package io.github.isinghayush007.jarhound.rawclient;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Newline-delimited JSON-RPC over a server process's stdin and stdout.
 *
 * <p>One reader thread matches responses to waiting requests by {@code id}. Server
 * notifications carry no {@code id} and never match a request.
 */
public final class StdioConnection implements RequestSender, AutoCloseable {

    public static final Duration DEFAULT_TIMEOUT = Duration.ofMillis(20_000);
    private static final Duration SHUTDOWN_GRACE = Duration.ofMillis(2_000);
    private static final Duration TERMINATE_GRACE = Duration.ofMillis(500);
    private static final Duration EXIT_CODE_WAIT = Duration.ofMillis(200);
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final Process process;
    private final BufferedWriter writer;
    private final Thread reader;
    private final Duration timeout;
    private final PrintStream trace;
    private final Map<String, Pending> pending = new ConcurrentHashMap<>();
    private final AtomicReference<String> ended = new AtomicReference<>();
    private final Object writeLock = new Object();
    private volatile Consumer<JsonNode> notificationListener;

    private record Pending(String method, String displayId, CompletableFuture<JsonNode> response) {
    }

    private StdioConnection(Process process, Duration timeout, PrintStream trace) {
        this.process = process;
        this.timeout = Objects.requireNonNull(timeout, "timeout");
        this.trace = trace;
        this.writer = new BufferedWriter(
                new OutputStreamWriter(process.getOutputStream(), StandardCharsets.UTF_8));
        reader = new Thread(this::readLoop, "mcp-stdout-reader");
        reader.setDaemon(true);
        reader.start();
    }

    /**
     * Starts the server. Its stderr is passed through to ours; raw messages are written
     * to {@code trace} when it is not null.
     */
    public static StdioConnection start(List<String> command, Duration timeout, PrintStream trace)
            throws IOException {
        ProcessBuilder builder = new ProcessBuilder(command);
        builder.redirectError(ProcessBuilder.Redirect.INHERIT);
        return new StdioConnection(builder.start(), timeout, trace);
    }

    /** Receives server notifications (messages with a method and no id), such as subscription notices. */
    public void onNotification(Consumer<JsonNode> listener) {
        this.notificationListener = listener;
    }

