package io.github.isinghayush007.jarhound.host;

import com.sun.net.httpserver.HttpServer;
import io.modelcontextprotocol.json.McpJsonDefaults;
import io.modelcontextprotocol.modern.McpException;
import io.modelcontextprotocol.modern.McpSchema.ErrorCodes;
import io.modelcontextprotocol.modern.McpSchema.CacheScope;
import io.modelcontextprotocol.modern.McpSchema.CallToolOutcome;
import io.modelcontextprotocol.modern.McpSchema.CallToolRequest;
import io.modelcontextprotocol.modern.McpSchema.CallToolResult;
import io.modelcontextprotocol.modern.McpSchema.GetPromptOutcome;
import io.modelcontextprotocol.modern.McpSchema.GetPromptRequest;
import io.modelcontextprotocol.modern.McpSchema.GetPromptResult;
import io.modelcontextprotocol.modern.McpSchema.Implementation;
import io.modelcontextprotocol.modern.McpSchema.InputRequiredResult;
import io.modelcontextprotocol.modern.McpSchema.Prompt;
import io.modelcontextprotocol.modern.McpSchema.PromptMessage;
import io.modelcontextprotocol.modern.McpSchema.ReadResourceOutcome;
import io.modelcontextprotocol.modern.McpSchema.ReadResourceRequest;
import io.modelcontextprotocol.modern.McpSchema.ReadResourceResult;
import io.modelcontextprotocol.modern.McpSchema.Resource;
import io.modelcontextprotocol.modern.McpSchema.ResourceContents;
import io.modelcontextprotocol.modern.McpSchema.ResourceTemplate;
import io.modelcontextprotocol.modern.McpSchema.Role;
import io.modelcontextprotocol.modern.McpSchema.SubscriptionFilter;
import io.modelcontextprotocol.modern.McpSchema.TextContent;
import io.modelcontextprotocol.modern.McpSchema.TextResourceContents;
import io.modelcontextprotocol.modern.McpSchema.Tool;
import io.modelcontextprotocol.modern.McpSchema.ToolAnnotations;
import io.modelcontextprotocol.modern.server.McpRequestContext;
import io.modelcontextprotocol.modern.server.McpServer;
import io.modelcontextprotocol.modern.server.McpSyncResponse;
import io.modelcontextprotocol.modern.server.feature.McpChangeFeed;
import io.modelcontextprotocol.modern.server.feature.McpChangePublisher;
import io.modelcontextprotocol.modern.server.feature.McpSyncPrompt;
import io.modelcontextprotocol.modern.server.feature.McpSyncPromptRepository;
import io.modelcontextprotocol.modern.server.feature.McpSyncResource;
import io.modelcontextprotocol.modern.server.feature.McpSyncResourceRepository;
import io.modelcontextprotocol.modern.server.feature.McpSyncResourceTemplate;
import io.modelcontextprotocol.modern.server.feature.McpSyncTool;
import io.modelcontextprotocol.modern.server.feature.McpSyncToolRepository;
import io.modelcontextprotocol.modern.server.feature.PromptsFeature;
import io.modelcontextprotocol.modern.server.feature.PromptsPage;
import io.modelcontextprotocol.modern.server.feature.ResourceTemplatesPage;
import io.modelcontextprotocol.modern.server.feature.ResourcesFeature;
import io.modelcontextprotocol.modern.server.feature.ResourcesPage;
import io.modelcontextprotocol.modern.server.feature.ServerChange;
import io.modelcontextprotocol.modern.server.feature.ToolsFeature;
import io.modelcontextprotocol.modern.server.feature.ToolsPage;
import io.modelcontextprotocol.modern.server.transport.StdioMcpTransport;
import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;
import tools.jackson.databind.json.JsonMapper;

