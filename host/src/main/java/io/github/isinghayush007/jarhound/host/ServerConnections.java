package io.github.isinghayush007.jarhound.host;

import io.github.isinghayush007.jarhound.common.diagnostics.DiagnosticContext;
import io.github.isinghayush007.jarhound.common.diagnostics.DownstreamCall;
import io.github.isinghayush007.jarhound.host.RecordingTransport.RoundRecorder;
import io.modelcontextprotocol.modern.McpSchema.CallToolResult;
import io.modelcontextprotocol.modern.McpSchema.CompleteReference;
import io.modelcontextprotocol.modern.McpSchema.CompleteResult;
import io.modelcontextprotocol.modern.McpSchema.DiscoverResult;
import io.modelcontextprotocol.modern.McpSchema.GetPromptResult;
import io.modelcontextprotocol.modern.McpSchema.Implementation;
import io.modelcontextprotocol.modern.McpSchema.ListPromptsResult;
import io.modelcontextprotocol.modern.McpSchema.ListResourceTemplatesResult;
import io.modelcontextprotocol.modern.McpSchema.ListResourcesResult;
import io.modelcontextprotocol.modern.McpSchema.ListToolsResult;
import io.modelcontextprotocol.modern.McpSchema.ProgressParams;
import io.modelcontextprotocol.modern.McpSchema.ReadResourceResult;
import io.modelcontextprotocol.modern.McpSchema.ServerCapabilities;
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
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.function.ToLongFunction;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Starts the configured MCP servers, keeps their connections and runs their tools. */
final class ServerConnections implements AutoCloseable {

    static final String TOOL_NAME_PATTERN = "^[a-zA-Z0-9_-]{1,64}$";
    static final String SERVER_NAME_PATTERN = "^[a-z0-9-]{1,20}$";
    static final long HTTP_CONNECT_TIMEOUT_MS = 2000;
    static final long DEFAULT_STARTUP_TIMEOUT_MS = 20_000;
    static final int INSTRUCTION_LIMIT = 2000;
    static final String PROMPTS_LIST = "prompts/list";
    static final String RESOURCES_LIST = "resources/list";
    static final String RESOURCES_TEMPLATES_LIST = "resources/templates/list";
    static final String RESOURCES_READ = "resources/read";

    private static final Logger LOG = LoggerFactory.getLogger(ServerConnections.class);
    private static final String CLIENT_NAME = "jarhound-host";
    private static final String CLIENT_VERSION = "0.1.0-SNAPSHOT";

    record ExposedTool(String qualifiedName, String server, Tool definition, boolean approval, boolean alwaysLoaded) {
    }

    record ToolDelta(List<String> added, List<String> removed) {
    }

    interface ResourceListener {
        default void resourceInvalidated(String server, String uri) {
        }

        default void serverResourcesDropped(String server) {
        }
    }

    record ServerInstructions(String server, String text) {
    }

    record ServerInfo(String name, boolean prompts, boolean resources) {
    }

    private record Running(StdioMcpClientTransport transport, ServerProcess process) {
    }

    private record Connection(
            String name,
            McpSyncClient client,
            RecordingTransport recording,
            List<Tool> tools,
            List<String> readOnlyTools,
            List<String> approvalTools,
            Map<String, Long> toolTimeouts,
            String instructions,
            boolean alwaysLoaded,
            long toolTimeoutMs,
            ServerCapabilities capabilities) {

        long timeoutFor(String toolName) {
            Long override = toolTimeouts.get(toolName);
            return override != null && override > 0 ? override : toolTimeoutMs;
        }

        Connection withTools(List<Tool> newTools) {
            return new Connection(
                    name, client, recording, newTools, readOnlyTools, approvalTools, toolTimeouts, instructions,
                    alwaysLoaded, toolTimeoutMs, capabilities);
        }
    }

    private record Exposure(List<ExposedTool> tools, Set<String> blocked) {
    }

