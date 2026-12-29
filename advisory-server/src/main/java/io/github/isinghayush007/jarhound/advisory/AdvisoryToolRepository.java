package io.github.isinghayush007.jarhound.advisory;

import io.github.isinghayush007.jarhound.common.diagnostics.DiagnosticContext;
import io.github.isinghayush007.jarhound.common.diagnostics.RequestDiagnostics;
import io.modelcontextprotocol.modern.McpException;
import io.modelcontextprotocol.modern.McpSchema;
import io.modelcontextprotocol.modern.McpSchema.CallToolOutcome;
import io.modelcontextprotocol.modern.McpSchema.CallToolRequest;
import io.modelcontextprotocol.modern.McpSchema.CallToolResult;
import io.modelcontextprotocol.modern.McpSchema.TextContent;
import io.modelcontextprotocol.modern.McpSchema.Tool;
import io.modelcontextprotocol.modern.server.McpRequestContext;
import io.modelcontextprotocol.modern.server.McpSyncResponse;
import io.modelcontextprotocol.modern.server.feature.McpSyncTool;
import io.modelcontextprotocol.modern.server.feature.McpSyncToolRepository;
import io.modelcontextprotocol.modern.server.feature.ToolsPage;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.springframework.beans.factory.ObjectProvider;

/** Lists the advisory tools, binds each call's diagnostic context, and logs one diagnostic line per call. */
final class AdvisoryToolRepository implements McpSyncToolRepository {

    // Bound only for the synchronous duration of one tool call on its own request thread.
    private static final ThreadLocal<DiagnosticContext> CURRENT = new ThreadLocal<>();

    private final Map<String, McpSyncTool> tools;
    private final RequestDiagnostics requests = new RequestDiagnostics();

    AdvisoryToolRepository(ObjectProvider<List<McpSyncTool>> discovered) {
        List<McpSyncTool> all = discovered.stream().flatMap(List::stream).toList();
        this.tools = all.stream()
                .map(this::wrap)
                .collect(Collectors.toMap(
                        tool -> tool.definition().name(),
                        Function.identity(),
                        (first, second) -> {
                            throw new IllegalArgumentException("Duplicate tool: " + first.definition().name());
                        },
                        LinkedHashMap::new));
    }

    /** Returns the diagnostic context bound to the tool call running on this thread. */
    static DiagnosticContext currentDiagnostics() {
        DiagnosticContext current = CURRENT.get();
        if (current == null) {
            throw new IllegalStateException("No diagnostic context is bound to this call");
        }
        return current;
    }

    @Override
    public ToolsPage list(McpRequestContext context, String cursor) {
        if (cursor != null) {
            throw McpException.invalidParams("Unknown cursor: " + cursor);
        }
        List<Tool> definitions = tools.values().stream()
                .map(McpSyncTool::definition)
                .toList();
        return new ToolsPage(definitions, null, null, null);
    }

    @Override
    public McpSyncTool find(McpRequestContext context, String name) {
        McpSyncTool tool = tools.get(name);
        if (tool == null) {
            requests.recordFailure(
                    McpSchema.METHOD_TOOLS_CALL,
                    "tool",
                    name,
                    McpException.invalidParams("Unknown tool: " + name));
            return null;
        }
        return tool;
    }

    private McpSyncTool wrap(McpSyncTool tool) {
        Tool definition = renamePackageArgument(tool.definition());
        McpSyncTool.Handler handler = (context, request) -> requests.record(
                McpSchema.METHOD_TOOLS_CALL, "tool", definition.name(), diagnostics -> {
                    CURRENT.set(diagnostics);
                    try {
                        return normalizeResponse(
                                diagnostics, tool.handler().call(context, toMethodArguments(request)));
                    } finally {
                        CURRENT.remove();
                    }
                });
        return McpSyncTool.of(definition, handler);
    }

    /** Renames the Java-safe parameter packageName to package in the generated input schema. */
    private static Tool renamePackageArgument(Tool base) {
        Map<String, Object> schema = base.inputSchema();
        if (schema == null
                || !(schema.get("properties") instanceof Map<?, ?> properties)
                || !properties.containsKey("packageName")) {
            return base;
        }
        Map<String, Object> rewrittenProperties = new LinkedHashMap<>();
        properties.forEach((name, value) ->
                rewrittenProperties.put("packageName".equals(name) ? "package" : String.valueOf(name), value));
        Map<String, Object> rewritten = new LinkedHashMap<>(schema);
        rewritten.put("properties", rewrittenProperties);
        if (schema.get("required") instanceof List<?> required) {
            rewritten.put(
                    "required",
                    required.stream()
                            .map(name -> "packageName".equals(name) ? "package" : name)
                            .toList());
        }
        rewritten.put("additionalProperties", false);
        Tool.Builder builder = Tool.builder(base.name(), rewritten)
                .description(base.description())
                .outputSchema(base.outputSchema())
                .annotations(base.annotations());
        if (base.title() != null) {
            builder.title(base.title());
        }
        if (base.meta() != null) {
            builder.meta(base.meta());
        }
        if (base.icons() != null) {
            builder.icons(base.icons());
        }
        return builder.build();
    }

    /** Renames the caller's package argument back to packageName for the Spring AI method parameter. */
    private static CallToolRequest toMethodArguments(CallToolRequest request) {
        Map<String, Object> arguments = request.arguments();
        if (arguments == null || !arguments.containsKey("package") || arguments.containsKey("packageName")) {
            return request;
        }
        Map<String, Object> renamed = new LinkedHashMap<>(arguments);
        renamed.put("packageName", renamed.remove("package"));
        return CallToolRequest.builder(request.name())
                .arguments(renamed)
                .inputResponses(request.inputResponses())
                .requestState(request.requestState())
                .meta(request.meta())
                .build();
    }

    // Spring AI turns a thrown RuntimeException into an error result containing the message and
    // the root cause message again; keep one clean line for the LLM.
    private static McpSyncResponse<CallToolOutcome> normalizeResponse(
            DiagnosticContext diagnostics, McpSyncResponse<CallToolOutcome> response) {
        if (response instanceof McpSyncResponse.Result<?> result
                && result.result() instanceof CallToolResult toolResult
                && Boolean.TRUE.equals(toolResult.isError())) {
            String message = firstLine(errorMessage(toolResult));
            diagnostics.fail(new RuntimeException(message));
            return McpSyncResponse.result(CallToolResult.builder()
                    .addContent(TextContent.builder(message).build())
                    .isError(true)
                    .build());
        }
        return response;
    }

    private static String firstLine(String text) {
        return text.lines()
                .map(String::strip)
                .filter(line -> !line.isEmpty())
                .findFirst()
                .orElse("Tool returned an error result");
    }

    private static String errorMessage(CallToolResult result) {
        if (result.content() != null) {
            return result.content().stream()
                    .filter(TextContent.class::isInstance)
                    .map(TextContent.class::cast)
                    .map(TextContent::text)
                    .filter(text -> text != null && !text.isBlank())
                    .findFirst()
                    .orElse("Tool returned an error result");
        }
        return "Tool returned an error result";
    }
}