/** A test MCP server whose resources, notices and streams the test controls over HTTP. */
public final class ControlledNoticesServer {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final List<String> breakable = List.of("res://a", "res://b", "res://held", "res://round");
    private final Map<String, String> texts = new ConcurrentHashMap<>(Map.of(
            "res://a", "alpha one",
            "res://b", "beta one",
            "res://held", "held one",
            "res://rejected", "rejected one"));
    private final AtomicLong ttlMs = new AtomicLong(60_000);
    private final AtomicLong subscribeDelayMs = new AtomicLong();
    private final AtomicLong toolsListDelayMs = new AtomicLong();
    private final Map<String, Boolean> gone = new ConcurrentHashMap<>();
    private final java.util.Set<String> legacyGone = ConcurrentHashMap.newKeySet();
    private final java.util.Set<String> readErrors = ConcurrentHashMap.newKeySet();
    private final AtomicBoolean refuseNewStreams = new AtomicBoolean();
    private final AtomicBoolean extraTool = new AtomicBoolean();
    private final AtomicInteger listenRequests = new AtomicInteger();
    private final AtomicInteger activeStreams = new AtomicInteger();
    private final AtomicInteger resourcesListCount = new AtomicInteger();
    private final AtomicInteger templatesListCount = new AtomicInteger();
    private final AtomicInteger promptsListCount = new AtomicInteger();
    private final AtomicInteger toolsListCount = new AtomicInteger();
    private final Map<String, AtomicInteger> reads = new ConcurrentHashMap<>();
    private final AtomicInteger heldReads = new AtomicInteger();
    private final AtomicInteger roundReads = new AtomicInteger();
    private final ReentrantLock heldLock = new ReentrantLock();
    private final Condition heldReleased = heldLock.newCondition();
    private int releasePermits;
    private final List<Sinks.Empty<Void>> breakSignals = new CopyOnWriteArrayList<>();
    private volatile List<String> lastRequestedUris = List.of();
    private volatile List<String> lastHonouredUris = List.of();

    private final McpChangeFeed feed = new McpChangeFeed();

    private ControlledNoticesServer() {
    }

    public static void main(String[] args) throws Exception {
        ControlledNoticesServer server = new ControlledNoticesServer();
        if (args.length > 1) {
            server.subscribeDelayMs.set(Long.parseLong(args[1]));
        }
        server.startControl(Path.of(args[0]));
        new StdioMcpTransport(server.build(), McpJsonDefaults.getMapper()).start().block();
    }

    private McpServer build() {
        return McpServer.builder()
                .serverInfo(Implementation.builder("controlled-notices-server", "1.0.0").build())
                .instructions("Controlled server for host notice tests.")
                .feature(ToolsFeature.ofSync(new Tools()))
                .feature(PromptsFeature.ofSync(new Prompts(), McpJsonDefaults.getMapper(), 60_000, CacheScope.PRIVATE))
                .feature(ResourcesFeature.ofSync(
                        new Resources(), McpJsonDefaults.getMapper(), 60_000, CacheScope.PRIVATE))
                .subscriptions(publisher())
                .restrictSubscriptions((ctx, requested, honoured) -> {
                    List<String> uris = new ArrayList<>();
                    for (String uri : requested.resourceSubscriptionsOrEmpty()) {
                        if (breakable.contains(uri) || uri.startsWith("res://n/")) {
                            uris.add(uri);
                        }
                    }
                    if (!uris.contains("res://nobody")) {
                        uris.add("res://nobody");
                    }
                    lastRequestedUris = requested.resourceSubscriptionsOrEmpty();
                    lastHonouredUris = List.copyOf(uris);
                    Mono<SubscriptionFilter> result = Mono.just(honoured.with(SubscriptionFilter.RESOURCE_SUBSCRIPTIONS, uris));
                    long delay = subscribeDelayMs.get();
                    return delay > 0 ? result.delayElement(Duration.ofMillis(delay)) : result;
                })
                .build();
    }

    private McpChangePublisher publisher() {
        return () -> Flux.defer(() -> {
            listenRequests.incrementAndGet();
            if (refuseNewStreams.get()) {
                return Flux.error(new IllegalStateException("streams are refused"));
            }
            Sinks.Empty<Void> breakSignal = Sinks.empty();
            breakSignals.add(breakSignal);
            activeStreams.incrementAndGet();
            return feed.changes()
                    .takeUntilOther(breakSignal.asMono())
                    .doFinally(signal -> {
                        breakSignals.remove(breakSignal);
                        activeStreams.decrementAndGet();
                    });
        });
    }

