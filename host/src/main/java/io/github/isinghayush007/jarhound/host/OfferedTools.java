package io.github.isinghayush007.jarhound.host;

import io.modelcontextprotocol.modern.McpSchema.Tool;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * The server tools offered to the LLM at the moment: always-loaded tools first, then found ones in
 * the order in which they were found. Found definitions are only ever appended, so the prefix of
 * the array stays the same and a provider can reuse it.
 */
final class OfferedTools {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final Map<String, ServerConnections.ExposedTool> all = new LinkedHashMap<>();
    private final Set<String> loadedNames = new LinkedHashSet<>();
    private final ArrayNode definitions = JSON.createArrayNode();
    private final boolean searchEnabled;
    private int hostToolCount;

    OfferedTools(List<ServerConnections.ExposedTool> tools, HostConfig.ToolSearchMode mode, int contextBudget) {
        tools.forEach(tool -> all.put(tool.qualifiedName(), tool));
        ArrayNode allDefinitions = JSON.createArrayNode();
        tools.forEach(tool -> allDefinitions.add(functionDefinition(tool.qualifiedName(), tool.definition())));
        this.searchEnabled = switch (mode) {
            case ON -> true;
            case OFF -> false;
            case AUTO -> allDefinitions.toString().length() / 4.0 > contextBudget * 0.05;
        };
        for (ServerConnections.ExposedTool tool : tools) {
            if (!searchEnabled || tool.alwaysLoaded()) {
                load(tool);
            }
        }
    }

    boolean searchEnabled() {
        return searchEnabled;
    }

    /** Adds a host tool's definition at the end of the tools that are always there. */
    synchronized void addHostTool(HostTool hostTool) {
        definitions.add(functionDefinition(hostTool.definition().name(), hostTool.definition()));
        hostToolCount++;
    }

    /** Adds a found tool's definition at the end unless it is already loaded. */
    synchronized void load(ServerConnections.ExposedTool tool) {
        if (tool == null) {
            return;
        }
        ServerConnections.ExposedTool allowed = all.get(tool.qualifiedName());
        if (allowed == null || !loadedNames.add(allowed.qualifiedName())) {
            return;
        }
        definitions.add(functionDefinition(allowed.qualifiedName(), allowed.definition()));
    }

    synchronized void load(List<ServerConnections.ExposedTool> found) {
        found.forEach(this::load);
    }

    /** The allowed tool with that qualified name, whether or not its definition is loaded. */
    ServerConnections.ExposedTool allowedTool(String qualifiedName) {
        return all.get(qualifiedName);
    }

    List<ServerConnections.ExposedTool> allTools() {
        return List.copyOf(all.values());
    }

    boolean isLoaded(String qualifiedName) {
        return loadedNames.contains(qualifiedName);
    }

    ArrayNode definitions() {
        return definitions;
    }

    int definitionCount() {
        return definitions.size();
    }

    int definitionChars() {
        return definitions.toString().length();
    }

    /** All server tools that are allowed, plus the host tools offered. */
    int totalToolCount() {
        return all.size() + hostToolCount;
    }

    static ObjectNode functionDefinition(String qualifiedName, Tool tool) {
        ObjectNode wrapper = JSON.createObjectNode();
        wrapper.put("type", "function");
        ObjectNode function = wrapper.putObject("function");
        function.put("name", qualifiedName);
        if (tool.description() != null && !tool.description().isBlank()) {
            function.put("description", tool.description());
        }
        Map<String, Object> schema =
                tool.inputSchema() == null ? Map.of("type", "object", "properties", Map.of()) : tool.inputSchema();
        function.set("parameters", JSON.valueToTree(schema));
        return wrapper;
    }
}
