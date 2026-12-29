package io.github.isinghayush007.jarhound.workspace;

import io.github.isinghayush007.jarhound.common.diagnostics.DiagnosticContext;
import io.github.isinghayush007.jarhound.common.diagnostics.DiagnosticLogger;
import io.modelcontextprotocol.modern.McpException;
import io.modelcontextprotocol.modern.McpSchema.CallToolOutcome;
import io.modelcontextprotocol.modern.McpSchema.CallToolRequest;
import io.modelcontextprotocol.modern.McpSchema.CallToolResult;
import io.modelcontextprotocol.modern.McpSchema.TextContent;
import io.modelcontextprotocol.modern.server.McpRequestContext;
import io.modelcontextprotocol.modern.server.McpSyncResponse;
import io.modelcontextprotocol.modern.server.feature.McpSyncTool;
import io.modelcontextprotocol.modern.server.feature.McpSyncToolRepository;
import io.modelcontextprotocol.modern.server.feature.ToolsPage;

/** Records one diagnostic line for every tools/call, without ever changing the tool's result. */
final class DiagnosticToolRepository implements McpSyncToolRepository {

    private final McpSyncToolRepository delegate;
    private final DiagnosticLogger diagnosticsLogger = new DiagnosticLogger();

    DiagnosticToolRepository(McpSyncToolRepository delegate) {
        this.delegate = delegate;
    }

    @Override
    public ToolsPage list(McpRequestContext context, String cursor) {
        return delegate.list(context, cursor);
    }

    @Override
    public McpSyncTool find(McpRequestContext context, String name) {
        McpSyncTool tool = delegate.find(context, name);
        if (tool == null) {
            logUnknownTool(name);
            return null;
        }
        McpSyncTool.Handler handler = tool.handler();
        McpSyncTool.Handler wrapped =
                (requestContext, request) -> callWithDiagnostics(name, handler, requestContext, request);
        return tool.requiredCapabilities() == null
                ? McpSyncTool.of(tool.definition(), wrapped)
                : McpSyncTool.of(tool.definition(), tool.requiredCapabilities(), wrapped);
    }

    private McpSyncResponse<CallToolOutcome> callWithDiagnostics(
            String name, McpSyncTool.Handler handler, McpRequestContext context, CallToolRequest request) {
        var diagnostics = new DiagnosticContext();
        try {
            diagnostics.add("tool", name);
            McpSyncResponse<CallToolOutcome> response = handler.call(context, request);
            recordOutcome(diagnostics, response);
            return response;
        } catch (RuntimeException | Error e) {
            diagnostics.fail(e);
            throw e;
        } finally {
            diagnosticsLogger.log(diagnostics);
        }
    }

    private void logUnknownTool(String name) {
        var diagnostics = new DiagnosticContext();
        diagnostics.add("tool", name);
        diagnostics.fail(McpException.invalidParams("Unknown tool: " + name));
        diagnosticsLogger.log(diagnostics);
    }

    private static void recordOutcome(DiagnosticContext diagnostics, McpSyncResponse<CallToolOutcome> response) {
        if (response instanceof McpSyncResponse.Result<?> result
                && result.result() instanceof CallToolResult callResult
                && Boolean.TRUE.equals(callResult.isError())) {
            diagnostics.fail(new RuntimeException(errorMessage(callResult)));
        }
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
