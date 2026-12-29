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
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Records one diagnostic line for every tools/call, without ever changing the tool's result. */
final class DiagnosticToolRepository implements McpSyncToolRepository {

    private static final Logger log = LoggerFactory.getLogger(DiagnosticToolRepository.class);

    private final McpSyncToolRepository delegate;
    private final DiagnosticLogger diagnosticsLogger;

    DiagnosticToolRepository(McpSyncToolRepository delegate) {
        this(delegate, new DiagnosticLogger());
    }

    DiagnosticToolRepository(McpSyncToolRepository delegate, DiagnosticLogger diagnosticsLogger) {
        this.delegate = delegate;
        this.diagnosticsLogger = diagnosticsLogger;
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
            recordTool(diagnostics, name);
            McpSyncResponse<CallToolOutcome> response = handler.call(context, request);
            recordOutcome(diagnostics, response);
            return response;
        } catch (RuntimeException | Error e) {
            recordFailure(diagnostics, e);
            throw e;
        } finally {
            writeDiagnostics(diagnostics);
        }
    }

    private void logUnknownTool(String name) {
        var diagnostics = new DiagnosticContext();
        recordTool(diagnostics, name);
        recordFailure(diagnostics, McpException.invalidParams("Unknown tool: " + name));
        writeDiagnostics(diagnostics);
    }

    private static void recordTool(DiagnosticContext diagnostics, String name) {
        try {
            diagnostics.add("tool", name);
        } catch (RuntimeException e) {
            log.warn("Failed to record tool name in diagnostics", e);
        }
    }

    private static void recordOutcome(DiagnosticContext diagnostics, McpSyncResponse<CallToolOutcome> response) {
        if (response instanceof McpSyncResponse.Result<?> result
                && result.result() instanceof CallToolResult callResult
                && Boolean.TRUE.equals(callResult.isError())) {
            recordFailure(diagnostics, new RuntimeException(errorMessage(callResult)));
        }
    }

    private static void recordFailure(DiagnosticContext diagnostics, Throwable failure) {
        try {
            diagnostics.fail(failure);
        } catch (RuntimeException e) {
            log.warn("Failed to record failure in diagnostics", e);
        }
    }

    private void writeDiagnostics(DiagnosticContext diagnostics) {
        try {
            diagnosticsLogger.log(diagnostics);
        } catch (RuntimeException e) {
            log.warn("Failed to log diagnostics", e);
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
