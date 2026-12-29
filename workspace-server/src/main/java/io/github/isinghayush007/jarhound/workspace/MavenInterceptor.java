package io.github.isinghayush007.jarhound.workspace;

import io.github.isinghayush007.jarhound.workspace.MavenCommand.MavenResult;
import io.github.isinghayush007.jarhound.common.diagnostics.DiagnosticContext;
import io.github.isinghayush007.jarhound.common.diagnostics.DownstreamCall;

/** Records every Maven run as a downstream call named {@code maven} in the request's diagnostics. */
final class MavenInterceptor {

    static final String DOWNSTREAM_NAME = "maven";

    private MavenInterceptor() {
    }

    /** Returns a command that records its run and failure message as a downstream call. */
    static MavenCommand wrap(MavenCommand command, DiagnosticContext diagnostics) {
        return (arguments, directory) -> {
            try (DownstreamCall call = diagnostics.downstreamCall(DOWNSTREAM_NAME)) {
                try {
                    MavenResult result = command.run(arguments, directory);
                    if (result.failed()) {
                        call.fail(result.error());
                    }
                    return result;
                } catch (RuntimeException e) {
                    call.fail(e);
                    throw e;
                }
            }
        };
    }
}
