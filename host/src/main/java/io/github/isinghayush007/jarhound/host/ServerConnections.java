package io.github.isinghayush007.jarhound.host;

import io.github.isinghayush007.jarhound.common.diagnostics.DiagnosticContext;
import io.github.isinghayush007.jarhound.common.diagnostics.DownstreamCall;
import io.modelcontextprotocol.modern.McpSchema.CallToolResult;
import io.modelcontextprotocol.modern.McpSchema.DiscoverResult;
import io.modelcontextprotocol.modern.McpSchema.Implementation;
import io.modelcontextprotocol.modern.McpSchema.ListToolsResult;
import io.modelcontextprotocol.modern.McpSchema.Tool;
import io.modelcontextprotocol.modern.client.McpClient;
import io.modelcontextprotocol.modern.client.McpSyncClient;
import io.modelcontextprotocol.modern.client.McpTimeoutException;
import io.modelcontextprotocol.modern.client.transport.HttpClientMcpTransport;
import io.modelcontextprotocol.modern.client.transport.StdioMcpClientTransport;
import java.io.IOException;
import java.net.URI;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Starts the configured MCP servers, keeps their connections and runs their read-only tools. */
final class ServerConnections implements AutoCloseable {

    static final String TOOL_NAME_PATTERN = "^[a-zA-Z0-9_-]{1,64}$";
    static final String SERVER_NAME_PATTERN = "^[a-z0-9-]{1,20}$";
    static final long HTTP_CONNECT_TIMEOUT_MS = 2000;

    private static final Logger LOG = LoggerFactory.getLogger(ServerConnections.class);
    private static final String CLIENT_NAME = "jarhound-host";
    private static final String CLIENT_VERSION = "0.1.0-SNAPSHOT";

    record ExposedTool(String qualifiedName, String server, Tool definition) {
    }

    record ServerInstructions(String server, String text) {
    }

    private record Running(StdioMcpClientTransport transport, ServerProcess process) {
    }

