package io.github.isinghayush007.jarhound.rawclient;

import io.github.isinghayush007.jarhound.rawclient.McpClient.DiscoverResult;
import io.github.isinghayush007.jarhound.rawclient.McpClient.ServerInfo;
import io.github.isinghayush007.jarhound.rawclient.McpClient.Tool;
import io.github.isinghayush007.jarhound.rawclient.McpClient.ToolResult;
import java.io.PrintStream;
import java.util.List;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Prints results in a short human-readable form. */
final class Renderer {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private Renderer() {
    }

    static void renderDiscover(PrintStream out, DiscoverResult discover) {
        out.println("server/discover");
        ServerInfo server = discover.serverInfo();
        if (server.name().isEmpty() && server.version().isEmpty()) {
            out.println("  server: (not reported)");
        } else {
            out.println("  server: " + server.name() + " " + server.version());
        }
        out.println("  supportedVersions: " + String.join(", ", discover.supportedVersions()));
        out.println("  capabilities:");
        indent(out, pretty(discover.capabilities()), "    ");
        if (discover.instructions() != null) {
            out.println("  instructions: " + discover.instructions());
        }
        out.println();
    }

    static void renderTools(PrintStream out, List<Tool> tools) {
        out.println("tools/list (" + tools.size() + (tools.size() == 1 ? " tool)" : " tools)"));
        for (Tool tool : tools) {
            String title = tool.title() == null || tool.title().isBlank() ? "" : " \"" + tool.title() + "\"";
            out.println("  " + tool.name() + title);
            if (tool.description() != null && !tool.description().isBlank()) {
                out.println("    " + tool.description());
            }
            out.println("    inputSchema:");
            indent(out, pretty(tool.inputSchema()), "      ");
        }
        out.println();
    }

    static void renderToolResult(PrintStream out, String tool, ToolResult result) {
        out.println("tools/call " + tool);
        renderContent(out, result.content());
        if (result.structuredContent() != null) {
            out.println("  structuredContent:");
            indent(out, pretty(result.structuredContent()), "    ");
        }
    }

    static void renderToolError(PrintStream out, ToolResult result) {
        out.println("Tool error (isError=true):");
        renderContent(out, result.content());
    }

    static void renderListenStart(PrintStream out, List<String> uris) {
        out.println("subscriptions/listen");
        out.println("  list changes: tools, prompts, resources");
        out.println("  uris: " + (uris.isEmpty() ? "(none)" : String.join(", ", uris)));
        out.println("waiting for notices (Ctrl-C to stop)");
        out.flush();
    }

    static void renderNotification(PrintStream out, JsonNode message) {
        out.println("notification: " + message.path("method").asString(""));
        JsonNode params = message.get("params");
        if (params != null && !params.isEmpty()) {
            indent(out, pretty(params), "  ");
        }
        out.flush();
    }

    private static void renderContent(PrintStream out, JsonNode content) {
        if (content == null || !content.isArray() || content.isEmpty()) {
            out.println("  content: (none)");
            return;
        }
        out.println("  content:");
        for (JsonNode item : content) {
            if (item.isObject() && "text".equals(item.path("type").asString(""))) {
                String text = item.path("text").asString("");
                text.lines().forEach(line -> out.println("    text: " + line));
            } else {
                indent(out, pretty(item), "    ");
            }
        }
    }

    private static void indent(PrintStream out, String text, String prefix) {
        text.lines().forEach(line -> out.println(prefix + line));
    }

    private static String pretty(JsonNode node) {
        return JSON.writerWithDefaultPrettyPrinter().writeValueAsString(node);
    }
}
