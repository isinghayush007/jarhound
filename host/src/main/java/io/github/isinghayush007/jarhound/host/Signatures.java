package io.github.isinghayush007.jarhound.host;

import io.modelcontextprotocol.modern.McpSchema.Tool;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import tools.jackson.databind.json.JsonMapper;

/** Turns MCP tool definitions into the text the LLM sees and the runner-safe names the sandbox needs. */
final class Signatures {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final int MAX_DESCRIPTION_LENGTH = 200;
    private static final int MAX_LINE_LENGTH = 1000;
    private static final int SCHEMA_DEPTH = 2;
    private static final Pattern PYTHON_NAME = Pattern.compile("[A-Za-z][A-Za-z0-9_]*");
    private static final Pattern SENTENCE_END = Pattern.compile("[.!?](?= |$)");
    private static final Pattern INVISIBLE = Pattern.compile("[\\p{Cc}\\p{Cf}\\p{Zl}\\p{Zp}]");
    private static final Set<String> RESERVED_SERVERS = Set.of("ToolError");
    private static final Set<String> KEYWORDS = Set.of(
            "False", "None", "True", "and", "as", "assert", "async", "await", "break", "class",
            "continue", "def", "del", "elif", "else", "except", "finally", "for", "from", "global",
            "if", "import", "in", "is", "lambda", "nonlocal", "not", "or", "pass", "raise",
            "return", "try", "while", "with", "yield");

    record Function(String server, Tool tool) {
    }

    record RunnerName(String server, String tool) {
    }

    record Result(String text, Map<String, List<String>> runnerTools, Map<RunnerName, Function> originals) {
        Function original(String runnerServer, String runnerTool) {
            return originals.get(new RunnerName(runnerServer, runnerTool));
        }
    }

    private Signatures() {
    }

    static Result of(List<Function> functions) {
        Map<String, String> serverNames = new LinkedHashMap<>();
        Map<String, Set<String>> usedTools = new LinkedHashMap<>();
        Set<String> usedServers = new LinkedHashSet<>();
        Map<String, List<String>> runnerTools = new LinkedHashMap<>();
        Map<RunnerName, Function> originals = new LinkedHashMap<>();
        List<String> lines = new ArrayList<>();
        for (Function function : functions) {
            String source = function.server() == null ? "" : function.server();
            String server = serverNames.get(source);
            if (server == null) {
                server = safeName(source, true, usedServers);
                serverNames.put(source, server);
                usedTools.put(server, new LinkedHashSet<>());
                runnerTools.put(server, new ArrayList<>());
            }
            Tool tool = function.tool();
            String toolName = tool == null || tool.name() == null ? "" : tool.name();
            String runnerTool = safeName(toolName, false, usedTools.get(server));
            runnerTools.get(server).add(runnerTool);
            originals.put(new RunnerName(server, runnerTool), function);
            lines.add(signatureLine(server, runnerTool, tool));
        }
        Map<String, List<String>> frozen = new LinkedHashMap<>();
        runnerTools.forEach((server, names) -> frozen.put(server, List.copyOf(names)));
        return new Result(String.join("\n", lines), frozen, originals);
    }

    // One line per function: the callable signature, the result shape and the first sentence of the description.
    private static String signatureLine(String server, String toolName, Tool tool) {
        String line = server + "." + toolName + "(" + parameters(tool) + ") -> " + resultType(tool);
        String sentence = firstSentence(tool == null ? null : tool.description());
        if (sentence.isEmpty()) {
            return cut(line, MAX_LINE_LENGTH);
        }
        return cut(line + " - " + sentence, MAX_LINE_LENGTH);
    }

    // Required parameters first, then optional ones, each group sorted alphabetically.
    private static String parameters(Tool tool) {
        Map<String, Object> root = map(tool == null ? null : tool.inputSchema());
        Map<String, Object> schema = resolve(root, root);
        Map<String, Object> properties = map(schema.get("properties"));
        Set<String> required = strings(schema.get("required"));
        List<String> names = new ArrayList<>(keys(properties));
        names.sort((first, second) ->
                Boolean.compare(!required.contains(first), !required.contains(second)));
        List<String> parts = new ArrayList<>();
        for (String name : names) {
            String type = renderType(properties.get(name), root, SCHEMA_DEPTH, new LinkedHashSet<>());
            String optional = required.contains(name) ? "" : " = None";
            if (isPythonName(name)) {
                parts.add(name + ": " + type + optional);
            } else {
                parts.add("**{" + quoted(name) + ": " + type + optional + "}");
            }
        }
        return String.join(", ", parts);
    }

    // Returns the output schema rendered as a short type, or str when the tool has no output schema.
    private static String resultType(Tool tool) {
        Map<String, Object> schema = tool == null ? null : tool.outputSchema();
        if (schema == null) {
            return "str";
        }
        return renderType(schema, schema, SCHEMA_DEPTH, new LinkedHashSet<>());
    }

