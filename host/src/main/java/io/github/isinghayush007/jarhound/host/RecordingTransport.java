package io.github.isinghayush007.jarhound.host;

import io.github.isinghayush007.jarhound.common.diagnostics.DiagnosticContext;
import io.github.isinghayush007.jarhound.common.diagnostics.DownstreamCall;
import io.modelcontextprotocol.common.McpTransportContext;
import io.modelcontextprotocol.modern.JsonRpc;
import io.modelcontextprotocol.modern.client.transport.McpClientTransport;
import io.modelcontextprotocol.modern.client.transport.McpTransportRequest;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import reactor.core.publisher.Flux;

/**
 * Wraps a client transport and records each round of an MCP call as its own DownstreamCall.
 * Reactor types are here only because the SDK transport interface uses them.
 */
final class RecordingTransport implements McpClientTransport {

    static final String DOWNSTREAM_CALL_KEY = "jarhound.roundRecorder";

    /** Tracks the rounds of one SDK call and remembers the last one so a later failure can be recorded on it. */
    static final class RoundRecorder {
        private final DiagnosticContext diagnostics;
        private final String serverName;
        private final AtomicReference<DownstreamCall> last = new AtomicReference<>();
        private final AtomicInteger rounds = new AtomicInteger();

        RoundRecorder(DiagnosticContext diagnostics, String serverName) {
            this.diagnostics = diagnostics;
            this.serverName = serverName;
        }

        private DownstreamCall start() {
            DownstreamCall call = diagnostics.downstreamCall(serverName);
            last.set(call);
            return call;
        }

        /** Records one exchange; more than one means the call went through an input round. */
        void round() {
            rounds.incrementAndGet();
        }

        int rounds() {
            return rounds.get();
        }

        void failLast(Throwable failure) {
            callForFailure().fail(failure);
        }

        void failLast(String message) {
            callForFailure().fail(message);
        }

        private DownstreamCall callForFailure() {
            DownstreamCall call = last.get();
            if (call != null) {
                return call;
            }
            DownstreamCall created = start();
            created.close();
            return created;
        }
    }

    private final McpClientTransport delegate;
    private final ThreadLocal<RoundRecorder> current = new ThreadLocal<>();

    RecordingTransport(McpClientTransport delegate) {
        this.delegate = delegate;
    }

    /** Supplies the current thread's recorder to the SDK so it reaches exchange() through Reactor's context. */
    McpTransportContext transportContext() {
        RoundRecorder recorder = current.get();
        return recorder == null
                ? McpTransportContext.EMPTY
                : McpTransportContext.create(Map.of(DOWNSTREAM_CALL_KEY, recorder));
    }

    /** Runs one SDK call with the recorder that belongs to this thread's call. */
    <T> T withRecorder(RoundRecorder recorder, Supplier<T> work) {
        RoundRecorder previous = current.get();
        current.set(recorder);
        try {
            return work.get();
        } finally {
            if (previous == null) {
                current.remove();
            } else {
                current.set(previous);
            }
        }
    }

    @Override
    public Flux<JsonRpc.JSONRPCMessage> exchange(McpTransportRequest request) {
        return Flux.deferContextual(context -> {
            McpTransportContext transportContext =
                    context.getOrDefault(McpTransportContext.KEY, McpTransportContext.EMPTY);
            Object value = transportContext.get(DOWNSTREAM_CALL_KEY);
            if (!(value instanceof RoundRecorder recorder)) {
                return delegate.exchange(request);
            }
            recorder.round();
            DownstreamCall call = recorder.start();
            Flux<JsonRpc.JSONRPCMessage> messages;
            try {
                messages = delegate.exchange(request);
            } catch (RuntimeException e) {
                call.fail(e);
                call.close();
                return Flux.error(e);
            }
            return messages
                    .doOnNext(message -> failOnError(call, message))
                    .doOnError(call::fail)
                    .doFinally(signal -> call.close());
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
