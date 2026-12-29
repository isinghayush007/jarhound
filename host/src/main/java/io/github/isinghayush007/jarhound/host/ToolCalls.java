package io.github.isinghayush007.jarhound.host;

import io.github.isinghayush007.jarhound.common.diagnostics.DiagnosticContext;
import io.modelcontextprotocol.json.McpJsonDefaults;
import io.modelcontextprotocol.json.schema.JsonSchemaValidator;
import io.modelcontextprotocol.modern.McpSchema.AudioContent;
import io.modelcontextprotocol.modern.McpSchema.CallToolResult;
import io.modelcontextprotocol.modern.McpSchema.Content;
import io.modelcontextprotocol.modern.McpSchema.EmbeddedResource;
import io.modelcontextprotocol.modern.McpSchema.ImageContent;
import io.modelcontextprotocol.modern.McpSchema.ResourceLink;
import io.modelcontextprotocol.modern.McpSchema.TextContent;
import io.modelcontextprotocol.modern.McpSchema.Tool;
import io.modelcontextprotocol.modern.client.McpTimeoutException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/** Finds, checks, runs and turns MCP tool calls into messages for the LLM. */
final class ToolCalls {

    static final int TOOL_RESULT_LIMIT = 50_000;
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final JsonSchemaValidator VALIDATOR = McpJsonDefaults.getSchemaValidator();
    private static final int TERMINAL_LINE_LIMIT = 120;

    record ToolCall(String id, String name, String arguments) {
    }

    record ToolResult(String id, String content, boolean error) {
    }

    record Outcome(Object value, String directText, String error) {
        boolean failed() {
            return error != null;
        }
    }

    private final ServerConnections servers;
    private final Terminal terminal;
    private final Map<String, ServerConnections.ExposedTool> tools = new LinkedHashMap<>();
    private final Map<String, HostTool> hostTools = new LinkedHashMap<>();
    private ArrayNode definitions;

    ToolCalls(ServerConnections servers, Terminal terminal) {
        this.servers = servers;
        this.terminal = terminal;
        servers.tools().forEach(tool -> tools.put(tool.qualifiedName(), tool));
        this.definitions = buildDefinitions();
    }

    ArrayNode definitions() {
        return definitions;
    }

    void addHostTool(HostTool hostTool) {
        hostTools.put(hostTool.definition().name(), hostTool);
        definitions = buildDefinitions();
    }

    List<Signatures.Function> readOnlyFunctions() {
        return tools.values().stream()
                .map(tool -> new Signatures.Function(tool.server(), tool.definition()))
                .toList();
    }

    /** Reads the tool calls from the LLM's assistant message, keeping their order and raw arguments. */
    static List<ToolCall> toolCalls(JsonNode assistantMessage) {
        JsonNode calls = assistantMessage.path("tool_calls");
        if (!calls.isArray()) {
            return List.of();
        }
        List<ToolCall> result = new ArrayList<>();
        for (JsonNode call : calls) {
            String id = call.path("id").isString() ? call.path("id").stringValue() : "";
            JsonNode function = call.path("function");
            String name = function.path("name").isString() ? function.path("name").stringValue() : "";
            JsonNode argumentsNode = function.path("arguments");
            String arguments;
            if (argumentsNode.isMissingNode() || argumentsNode.isNull()) {
                arguments = null;
            } else if (argumentsNode.isString()) {
                arguments = argumentsNode.stringValue();
            } else {
                arguments = JSON.writeValueAsString(argumentsNode);
            }
            result.add(new ToolCall(id, name, arguments));
        }
        return result;
    }