    private final class Tools implements McpSyncToolRepository {
        private final Map<String, McpSyncTool> tools = new LinkedHashMap<>();

        Tools() {
            Map<String, Object> noArgs = Map.of("type", "object", "additionalProperties", false);
            Map<String, Object> textArg = Map.of(
                    "type", "object",
                    "properties", Map.of("text", Map.of("type", "string")),
                    "required", List.of("text"),
                    "additionalProperties", false);
            add("ping", noArgs, true, request -> toolText("pong"));
            add("approved", noArgs, true, request -> toolText("approved"));
            add("mutate", textArg, false, request -> {
                texts.put("res://a", String.valueOf(request.arguments().get("text")));
                return toolText("mutated");
            });
            add("extra", noArgs, true, request -> toolText("extra result"));
        }

        private void add(
                String name,
                Map<String, Object> schema,
                boolean readOnly,
                java.util.function.Function<CallToolRequest, CallToolResult> handler) {
            Tool tool = Tool.builder(name, schema)
                    .description("Controlled tool " + name)
                    .annotations(ToolAnnotations.builder().readOnlyHint(readOnly).build())
                    .build();
            tools.put(
                    name,
                    McpSyncTool.of(
                            tool,
                            (context, request) -> McpSyncResponse.<CallToolOutcome>result(handler.apply(request))));
        }

        private CallToolResult toolText(String text) {
            return CallToolResult.builder().addContent(TextContent.builder(text).build()).build();
        }

        @Override
        public ToolsPage list(McpRequestContext context, String cursor) {
            List<Tool> definitions = new ArrayList<>();
            for (McpSyncTool tool : tools.values()) {
                if (!tool.definition().name().equals("extra") || extraTool.get()) {
                    definitions.add(tool.definition());
                }
            }
            toolsListCount.incrementAndGet();
            long delay = toolsListDelayMs.getAndSet(0);
            if (delay > 0) {
                sleep(delay);
            }
            return new ToolsPage(List.copyOf(definitions), null, ttlMs.get(), CacheScope.PRIVATE);
        }

        @Override
        public McpSyncTool find(McpRequestContext context, String name) {
            if (name.equals("extra") && !extraTool.get()) {
                return null;
            }
            return tools.get(name);
        }
    }

    private final class Prompts implements McpSyncPromptRepository {
        @Override
        public PromptsPage list(McpRequestContext context, String cursor) {
            promptsListCount.incrementAndGet();
            Prompt prompt = Prompt.builder("p1").description("Controlled prompt.").build();
            return new PromptsPage(List.of(prompt), null, ttlMs.get(), CacheScope.PRIVATE);
        }

        @Override
        public McpSyncPrompt find(McpRequestContext context, String name) {
            if (!name.equals("p1")) {
                return null;
            }
            Prompt prompt = Prompt.builder("p1").description("Controlled prompt.").build();
            return McpSyncPrompt.of(prompt, (requestContext, request) ->
                    McpSyncResponse.<GetPromptOutcome>result(GetPromptResult.builder(List.of(PromptMessage.builder(
                                    Role.USER, TextContent.builder("controlled prompt text").build())
                            .build())).build()));
        }
    }

    private final class Resources implements McpSyncResourceRepository {
        private final List<Resource> definitions = List.of(
                Resource.builder("res://a", "a").description("Resource a.").build(),
                Resource.builder("res://b", "b").description("Resource b.").build(),
                Resource.builder("res://held", "held").description("Held resource.").build(),
                Resource.builder("res://rejected", "rejected").description("Rejected subscription.").build(),
                Resource.builder("res://round", "round").description("Multi-round resource.").build());
        private final List<ResourceTemplate> templates = List.of(
                ResourceTemplate.builder("res://item/{id}", "item").description("One item.").build());

        @Override
        public ResourcesPage list(McpRequestContext context, String cursor) {
            resourcesListCount.incrementAndGet();
            return new ResourcesPage(definitions, null, ttlMs.get(), CacheScope.PRIVATE);
        }

        @Override
        public ResourceTemplatesPage listTemplates(McpRequestContext context, String cursor) {
            templatesListCount.incrementAndGet();
            return new ResourceTemplatesPage(templates, null, ttlMs.get(), CacheScope.PRIVATE);
        }

