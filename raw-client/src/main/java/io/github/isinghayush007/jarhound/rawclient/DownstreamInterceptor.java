package io.github.isinghayush007.jarhound.rawclient;

import io.github.isinghayush007.jarhound.common.diagnostics.DiagnosticContext;
import io.github.isinghayush007.jarhound.common.diagnostics.DownstreamCall;
import java.util.Objects;

/** Records every outgoing MCP request as a downstream call in the run's diagnostics. */
public final class DownstreamInterceptor {

    static final String DOWNSTREAM_NAME = "mcp";

    private DownstreamInterceptor() {
    }

    public static RequestSender wrap(RequestSender sender, DiagnosticContext diagnostics) {
        Objects.requireNonNull(sender, "sender");
        Objects.requireNonNull(diagnostics, "diagnostics");
        return request -> {
            try (DownstreamCall call = diagnostics.downstreamCall(DOWNSTREAM_NAME)) {
                try {
                    return sender.send(request);
                } catch (RuntimeException e) {
                    call.fail(e);
                    throw e;
                }
            }
        };
    }
}
