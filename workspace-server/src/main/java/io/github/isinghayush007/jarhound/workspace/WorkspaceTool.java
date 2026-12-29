package io.github.isinghayush007.jarhound.workspace;

import io.github.isinghayush007.jarhound.common.diagnostics.DiagnosticContext;
import io.modelcontextprotocol.modern.McpSchema.CallToolOutcome;
import io.modelcontextprotocol.modern.McpSchema.CallToolRequest;
import io.modelcontextprotocol.modern.McpSchema.Tool;
import io.modelcontextprotocol.modern.server.McpRequestContext;
import io.modelcontextprotocol.modern.server.McpSyncResponse;
import java.util.function.BooleanSupplier;

/** A tool's definition and its handler, which receives the request, its context and the request's diagnostics. */
record WorkspaceTool(Tool definition, Handler handler, BooleanSupplier enabled) {

    WorkspaceTool(Tool definition, Handler handler) {
        this(definition, handler, () -> true);
    }

    @FunctionalInterface
    interface Handler {
        McpSyncResponse<CallToolOutcome> call(
                McpRequestContext context, CallToolRequest request, DiagnosticContext diagnostics);
    }
}