    private final Object lock = new Object();
    private final List<Running> running = new ArrayList<>();
    private final long startupTimeoutMs;
    private final ResultCache cache;
    private final Map<String, ReentrantLock> toolRefreshLocks = new ConcurrentHashMap<>();
    private boolean closed;
    private volatile boolean cacheEnabled = true;
    private volatile boolean noticesEnabled = true;
    private volatile ServerStreams streams;
    private volatile List<Connection> connections = List.of();
    private volatile List<ExposedTool> tools = List.of();
    private volatile Set<String> notAllowedTools = Set.of();
    private List<ServerInstructions> instructions = List.of();
    private List<ServerInstructions> serverDescriptions = List.of();
    private Terminal terminal;
    private Form form;
    private volatile ResourceListener resourceListener = new ResourceListener() {};
    private volatile Consumer<List<ExposedTool>> toolsListener = ignored -> {};

    ServerConnections() {
        this(DEFAULT_STARTUP_TIMEOUT_MS);
    }

    ServerConnections(long startupTimeoutMs) {
        this(startupTimeoutMs, new ResultCache());
    }

    ServerConnections(long startupTimeoutMs, ResultCache cache) {
        this.startupTimeoutMs = startupTimeoutMs;
        this.cache = cache;
    }

    /**
     * Opens every configured server at the same time and keeps the configuration order for tools
     * and instructions, whatever answers first. Only the tools named in a server's read-only-tools
     * list are exposed. A server with a bad name or configuration, or one that fails to answer,
     * gets one line on stderr and is skipped.
     */
    void connect(HostConfig config, Terminal terminal, DiagnosticContext startup) {
        this.terminal = terminal;
        this.form = new Form(terminal);
        cacheEnabled = config.cacheEnabled();
        noticesEnabled = config.noticesEnabled();
        Map<String, HostConfig.Server> configured =
                config.servers() == null ? Map.of() : config.servers();
        List<Future<Optional<Connection>>> futures;
        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            futures = configured.entrySet().stream()
                    .map(entry -> executor.submit(() -> openConfigured(
                            entry.getKey(), entry.getValue(), config.toolTimeout(), terminal, startup)))
                    .toList();
        }

        List<Connection> openedConnections = new ArrayList<>();
        for (Future<Optional<Connection>> future : futures) {
            if (future.state() == Future.State.SUCCESS) {
                future.resultNow().ifPresent(openedConnections::add);
            }
        }

