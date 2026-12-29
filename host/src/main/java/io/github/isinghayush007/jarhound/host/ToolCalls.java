package io.github.isinghayush007.jarhound.host;

import io.github.isinghayush007.jarhound.common.diagnostics.DiagnosticContext;
import io.modelcontextprotocol.modern.McpSchema.AudioContent;
import io.modelcontextprotocol.modern.McpSchema.CallToolResult;
import io.modelcontextprotocol.modern.McpSchema.Content;
import io.modelcontextprotocol.modern.McpSchema.EmbeddedResource;
import io.modelcontextprotocol.modern.McpSchema.ImageContent;
import io.modelcontextprotocol.modern.McpSchema.ResourceLink;
import io.modelcontextprotocol.modern.McpSchema.TextContent;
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
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;

/** Finds, checks, runs and turns MCP tool calls into messages for the LLM. */
final class ToolCalls {

    static final int TOOL_RESULT_LIMIT = 50_000;
    private static final JsonMapper JSON = JsonMapper.builder().build();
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
    private final OfferedTools offered;
    private final ToolSearch toolSearch;
    private final Map<String, HostTool> hostTools = new LinkedHashMap<>();

    ToolCalls(ServerConnections servers, Terminal terminal, HostConfig.ToolSearchMode toolSearchMode, int contextBudget) {
        this.servers = servers;
        this.terminal = terminal;
        this.offered = new OfferedTools(servers.tools(), toolSearchMode, contextBudget);
        if (offered.searchEnabled()) {
            this.toolSearch = new ToolSearch(new ToolIndex(servers.tools()), offered, servers.serverDescriptions());
            addHostTool(toolSearch.hostTool());
        } else {
            this.toolSearch = null;
        }
    }

    void addHostTool(HostTool hostTool) {
        hostTools.put(hostTool.definition().name(), hostTool);
        offered.addHostTool(hostTool);
    }

    ArrayNode definitions() {
        return offered.definitions();
    }

    boolean searchEnabled() {
        return offered.searchEnabled();
    }

    String searchPrompt() {
        return toolSearch == null ? "" : toolSearch.promptSentence();
    }

    int totalTools() {
        return offered.totalToolCount();
    }

    List<Signatures.Function> signatureFunctions() {
        return offered.allTools().stream()
                .filter(ServerConnections.ExposedTool::alwaysLoaded)
                .map(tool -> new Signatures.Function(tool.server(), tool.definition()))
                .toList();
    }

    List<Signatures.Function> readOnlyFunctions() {
        return offered.allTools().stream()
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
        if (offered.searchEnabled()) {
            calls.stream().map(call -> offered.allowedTool(call.name())).forEach(offered::load);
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
        ServerConnections.ExposedTool tool = offered.allowedTool(call.name());
        if (tool == null) {
            String message = servers.isNotAllowed(call.name())
                    ? "Error: tool \"" + call.name() + "\" is not allowed."
                    : "Error: unknown tool \"" + call.name() + "\".";
            return toolResult(call.id(), message, true);
        }
        ToolInput.Parsed input = ToolInput.parse(call.arguments(), tool.definition());
        if (input.error() != null) {
            return toolResult(call.id(), "Error: " + input.error(), true);
        }
        Outcome outcome = invoke(call.name(), input.arguments(), diagnostics);
        return toolResult(call.id(), outcome.directText(), outcome.failed());
    }

    private ToolResult executeHostTool(ToolCall call, HostTool hostTool, DiagnosticContext diagnostics) {
        ToolInput.Parsed input = ToolInput.parse(call.arguments(), hostTool.definition());
        if (input.error() != null) {
            return toolResult(call.id(), "Error: " + input.error(), true);
        }
        try {
            HostTool.Result result = hostTool.call().apply(input.arguments(), diagnostics);
            return toolResult(call.id(), result.content(), result.error());
        } catch (RuntimeException e) {
            return toolResult(call.id(), "Error: " + failureReason(e), true);
        }
    }

    // Known, allowed, schema-checked and recorded tool call shared by direct calls and sandbox programs.
    Outcome invoke(String qualifiedName, Map<String, Object> arguments, DiagnosticContext diagnostics) {
        ServerConnections.ExposedTool tool = offered.allowedTool(qualifiedName);
        if (tool == null) {
            String message = servers.isNotAllowed(qualifiedName)
                    ? "tool \"" + qualifiedName + "\" is not allowed."
                    : "unknown tool \"" + qualifiedName + "\".";
            return new Outcome(null, "Error: " + message, message);
        }
        String validationError = ToolInput.validate(tool.definition(), arguments);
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
            } else if (item instanceof EmbeddedResource embedded) {
                parts.add(embedded.resource() == null
                        ? "[resource content left out]"
                        : ResourceContentsText.of(embedded.resource(), "(embedded)").toolResult());
            } else if (item instanceof ResourceLink link) {
                parts.add("[resource link: "
                        + (link.uri() == null ? "" : link.uri())
                        + ", " + (link.name() == null ? "" : link.name()) + "]");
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
}