    /**
     * Matches one request to its answer by id and waits at most the configured timeout. A write
     * failure on a server that already exited waits briefly for the reader's end reason, so
     * invalid server output is reported instead of the broken pipe.
     */
    @Override
    public JsonNode send(JsonNode request) {
        JsonNode id = request.get("id");
        String key = idKey(id);
        String method = request.path("method").asString("");
        Pending entry = writeRequest(request, key, method);
        try {
            return entry.response().get(timeout.toMillis(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            pending.remove(key, entry);
            throw new McpException("Request " + method + " (id " + entry.displayId() + ") timed out after "
                    + timeout.toMillis() + " ms");
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof McpException mcp) {
                throw mcp;
            }
            throw new McpException("Request " + method + " failed: " + cause.getMessage(), cause);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            pending.remove(key, entry);
            throw new McpException("Interrupted while waiting for " + method);
        }
    }

    /** Sends a request that may stay open until the server ends, without applying the request timeout. */
    @Override
    public CompletableFuture<JsonNode> sendAsync(JsonNode request) {
        JsonNode id = request.get("id");
        Pending entry = writeRequest(request, idKey(id), request.path("method").asString(""));
        return entry.response();
    }

    // Checks the id and the connection, registers the waiting answer and writes one request line.
    private Pending writeRequest(JsonNode request, String key, String method) {
        JsonNode id = request.get("id");
        if (key == null) {
            throw new McpException("Request has no string or integer id");
        }
        String end = ended.get();
        if (end != null) {
            throw new McpException(end + "; " + method + " was not sent");
        }

        String line;
        try {
            line = JSON.writeValueAsString(request);
        } catch (RuntimeException e) {
            throw new McpException("Could not serialize " + method + ": " + e.getMessage(), e);
        }

        Pending entry = new Pending(method, id.toString(), new CompletableFuture<>());
        if (pending.putIfAbsent(key, entry) != null) {
            throw new McpException("Request id " + id + " is already in use");
        }
        end = ended.get();
        if (end != null) {
            pending.remove(key, entry);
            throw new McpException(end + "; " + method + " was not sent");
        }

        // ponytail: a write to a server that stopped reading can block once the pipe buffer fills;
        // the timeout covers only the wait for the answer. Move the write to a virtual thread if needed.
        try {
            synchronized (writeLock) {
                writer.write(line);
                writer.write('\n');
                writer.flush();
            }
        } catch (IOException e) {
            pending.remove(key, entry);
            if (ended.get() == null) {
                joinReader();
            }
            String reason = ended.get();
            if (reason != null) {
                throw new McpException(
                        reason + "; request " + method + " (id " + entry.displayId() + ") failed");
            }
            throw new McpException("Could not write " + method + " to the server: " + e.getMessage(), e);
        }
        trace("sent", line);
        return entry;
    }

    // Drains server output until the pipe closes, then ends the connection with why it ended.
    // The server's exit alone does not end it, so an answer written just before the exit is still delivered.
    private void readLoop() {
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                trace("received", line);
                handle(line);
            }
        } catch (IOException e) {
            // The pipe is gone; treated as the server ending below.
        } finally {
            endServer(endReason());
        }
    }

    // Waits a short while for the stdout reader to finish, so its end reason is known.
    private void joinReader() {
        try {
            reader.join(EXIT_CODE_WAIT.toMillis());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    // Reports the exit code when the process ends within a short wait, otherwise that its output closed.
    private String endReason() {
        try {
            if (process.waitFor(EXIT_CODE_WAIT.toMillis(), TimeUnit.MILLISECONDS)) {
                return "Server ended with exit code " + process.exitValue();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        return "Server closed its output";
    }

    // Routes one server line to the request waiting on its id. Notifications have a method and no
    // id, and unknown or late ids are dropped; a line that is not JSON ends the connection.
    private void handle(String line) {
        JsonNode message;
        try {
            message = JSON.readTree(line);
        } catch (RuntimeException e) {
            endServer("Server sent invalid JSON: " + e.getMessage());
            return;
        }
        if (message == null || !message.isObject()) {
            endServer("Server sent a message that is not a JSON object");
            return;
        }
        if (message.has("method")) {
            // Notifications carry a method and no id, and servers never send requests in
            // this protocol version. Neither can answer a pending request.
            Consumer<JsonNode> listener = notificationListener;
            if (listener != null) {
                listener.accept(message);
            }
            return;
        }

        String key = idKey(message.get("id"));
        Pending entry = key == null ? null : pending.remove(key);
        if (entry == null) {
            // Unknown id, or an answer that arrived after its request timed out.
            return;
        }
        if (message.has("error")) {
            JsonNode error = message.get("error");
            String code = error.path("code").asString("?");
            String text = error.path("message").asString("");
            entry.response().completeExceptionally(new McpException("JSON-RPC error " + code + ": " + text));
        } else if (message.has("result")) {
            entry.response().complete(message.get("result"));
        } else {
            entry.response().completeExceptionally(
                    new McpException("Server answer (id " + entry.displayId() + ") has neither result nor error"));
        }
    }

    // Records why the connection ended and fails every still-open request once. Only the first
    // reason counts, so a later close or end keeps the original one.
    private void endServer(String reason) {
        if (!ended.compareAndSet(null, reason)) {
            return;
        }
        pending.forEach((key, entry) -> {
            if (pending.remove(key, entry)) {
                entry.response().completeExceptionally(new McpException(
                        reason + "; request " + entry.method() + " (id " + entry.displayId() + ") failed"));
            }
        });
    }

    // Normalizes a JSON-RPC id for the pending map, keeping integer and string ids distinct.
    private static String idKey(JsonNode id) {
        if (id == null) {
            return null;
        }
        if (id.isIntegralNumber()) {
            return "n:" + id.longValue();
        }
        if (id.isTextual()) {
            return "s:" + id.asString();
        }
        return null;
    }

    private void trace(String direction, String line) {
        if (trace != null) {
            trace.println(direction + ": " + line);
            trace.flush();
        }
    }

    /**
     * Closes the server's stdin and waits briefly for it to exit; a server that ignores that
     * is terminated, then killed.
     */
    @Override
    public void close() {
        endServer("Client closed the connection");
        synchronized (writeLock) {
            try {
                writer.close();
            } catch (IOException ignored) {
                // Already broken or closed.
            }
        }
        try {
            if (!process.waitFor(SHUTDOWN_GRACE.toMillis(), TimeUnit.MILLISECONDS)) {
                process.destroy();
                if (!process.waitFor(TERMINATE_GRACE.toMillis(), TimeUnit.MILLISECONDS)) {
                    process.destroyForcibly();
                    process.waitFor(TERMINATE_GRACE.toMillis(), TimeUnit.MILLISECONDS);
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            process.destroyForcibly();
        }
    }
}