    private record Connection(
            String name,
            McpSyncClient client,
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
     * Opens every configured server at the same time and keeps the configuration order for tools
     * and instructions, whatever answers first. Only the tools named in a server's read-only-tools
     * list are exposed. A server with a bad name or configuration, or one that fails to answer,
     * gets one line on stderr and is skipped.
     */
    void connect(HostConfig config, Terminal terminal, DiagnosticContext startup) {
        Map<String, HostConfig.Server> servers = config.servers() == null ? Map.of() : config.servers();
        String apiKey = config.llm() == null ? null : config.llm().apiKey();
        List<Map.Entry<String, HostConfig.Server>> entries = List.copyOf(servers.entrySet());
        List<Connection> openedConnections = new ArrayList<>(entries.size());

        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<Connection>> futures = entries.stream()
                    .map(entry -> executor.submit(() -> openConfigured(
                            entry.getKey(), entry.getValue(), config.toolTimeout(), apiKey, terminal, startup)))
                    .toList();
            for (int i = 0; i < futures.size(); i++) {
                try {
                    openedConnections.add(futures.get(i).get());
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    for (int j = openedConnections.size(); j < entries.size(); j++) {
                        openedConnections.add(null);
                    }
                    break;
                } catch (ExecutionException e) {
                    String reason = LlmErrors.describeMcpFailure(e.getCause());
                    startup.markPartial();
                    if (!isClosed()) {
                        terminal.status("Server " + entries.get(i).getKey() + " did not answer: " + reason);
                    }
                    openedConnections.add(null);
                }
            }
        }

        List<ExposedTool> exposedTools = new ArrayList<>();
        Set<String> blockedTools = new HashSet<>();
        List<ServerInstructions> serverInstructions = new ArrayList<>();
        for (int i = 0; i < entries.size(); i++) {
            Connection connection = openedConnections.get(i);
            if (connection == null) {
                continue;
            }
            String name = connection.name();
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
        connections = List.copyOf(openedConnections.stream().filter(c -> c != null).toList());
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

    int serverCount() {
        return connections.size();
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

    private Connection openConfigured(
            String name,
            HostConfig.Server server,
            long toolTimeoutMs,
            String apiKey,
            Terminal terminal,
            DiagnosticContext startup) {
        if (isClosed()) {
            return null;
        }
        if (!name.matches(SERVER_NAME_PATTERN)) {
            startup.markPartial();
            LOG.info("Leaving out server {}: name does not match {}", LlmErrors.oneLine(name), SERVER_NAME_PATTERN);
            if (!isClosed()) {
                terminal.status("Server name \"" + LlmErrors.oneLine(name) + "\" is not allowed: names must match "
                        + SERVER_NAME_PATTERN);
            }
            return null;
        }
        List<String> command = server == null || server.command() == null ? List.of() : server.command();
        String url = server == null || server.url() == null ? "" : server.url().trim();
        boolean hasCommand = !command.isEmpty();
        boolean hasUrl = !url.isBlank();
        if (hasCommand == hasUrl) {
            String reason = hasCommand
                    ? "set either command or url, not both"
                    : "neither command nor url is configured";
            recordStartupFailure(name, reason, startup);
            if (!isClosed()) {
                terminal.status("Server " + name + " could not start: " + reason);
            }
            return null;
        }
        if (hasUrl) {
            return openHttp(name, url, server, toolTimeoutMs, terminal, startup);
        }
        return openStdio(name, command, server, toolTimeoutMs, apiKey, terminal, startup);
    }

    private Connection openStdio(
            String name,
            List<String> command,
            HostConfig.Server server,
            long toolTimeoutMs,
            String apiKey,
            Terminal terminal,
            DiagnosticContext startup) {
        ServerProcess process;
        try {
            process = ServerProcess.start(name, command, apiKey);
        } catch (IOException | RuntimeException e) {
            String reason = ServerProcess.describeStartFailure(e);
            recordStartupFailure(name, reason, startup);
            if (!isClosed()) {
                terminal.status("Server " + name + " could not start: " + reason);
            }
            return null;
        }

        StdioMcpClientTransport transport = null;
        try {
            transport = StdioMcpClientTransport.builder(process.stdout(), process.stdin())
                    .start();
            if (!register(new Running(transport, process))) {
                closeQuietly(transport, process);
                return null;
            }
            RecordingTransport recording = new RecordingTransport(transport);
            McpSyncClient client = client(recording, toolTimeoutMs);
            return connectClient(name, server, recording, client, startup);
        } catch (RuntimeException e) {
            String failureMessage = process.describeFailure(e);
            closeQuietly(transport, process);
            startup.markPartial();
            if (!isClosed()) {
                terminal.status("Server " + name + " did not answer: " + failureMessage);
            }
            return null;
        }
    }

    // An HTTP server has no process to start or stop; every call brings its own connection.
    private Connection openHttp(
            String name,
            String url,
            HostConfig.Server server,
            long toolTimeoutMs,
            Terminal terminal,
            DiagnosticContext startup) {
        URI endpoint;
        try {
            endpoint = URI.create(url);
        } catch (IllegalArgumentException e) {
            String reason = "invalid url: " + LlmErrors.oneLine(e.getMessage());
            recordStartupFailure(name, reason, startup);
            if (!isClosed()) {
                terminal.status("Server " + name + " could not start: " + reason);
            }
            return null;
        }
        try {
            HttpClientMcpTransport transport = HttpClientMcpTransport.builder(endpoint)
                    .connectTimeout(Duration.ofMillis(HTTP_CONNECT_TIMEOUT_MS))
                    .build();
            RecordingTransport recording = new RecordingTransport(transport);
            McpSyncClient client = client(recording, toolTimeoutMs);
            return connectClient(name, server, recording, client, startup);
        } catch (RuntimeException e) {
            String failureMessage = failureMessage(e);
            startup.markPartial();
            if (!isClosed()) {
                terminal.status("Server " + name + " did not answer: " + failureMessage + startHint(name));
            }
            return null;
        }
    }

    private Connection connectClient(
            String name,
            HostConfig.Server server,
            RecordingTransport recording,
            McpSyncClient client,
            DiagnosticContext startup) {
        DiscoverResult discovered = tracked(recording, startup, name, client::discover);
        ListToolsResult listed = tracked(recording, startup, name, () -> client.listTools().list());
        return new Connection(
                name,
                client,
                recording,
                listed.tools() == null ? List.of() : listed.tools(),
                server.readOnlyTools() == null ? List.of() : server.readOnlyTools(),
                discovered.instructions());
    }

    private static McpSyncClient client(RecordingTransport recording, long toolTimeoutMs) {
        Duration timeout = Duration.ofMillis(toolTimeoutMs);
        return McpClient.sync(recording)
                .clientInfo(Implementation.builder(CLIENT_NAME, CLIENT_VERSION).build())
                .roundTimeout(timeout)
                .callTimeout(timeout)
                .transportContextProvider(recording::transportContext)
                .build();
    }

    private static String failureMessage(Throwable failure) {
        if (failure instanceof McpTimeoutException timeout
                && timeout.getMessage() != null
                && !timeout.getMessage().isBlank()) {
            return LlmErrors.oneLine(timeout.getMessage());
        }
        return LlmErrors.describeMcpFailure(failure);
    }

    private static String startHint(String serverName) {
        if (!"advisory".equals(serverName)) {
            return "";
        }
        return " (start it with ./jarhound, or java -jar advisory-server/target/advisory-server.jar)";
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

    private static void closeQuietly(StdioMcpClientTransport transport, ServerProcess process) {
        if (process != null) {
            process.close();
        }
        if (transport != null) {
            try {
                transport.close();
            } catch (RuntimeException ignored) {
                // The process is already stopped.
            }
        }
    }
}
