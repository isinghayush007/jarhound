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
import tools.jackson.databind.json.JsonMapper;

/** Turns MCP tool definitions into the text the LLM sees and the runner-safe names the sandbox needs. */
final class Signatures {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final int MAX_DESCRIPTION_LENGTH = 200;
    private static final int MAX_LINE_LENGTH = 1000;
    private static final int MAX_NAME_LENGTH = 64;
    private static final int SCHEMA_DEPTH = 2;
    private static final Set<String> RESERVED_SERVERS = Set.of("ToolError");

    private static final Set<String> KEYWORDS = Set.of(
            "False", "None", "True", "and", "as", "assert", "async", "await", "break", "class",
            "continue", "def", "del", "elif", "else", "except", "finally", "for", "from", "global",
            "if", "import", "in", "is", "lambda", "nonlocal", "not", "or", "pass", "raise",
            "return", "try", "while", "with", "yield");

    private static final Set<String> BUILTINS = Set.of(
            "ArithmeticError", "AssertionError", "AttributeError", "BaseException", "BaseExceptionGroup",
            "BlockingIOError", "BrokenPipeError", "BufferError", "BytesWarning", "ChildProcessError",
            "ConnectionAbortedError", "ConnectionError", "ConnectionRefusedError", "ConnectionResetError",
            "DeprecationWarning", "EOFError", "Ellipsis", "EncodingWarning", "EnvironmentError", "Exception",
            "ExceptionGroup", "False", "FileExistsError", "FileNotFoundError", "FloatingPointError",
            "FutureWarning", "GeneratorExit", "IOError", "ImportError", "ImportWarning", "IndentationError",
            "IndexError", "InterruptedError", "IsADirectoryError", "KeyError", "KeyboardInterrupt",
            "LookupError", "MemoryError", "ModuleNotFoundError", "NameError", "None", "NotADirectoryError",
            "NotImplemented", "NotImplementedError", "OSError", "OverflowError", "PendingDeprecationWarning",
            "PermissionError", "ProcessLookupError", "PythonFinalizationError", "RecursionError",
            "ReferenceError", "ResourceWarning", "RuntimeError", "RuntimeWarning", "StopAsyncIteration",
            "StopIteration", "SyntaxError", "SyntaxWarning", "SystemError", "SystemExit", "TabError",
            "TimeoutError", "True", "TypeError", "UnboundLocalError", "UnicodeDecodeError",
            "UnicodeEncodeError", "UnicodeError", "UnicodeTranslateError", "UnicodeWarning", "UserWarning",
            "ValueError", "Warning", "ZeroDivisionError", "abs", "aiter", "all", "anext", "any", "ascii",
            "bin", "bool", "breakpoint", "bytearray", "bytes", "callable", "chr", "classmethod", "compile",
            "complex", "copyright", "credits", "delattr", "dict", "dir", "divmod", "enumerate", "eval",
            "exec", "exit", "filter", "float", "format", "frozenset", "getattr", "globals", "hasattr",
            "hash", "help", "hex", "id", "input", "int", "isinstance", "issubclass", "iter", "len",
            "license", "list", "locals", "map", "max", "memoryview", "min", "next", "object", "oct",
            "open", "ord", "pow", "print", "property", "quit", "range", "repr", "reversed", "round",
            "set", "setattr", "slice", "sorted", "staticmethod", "str", "sum", "super", "tuple", "type",
            "vars", "zip");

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
            String originalServer = function.server() == null ? "" : function.server();
            String runnerServer = serverNames.get(originalServer);
            if (runnerServer == null) {
                runnerServer = allocateName(originalServer, usedServers, true);
                serverNames.put(originalServer, runnerServer);
                usedTools.put(runnerServer, new LinkedHashSet<>());
                runnerTools.put(runnerServer, new ArrayList<>());
            }
            String originalTool = function.tool() == null || function.tool().name() == null
                    ? ""
                    : function.tool().name();
            String runnerTool = allocateName(originalTool, usedTools.get(runnerServer), false);
            runnerTools.get(runnerServer).add(runnerTool);
            originals.put(new RunnerName(runnerServer, runnerTool), function);
            lines.add(signatureLine(runnerServer, runnerTool, function.tool()));
        }

        Map<String, List<String>> frozenTools = new LinkedHashMap<>();
        runnerTools.forEach((server, names) -> frozenTools.put(server, List.copyOf(names)));
        return new Result(String.join("\n", lines), frozenTools, originals);
    }

    // One line per function: the callable signature, the result shape and the first sentence of the description.
    private static String signatureLine(String server, String toolName, Tool tool) {
        StringBuilder line = new StringBuilder();
        line.append(server).append('.').append(toolName)
                .append('(').append(parameters(tool)).append(") -> ").append(resultType(tool));
        String sentence = firstSentence(tool == null ? null : tool.description());
        if (!sentence.isEmpty()) {
            line.append(" - ").append(sentence);
        }
        return cut(line.toString(), MAX_LINE_LENGTH);
    }

    // Lists the input properties in alphabetical order, grouping names Python cannot take as keywords.
    private static String parameters(Tool tool) {
        Map<String, Object> root = map(tool == null ? null : tool.inputSchema());
        Map<String, Object> schema = resolve(root, root);
        Map<String, Object> properties = map(schema.get("properties"));
        Set<String> required = strings(schema.get("required"));
        List<String> named = new ArrayList<>();
        List<String> special = new ArrayList<>();
        for (String name : sortedKeys(properties)) {
            String type = renderType(properties.get(name), root, SCHEMA_DEPTH, new LinkedHashSet<>());
            String optional = required.contains(name) ? "" : " = None";
            if (isPythonName(name)) {
                named.add(name + ": " + type + optional);
            } else {
                special.add(quoted(name) + ": " + type + optional);
            }
        }
        List<String> parts = new ArrayList<>(named);
        if (!special.isEmpty()) {
            parts.add("**{" + String.join(", ", special) + "}");
        }
        return String.join(", ", parts);
    }

    // Returns the output schema rendered as a short type, or str when the tool has no output schema.
    private static String resultType(Tool tool) {
        Map<String, Object> schema = tool == null ? null : tool.outputSchema();
        if (schema == null) {
            return "str";
        }
        String rendered = renderType(schema, schema, SCHEMA_DEPTH, new LinkedHashSet<>());
        return rendered.isEmpty() ? "str" : rendered;
    }

    // Renders a JSON schema as a short Python-like type; refs are followed and objects stop after depth levels.
    private static String renderType(
            Object schemaValue, Map<String, Object> root, int depth, Set<String> activeRefs) {
        if (!(schemaValue instanceof Map<?, ?>)) {
            return "any";
        }
        Map<String, Object> schema = map(schemaValue);
        if (schema.get("$ref") instanceof String ref) {
            if (!activeRefs.add(ref)) {
                return "...";
            }
            try {
                Object target = pointer(root, ref);
                return target == null ? "any" : renderType(target, root, depth, activeRefs);
            } finally {
                activeRefs.remove(ref);
            }
        }
        String alternatives = alternatives(schema.get("oneOf"), root, depth, activeRefs, " | ");
        if (alternatives != null) {
            return alternatives;
        }
        alternatives = alternatives(schema.get("anyOf"), root, depth, activeRefs, " | ");
        if (alternatives != null) {
            return alternatives;
        }
        alternatives = alternatives(schema.get("allOf"), root, depth, activeRefs, " & ");
        if (alternatives != null) {
            return alternatives;
        }
        Object typeValue = schema.get("type");
        if (typeValue instanceof List<?> types) {
            LinkedHashSet<String> parts = new LinkedHashSet<>();
            for (Object item : types) {
                if (item instanceof String typeName) {
                    Map<String, Object> branch = new LinkedHashMap<>(schema);
                    branch.put("type", typeName);
                    parts.add(renderType(branch, root, depth, activeRefs));
                }
            }
            if (!parts.isEmpty()) {
                return String.join(" | ", parts);
            }
        }
        String type = typeValue instanceof String value ? value : inferType(schema);
        return switch (type) {
            case "string" -> "str";
            case "integer" -> "int";
            case "number" -> "float";
            case "boolean" -> "bool";
            case "null" -> "None";
            case "array" -> {
                Object items = schema.get("items");
                yield "[" + (items == null ? "any" : renderType(items, root, depth, activeRefs)) + "]";
            }
            case "object" -> renderObject(schema, root, depth, activeRefs);
            default -> "any";
        };
    }

    // Renders object properties until the depth allowed by the brief runs out; deeper objects show {...}.
    private static String renderObject(
            Map<String, Object> schema, Map<String, Object> root, int depth, Set<String> activeRefs) {
        if (depth <= 0) {
            return "{...}";
        }
        Map<String, Object> properties = map(schema.get("properties"));
        if (properties.isEmpty()) {
            return "{}";
        }
        List<String> entries = new ArrayList<>();
        for (String key : sortedKeys(properties)) {
            entries.add(quoted(key) + ": " + renderType(properties.get(key), root, depth - 1, activeRefs));
        }
        return "{" + String.join(", ", entries) + "}";
    }

    // Joins the branches of oneOf, anyOf or allOf into one compact type.
    private static String alternatives(
            Object value, Map<String, Object> root, int depth, Set<String> activeRefs, String join) {
        if (!(value instanceof List<?> branches) || branches.isEmpty()) {
            return null;
        }
        LinkedHashSet<String> parts = new LinkedHashSet<>();
        for (Object branch : branches) {
            parts.add(renderType(branch, root, depth, activeRefs));
        }
        return String.join(join, parts);
    }

    // Guesses a JSON schema type when the schema omits the type keyword.
    private static String inferType(Map<String, Object> schema) {
        if (schema.containsKey("properties")
                || schema.containsKey("additionalProperties")
                || schema.containsKey("required")) {
            return "object";
        }
        if (schema.containsKey("items") || schema.containsKey("prefixItems")) {
            return "array";
        }
        Object values = schema.get("enum");
        if (!(values instanceof List<?> list) || list.isEmpty()) {
            values = schema.containsKey("const") ? List.of(schema.get("const")) : null;
        }
        if (values instanceof List<?> list) {
            for (Object value : list) {
                if (value != null) {
                    return typeOfValue(value);
                }
            }
        }
        return "any";
    }

    private static String typeOfValue(Object value) {
        if (value instanceof String) {
            return "string";
        }
        if (value instanceof Boolean) {
            return "boolean";
        }
        if (value instanceof Integer || value instanceof Long) {
            return "integer";
        }
        if (value instanceof Number) {
            return "number";
        }
        return "any";
    }

    private static Map<String, Object> resolve(Map<String, Object> schema, Map<String, Object> root) {
        Set<String> seen = new LinkedHashSet<>();
        Map<String, Object> current = schema;
        while (current.get("$ref") instanceof String ref && seen.add(ref)) {
            Object next = pointer(root, ref);
            if (!(next instanceof Map<?, ?>)) {
                break;
            }
            current = map(next);
        }
        return current;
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
            String segment = raw.replace("~1", "/").replace("~0", "~");
            if (current instanceof Map<?, ?> map) {
                current = map.get(segment);
            } else if (current instanceof List<?> list) {
                try {
                    int index = Integer.parseInt(segment);
                    current = index >= 0 && index < list.size() ? list.get(index) : null;
                } catch (NumberFormatException e) {
                    return null;
                }
            } else {
                return null;
            }
            if (current == null) {
                return null;
            }
        }
        return current;
    }

    // Keeps the original name when the runner accepts it; otherwise makes a safe Python name.
    private static String allocateName(String original, Set<String> used, boolean server) {
        String base = original == null ? "" : original;
        if (!isRunnerName(base, server)) {
            base = identifierFrom(base, server);
        }
        String candidate = base;
        int suffix = 2;
        while (used.contains(candidate) || !isRunnerName(candidate, server)) {
            String suffixText = "_" + suffix++;
            int room = MAX_NAME_LENGTH - suffixText.length();
            candidate = (base.length() > room ? base.substring(0, room) : base) + suffixText;
        }
        used.add(candidate);
        return candidate;
    }

    private static boolean isRunnerName(String name, boolean server) {
        if (name == null || name.isEmpty() || name.length() > MAX_NAME_LENGTH) {
            return false;
        }
        if (!isAsciiIdentifier(name)) {
            return false;
        }
        if (KEYWORDS.contains(name) || BUILTINS.contains(name)) {
            return false;
        }
        return !server || !RESERVED_SERVERS.contains(name);
    }

    private static String identifierFrom(String original, boolean server) {
        StringBuilder builder = new StringBuilder();
        for (int i = 0; i < original.length(); i++) {
            char c = original.charAt(i);
            if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') || c == '_') {
                builder.append(c);
            } else {
                builder.append('_');
            }
        }
        int start = 0;
        while (start < builder.length() && builder.charAt(start) == '_') {
            start++;
        }
        if (start > 0) {
            builder.delete(0, start);
        }
        if (builder.length() > MAX_NAME_LENGTH - 8) {
            builder.setLength(MAX_NAME_LENGTH - 8);
        }
        String base = builder.toString();
        if (base.isEmpty()) {
            base = server ? "server" : "tool";
        }
        if (Character.isDigit(base.charAt(0))) {
            base = (server ? "server_" : "tool_") + base;
        }
        if (!isRunnerName(base, server)) {
            base = base + "_";
        }
        return base;
    }

    private static boolean isAsciiIdentifier(String name) {
        if (name.isEmpty() || !isAsciiLetter(name.charAt(0))) {
            return false;
        }
        for (int i = 1; i < name.length(); i++) {
            char c = name.charAt(i);
            if (!isAsciiLetter(c) && !(c >= '0' && c <= '9') && c != '_') {
                return false;
            }
        }
        return true;
    }

    private static boolean isAsciiLetter(char c) {
        return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z');
    }

    private static boolean isPythonName(String name) {
        if (name == null || name.isEmpty() || KEYWORDS.contains(name)) {
            return false;
        }
        char first = name.charAt(0);
        if (!(Character.isLetter(first) || first == '_')) {
            return false;
        }
        for (int i = 1; i < name.length(); i++) {
            char c = name.charAt(i);
            if (!(Character.isLetterOrDigit(c) || c == '_')) {
                return false;
            }
        }
        return true;
    }

    // Keeps the first sentence of a description, cleaned to one line and cut to a safe length.
    private static String firstSentence(String description) {
        String line = singleLine(description);
        if (line.isEmpty()) {
            return "";
        }
        int end = line.length();
        for (int i = 0; i < line.length(); i++) {
            char c = line.charAt(i);
            if ((c == '.' || c == '!' || c == '?')
                    && (i + 1 == line.length() || line.charAt(i + 1) == ' ')) {
                end = i + 1;
                break;
            }
        }
        return cut(line.substring(0, end).trim(), MAX_DESCRIPTION_LENGTH);
    }

    // Collapses whitespace and control characters into single spaces and drops invisible format characters.
    private static String singleLine(String text) {
        if (text == null) {
            return "";
        }
        StringBuilder out = new StringBuilder(text.length());
        boolean space = false;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (Character.isISOControl(c) || Character.isWhitespace(c) || Character.isSpaceChar(c)) {
                space = out.length() > 0;
            } else if (Character.getType(c) == Character.FORMAT) {
                // Drop invisible directional and zero-width controls.
            } else {
                if (space) {
                    out.append(' ');
                    space = false;
                }
                out.append(c);
            }
        }
        return out.toString();
    }

    // Quotes a schema name as JSON and escapes any control or line separator that would break one line.
    private static String quoted(String text) {
        String json = JSON.writeValueAsString(text == null ? "" : text);
        StringBuilder out = new StringBuilder(json.length());
        for (int i = 0; i < json.length(); i++) {
            char c = json.charAt(i);
            if (Character.isISOControl(c)
                    || Character.getType(c) == Character.FORMAT
                    || c == '\u2028'
                    || c == '\u2029') {
                out.append(String.format(Locale.ROOT, "\\u%04x", (int) c));
            } else {
                out.append(c);
            }
        }
        return out.toString();
    }

    // Cuts text at a length without splitting a surrogate pair.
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

    private static Set<String> sortedKeys(Map<String, Object> map) {
        Set<String> keys = new TreeSet<>();
        for (Object key : map.keySet()) {
            keys.add(String.valueOf(key));
        }
        return keys;
    }

    private static Set<String> strings(Object value) {
        Set<String> result = new LinkedHashSet<>();
        if (value instanceof List<?> list) {
            for (Object item : list) {
                if (item instanceof String text) {
                    result.add(text);
                }
            }
        }
        return result;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> map(Object value) {
        return value instanceof Map<?, ?> raw ? (Map<String, Object>) raw : Map.of();
    }
}
