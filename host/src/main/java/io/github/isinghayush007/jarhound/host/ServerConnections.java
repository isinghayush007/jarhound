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
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;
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

    private record Running(StdioMcpClientTransport transport, Process process) {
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

    private final Object lock = new Object();
    private final List<Running> running = new ArrayList<>();
    private boolean closed;
    private List<Connection> connections = List.of();
    private List<ExposedTool> tools = List.of();
    private Set<String> notAllowedTools = Set.of();
    private List<ServerInstructions> instructions = List.of();

    ServerConnections() {
    }

    /**
     * Starts each configured server, runs server/discover and tools/list under the start-up
     * diagnostics, and exposes only the tools named in the server's read-only-tools list. A server
     * that fails gets one line on stderr and is skipped.
     */
    void connect(HostConfig config, Terminal terminal, DiagnosticContext startup) {
        List<Connection> openedConnections = new ArrayList<>();
        List<ExposedTool> exposedTools = new ArrayList<>();
        Set<String> blockedTools = new HashSet<>();
        List<ServerInstructions> serverInstructions = new ArrayList<>();
        Map<String, HostConfig.Server> servers = config.servers() == null ? Map.of() : config.servers();
        String apiKey = config.llm() == null ? null : config.llm().apiKey();

        for (Map.Entry<String, HostConfig.Server> entry : servers.entrySet()) {
            if (isClosed()) {
                break;
            }
            String name = entry.getKey();
            Connection connection = open(name, entry.getValue(), config.toolTimeout(), apiKey, terminal, startup);
            if (connection == null) {
                continue;
            }
            openedConnections.add(connection);
            if (connection.instructions() != null && !connection.instructions().isBlank()) {
                serverInstructions.add(new ServerInstructions(name, connection.instructions()));
            }
            for (Tool tool : connection.tools()) {
                String qualified = name + "__" + tool.name();
                if (!qualified.matches(TOOL_NAME_PATTERN)) {
                    LOG.info(
                            "Leaving out tool {} from server {}: name does not match {}",
                            LlmErrors.oneLine(tool.name()),
                            name,
                            TOOL_NAME_PATTERN);
                    blockedTools.add(qualified);
                    continue;
                }
                if (!connection.readOnlyTools().contains(tool.name())) {
                    blockedTools.add(qualified);
                    continue;
                }
                exposedTools.add(new ExposedTool(qualified, name, tool));
            }
        }
        connections = List.copyOf(openedConnections);
        tools = List.copyOf(exposedTools);
        notAllowedTools = Set.copyOf(blockedTools);
        instructions = List.copyOf(serverInstructions);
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
    CallToolResult callTool(
            String serverName, String toolName, Map<String, Object> arguments, DiagnosticContext diagnostics) {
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
        List<Running> toClose;
        synchronized (lock) {
            if (closed) {
                return;
            }
            closed = true;
            toClose = List.copyOf(running);
        }
        toClose.forEach(item -> closeQuietly(item.transport(), item.process()));
    }

    boolean isClosed() {
        synchronized (lock) {
            return closed;
        }
    }

    private boolean register(Running item) {
        synchronized (lock) {
            if (closed) {
                return false;
            }
            running.add(item);
            return true;
        }
    }

    private Connection open(
            String name,
            HostConfig.Server server,
            long toolTimeoutMs,
            String apiKey,
            Terminal terminal,
            DiagnosticContext startup) {
        if (isClosed()) {
            return null;
        }
        List<String> command = server == null || server.command() == null ? List.of() : server.command();
        if (command.isEmpty()) {
            recordStartupFailure(name, "command is not configured", startup);
            if (!isClosed()) {
                terminal.status("Server " + name + " could not start: command is not configured");
            }
            return null;
        }

        Process process;
        try {
            process = startProcess(command, apiKey);
        } catch (IOException | RuntimeException e) {
            String reason = LlmErrors.oneLine(reason(e));
            recordStartupFailure(name, reason, startup);
            if (!isClosed()) {
                terminal.status("Server " + name + " could not start: " + reason);
            }
            return null;
        }

        StderrPump stderrPump = startStderrPump(name, process);
        StdioMcpClientTransport transport = null;
        try {
            transport = StdioMcpClientTransport.builder(process.getInputStream(), process.getOutputStream())
                    .start();
            if (!register(new Running(transport, process))) {
                closeQuietly(transport, process);
                return null;
            }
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
            String failureMessage = describeFailure(process, stderrPump, e);
            closeQuietly(transport, process);
            startup.markPartial();
            if (!isClosed()) {
                terminal.status("Server " + name + " did not answer: " + failureMessage);
            }
            return null;
        }
    }

    // The SDK's ServerParameters adds variables to the inherited environment, so the process is
    // started here to remove the API key, whatever name it was configured under.
    private static Process startProcess(List<String> command, String apiKey) throws IOException {
        ProcessBuilder builder = new ProcessBuilder(command);
        Map<String, String> environment = builder.environment();
        environment.remove("GEMINI_API_KEY");
        environment.remove("JARHOUND_LLM_API_KEY");
        environment.remove("JARHOUND_LLM_APIKEY");
        if (apiKey != null && !apiKey.isBlank()) {
            List<String> withKey = environment.entrySet().stream()
                    .filter(entry -> entry.getValue() != null && entry.getValue().contains(apiKey))
                    .map(Map.Entry::getKey)
                    .toList();
            withKey.forEach(environment::remove);
        }
        return builder.start();
    }

    private static StderrPump startStderrPump(String serverName, Process process) {
        return new StderrPump(serverName, process);
    }

    private static String describeFailure(Process process, StderrPump stderrPump, Throwable failure) {
        if (!process.isAlive()) {
            stderrPump.join(500);
            String exit = "exited with code " + process.exitValue();
            String last = stderrPump.lastLine();
            if (last == null || last.isBlank()) {
                return exit;
            }
            return LlmErrors.oneLine(last) + " (" + exit + ")";
        }
        return LlmErrors.oneLine(reason(failure));
    }

    private static final class StderrPump {

        private final Thread thread;
        private final AtomicReference<String> lastLine = new AtomicReference<>();

        private StderrPump(String serverName, Process process) {
            this.thread = Thread.ofVirtual().name("mcp-stderr-" + serverName).start(() -> {
                try (var reader =
                        new BufferedReader(new InputStreamReader(process.getErrorStream(), StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = reader.readLine()) != null) {
                        lastLine.set(line);
                        LOG.info("{} stderr: {}", serverName, line);
                    }
                } catch (IOException e) {
                    // The process ended and closed its stderr.
                }
            });
        }

        private void join(long millis) {
            try {
                thread.join(millis);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }

        private String lastLine() {
            return lastLine.get();
        }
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
        List<ProcessHandle> descendants = process == null ? List.of() : process.descendants().toList();
        if (transport != null) {
            try {
                transport.close();
            } catch (RuntimeException ignored) {
                // Still stop the process below.
            }
        }
        if (process != null && process.isAlive()) {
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
        for (ProcessHandle descendant : descendants) {
            if (descendant.isAlive()) {
                descendant.destroyForcibly();
                awaitExit(descendant);
            }
        }
    }

    private static void awaitExit(ProcessHandle handle) {
        try {
            handle.onExit().get(STOP_WAIT_MS, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (ExecutionException | TimeoutException ignored) {
            // Best effort: destroyForcibly was already sent.
        }
    }
}
