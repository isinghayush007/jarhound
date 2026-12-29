package io.github.isinghayush007.jarhound.workspace;

import io.github.isinghayush007.jarhound.common.diagnostics.DiagnosticContext;
import io.modelcontextprotocol.modern.McpSchema.CallToolResult;
import io.modelcontextprotocol.modern.McpSchema.Tool;
import java.util.Map;

/** A tool's definition and its handler, which receives the arguments and the request's diagnostics. */
record WorkspaceTool(Tool definition, Handler handler) {

    @FunctionalInterface
    interface Handler {
        CallToolResult call(Map<String, Object> arguments, DiagnosticContext diagnostics);
    }
}
