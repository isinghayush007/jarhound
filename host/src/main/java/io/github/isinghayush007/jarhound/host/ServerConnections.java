package io.github.isinghayush007.jarhound.host;

import io.github.isinghayush007.jarhound.common.diagnostics.DiagnosticContext;
import io.github.isinghayush007.jarhound.common.diagnostics.DownstreamCall;
import io.modelcontextprotocol.modern.McpException;
import io.modelcontextprotocol.modern.McpSchema.CallToolResult;
import io.modelcontextprotocol.modern.McpSchema.DiscoverResult;
import io.modelcontextprotocol.modern.McpSchema.Implementation;
import io.modelcontextprotocol.modern.McpSchema.ListToolsResult;
import io.modelcontextprotocol.modern.McpSchema.Tool;
import io.modelcontextprotocol.modern.client.McpClient;
import io.modelcontextprotocol.modern.client.McpSyncClient;
import io.modelcontextprotocol.modern.client.transport.StdioMcpClientTransport;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Starts the configured MCP servers, keeps their connections and runs their read-only tools. */
final class ServerConnections implements AutoCloseable {

    static final String TOOL_NAME_PATTERN = "^[a-zA-Z0-9_-]{1,64}$";

    private static final Logger LOG = LoggerFactory.getLogger(ServerConnections.class);
    private static final String CLIENT_NAME = "jarhound-host";
    private static final String CLIENT_VERSION = "0.1.0-SNAPSHOT";
    private static final long STOP_WAIT_MS = 2000;

    record ExposedTool(String qualifiedName, String server, Tool definition) {
    }

    record ServerInstructions(String server, String text) {
    }

    private record Connection(
            String name,
            McpSyncClient client,
            StdioMcpClientTransport transport,
            Process process,
            RecordingTransport recording,
            List<Tool> tools,
            List<String> readOnlyTools,
            String instructions) {
    }

    private final List<Connection> connections;
    private final List<ExposedTool> tools;
    private final Set<String> notAllowedTools;
    private final List<ServerInstructions> instructions;
    private final AtomicBoolean closed = new AtomicBoolean();

    private ServerConnections(
            List<Connection> connections,
            List<ExposedTool> tools,
            Set<String> notAllowedTools,
            List<ServerInstructions> instructions) {
        this.connections = connections;
        this.tools = tools;
        this.notAllowedTools = notAllowedTools;
        this.instructions = instructions;
    }

    /**
     * Starts each configured server, runs server/discover and tools/list under the start-up
     * diagnostics, and exposes only the tools named in the server's read-only-tools list. A server
     * that fails gets one line on stderr and is skipped.
     */
    static ServerConnections connect(HostConfig config, Terminal terminal, DiagnosticContext startup) {
        List<Connection> connections = new ArrayList<>();
        List<ExposedTool> tools = new ArrayList<>();
        Set<String> notAllowedTools = new HashSet<>();
        List<ServerInstructions> instructions = new ArrayList<>();
        Map<String, HostConfig.Server> servers = config.servers() == null ? Map.of() : config.servers();

        for (Map.Entry<String, HostConfig.Server> entry : servers.entrySet()) {
            String name = entry.getKey();
            Connection connection = open(name, entry.getValue(), config.toolTimeout(), terminal, startup);
            if (connection == null) {
                continue;
            }
            connections.add(connection);
            if (connection.instructions() != null && !connection.instructions().isBlank()) {
                instructions.add(new ServerInstructions(name, connection.instructions()));
            }
            for (Tool tool : connection.tools()) {
                String qualified = name + "__" + tool.name();
                if (!qualified.matches(TOOL_NAME_PATTERN)) {
                    LOG.info(
                            "Leaving out tool {} from server {}: name does not match {}",
                            LlmErrors.oneLine(tool.name()),
                            name,
                            TOOL_NAME_PATTERN);
                    notAllowedTools.add(qualified);
                    continue;
                }
                if (!connection.readOnlyTools().contains(tool.name())) {
                    notAllowedTools.add(qualified);
                    continue;
                }
                tools.add(new ExposedTool(qualified, name, tool));
            }
        }
        return new ServerConnections(
                List.copyOf(connections), List.copyOf(tools), Set.copyOf(notAllowedTools), List.copyOf(instructions));
    }

    List<ExposedTool> tools() {
        return tools;
    }

    boolean isNotAllowed(String qualifiedName) {
        return notAllowedTools.contains(qualifiedName);
    }

    List<ServerInstructions> instructions() {
        return instructions;
    }