        @Override
        public McpSyncResource find(McpRequestContext context, String uri) {
            return McpSyncResource.of((requestContext, request) ->
                    McpSyncResponse.<ReadResourceOutcome>result(read(request)));
        }

        @Override
        public boolean supportsSubscribe() {
            return true;
        }

        private ReadResourceOutcome read(ReadResourceRequest request) {
            String uri = request.uri();
            reads.computeIfAbsent(uri, ignored -> new AtomicInteger()).incrementAndGet();
            if (Boolean.TRUE.equals(gone.get(uri))) {
                if (legacyGone.contains(uri)) {
                    throw new McpException(-32002, "Resource not found");
                }
                throw McpException.invalidParams("Unknown resource URI: " + uri);
            }
            if (readErrors.contains(uri)) {
                throw new McpException(ErrorCodes.INTERNAL_ERROR, "server broke while reading " + uri);
            }
            if (uri.equals("res://round")) {
                if (request.requestState() == null) {
                    return InputRequiredResult.builder().requestState("round-" + roundReads.get()).build();
                }
                return result(uri, "round-" + roundReads.incrementAndGet(), ttlMs.get());
            }
            if (uri.equals("res://held")) {
                String snapshot = texts.getOrDefault(uri, "");
                heldLock.lock();
                try {
                    heldReads.incrementAndGet();
                    while (releasePermits == 0) {
                        heldReleased.await();
                    }
                    releasePermits--;
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } finally {
                    heldLock.unlock();
                }
                return result(uri, snapshot, ttlMs.get());
            }
            if (uri.startsWith("res://n/")) {
                return result(uri, "item " + uri.substring("res://n/".length()), ttlMs.get());
            }
            String text = texts.get(uri);
            if (text == null) {
                throw McpException.invalidParams("Unknown resource URI: " + uri);
            }
            return result(uri, text, ttlMs.get());
        }

        private ReadResourceResult result(String uri, String text, long ttlMs) {
            return ReadResourceResult.builder(List.<ResourceContents>of(
                            TextResourceContents.builder(uri, text).mimeType("text/plain").build()))
                    .ttlMs(ttlMs)
                    .cacheScope(CacheScope.PRIVATE)
                    .build();
        }
    }