        List<ServerInstructions> serverInstructions = new ArrayList<>();
        List<ServerInstructions> descriptions = new ArrayList<>();
        for (Connection connection : openedConnections) {
            String name = connection.name();
            String text = connection.instructions() == null ? "" : connection.instructions();
            descriptions.add(new ServerInstructions(name, text));
            if (!text.isBlank()) {
                serverInstructions.add(new ServerInstructions(name, text));
            }
        }
        Exposure exposure = expose(openedConnections);
        connections = List.copyOf(openedConnections);
        tools = exposure.tools();
        notAllowedTools = exposure.blocked();
        instructions = List.copyOf(serverInstructions);
        serverDescriptions = List.copyOf(descriptions);
        if (noticesEnabled) {
            ServerStreams started = new ServerStreams(this, cache, terminal);
            boolean startStreams;
            synchronized (lock) {
                startStreams = !closed;
                if (startStreams) {
                    streams = started;
                }
            }
            if (startStreams) {
                started.start(connections.stream()
                        .map(connection -> new ServerStreams.Target(
                                connection.name(), connection.client(), connection.capabilities()))
                        .toList());
            } else {
                started.close();
            }
        }
    }

    private static Exposure expose(List<Connection> connections) {
        List<ExposedTool> exposedTools = new ArrayList<>();
        Set<String> blockedTools = new HashSet<>();
        for (Connection connection : connections) {
            String name = connection.name();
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
                boolean approval = matches(connection.approvalTools(), tool.name());
                boolean readOnly = matches(connection.readOnlyTools(), tool.name());
                if (!approval && !readOnly) {
                    blockedTools.add(qualified);
                    continue;
                }
                exposedTools.add(new ExposedTool(qualified, name, tool, approval, connection.alwaysLoaded()));
            }
        }
        return new Exposure(List.copyOf(exposedTools), Set.copyOf(blockedTools));
    }

    // A tool is allowed when an exact name or a pattern with * standing for any characters matches
    // and no pattern starting with ! matches; the same matching serves any other tool list, such as
    // approval-tools.
    static boolean matches(List<String> patterns, String toolName) {
        if (patterns == null) {
            return false;
        }
        boolean allowed = false;
        for (String pattern : patterns) {
            if (pattern == null) {
                continue;
            }
            if (pattern.startsWith("!")) {
                if (matchesPattern(pattern.substring(1), toolName)) {
                    return false;
                }
            } else if (matchesPattern(pattern, toolName)) {
                allowed = true;
            }
        }
        return allowed;
    }

    static boolean matchesPattern(String pattern, String toolName) {
        if (pattern.indexOf('*') < 0) {
            return pattern.equals(toolName);
        }
        String regex = Arrays.stream(pattern.split("\\*", -1))
                .map(Pattern::quote)
                .collect(Collectors.joining(".*"));
        return toolName.matches(regex);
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

    List<ServerInstructions> serverDescriptions() {
        return serverDescriptions;
    }

    void setToolsListener(Consumer<List<ExposedTool>> listener) {
        toolsListener = listener == null ? ignored -> {} : listener;
        if (listener != null) {
            listener.accept(tools);
        }
    }

    void setResourceListener(ResourceListener listener) {
        resourceListener = listener == null ? new ResourceListener() {} : listener;
    }

    void flushNotices(Terminal terminal) {
        ServerStreams current = streams;
        if (current != null) {
            current.flush(terminal);
        }
    }

    void status(String line) {
        Terminal current = terminal;
        if (current != null) {
            current.status(line);
        }
    }

    /** Drops the cache of one resource read and lets listeners know its content changed. */
    void resourceUpdated(String server, String uri) {
        cache.drop(new ResultCache.Key(server, RESOURCES_READ, uri));
        resourceListener.resourceInvalidated(server, uri);
    }

    void resourcesListChanged(String server) {
        dropServerResources(server);
    }

    void promptsListChanged(String server) {
        cache.drop(server, PROMPTS_LIST);
    }

    void serverResourcesChanged(String server) {
        resourceListener.serverResourcesDropped(server);
    }

    /** Re-reads the tools of one server after its list-changed notice and updates the offered tools. */
    ToolDelta refreshTools(String server, DiagnosticContext diagnostics) {
        ReentrantLock refreshLock = toolRefreshLocks.computeIfAbsent(server, ignored -> new ReentrantLock());
        refreshLock.lock();
        try {
            Connection connection = connection(server);
            ListToolsResult listed = tracked(
                    connection.recording(),
                    diagnostics,
                    server,
                    () -> connection.client().listTools().skipCache().list());
            List<Tool> listedTools = listed.tools() == null ? List.of() : listed.tools();
            List<String> added;
            List<String> removed;
            List<ExposedTool> updated;
            synchronized (lock) {
                if (closed) {
                    return new ToolDelta(List.of(), List.of());
                }
                List<Connection> nextConnections = connections.stream()
                        .map(candidate -> candidate.name().equals(server) ? candidate.withTools(listedTools) : candidate)
                        .toList();
                Exposure exposure = expose(nextConnections);
                List<String> before = tools.stream()
                        .filter(tool -> tool.server().equals(server))
                        .map(tool -> tool.definition().name())
                        .toList();
                List<String> after = exposure.tools().stream()
                        .filter(tool -> tool.server().equals(server))
                        .map(tool -> tool.definition().name())
                        .toList();
                added = after.stream().filter(name -> !before.contains(name)).toList();
                removed = before.stream().filter(name -> !after.contains(name)).toList();
                connections = List.copyOf(nextConnections);
                tools = exposure.tools();
                notAllowedTools = exposure.blocked();
                updated = tools;
            }
            toolsListener.accept(updated);
            return new ToolDelta(added, removed);
        } finally {
            refreshLock.unlock();
        }
    }

    int serverCount() {
        return connections.size();
    }

    List<ServerInfo> servers() {
        return connections.stream()
                .map(connection -> new ServerInfo(
                        connection.name(),
                        connection.capabilities().prompts() != null,
                        connection.capabilities().resources() != null))
                .toList();
    }

    /** Runs one tool on its server, recording each round under the question's diagnostics. */
    CallToolResult callTool(
            String serverName, String toolName, Map<String, Object> arguments, DiagnosticContext diagnostics) {
        Connection connection = connection(serverName);
        boolean readOnly = matches(connection.readOnlyTools(), toolName)
                && !matches(connection.approvalTools(), toolName);
        RoundRecorder recorder = new RoundRecorder(diagnostics, serverName);
        Tool definition = connection.tools().stream()
                .filter(tool -> tool.name().equals(toolName))
                .findFirst()
                .orElse(null);
        try {
            CallToolResult result = connection.recording().withRecorder(recorder, () -> {
                AtomicBoolean running = new AtomicBoolean(true);
                AtomicLong lastProgress = new AtomicLong();
                try {
                    McpSyncClient.ToolSpec spec = definition == null
                            ? connection.client().tool(toolName)
                            : connection.client().tool(definition);
                    return spec.arguments(arguments)
                            .roundTimeout(Duration.ofMillis(connection.timeoutFor(toolName)))
                            .formElicitation(request -> form.ask(serverName, request, diagnostics))
                            .progress(progress -> printProgress(
                                    serverName, toolName, progress, running, lastProgress))
                            .call();
                } finally {
                    running.set(false);
                }
            });
            if (Boolean.TRUE.equals(result.isError())) {
                recorder.failLast("Tool returned an error result");
            }
            return result;
        } catch (RuntimeException e) {
            recorder.failLast(e);
            throw e;
        } finally {
            if (!readOnly) {
                dropServerResources(serverName);
            }
        }
    }

    // A tool that is not read-only may have changed the server's resources, so forget what we
    // cached from them without waiting for a notice.
    private void dropServerResources(String server) {
        cache.drop(server, RESOURCES_READ);
        cache.drop(server, RESOURCES_LIST);
        cache.drop(server, RESOURCES_TEMPLATES_LIST);
        resourceListener.serverResourcesDropped(server);
    }

    // Prints progress at most once a second and never after the call has ended.
    private void printProgress(
            String serverName, String toolName, ProgressParams progress, AtomicBoolean running, AtomicLong lastPrint) {
        if (!running.get() || progress == null) {
            return;
        }
        String message = progress.message();
        if (message == null || message.isBlank()) {
            return;
        }
        String cleaned = Terminal.visible(Terminal.withoutControl(message).replaceAll("\\s+", " ").trim());
        if (cleaned.isEmpty()) {
            return;
        }
        long now = System.nanoTime();
        long previous = lastPrint.get();
        if (previous != 0 && now - previous < 1_000_000_000L) {
            return;
        }
        if (lastPrint.compareAndSet(previous, now)) {
            terminal.status(serverName + ": " + toolName + ": " + cleaned);
        }
    }

    ResultCache.Read<ListPromptsResult> listPrompts(
            String serverName, String cursor, DiagnosticContext diagnostics) {
        Connection connection = connection(serverName);
        Duration timeout = Duration.ofMillis(connection.toolTimeoutMs());
        return cachedRead(
                connection,
                PROMPTS_LIST,
                cursor == null ? "" : cursor,
                diagnostics,
                () -> connection.client()
                        .prompts()
                        .cursor(cursor)
                        .roundTimeout(timeout)
                        .list(),
                result -> ttlOf(result.ttlMs()));
    }

    ResultCache.Read<ListResourcesResult> listResources(
            String serverName, String cursor, DiagnosticContext diagnostics) {
        Connection connection = connection(serverName);
        Duration timeout = Duration.ofMillis(connection.toolTimeoutMs());
        return cachedRead(
                connection,
                RESOURCES_LIST,
                cursor == null ? "" : cursor,
                diagnostics,
                () -> connection.client()
                        .resources()
                        .cursor(cursor)
                        .roundTimeout(timeout)
                        .list(),
                result -> ttlOf(result.ttlMs()));
    }

    ResultCache.Read<ListResourceTemplatesResult> listResourceTemplates(
            String serverName, String cursor, DiagnosticContext diagnostics) {
        Connection connection = connection(serverName);
        Duration timeout = Duration.ofMillis(connection.toolTimeoutMs());
        return cachedRead(
                connection,
                RESOURCES_TEMPLATES_LIST,
                cursor == null ? "" : cursor,
                diagnostics,
                () -> connection.client()
                        .resourceTemplates()
                        .cursor(cursor)
                        .roundTimeout(timeout)
                        .list(),
                result -> ttlOf(result.ttlMs()));
    }

    GetPromptResult getPrompt(
            String serverName, String name, Map<String, String> arguments, DiagnosticContext diagnostics) {
        Connection connection = connection(serverName);
        Duration timeout = Duration.ofMillis(connection.toolTimeoutMs());
        return recorded(connection, diagnostics, () -> connection.client()
                .prompt(name)
                .arguments(arguments)
                .roundTimeout(timeout)
                .formElicitation(request -> form.ask(serverName, request, diagnostics))
                .get());
    }

    ResultCache.Read<ReadResourceResult> readResource(
            String serverName, String uri, DiagnosticContext diagnostics) {
        return readResource(serverName, uri, diagnostics, false);
    }

    /** Reads a resource again even if a broken stream still has an older cached copy. */
    ResultCache.Read<ReadResourceResult> readResourceFresh(
            String serverName, String uri, DiagnosticContext diagnostics) {
        return readResource(serverName, uri, diagnostics, true);
    }

    private ResultCache.Read<ReadResourceResult> readResource(
            String serverName, String uri, DiagnosticContext diagnostics, boolean fresh) {
        Connection connection = connection(serverName);
        if (noticesEnabled) {
            ServerStreams current = streams;
            if (current != null) {
                current.attach(connection.name(), uri);
            }
        }
        if (fresh && cacheEnabled) {
            cache.drop(new ResultCache.Key(connection.name(), RESOURCES_READ, uri));
        }
        Duration timeout = Duration.ofMillis(connection.toolTimeoutMs());
        return cachedRead(
                connection,
                RESOURCES_READ,
                uri,
                diagnostics,
                () -> connection.client()
                        .resource(uri)
                        .roundTimeout(timeout)
                        .formElicitation(request -> form.ask(serverName, request, diagnostics))
                        .read(),
                result -> ttlOf(result.ttlMs()));
    }

    private <T> ResultCache.Read<T> cachedRead(
            Connection connection,
            String method,
            String parameters,
            DiagnosticContext diagnostics,
            Supplier<T> call,
            ToLongFunction<T> ttlOf) {
        if (!cacheEnabled) {
            T value = recorded(connection, diagnostics, call);
            ResultCache.Read<T> read = new ResultCache.Read<>(value, false, 0, false);
            recordCache(diagnostics, read);
            return read;
        }
        ResultCache.Key key = new ResultCache.Key(connection.name(), method, parameters);
        ResultCache.Read<T> read =
                cache.read(key, () -> loadCached(connection, diagnostics, call, ttlOf));
        recordCache(diagnostics, read);
        return read;
    }

    // A read that took more than one exchange went through an input round or an elicitation, so
    // its result is used once and never kept.
    private <T> ResultCache.Loaded<T> loadCached(
            Connection connection, DiagnosticContext diagnostics, Supplier<T> call, ToLongFunction<T> ttlOf) {
        RoundRecorder recorder = new RoundRecorder(diagnostics, connection.name());
        try {
            T value = connection.recording().withRecorder(recorder, call);
            long ttl = recorder.rounds() > 1 ? 0 : ttlOf.applyAsLong(value);
            return new ResultCache.Loaded<>(value, ttl);
        } catch (RuntimeException e) {
            recorder.failLast(e);
            throw e;
        }
    }

    private static long ttlOf(Long ttlMs) {
        return ttlMs == null ? 0 : ttlMs;
    }

    private static void recordCache(DiagnosticContext diagnostics, ResultCache.Read<?> read) {
        if (read.fromCache()) {
            diagnostics.increment("cache-hits");
            long stale = read.ageMs();
            String previous = diagnostics.snapshot().get("stale-ms");
            if (previous != null) {
                try {
                    stale = Math.max(stale, Long.parseLong(previous));
                } catch (NumberFormatException ignored) {
                    // A non-numeric value can only come from our own defaults.
                }
            }
            diagnostics.add("stale-ms", stale);
        } else {
            diagnostics.increment("cache-misses");
        }
    }

    CompleteResult complete(
            String serverName,
            CompleteReference ref,
            String argumentName,
            String argumentValue,
            Map<String, String> context,
            DiagnosticContext diagnostics) {
        Connection connection = connection(serverName);
        Duration timeout = Duration.ofMillis(connection.toolTimeoutMs());
        return recorded(connection, diagnostics, () -> connection.client()
                .completion(ref, argumentName, argumentValue)
                .context(context == null || context.isEmpty() ? null : context)
                .roundTimeout(timeout)
                .callTimeout(timeout)
                .complete());
    }

    private Connection connection(String serverName) {
        return connections.stream()
                .filter(candidate -> candidate.name().equals(serverName))
                .findFirst()
                .orElseThrow(() -> new IllegalStateException("No connection for server " + serverName));
    }

    private static <T> T recorded(Connection connection, DiagnosticContext diagnostics, Supplier<T> work) {
        RoundRecorder recorder = new RoundRecorder(diagnostics, connection.name());
        try {
            return connection.recording().withRecorder(recorder, work);
        } catch (RuntimeException e) {
            recorder.failLast(e);
            throw e;
        }
    }

    @Override
    public void close() {
        ServerStreams toStop = streams;
        if (toStop != null) {
            toStop.close();
        }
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

    private Optional<Connection> openConfigured(
            String name,
            HostConfig.Server server,
            long toolTimeoutMs,
            Terminal terminal,
            DiagnosticContext startup) {
        if (isClosed()) {
            return Optional.empty();
        }
        if (!name.matches(SERVER_NAME_PATTERN)) {
            startup.markPartial();
            LOG.info("Leaving out server {}: name does not match {}", LlmErrors.oneLine(name), SERVER_NAME_PATTERN);
            if (!isClosed()) {
                terminal.status("Server name \"" + LlmErrors.oneLine(name) + "\" is not allowed: names must match "
                        + SERVER_NAME_PATTERN);
            }
            return Optional.empty();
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
            return Optional.empty();
        }
        if (hasUrl) {
            return openHttp(name, url, server, toolTimeoutMs, terminal, startup);
        }
        List<String> env = server == null || server.env() == null ? List.of() : server.env();
        return openStdio(name, command, server, toolTimeoutMs, env, terminal, startup);
    }

    private Optional<Connection> openStdio(
            String name,
            List<String> command,
            HostConfig.Server server,
            long toolTimeoutMs,
            List<String> env,
            Terminal terminal,
            DiagnosticContext startup) {
        ServerProcess process;
        try {
            process = ServerProcess.start(name, command, env);
        } catch (IOException | RuntimeException e) {
            String reason = ServerProcess.describeStartFailure(e);
            recordStartupFailure(name, reason, startup);
            if (!isClosed()) {
                terminal.status("Server " + name + " could not start: " + reason);
            }
            return Optional.empty();
        }

        StdioMcpClientTransport transport = null;
        try {
            transport = StdioMcpClientTransport.builder(process.stdout(), process.stdin())
                    .start();
            if (!register(new Running(transport, process))) {
                closeQuietly(transport, process);
                return Optional.empty();
            }
            RecordingTransport recording = new RecordingTransport(transport);
            McpSyncClient client = startupClient(recording, toolTimeoutMs);
            return Optional.of(connectClient(name, server, recording, client, startup, toolTimeoutMs));
        } catch (RuntimeException e) {
            String failureMessage = process.describeFailure(e);
            closeQuietly(transport, process);
            startup.markPartial();
            if (!isClosed()) {
                terminal.status("Server " + name + " did not answer: " + failureMessage);
            }
            return Optional.empty();
        }
    }

    // An HTTP server has no process to start or stop; every call brings its own connection.
    private Optional<Connection> openHttp(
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
            return Optional.empty();
        }
        try {
            HttpClientMcpTransport transport = HttpClientMcpTransport.builder(endpoint)
                    .connectTimeout(Duration.ofMillis(HTTP_CONNECT_TIMEOUT_MS))
                    .build();
            RecordingTransport recording = new RecordingTransport(transport);
            McpSyncClient client = startupClient(recording, toolTimeoutMs);
            return Optional.of(connectClient(name, server, recording, client, startup, toolTimeoutMs));
        } catch (RuntimeException e) {
            String failureMessage = failureMessage(e);
            startup.markPartial();
            if (!isClosed()) {
                terminal.status("Server " + name + " did not answer: " + failureMessage + startHint(name));
            }
            return Optional.empty();
        }
    }

    private Connection connectClient(
            String name,
            HostConfig.Server server,
            RecordingTransport recording,
            McpSyncClient client,
            DiagnosticContext startup,
            long toolTimeoutMs) {
        DiscoverResult discovered = tracked(recording, startup, name, client::discover);
        ListToolsResult listed = tracked(recording, startup, name, () -> client.listTools().list());
        String instructions = discovered.instructions();
        if (instructions != null && instructions.length() > INSTRUCTION_LIMIT) {
            String cut = cutInstructions(instructions, INSTRUCTION_LIMIT);
            LOG.info(
                    "Cut instructions of server {} from {} to {} characters",
                    name,
                    instructions.length(),
                    cut.length());
            instructions = cut;
        }
        boolean alwaysLoaded = server == null || server.alwaysLoaded() == null || server.alwaysLoaded();
        return new Connection(
                name,
                client,
                recording,
                listed.tools() == null ? List.of() : listed.tools(),
                server == null || server.readOnlyTools() == null ? List.of() : server.readOnlyTools(),
                server == null || server.approvalTools() == null ? List.of() : server.approvalTools(),
                server == null || server.toolTimeouts() == null ? Map.of() : Map.copyOf(server.toolTimeouts()),
                instructions,
                alwaysLoaded,
                toolTimeoutMs,
                discovered.capabilities());
    }

    // Cuts long server instructions at the last line end inside the limit, or at the limit when a
    // single line is longer, without splitting a surrogate pair.
    static String cutInstructions(String text, int limit) {
        if (text.length() <= limit) {
            return text;
        }
        int newline = text.lastIndexOf('\n', limit - 1);
        int end = newline > 0 ? newline : limit;
        if (end > 0 && text.charAt(end - 1) == '\r') {
            end--;
        }
        if (end > 0 && Character.isHighSurrogate(text.charAt(end - 1))) {
            end--;
        }
        return text.substring(0, end);
    }

    // Starting has its own limit so a silent server cannot hold the host for the whole tool timeout.
    private McpSyncClient startupClient(RecordingTransport recording, long toolTimeoutMs) {
        Duration startupTimeout = Duration.ofMillis(Math.min(toolTimeoutMs, startupTimeoutMs));
        return McpClient.sync(recording)
                .clientInfo(Implementation.builder(CLIENT_NAME, CLIENT_VERSION).build())
                .roundTimeout(startupTimeout)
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
        RoundRecorder recorder = new RoundRecorder(diagnostics, serverName);
        try {
            return recording.withRecorder(recorder, work);
        } catch (RuntimeException e) {
            recorder.failLast(e);
            throw e;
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
