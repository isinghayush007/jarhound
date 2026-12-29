package io.github.isinghayush007.jarhound.workspace;

import io.github.isinghayush007.jarhound.common.diagnostics.DiagnosticContext;
import io.github.isinghayush007.jarhound.common.diagnostics.DiagnosticLogger;
import java.util.function.Function;

/** Records one diagnostic line for every MCP request that reads a tool, resource or prompt. */
final class RequestDiagnostics {

    private final DiagnosticLogger logger = new DiagnosticLogger();

    /** Runs the request with a diagnostic context holding the method and target, and logs one line whatever happens. */
    <T> T record(String method, String key, String value, Function<DiagnosticContext, T> work) {
        var diagnostics = new DiagnosticContext();
        try {
            diagnostics.add("method", method);
            diagnostics.add(key, value);
            return work.apply(diagnostics);
        } catch (RuntimeException | Error e) {
            diagnostics.fail(e);
            throw e;
        } finally {
            logger.log(diagnostics);
        }
    }

    /** Logs a failed line for a request the SDK rejects before calling any handler. */
    void recordFailure(String method, String key, String value, RuntimeException failure) {
        var diagnostics = new DiagnosticContext();
        diagnostics.add("method", method);
        diagnostics.add(key, value);
        diagnostics.fail(failure);
        logger.log(diagnostics);
    }
}
