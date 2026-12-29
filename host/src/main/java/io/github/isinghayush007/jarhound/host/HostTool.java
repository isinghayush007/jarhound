package io.github.isinghayush007.jarhound.host;

import io.github.isinghayush007.jarhound.common.diagnostics.DiagnosticContext;
import io.modelcontextprotocol.modern.McpSchema.Tool;
import java.util.Map;
import java.util.function.BiFunction;

/** A tool of the host itself: its definition and the function that runs it with validated arguments. */
record HostTool(Tool definition, BiFunction<Map<String, Object>, DiagnosticContext, Result> call) {

    record Result(String content, boolean error) {

        static Result ok(String content) {
            return new Result(content, false);
        }

        static Result error(String content) {
            return new Result(content, true);
        }
    }
}
