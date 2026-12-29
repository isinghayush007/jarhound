package io.github.isinghayush007.jarhound.host;

import io.github.isinghayush007.jarhound.common.diagnostics.DownstreamCall;
import io.modelcontextprotocol.common.McpTransportContext;
import io.modelcontextprotocol.modern.JsonRpc;
import io.modelcontextprotocol.modern.client.transport.McpClientTransport;
import io.modelcontextprotocol.modern.client.transport.McpTransportRequest;
import java.util.Map;
import java.util.function.Supplier;
import reactor.core.publisher.Flux;

/**
 * Wraps a client transport and records each MCP exchange on the DownstreamCall passed through the
 * SDK's transport context. Reactor types are here only because the SDK transport interface uses them.
 */
final class RecordingTransport implements McpClientTransport {

    static final String DOWNSTREAM_CALL_KEY = "jarhound.downstreamCall";

    private final McpClientTransport delegate;
    private final ThreadLocal<DownstreamCall> currentCall = new ThreadLocal<>();

    RecordingTransport(McpClientTransport delegate) {
        this.delegate = delegate;
    }

    /** Supplies the current thread's call to the SDK so it reaches exchange() through Reactor's context. */
    McpTransportContext transportContext() {
        DownstreamCall call = currentCall.get();
        return call == null
                ? McpTransportContext.EMPTY
                : McpTransportContext.create(Map.of(DOWNSTREAM_CALL_KEY, call));
    }

    /** Runs one SDK call with the tracker that belongs to this thread's call. */
    <T> T withCall(DownstreamCall call, Supplier<T> work) {
        DownstreamCall previous = currentCall.get();
        currentCall.set(call);
        try {
            return work.get();
        } finally {
            if (previous == null) {
                currentCall.remove();
            } else {
                currentCall.set(previous);
            }
        }
    }

    @Override
    public Flux<JsonRpc.JSONRPCMessage> exchange(McpTransportRequest request) {
        return Flux.deferContextual(context -> {
            McpTransportContext transportContext =
                    context.getOrDefault(McpTransportContext.KEY, McpTransportContext.EMPTY);
            Object value = transportContext.get(DOWNSTREAM_CALL_KEY);
            if (!(value instanceof DownstreamCall call)) {
                return delegate.exchange(request);
            }
            Flux<JsonRpc.JSONRPCMessage> messages;
            try {
                messages = delegate.exchange(request);
            } catch (RuntimeException e) {
                call.fail(e);
                return Flux.error(e);
            }
            return messages.doOnNext(message -> failOnError(call, message)).doOnError(call::fail);
        });
    }

    @Override
    public boolean mirrorsToolParams() {
        return delegate.mirrorsToolParams();
    }

    private static void failOnError(DownstreamCall call, JsonRpc.JSONRPCMessage message) {
        if (message instanceof JsonRpc.JSONRPCResponse response && response.error() != null) {
            JsonRpc.JSONRPCResponse.JSONRPCError error = response.error();
            String code = error.code() == null ? "" : " " + error.code();
            call.fail("JSON-RPC error" + code);
        }
    }
}