    /** Runs all calls of one message at the same time and returns their results in call order. */
    List<ToolResult> runAll(List<ToolCall> calls, DiagnosticContext diagnostics) {
        calls.forEach(this::printCall);
        if (calls.isEmpty()) {
            return List.of();
        }
        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<ToolResult>> futures = calls.stream()
                    .map(call -> executor.submit(() -> execute(call, diagnostics)))
                    .toList();
            List<ToolResult> results = new ArrayList<>(calls.size());
            for (int i = 0; i < futures.size(); i++) {
                try {
                    results.add(futures.get(i).get());
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new LlmException("Interrupted while running tools.");
                } catch (ExecutionException e) {
                    results.add(toolResult(
                            calls.get(i).id(), "Error: tool call failed: " + failureReason(e), true));
                }
            }
            return results;
        }
    }

    private ToolResult execute(ToolCall call, DiagnosticContext diagnostics) {
        HostTool hostTool = hostTools.get(call.name());
        if (hostTool != null) {
            return executeHostTool(call, hostTool, diagnostics);
        }
        if (!tools.containsKey(call.name())) {
            return toolResult(call.id(), invoke(call.name(), Map.of(), diagnostics).directText(), true);
        }
        Map<String, Object> arguments;
        try {
            arguments = parseArguments(call.arguments());
        } catch (IllegalArgumentException e) {
            return toolResult(call.id(), "Error: " + e.getMessage(), true);
        }
        Outcome outcome = invoke(call.name(), arguments, diagnostics);
        return toolResult(call.id(), outcome.directText(), outcome.failed());
    }

    private ToolResult executeHostTool(ToolCall call, HostTool hostTool, DiagnosticContext diagnostics) {
        Map<String, Object> arguments;
        try {
            arguments = parseArguments(call.arguments());
        } catch (IllegalArgumentException e) {
            return toolResult(call.id(), "Error: " + e.getMessage(), true);
        }
        String validationError = validate(hostTool.definition(), arguments);
        if (validationError != null) {
            return toolResult(call.id(), "Error: " + validationError, true);
        }
        try {
            HostTool.Result result = hostTool.call().apply(arguments, diagnostics);
            return toolResult(call.id(), result.content(), result.error());
        } catch (RuntimeException e) {
            return toolResult(call.id(), "Error: " + failureReason(e), true);
        }
    }

    // Known, allowed, schema-checked and recorded tool call shared by direct calls and sandbox programs.
    Outcome invoke(String qualifiedName, Map<String, Object> arguments, DiagnosticContext diagnostics) {
        ServerConnections.ExposedTool tool = tools.get(qualifiedName);
        if (tool == null) {
            String message = servers.isNotAllowed(qualifiedName)
                    ? "tool \"" + qualifiedName + "\" is not allowed."
                    : "unknown tool \"" + qualifiedName + "\".";
            return new Outcome(null, "Error: " + message, message);
        }
        String validationError = validate(tool.definition(), arguments);
        if (validationError != null) {
            return new Outcome(null, "Error: " + validationError, validationError);
        }
        try {
            CallToolResult result =
                    servers.callTool(tool.server(), tool.definition().name(), arguments, diagnostics);
            if (Boolean.TRUE.equals(result.isError())) {
                String text = contentText(result);
                if (text.isEmpty()) {
                    return new Outcome(null, "Error: tool returned an error.", "tool returned an error.");
                }
                return new Outcome(null, text, text);
            }
            Object value = result.structuredContent() != null
                    ? result.structuredContent()
                    : contentText(result);
            return new Outcome(value, successText(result), null);
        } catch (Exception e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            String reason = failureReason(e);
            return new Outcome(null, "Error: " + reason, reason);
        }
    }

    private static ToolResult toolResult(String id, String content, boolean error) {
        return new ToolResult(id, limitText(content), error);
    }

    static String limitText(String text) {
        if (text == null || text.length() <= TOOL_RESULT_LIMIT) {
            return text;
        }
        int end = TOOL_RESULT_LIMIT;
        if (end > 0 && Character.isHighSurrogate(text.charAt(end - 1))) {
            end--;
        }
        int omitted = text.length() - end;
        return text.substring(0, end)
                + "\n[cut: " + String.format(Locale.ROOT, "%,d", omitted) + " more characters left out]";
    }

    private static Map<String, Object> parseArguments(String arguments) {
        if (arguments == null || arguments.isBlank()) {
            return Map.of();
        }
        JsonNode root;
        try {
            root = JSON.readTree(arguments);
        } catch (RuntimeException e) {
            throw new IllegalArgumentException(
                    "arguments are not valid JSON: " + LlmErrors.oneLine(e.getMessage()));
        }
        if (root == null || !root.isObject()) {
            throw new IllegalArgumentException("arguments must be a JSON object.");
        }
        try {
            return JSON.treeToValue(root, new TypeReference<Map<String, Object>>() {});
        } catch (RuntimeException e) {
            throw new IllegalArgumentException("arguments could not be read: " + LlmErrors.oneLine(e.getMessage()));
        }
    }

    private static String validate(Tool tool, Map<String, Object> arguments) {
        Map<String, Object> schema = tool.inputSchema() == null ? Map.of("type", "object") : tool.inputSchema();
        try {
            JsonSchemaValidator.ValidationResponse response = VALIDATOR.validate(schema, arguments);
            if (response == null || response.valid()) {
                return null;
            }
            String message = response.errorMessage();
            if (message == null || message.isBlank()) {
                return "arguments do not match the tool's input schema";
            }
            return "arguments do not match the tool's input schema: " + LlmErrors.oneLine(message);
        } catch (RuntimeException e) {
            return "arguments could not be validated: " + LlmErrors.oneLine(e.getMessage());
        }
    }

    private static String contentText(CallToolResult result) {
        if (result.content() == null || result.content().isEmpty()) {
            return "";
        }
        List<String> parts = new ArrayList<>();
        for (Content item : result.content()) {
            if (item instanceof TextContent text) {
                if (text.text() != null) {
                    parts.add(text.text());
                }
            } else if (item instanceof ImageContent) {
                parts.add("[image left out]");
            } else if (item instanceof AudioContent) {
                parts.add("[audio left out]");
            } else if (item instanceof EmbeddedResource) {
                parts.add("[embedded resource left out]");
            } else if (item instanceof ResourceLink) {
                parts.add("[resource link left out]");
            } else {
                parts.add("[content left out]");
            }
        }
        return String.join("\n", parts);
    }

    private static String successText(CallToolResult result) {
        String text = contentText(result);
        if (!text.isEmpty()) {
            return text;
        }
        if (result.structuredContent() != null) {
            return JSON.writeValueAsString(result.structuredContent());
        }
        return "(no content)";
    }

    private static String failureReason(Throwable failure) {
        if (failure instanceof McpTimeoutException timeout) {
            return "tool call timed out after " + RetryWait.formatWait(timeout.timeout().toMillis());
        }
        return LlmErrors.describeMcpFailure(failure);
    }

    private void printCall(ToolCall call) {
        if (RunCode.NAME.equals(call.name())) {
            return;
        }
        int separator = call.name().indexOf("__");
        String displayName = separator >= 0
                ? call.name().substring(0, separator) + ": " + call.name().substring(separator + 2)
                : call.name();
        String arguments = call.arguments() == null || call.arguments().isBlank() ? "" : call.arguments();
        String raw = arguments.isEmpty() ? displayName : displayName + " " + arguments;
        String line = Terminal.withoutControl(raw).replaceAll("\\s+", " ").trim();
        if (line.length() > TERMINAL_LINE_LIMIT) {
            line = line.substring(0, TERMINAL_LINE_LIMIT);
        }
        terminal.status(line);
    }

    private ArrayNode buildDefinitions() {
        ArrayNode built = JSON.createArrayNode();
        tools.values().forEach(exposed -> addDefinition(built, exposed.qualifiedName(), exposed.definition()));
        hostTools.values().forEach(hostTool -> addDefinition(built, hostTool.definition().name(), hostTool.definition()));
        return built;
    }

    private static void addDefinition(ArrayNode built, String name, Tool tool) {
        ObjectNode wrapper = JSON.createObjectNode();
        wrapper.put("type", "function");
        ObjectNode function = wrapper.putObject("function");
        function.put("name", name);
        if (tool.description() != null && !tool.description().isBlank()) {
            function.put("description", tool.description());
        }
        Map<String, Object> schema =
                tool.inputSchema() == null ? Map.of("type", "object", "properties", Map.of()) : tool.inputSchema();
        function.set("parameters", JSON.valueToTree(schema));
        built.add(wrapper);
    }
}
