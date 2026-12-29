package io.github.isinghayush007.jarhound.rawclient;

import io.github.isinghayush007.jarhound.common.diagnostics.DiagnosticContext;
import io.github.isinghayush007.jarhound.common.diagnostics.DownstreamCall;
import java.util.Objects;
import tools.jackson.databind.JsonNode;

/** Records every outgoing MCP request as a downstream call in the run's diagnostics. */
public final class DownstreamInterceptor {

    static final String DOWNSTREAM_NAME = "mcp";

    private DownstreamInterceptor() {
    }

    /**
     * Wraps a sender so each request is recorded as one downstream call in the run's diagnostics;
     * a thrown error or a tool result with isError=true fails that call.
     */
    public static RequestSender wrap(RequestSender sender, DiagnosticContext diagnostics) {
        Objects.requireNonNull(sender, "sender");
        Objects.requireNonNull(diagnostics, "diagnostics");
        return request -> {
            try (DownstreamCall call = diagnostics.downstreamCall(DOWNSTREAM_NAME)) {
                try {
                    JsonNode result = sender.send(request);
                    if (result != null && result.path("isError").asBoolean(false)) {
                        call.fail("Tool error");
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
