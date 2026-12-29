package io.github.isinghayush007.jarhound.host;

import io.modelcontextprotocol.modern.McpSchema.Tool;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import tools.jackson.databind.JsonNode;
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
    private final Set<String> alwaysLoadedNames = new LinkedHashSet<>();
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
                insertAlwaysLoaded(tool);
            }
        }
    }

    boolean searchEnabled() {
        return searchEnabled;
    }

    /**
     * Adds a host tool's definition at the end of the tools that are always there. The host's
     * tools are part of the always-loaded prefix.
     */
    synchronized void addHostTool(HostTool hostTool) {
        String name = hostTool.definition().name();
        definitions.add(functionDefinition(name, hostTool.definition()));
        loadedNames.add(name);
        alwaysLoadedNames.add(name);
        hostToolCount++;
    }

    /**
     * Brings the offered tools in line with a changed server tool list. Tools that are gone are
     * removed. Existing definitions stay where they are. A new always-loaded tool is inserted at
     * the end of the always-loaded prefix (after the host's own tools) rather than at its server's
     * position in the configuration: that leaves the prefix already sent to the provider, and so
     * its prompt cache, unchanged. A new tool found by search goes into the search index and is
     * added when search finds it. The next LLM request picks up the change.
     */
    synchronized void setTools(List<ServerConnections.ExposedTool> tools) {
        Map<String, ServerConnections.ExposedTool> next = new LinkedHashMap<>();
        tools.forEach(tool -> next.put(tool.qualifiedName(), tool));
        for (String name : new ArrayList<>(all.keySet())) {
            if (!next.containsKey(name)) {
                remove(name);
            }
        }
        for (ServerConnections.ExposedTool tool : tools) {
            ServerConnections.ExposedTool previous = all.get(tool.qualifiedName());
            if (previous == null) {
                all.put(tool.qualifiedName(), tool);
                if (!searchEnabled || tool.alwaysLoaded()) {
                    insertAlwaysLoaded(tool);
                }
            } else if (!previous.definition().equals(tool.definition()) && loadedNames.contains(tool.qualifiedName())) {
                replaceDefinition(tool);
            }
        }
        all.clear();
        all.putAll(next);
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
    synchronized ServerConnections.ExposedTool allowedTool(String qualifiedName) {
        return all.get(qualifiedName);
    }

    synchronized List<ServerConnections.ExposedTool> allTools() {
        return List.copyOf(all.values());
    }

    synchronized boolean isLoaded(String qualifiedName) {
        return loadedNames.contains(qualifiedName);
    }

    synchronized ArrayNode definitions() {
        return definitions.deepCopy();
    }

    synchronized int definitionCount() {
        return definitions.size();
    }

    /** All server tools that are allowed, plus the host tools offered. */
    synchronized int totalToolCount() {
        return all.size() + hostToolCount;
    }

    private void insertAlwaysLoaded(ServerConnections.ExposedTool tool) {
        String name = tool.qualifiedName();
        if (!loadedNames.add(name)) {
            return;
        }
        definitions.insert(alwaysLoadedNames.size(), functionDefinition(name, tool.definition()));
        alwaysLoadedNames.add(name);
    }

    private void remove(String name) {
        ServerConnections.ExposedTool removed = all.remove(name);
        if (removed == null) {
            return;
        }
        if (loadedNames.remove(name)) {
            int index = definitionIndex(name);
            if (index >= 0) {
                definitions.remove(index);
            }
        }
        alwaysLoadedNames.remove(name);
    }

    private void replaceDefinition(ServerConnections.ExposedTool tool) {
        int index = definitionIndex(tool.qualifiedName());
        if (index >= 0) {
            definitions.set(index, functionDefinition(tool.qualifiedName(), tool.definition()));
        }
    }

    private int definitionIndex(String name) {
        for (int i = 0; i < definitions.size(); i++) {
            JsonNode function = definitions.get(i).path("function");
            if (name.equals(function.path("name").stringValue())) {
                return i;
            }
        }
        return -1;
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