    // Renders a JSON schema as a short type; refs are followed and objects stop after SCHEMA_DEPTH levels.
    private static String renderType(Object value, Map<String, Object> root, int depth, Set<String> refs) {
        if (!(value instanceof Map<?, ?>)) {
            return "any";
        }
        Map<String, Object> schema = map(value);
        if (schema.get("$ref") instanceof String ref) {
            if (!refs.add(ref)) {
                return "...";
            }
            try {
                Object target = pointer(root, ref);
                if (target == null) {
                    return "any";
                }
                return renderType(target, root, depth, refs);
            } finally {
                refs.remove(ref);
            }
        }
        for (String key : List.of("oneOf", "anyOf", "allOf")) {
            if (schema.get(key) instanceof List<?> branches && !branches.isEmpty()) {
                Set<String> parts = new LinkedHashSet<>();
                for (Object branch : branches) {
                    parts.add(renderType(branch, root, depth, refs));
                }
                return String.join("allOf".equals(key) ? " & " : " | ", parts);
            }
        }
        Object typeValue = schema.get("type");
        if (typeValue instanceof List<?> types) {
            Set<String> parts = new LinkedHashSet<>();
            for (Object item : types) {
                if (item instanceof String name) {
                    Map<String, Object> branch = new LinkedHashMap<>(schema);
                    branch.put("type", name);
                    parts.add(renderType(branch, root, depth, refs));
                }
            }
            if (!parts.isEmpty()) {
                return String.join(" | ", parts);
            }
        }
        String type = typeValue instanceof String name ? name : "any";
        return switch (type) {
            case "string" -> "str";
            case "integer" -> "int";
            case "number" -> "float";
            case "boolean" -> "bool";
            case "null" -> "None";
            case "array" -> renderArray(schema, root, depth, refs);
            case "object" -> renderObject(schema, root, depth, refs);
            default -> "any";
        };
    }

    private static String renderArray(Map<String, Object> schema, Map<String, Object> root, int depth, Set<String> refs) {
        Object items = schema.get("items");
        if (items == null) {
            return "[any]";
        }
        return "[" + renderType(items, root, depth, refs) + "]";
    }

    private static String renderObject(Map<String, Object> schema, Map<String, Object> root, int depth, Set<String> refs) {
        if (depth <= 0) {
            return "{...}";
        }
        Map<String, Object> properties = map(schema.get("properties"));
        if (properties.isEmpty()) {
            return "{}";
        }
        List<String> entries = new ArrayList<>();
        for (String key : keys(properties)) {
            String child = renderType(properties.get(key), root, depth - 1, refs);
            entries.add(quoted(key) + ": " + child);
        }
        return "{" + String.join(", ", entries) + "}";
    }

    private static Map<String, Object> resolve(Map<String, Object> schema, Map<String, Object> root) {
        Set<String> seen = new LinkedHashSet<>();
        while (schema.get("$ref") instanceof String ref && seen.add(ref)) {
            if (!(pointer(root, ref) instanceof Map<?, ?> next)) {
                return schema;
            }
            schema = map(next);
        }
        return schema;
    }

    private static Object pointer(Map<String, Object> root, String ref) {
        if (root == null || !ref.startsWith("#")) {
            return null;
        }
        String path = ref.substring(1);
        if (path.isEmpty()) {
            return root;
        }
        if (!path.startsWith("/")) {
            return null;
        }
        Object current = root;
        for (String raw : path.substring(1).split("/", -1)) {
            if (!(current instanceof Map<?, ?> map)) {
                return null;
            }
            current = map.get(raw.replace("~1", "/").replace("~0", "~"));
            if (current == null) {
                return null;
            }
        }
        return current;
    }

    private static boolean isPythonName(String name) {
        return name != null && PYTHON_NAME.matcher(name).matches() && !KEYWORDS.contains(name);
    }

    // Keeps a name that is already fine; otherwise replaces bad characters and handles prefixes, keywords and clashes.
    private static String safeName(String name, boolean server, Set<String> used) {
        String base = (name == null ? "" : name).replaceAll("[^A-Za-z0-9_]", "_");
        if (base.isEmpty() || !Character.isLetter(base.charAt(0))) {
            base = "t_" + base;
        }
        if (KEYWORDS.contains(base) || (server && RESERVED_SERVERS.contains(base))) {
            base = base + "_";
        }
        String candidate = base;
        int number = 2;
        while (used.contains(candidate) || !isPythonName(candidate)) {
            candidate = base + "_" + number;
            number++;
        }
        used.add(candidate);
        return candidate;
    }

    private static String firstSentence(String description) {
        String line = singleLine(description);
        if (line.isEmpty()) {
            return "";
        }
        Matcher end = SENTENCE_END.matcher(line);
        if (end.find()) {
            return cut(line.substring(0, end.end()), MAX_DESCRIPTION_LENGTH);
        }
        return cut(line, MAX_DESCRIPTION_LENGTH);
    }

    private static String singleLine(String text) {
        if (text == null) {
            return "";
        }
        return text.replaceAll("[\\p{C}\\p{Z}\\s]+", " ").strip();
    }

    private static String quoted(String text) {
        String json = JSON.writeValueAsString(text == null ? "" : text);
        return INVISIBLE.matcher(json).replaceAll(match ->
                Matcher.quoteReplacement(
                        String.format(Locale.ROOT, "\\u%04x", (int) match.group().charAt(0))));
    }

    private static String cut(String text, int limit) {
        if (text.length() <= limit) {
            return text;
        }
        int end = Math.max(0, limit - 3);
        if (end > 0 && Character.isHighSurrogate(text.charAt(end - 1))) {
            end--;
        }
        return text.substring(0, end) + "...";
    }

    private static Set<String> keys(Map<String, Object> map) {
        return new TreeSet<>(map.keySet());
    }

    private static Set<String> strings(Object value) {
        Set<String> result = new LinkedHashSet<>();
        if (value instanceof List<?> list) {
            list.stream()
                    .filter(String.class::isInstance)
                    .map(String.class::cast)
                    .forEach(result::add);
        }
        return result;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> map(Object value) {
        if (value instanceof Map<?, ?> raw) {
            return (Map<String, Object>) raw;
        }
        return Map.of();
    }
}
