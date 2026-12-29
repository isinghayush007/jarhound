package io.github.isinghayush007.jarhound.rawclient;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicLong;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/** The MCP 2026-07-28 requests this client makes: discover, list tools, call a tool. */
public final class McpClient {

    public static final String PROTOCOL_VERSION = "2026-07-28";
    public static final String CLIENT_NAME = "jarhound-raw-client";
    public static final String CLIENT_VERSION = "0.1.0-SNAPSHOT";

    static final String META_PROTOCOL_VERSION = "io.modelcontextprotocol/protocolVersion";
    static final String META_CLIENT_INFO = "io.modelcontextprotocol/clientInfo";
    static final String META_CLIENT_CAPABILITIES = "io.modelcontextprotocol/clientCapabilities";
    static final String META_SERVER_INFO = "io.modelcontextprotocol/serverInfo";

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final RequestSender sender;
    private final AtomicLong nextId = new AtomicLong();

    public McpClient(RequestSender sender) {
        this.sender = Objects.requireNonNull(sender, "sender");
    }

    public DiscoverResult discover() {
        JsonNode result = request("server/discover", paramsWithMeta());
        JsonNode serverInfo = result.path("_meta").path(META_SERVER_INFO);
        return new DiscoverResult(
                supportedVersions(result),
                result.path("capabilities"),
                new ServerInfo(
                        serverInfo.path("name").asString(""),
                        serverInfo.path("version").asString("")),
                result.hasNonNull("instructions") ? result.get("instructions").asString() : null);
    }

    /**
     * Collects tools across all pages, following nextCursor until it is absent. Cursors are
     * opaque, so an empty string is still a cursor and a repeated one is an error instead of a loop.
     */
    public List<Tool> listTools() {
        List<Tool> tools = new ArrayList<>();
        Set<String> seenCursors = new HashSet<>();
        JsonNode cursor = null;
        while (true) {
            ObjectNode params = paramsWithMeta();
            if (cursor != null) {
                params.set("cursor", cursor);
            }
            JsonNode result = request("tools/list", params);
            JsonNode page = result.path("tools");
            if (page.isArray()) {
                page.forEach(tool -> tools.add(new Tool(
                        tool.path("name").asString(""),
                        optionalText(tool, "title"),
                        optionalText(tool, "description"),
                        tool.path("inputSchema"))));
            }
            JsonNode next = result.get("nextCursor");
            if (next == null || next.isNull()) {
                break;
            }
            // An empty string is a valid cursor, so only a missing or null value ends the pages.
            if (!next.isTextual() || !seenCursors.add(next.asString())) {
                throw new McpException("Server returned an invalid or repeated nextCursor: " + next);
            }
            cursor = next;
        }
        return List.copyOf(tools);
    }

    public ToolResult callTool(String name, JsonNode arguments) {
        ObjectNode params = paramsWithMeta();
        params.put("name", Objects.requireNonNull(name, "name"));
        params.set("arguments", arguments == null ? JSON.createObjectNode() : arguments);
        JsonNode result = request("tools/call", params);
        return new ToolResult(
                result.path("isError").asBoolean(false),
                result.path("content"),
                result.hasNonNull("structuredContent") ? result.get("structuredContent") : null);
    }

    /**
     * Opens {@code subscriptions/listen} for all list changes and the given resource URIs. The returned
     * future completes with the server's final result when the stream ends, or fails with an error.
     */
    public CompletableFuture<JsonNode> listen(List<String> uris) {
        ObjectNode request = JSON.createObjectNode();
        request.put("jsonrpc", "2.0");
        request.put("id", nextId.incrementAndGet());
        request.put("method", "subscriptions/listen");
        ObjectNode params = paramsWithMeta();
        ObjectNode notifications = params.putObject("notifications");
        notifications.put("toolsListChanged", true);
        notifications.put("promptsListChanged", true);
        notifications.put("resourcesListChanged", true);
        if (!uris.isEmpty()) {
            ArrayNode resources = notifications.putArray("resourceSubscriptions");
            uris.forEach(resources::add);
        }
        request.set("params", params);
        return sender.sendAsync(request);
    }

    private JsonNode request(String method, ObjectNode params) {
        ObjectNode request = JSON.createObjectNode();
        request.put("jsonrpc", "2.0");
        request.put("id", nextId.incrementAndGet());
        request.put("method", method);
        request.set("params", params);
        return complete(method, sender.send(request));
    }

    // Checks resultType before a result is trusted: absent counts as complete, complete passes,
    // and input_required or any other value is an error for this client.
    private static JsonNode complete(String method, JsonNode result) {
        if (result == null || !result.isObject()) {
            throw new McpException(method + " returned a result that is not a JSON object");
        }
        JsonNode resultType = result.get("resultType");
        if (resultType == null || resultType.isNull()) {
            // Servers from earlier protocol versions omit resultType; the spec says treat it as complete.
            return result;
        }
        if (resultType.isTextual() && resultType.asString().equals("complete")) {
            return result;
        }
        if (resultType.isTextual() && resultType.asString().equals("input_required")) {
            throw new McpException(
                    method + ": resultType \"input_required\" is not supported by this client");
        }
        throw new McpException(method + " returned an unknown resultType: " + resultType);
    }

    private static ObjectNode paramsWithMeta() {
        ObjectNode params = JSON.createObjectNode();
        ObjectNode meta = params.putObject("_meta");
        meta.put(META_PROTOCOL_VERSION, PROTOCOL_VERSION);
        ObjectNode clientInfo = meta.putObject(META_CLIENT_INFO);
        clientInfo.put("name", CLIENT_NAME);
        clientInfo.put("version", CLIENT_VERSION);
        meta.putObject(META_CLIENT_CAPABILITIES);
        return params;
    }

    private static List<String> supportedVersions(JsonNode result) {
        List<String> versions = new ArrayList<>();
        JsonNode array = result.path("supportedVersions");
        if (array.isArray()) {
            array.forEach(version -> {
                if (version.isTextual()) {
                    versions.add(version.asString());
                }
            });
        }
        return List.copyOf(versions);
    }

    private static String optionalText(JsonNode node, String field) {
        return node.hasNonNull(field) ? node.get(field).asString() : null;
    }

    public record ServerInfo(String name, String version) {
    }

    public record DiscoverResult(
            List<String> supportedVersions, JsonNode capabilities, ServerInfo serverInfo, String instructions) {
    }

    public record Tool(String name, String title, String description, JsonNode inputSchema) {
    }

    public record ToolResult(boolean isError, JsonNode content, JsonNode structuredContent) {
    }
}
