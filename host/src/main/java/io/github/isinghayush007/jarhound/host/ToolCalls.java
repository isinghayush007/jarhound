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
import java.util.Arrays;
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

    private record Prepared(
            ToolCall call, ServerConnections.ExposedTool tool, Map<String, Object> arguments, ToolResult error) {
    }

    private record Pending(int index, Future<ToolResult> future) {
    }

    private final ServerConnections servers;
    private final Terminal terminal;
    private final Approval approval;
    private final Map<String, ServerConnections.ExposedTool> tools = new LinkedHashMap<>();
    private final ArrayNode definitions;

    ToolCalls(ServerConnections servers, Terminal terminal) {
        this.servers = servers;
        this.terminal = terminal;
        this.approval = new Approval(terminal);
        servers.tools().forEach(tool -> tools.put(tool.qualifiedName(), tool));
        this.definitions = buildDefinitions();
    }

    ArrayNode definitions() {
        return definitions;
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

    /**
     * Runs the read-only calls of one message in parallel, then calls that need approval one by one in
     * the LLM's order, and returns all results in call order.
     */
    List<ToolResult> runAll(List<ToolCall> calls, DiagnosticContext diagnostics) {
        calls.forEach(this::printCall);
        if (calls.isEmpty()) {
            return List.of();
        }
        List<Prepared> prepared = calls.stream().map(this::prepare).toList();
        ToolResult[] results = new ToolResult[calls.size()];
        List<Integer> approvals = new ArrayList<>();
        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Pending> pending = new ArrayList<>();
            for (int i = 0; i < prepared.size(); i++) {
                Prepared item = prepared.get(i);
                if (item.error() != null) {
                    results[i] = item.error();
                } else if (item.tool().approval()) {
                    approvals.add(i);
                } else {
                    int index = i;
                    pending.add(new Pending(index, executor.submit(() -> execute(item, diagnostics))));
                }
            }
            for (Pending job : pending) {
                try {
                    results[job.index()] = job.future().get();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new LlmException("Interrupted while running tools.");
                } catch (ExecutionException e) {
                    results[job.index()] = toolResult(
                            calls.get(job.index()).id(), "Error: tool call failed: " + failureReason(e), true);
                }
            }
        }
        for (int index : approvals) {
            Prepared item = prepared.get(index);
            Approval.Decision decision = approval.decide(
                    item.tool().server(), item.tool().definition().name(), item.arguments(), diagnostics);
            results[index] = switch (decision) {
                case ALLOW -> execute(item, diagnostics);
                case DENY -> toolResult(item.call().id(),
                        "Error: the user did not allow " + item.tool().qualifiedName()
                                + " to run. Do not try again unless the user asks.", true);
                case TOO_LONG -> toolResult(item.call().id(),
                        "Error: the arguments for " + item.tool().qualifiedName()
                                + " are longer than " + Approval.MAX_ARGUMENT_CHARS
                                + " characters, so the user was not asked and the tool was not run.", true);
            };
        }
        return Arrays.asList(results);
    }

    private Prepared prepare(ToolCall call) {
        ServerConnections.ExposedTool tool = tools.get(call.name());
        if (tool == null) {
            String message = servers.isNotAllowed(call.name())
                    ? "Error: tool \"" + call.name() + "\" is not allowed."
                    : "Error: unknown tool \"" + call.name() + "\".";
            return new Prepared(call, null, Map.of(), toolResult(call.id(), message, true));
        }
        Map<String, Object> arguments;
        try {
            arguments = parseArguments(call.arguments());
        } catch (IllegalArgumentException e) {
            return new Prepared(call, tool, Map.of(), toolResult(call.id(), "Error: " + e.getMessage(), true));
        }
        String validationError = validate(tool.definition(), arguments);
        if (validationError != null) {
            return new Prepared(call, tool, arguments, toolResult(call.id(), "Error: " + validationError, true));
        }
        return new Prepared(call, tool, arguments, null);
    }

    private ToolResult execute(Prepared item, DiagnosticContext diagnostics) {
        ToolCall call = item.call();
        try {
            CallToolResult result = servers.callTool(
                    item.tool().server(), item.tool().definition().name(), item.arguments(), diagnostics);
            if (Boolean.TRUE.equals(result.isError())) {
                String text = contentText(result);
                return toolResult(call.id(), text.isEmpty() ? "Error: tool returned an error." : text, true);
            }
            return toolResult(call.id(), successText(result), false);
        } catch (Exception e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            return toolResult(call.id(), "Error: " + failureReason(e), true);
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
        int separator = call.name().indexOf("__");
        String displayName = separator >= 0
                ? call.name().substring(0, separator) + ": " + call.name().substring(separator + 2)
                : call.name();
        ServerConnections.ExposedTool tool = tools.get(call.name());
        if (tool != null && tool.approval()) {
            // The approval question shows the whole arguments, or refuses them when too long.
            terminal.status(displayName);
            return;
        }
        String arguments = call.arguments() == null || call.arguments().isBlank() ? "" : call.arguments();
        String raw = arguments.isEmpty() ? displayName : displayName + " " + arguments;
        String line = Terminal.visible(Terminal.withoutControl(raw).replaceAll("\\s+", " ").trim());
        if (line.length() > TERMINAL_LINE_LIMIT) {
            line = line.substring(0, TERMINAL_LINE_LIMIT);
        }
        terminal.status(line);
    }

    private ArrayNode buildDefinitions() {
        ArrayNode built = JSON.createArrayNode();
        for (ServerConnections.ExposedTool exposed : tools.values()) {
            Tool tool = exposed.definition();
            ObjectNode wrapper = JSON.createObjectNode();
            wrapper.put("type", "function");
            ObjectNode function = wrapper.putObject("function");
            function.put("name", exposed.qualifiedName());
            if (tool.description() != null && !tool.description().isBlank()) {
                function.put("description", tool.description());
            }
            Map<String, Object> schema =
                    tool.inputSchema() == null ? Map.of("type", "object", "properties", Map.of()) : tool.inputSchema();
            function.set("parameters", JSON.valueToTree(schema));
            built.add(wrapper);
        }
        return built;
    }
}
