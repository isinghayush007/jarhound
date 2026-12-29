package io.github.isinghayush007.jarhound.workspace;

import io.github.isinghayush007.jarhound.common.diagnostics.DiagnosticContext;
import io.github.isinghayush007.jarhound.common.diagnostics.DiagnosticLogger;
import io.github.isinghayush007.jarhound.common.diagnostics.RequestDiagnostics;
import io.modelcontextprotocol.modern.McpException;
import io.modelcontextprotocol.modern.McpSchema;
import io.modelcontextprotocol.modern.McpSchema.CacheScope;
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

/** Lists the workspace tools, finds them, and records one diagnostic line for every tool call. */
final class WorkspaceToolRepository implements McpSyncToolRepository {

    static final long TOOL_LIST_TTL_MS = 300_000;

    private final Map<String, WorkspaceTool> tools;
    private final RequestDiagnostics requests = new RequestDiagnostics();
    private final DiagnosticLogger logger = new DiagnosticLogger();

    WorkspaceToolRepository(List<WorkspaceTool> tools) {
        this.tools = tools.stream()
                .collect(Collectors.toMap(
                        tool -> tool.definition().name(),
                        Function.identity(),
                        (first, second) -> {
                            throw new IllegalArgumentException("Duplicate tool: " + first.definition().name());
                        },
                        LinkedHashMap::new));
    }

    @Override
    public ToolsPage list(McpRequestContext context, String cursor) {
        if (cursor != null) {
            throw McpException.invalidParams("Unknown cursor: " + cursor);
        }
        List<Tool> definitions = tools.values().stream()
                .filter(tool -> tool.enabled().getAsBoolean())
                .map(WorkspaceTool::definition)
                .toList();
        return new ToolsPage(definitions, null, TOOL_LIST_TTL_MS, CacheScope.PRIVATE);
    }

    /**
     * Returns the tool wrapped so that every call is recorded in the diagnostics. An unknown or
     * disabled name is logged here, because the SDK answers it without calling any tool.
     */
    @Override
    public McpSyncTool find(McpRequestContext context, String name) {
        WorkspaceTool tool = tools.get(name);
        if (tool == null || !tool.enabled().getAsBoolean()) {
            requests.recordFailure(
                    McpSchema.METHOD_TOOLS_CALL,
                    "tool",
                    name,
                    McpException.invalidParams("Unknown tool: " + name));
            return null;
        }
        McpSyncTool.Handler handler = (requestContext, request) -> callWithDiagnostics(tool, requestContext, request);
        return McpSyncTool.of(tool.definition(), handler);
    }

    /** Runs a tool handler with its own diagnostic context and logs one line whatever the outcome. */
    private McpSyncResponse<CallToolOutcome> callWithDiagnostics(
            WorkspaceTool tool, McpRequestContext context, CallToolRequest request) {
        DiagnosticContext diagnostics = new DiagnosticContext();
        diagnostics.add("method", McpSchema.METHOD_TOOLS_CALL);
        diagnostics.add("tool", tool.definition().name());
        McpSyncResponse<CallToolOutcome> response;
        try {
            response = tool.handler().call(context, request, diagnostics);
        } catch (RuntimeException | Error e) {
            diagnostics.fail(e);
            logger.log(diagnostics);
            throw e;
        }
        if (response instanceof McpSyncResponse.Result<CallToolOutcome> result) {
            recordOutcome(diagnostics, result.result());
            logger.log(diagnostics);
            return response;
        }
        McpSyncResponse.Body<CallToolOutcome> body =
                ((McpSyncResponse.Streaming<CallToolOutcome>) response).body();
        return McpSyncResponse.streaming(notifier -> {
            try {
                CallToolOutcome outcome = body.run(notifier);
                recordOutcome(diagnostics, outcome);
                return outcome;
            } catch (RuntimeException | Error e) {
                diagnostics.fail(e);
                throw e;
            } finally {
                logger.log(diagnostics);
            }
        });
    }

    private static void recordOutcome(DiagnosticContext diagnostics, CallToolOutcome outcome) {
        if (outcome instanceof CallToolResult result && Boolean.TRUE.equals(result.isError())) {
            diagnostics.fail(new RuntimeException(errorMessage(result)));
        }
    }

    /** Returns the first text of a failed result, which becomes the error in the diagnostic line. */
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
