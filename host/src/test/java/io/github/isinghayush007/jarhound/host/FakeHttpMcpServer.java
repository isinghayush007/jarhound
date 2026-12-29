package io.github.isinghayush007.jarhound.host;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Function;
import java.util.function.Supplier;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Small modern MCP server over HTTP in the test process. It answers server/discover, tools/list
 * and tools/call, optionally prompts and resources too, can be stopped and started on the same
 * port, and can answer with a raw HTTP response, a dropped connection or a delay for failure tests.
 */
final class FakeHttpMcpServer implements AutoCloseable {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    record Tool(
            String name,
            String description,
            Map<String, Object> inputSchema,
            Function<Map<String, Object>, String> handler) {

        static Tool noArgs(String name, String description, Supplier<String> handler) {
            return new Tool(
                    name,
                    description,
                    Map.of("type", "object", "properties", Map.of(), "additionalProperties", false),
                    arguments -> handler.get());
        }

        static Tool withArguments(
                String name, String description, List<String> argumentNames, Function<Map<String, Object>, String> handler) {
            Map<String, Object> properties = new LinkedHashMap<>();
            argumentNames.forEach(argument -> properties.put(argument, Map.of("type", "string")));
            return new Tool(
                    name,
                    description,
                    Map.of(
                            "type", "object",
                            "properties", properties,
                            "required", argumentNames,
                            "additionalProperties", false),
                    handler);
        }
    }

    private final List<Tool> tools;
    private final String instructions;
    private final boolean withContent;
    private final int port;
    private HttpServer server;
    private ExecutorService executor;

    private volatile int status = 200;
    private volatile String contentType = "application/json";
    private volatile String rawBody;
    private volatile boolean drop;
    private volatile long delayMs;
    private volatile long firstRequestAt;

    FakeHttpMcpServer(List<Tool> tools, String instructions) {
        this(tools, instructions, false);
    }

