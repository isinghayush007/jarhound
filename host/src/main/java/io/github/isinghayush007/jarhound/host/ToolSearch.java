package io.github.isinghayush007.jarhound.host;

import io.modelcontextprotocol.modern.McpSchema.Tool;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/** The host's own search_tools tool: finds tools by a short query and loads their definitions. */
final class ToolSearch {

    static final String NAME = "search_tools";
    static final int RESULT_LIMIT = 5;
    static final int DESCRIPTION_LINE_LIMIT = 200;
    static final int SERVER_ABOUT_LIMIT = 200;

    private static final Map<String, Object> INPUT_SCHEMA = Map.of(
            "type", "object",
            "properties", Map.of(
                    "query",
                    Map.of(
                            "type",
                            "string",
                            "description",
                            "What you want to do, in a few words, such as \"open an issue\".")),
            "required", List.of("query"),
            "additionalProperties", false);

    private static final String DESCRIPTION =
            "Search the available MCP tools for what you want to do and load the five best matches. "
                    + "The matched tools are added to your tool list for the rest of the conversation. "
                    + "Example arguments: {\"query\": \"open an issue\"}.";

    static final Tool DEFINITION =
            Tool.builder(NAME, INPUT_SCHEMA).description(DESCRIPTION).build();

    private volatile ToolIndex index;
    private final OfferedTools offered;
    private final List<ServerConnections.ServerInstructions> servers;

    ToolSearch(ToolIndex index, OfferedTools offered, List<ServerConnections.ServerInstructions> servers) {
        this.index = index;
        this.offered = offered;
        this.servers = servers;
    }

    /** Replaces the searchable tools after a server's tool list changed. */
    void update(List<ServerConnections.ExposedTool> tools) {
        this.index = new ToolIndex(tools);
    }

    HostTool hostTool() {
        return new HostTool(
                DEFINITION,
                (arguments, diagnostics) -> HostTool.Result.ok(search(String.valueOf(arguments.get("query")))));
    }

    /** Finds the best matches, loads their definitions and returns them for the LLM. */
    String search(String query) {
        List<ServerConnections.ExposedTool> found = index.search(query, RESULT_LIMIT);
        offered.load(found);
        if (found.isEmpty()) {
            return nothingFound(query);
        }
        return found.stream().map(ToolSearch::resultLine).collect(Collectors.joining("\n"));
    }

    /** One sentence for the system prompt naming search_tools and what the servers are about. */
    String promptSentence() {
        String about = servers.stream()
                .map(server -> server.server() + " (" + about(server) + ")")
                .collect(Collectors.joining("; "));
        if (about.isEmpty()) {
            return "More tools can be found with search_tools.";
        }
        return "More tools can be found with search_tools; the servers are " + about + ".";
    }

    private String nothingFound(String query) {
        StringBuilder message = new StringBuilder("No tools matched \"")
                .append(oneLine(LlmErrors.oneLine(query), 100))
                .append("\".");
        if (servers.isEmpty()) {
            return message.append(" No servers are connected.").toString();
        }
        message.append(" Available servers and what they are about:");
        for (ServerConnections.ServerInstructions server : servers) {
            message.append("\n- ").append(server.server()).append(": ").append(about(server));
        }
        return message.toString();
    }

    private String about(ServerConnections.ServerInstructions server) {
        String instructions = oneLine(server.text(), SERVER_ABOUT_LIMIT);
        if (!instructions.isBlank()) {
            return instructions;
        }
        List<String> names = offered.allTools().stream()
                .filter(tool -> tool.server().equals(server.server()))
                .map(tool -> tool.definition().name())
                .limit(5)
                .toList();
        return names.isEmpty() ? "no description." : "tools: " + String.join(", ", names);
    }

    private static String resultLine(ServerConnections.ExposedTool tool) {
        String description = oneLine(tool.definition().description(), DESCRIPTION_LINE_LIMIT);
        if (description.isBlank()) {
            description = "no description.";
        }
        return tool.qualifiedName() + " (server: " + tool.server() + "): " + description;
    }

    static String oneLine(String text, int limit) {
        if (text == null) {
            return "";
        }
        String line = text.replaceAll("\\s+", " ").trim();
        if (line.length() <= limit) {
            return line;
        }
        int end = limit;
        if (end > 0 && Character.isHighSurrogate(line.charAt(end - 1))) {
            end--;
        }
        return line.substring(0, end).stripTrailing() + "...";
    }
}