    /** Runs one read-only tool on its server, recording the exchange under the question's diagnostics. */
    CallToolResult callTool(String serverName, String toolName, Map<String, Object> arguments, DiagnosticContext diagnostics) {
        Connection connection = connections.stream()
                .filter(candidate -> candidate.name().equals(serverName))
                .findFirst()
                .orElseThrow(() -> new IllegalStateException("No connection for server " + serverName));
        try (DownstreamCall call = diagnostics.downstreamCall(serverName)) {
            try {
                CallToolResult result = connection
                        .recording()
                        .withCall(call, () -> connection.client()
                                .tool(toolName)
                                .arguments(arguments)
                                .call());
                if (Boolean.TRUE.equals(result.isError())) {
                    call.fail("Tool returned an error result");
                }
                return result;
            } catch (RuntimeException e) {
                call.fail(e);
                throw e;
            }
        }
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        connections.forEach(connection -> closeQuietly(connection.transport(), connection.process()));
    }

    private static Connection open(
            String name, HostConfig.Server server, long toolTimeoutMs, Terminal terminal, DiagnosticContext startup) {
        List<String> command = server == null || server.command() == null ? List.of() : server.command();
        if (command.isEmpty()) {
            recordStartupFailure(name, "command is not configured", startup);
            terminal.status("Server " + name + " could not start: command is not configured");
            return null;
        }

        Process process;
        try {
            process = startProcess(command);
        } catch (IOException | RuntimeException e) {
            String reason = LlmErrors.oneLine(reason(e));
            recordStartupFailure(name, reason, startup);
            terminal.status("Server " + name + " could not start: " + reason);
            return null;
        }

        StdioMcpClientTransport transport = null;
        try {
            startStderrPump(name, process);
            transport = StdioMcpClientTransport.builder(process.getInputStream(), process.getOutputStream())
                    .start();
            RecordingTransport recording = new RecordingTransport(transport);
            Duration timeout = Duration.ofMillis(toolTimeoutMs);
            McpSyncClient client = McpClient.sync(recording)
                    .clientInfo(Implementation.builder(CLIENT_NAME, CLIENT_VERSION).build())
                    .roundTimeout(timeout)
                    .callTimeout(timeout)
                    .transportContextProvider(recording::transportContext)
                    .build();
            DiscoverResult discovered = tracked(recording, startup, name, client::discover);
            ListToolsResult listed = tracked(recording, startup, name, () -> client.listTools().list());
            return new Connection(
                    name,
                    client,
                    transport,
                    process,
                    recording,
                    listed.tools() == null ? List.of() : listed.tools(),
                    server.readOnlyTools() == null ? List.of() : server.readOnlyTools(),
                    discovered.instructions());
        } catch (RuntimeException e) {
            closeQuietly(transport, process);
            terminal.status("Server " + name + " did not answer: " + LlmErrors.oneLine(reason(e)));
            startup.markPartial();
            return null;
        }
    }

    // The SDK's ServerParameters adds variables to the inherited environment, so the process is
    // started here to remove the API key before the server and any Maven it runs can see it.
    private static Process startProcess(List<String> command) throws IOException {
        ProcessBuilder builder = new ProcessBuilder(command);
        builder.environment().remove("GEMINI_API_KEY");
        builder.environment().remove("JARHOUND_LLM_API_KEY");
        return builder.start();
    }

    private static void startStderrPump(String serverName, Process process) {
        Thread.ofVirtual().name("mcp-stderr-" + serverName).start(() -> {
            try (var reader =
                    new BufferedReader(new InputStreamReader(process.getErrorStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    LOG.info("{} stderr: {}", serverName, line);
                }
            } catch (IOException e) {
                // The process ended and closed its stderr.
            }
        });
    }

    private static <T> T tracked(
            RecordingTransport recording, DiagnosticContext diagnostics, String serverName, Supplier<T> work) {
        try (DownstreamCall call = diagnostics.downstreamCall(serverName)) {
            try {
                return recording.withCall(call, work);
            } catch (RuntimeException e) {
                call.fail(e);
                throw e;
            }
        }
    }

    private static void recordStartupFailure(String serverName, String reason, DiagnosticContext startup) {
        try (DownstreamCall call = startup.downstreamCall(serverName)) {
            call.fail(reason);
        }
        startup.markPartial();
    }

    private static String reason(Throwable failure) {
        if (failure instanceof McpException mcp && mcp.getMessage() != null && !mcp.getMessage().isBlank()) {
            return mcp.getMessage();
        }
        return LlmErrors.redactedRootCause(failure, null);
    }

    private static void closeQuietly(StdioMcpClientTransport transport, Process process) {
        if (transport != null) {
            try {
                transport.close();
            } catch (RuntimeException ignored) {
                // Still stop the process below.
            }
        }
        if (process != null && process.isAlive()) {
            process.descendants().forEach(ProcessHandle::destroyForcibly);
            process.destroy();
            try {
                if (!process.waitFor(STOP_WAIT_MS, TimeUnit.MILLISECONDS)) {
                    process.destroyForcibly();
                    process.waitFor(STOP_WAIT_MS, TimeUnit.MILLISECONDS);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                process.destroyForcibly();
            }
        }
    }
}