    FakeHttpMcpServer(List<Tool> tools, String instructions, boolean withContent) {
        this.tools = List.copyOf(tools);
        this.instructions = instructions;
        this.withContent = withContent;
        try {
            HttpServer created = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            this.port = created.getAddress().getPort();
            serve(created);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    String url() {
        return "http://127.0.0.1:" + port + "/mcp";
    }

    long firstRequestAt() {
        return firstRequestAt;
    }

    void answerWith(int status, String contentType, String body) {
        this.status = status;
        this.contentType = contentType;
        this.rawBody = body;
        this.drop = false;
        this.delayMs = 0;
    }

    void dropEveryRequest() {
        this.rawBody = null;
        this.drop = true;
        this.delayMs = 0;
    }

    void delayEveryRequest(long millis) {
        this.rawBody = null;
        this.drop = false;
        this.delayMs = millis;
    }

    synchronized void stop() {
        if (server == null) {
            return;
        }
        server.stop(0);
        executor.shutdownNow();
        server = null;
        executor = null;
    }

    synchronized void start() {
        if (server != null) {
            return;
        }
        try {
            serve(HttpServer.create(new InetSocketAddress("127.0.0.1", port), 0));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @Override
    public void close() {
        stop();
    }

    private void serve(HttpServer httpServer) {
        ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor();
        httpServer.createContext("/mcp", this::handle);
        httpServer.setExecutor(pool);
        httpServer.start();
        server = httpServer;
        executor = pool;
    }

    private void handle(HttpExchange exchange) {
        try {
            if (firstRequestAt == 0) {
                firstRequestAt = System.currentTimeMillis();
            }
            byte[] requestBytes;
            try (InputStream in = exchange.getRequestBody()) {
                requestBytes = in.readAllBytes();
            }
            JsonNode request = requestBytes.length == 0
                    ? null
                    : JSON.readTree(new String(requestBytes, StandardCharsets.UTF_8));
            if (delayMs > 0) {
                try {
                    Thread.sleep(delayMs);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
            if (drop) {
                return;
            }
            if (rawBody != null) {
                send(exchange, status, contentType, rawBody);
                return;
            }
            String method = request.path("method").stringValue();
            JsonNode id = request.path("id");
            switch (method) {
                case "server/discover" -> sendResult(exchange, id, discoverResult());
                case "tools/list" -> sendResult(exchange, id, toolsResult());
                case "tools/call" -> callTool(exchange, request, id);
                case "prompts/list" -> sendResult(exchange, id, promptsResult());
                case "prompts/get" -> getPrompt(exchange, request, id);
                case "resources/list" -> sendResult(exchange, id, resourcesResult());
                case "resources/templates/list" -> sendResult(exchange, id, templatesResult());
                case "resources/read" -> readResource(exchange, request, id);
                default -> sendError(exchange, id, -32601, "Method not found");
            }
        } catch (IOException | RuntimeException ignored) {
            // The client may have timed out or closed the connection.
        } finally {
            exchange.close();
        }
    }

    private void callTool(HttpExchange exchange, JsonNode request, JsonNode id) throws IOException {
        String name = request.path("params").path("name").stringValue();
        Tool tool = tools.stream().filter(candidate -> candidate.name().equals(name)).findFirst().orElse(null);
        if (tool == null) {
            sendError(exchange, id, -32602, "Unknown tool " + name);
            return;
        }
        JsonNode argumentsNode = request.path("params").path("arguments");
        Map<String, Object> arguments = argumentsNode.isObject()
                ? JSON.treeToValue(argumentsNode, new TypeReference<Map<String, Object>>() {})
                : Map.of();
        String text = tool.handler().apply(arguments);
        sendResult(
                exchange,
                id,
                Map.of("content", List.of(Map.of("type", "text", "text", text)), "resultType", "complete"));
    }

    private Map<String, Object> discoverResult() {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("supportedVersions", List.of("2026-07-28"));
        Map<String, Object> capabilities = new LinkedHashMap<>();
        capabilities.put("tools", Map.of());
        if (withContent) {
            capabilities.put("prompts", Map.of());
            capabilities.put("resources", Map.of());
        }
        result.put("capabilities", capabilities);
        if (instructions != null) {
            result.put("instructions", instructions);
        }
        result.put("ttlMs", 0);
        result.put("cacheScope", "private");
        return result;
    }

    private Map<String, Object> promptsResult() {
        Map<String, Object> prompt = new LinkedHashMap<>();
        prompt.put("name", "advisory_prompt");
        prompt.put("description", "HTTP prompt.");
        prompt.put("arguments", List.of(Map.of(
                "name", "package",
                "description", "The package to check.",
                "required", true)));
        return Map.of("prompts", List.of(prompt), "ttlMs", 0, "cacheScope", "private");
    }

    private void getPrompt(HttpExchange exchange, JsonNode request, JsonNode id) throws IOException {
        String name = request.path("params").path("name").stringValue();
        if (!name.equals("advisory_prompt")) {
            sendError(exchange, id, -32602, "Unknown prompt: " + name);
            return;
        }
        String pkg = request.path("params").path("arguments").path("package").stringValue();
        Map<String, Object> message = Map.of(
                "role", "user",
                "content", Map.of("type", "text", "text", "Check package " + pkg));
        sendResult(
                exchange,
                id,
                Map.of("description", "HTTP prompt.", "messages", List.of(message), "resultType", "complete"));
    }

    private Map<String, Object> resourcesResult() {
        Map<String, Object> resource = new LinkedHashMap<>();
        resource.put("uri", "advisory://notice");
        resource.put("name", "notice");
        resource.put("description", "HTTP notice.");
        resource.put("mimeType", "text/plain");
        return Map.of("resources", List.of(resource), "ttlMs", 0, "cacheScope", "private");
    }

    private Map<String, Object> templatesResult() {
        Map<String, Object> template = new LinkedHashMap<>();
        template.put("uriTemplate", "advisory://item/{id}");
        template.put("name", "item");
        template.put("description", "HTTP item.");
        template.put("mimeType", "text/plain");
        return Map.of("resourceTemplates", List.of(template), "ttlMs", 0, "cacheScope", "private");
    }

    private void readResource(HttpExchange exchange, JsonNode request, JsonNode id) throws IOException {
        String uri = request.path("params").path("uri").stringValue();
        String text;
        if (uri.equals("advisory://notice")) {
            text = "advisory notice";
        } else if (uri.startsWith("advisory://item/")) {
            text = "advisory item " + uri.substring("advisory://item/".length());
        } else {
            sendError(exchange, id, -32602, "Unknown resource URI: " + uri);
            return;
        }
        Map<String, Object> contents = new LinkedHashMap<>();
        contents.put("uri", uri);
        contents.put("mimeType", "text/plain");
        contents.put("text", text);
        sendResult(
                exchange,
                id,
                Map.of("contents", List.of(contents), "ttlMs", 0, "cacheScope", "private"));
    }

    private Map<String, Object> toolsResult() {
        List<Map<String, Object>> listed = tools.stream()
                .map(tool -> {
                    Map<String, Object> entry = new LinkedHashMap<>();
                    entry.put("name", tool.name());
                    entry.put("description", tool.description());
                    entry.put("inputSchema", tool.inputSchema());
                    entry.put("annotations", Map.of("readOnlyHint", true));
                    return entry;
                })
                .toList();
        return Map.of("tools", listed, "ttlMs", 0, "cacheScope", "private");
    }

    private static void sendResult(HttpExchange exchange, JsonNode id, Object result) throws IOException {
        send(exchange, 200, "application/json", "{\"jsonrpc\":\"2.0\",\"id\":"
                + JSON.writeValueAsString(id) + ",\"result\":" + JSON.writeValueAsString(result) + "}");
    }

    private static void sendError(HttpExchange exchange, JsonNode id, int code, String message) throws IOException {
        String error = "{\"code\":" + code + ",\"message\":" + JSON.writeValueAsString(message) + "}";
        send(exchange, 200, "application/json", "{\"jsonrpc\":\"2.0\",\"id\":"
                + JSON.writeValueAsString(id) + ",\"error\":" + error + "}");
    }

    private static void send(HttpExchange exchange, int status, String contentType, String body) throws IOException {
        byte[] bytes = body == null ? new byte[0] : body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", contentType);
        exchange.sendResponseHeaders(status, bytes.length == 0 ? -1 : bytes.length);
        if (bytes.length > 0) {
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(bytes);
            }
        }
    }
}