    private void startControl(Path portFile) throws IOException {
        HttpServer control = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        control.createContext("/stats", exchange -> {
            Map<String, Object> stats = new LinkedHashMap<>();
            stats.put("listenRequests", listenRequests.get());
            stats.put("activeStreams", activeStreams.get());
            stats.put("resourcesRead", reads.values().stream().mapToInt(AtomicInteger::get).sum());
            Map<String, Object> byUri = new LinkedHashMap<>();
            reads.forEach((uri, count) -> byUri.put(uri, count.get()));
            stats.put("readsByUri", byUri);
            stats.put("heldReads", heldReads.get());
            stats.put("roundReads", roundReads.get());
            stats.put("resourcesList", resourcesListCount.get());
            stats.put("templatesList", templatesListCount.get());
            stats.put("promptsList", promptsListCount.get());
            stats.put("toolsList", toolsListCount.get());
            stats.put("lastRequestedUris", lastRequestedUris);
            stats.put("lastHonouredUris", lastHonouredUris);
            respond(exchange, 200, JSON.writeValueAsString(stats));
        });
        control.createContext("/set", exchange -> {
            Map<String, String> query = query(exchange.getRequestURI().getRawQuery());
            texts.put(query.getOrDefault("uri", "res://a"), query.getOrDefault("text", ""));
            respond(exchange, 200, "ok");
        });
        control.createContext("/release", exchange -> {
            heldLock.lock();
            try {
                releasePermits++;
                heldReleased.signalAll();
            } finally {
                heldLock.unlock();
            }
            respond(exchange, 200, "ok");
        });
        control.createContext("/ttl", exchange -> {
            Map<String, String> query = query(exchange.getRequestURI().getRawQuery());
            ttlMs.set(Long.parseLong(query.getOrDefault("ms", "60000")));
            respond(exchange, 200, "ok");
        });
        control.createContext("/notify", exchange -> {
            Map<String, String> query = query(exchange.getRequestURI().getRawQuery());
            String kind = query.get("kind");
            if ("resources_list".equals(kind)) {
                feed.broadcast(new ServerChange.ResourcesListChanged());
            } else if ("prompts_list".equals(kind)) {
                feed.broadcast(new ServerChange.PromptsListChanged());
            } else if ("tools_list".equals(kind)) {
                feed.broadcast(new ServerChange.ToolsListChanged());
            } else {
                feed.broadcast(new ServerChange.ResourceUpdated(query.getOrDefault("uri", "res://a")));
            }
            respond(exchange, 200, "ok");
        });
        control.createContext("/notices", exchange -> {
            Map<String, String> query = query(exchange.getRequestURI().getRawQuery());
            String uri = query.getOrDefault("uri", "res://a");
            int count = Integer.parseInt(query.getOrDefault("count", "1"));
            for (int i = 0; i < count; i++) {
                feed.broadcast(new ServerChange.ResourceUpdated(uri));
            }
            respond(exchange, 200, "ok");
        });
        control.createContext("/break", exchange -> {
            Map<String, String> query = query(exchange.getRequestURI().getRawQuery());
            if (query.containsKey("never")) {
                refuseNewStreams.set(true);
            }
            boolean error = !"complete".equals(query.getOrDefault("mode", "error"));
            for (Sinks.Empty<Void> signal : List.copyOf(breakSignals)) {
                if (error) {
                    signal.tryEmitError(new IllegalStateException("stream broke"));
                } else {
                    signal.tryEmitEmpty();
                }
            }
            respond(exchange, 200, "ok");
        });
        control.createContext("/extra", exchange -> {
            Map<String, String> query = query(exchange.getRequestURI().getRawQuery());
            extraTool.set("on".equals(query.get("on")));
            respond(exchange, 200, "ok");
        });
        control.createContext("/subscribe-delay", exchange -> {
            Map<String, String> query = query(exchange.getRequestURI().getRawQuery());
            subscribeDelayMs.set(Long.parseLong(query.getOrDefault("ms", "0")));
            respond(exchange, 200, "ok");
        });
        control.createContext("/tools-delay", exchange -> {
            Map<String, String> query = query(exchange.getRequestURI().getRawQuery());
            toolsListDelayMs.set(Long.parseLong(query.getOrDefault("ms", "0")));
            respond(exchange, 200, "ok");
        });
        control.createContext("/gone", exchange -> {
            Map<String, String> query = query(exchange.getRequestURI().getRawQuery());
            String uri = query.getOrDefault("uri", "res://a");
            if ("on".equals(query.get("on"))) {
                gone.put(uri, true);
                if ("on".equals(query.get("legacy"))) {
                    legacyGone.add(uri);
                }
            } else {
                gone.remove(uri);
                legacyGone.remove(uri);
            }
            respond(exchange, 200, "ok");
        });
        control.createContext("/read-error", exchange -> {
            Map<String, String> query = query(exchange.getRequestURI().getRawQuery());
            String uri = query.getOrDefault("uri", "res://a");
            if ("on".equals(query.get("on"))) {
                readErrors.add(uri);
            } else {
                readErrors.remove(uri);
            }
            respond(exchange, 200, "ok");
        });
        control.setExecutor(java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor());
        control.start();
        Files.writeString(portFile, Integer.toString(control.getAddress().getPort()), StandardCharsets.UTF_8);
    }

    private static Map<String, String> query(String raw) {
        Map<String, String> values = new LinkedHashMap<>();
        if (raw == null || raw.isEmpty()) {
            return values;
        }
        for (String pair : raw.split("&")) {
            int equals = pair.indexOf('=');
            String key = equals < 0 ? pair : pair.substring(0, equals);
            String value = equals < 0 ? "" : pair.substring(equals + 1);
            values.put(
                    URLDecoder.decode(key, StandardCharsets.UTF_8),
                    URLDecoder.decode(value, StandardCharsets.UTF_8));
        }
        return values;
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static void respond(com.sun.net.httpserver.HttpExchange exchange, int status, String body)
            throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }
}
