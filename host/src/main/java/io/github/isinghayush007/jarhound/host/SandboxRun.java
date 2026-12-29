package io.github.isinghayush007.jarhound.host;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/** Handles one program's protocol: starting it, its calls, its limits and its done line. */
final class SandboxRun {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final int OUTPUT_LIMIT = 20_000;
    private static final int MAX_HANDLERS = 8;
    private static final Pattern RUNNER_NOTE =
            Pattern.compile("\n\\[output truncated: \\d+ more characters\\]$");

    private final OutputStream stdin;
    private final SandboxSession.Handler handler;
    private final Signatures.Result signatures;
    private final long startNanos;
    private final long programLimitMs;
    private final long totalLimitMs;
    private final int callLimit;
    private final Object lock = new Object();
    private final ReentrantLock writeLock = new ReentrantLock();
    private final ExecutorService handlers =
            Executors.newFixedThreadPool(MAX_HANDLERS, Thread.ofVirtual().factory());
    private SandboxSession.Status status;
    private String reason = "";
    private String output = "";
    private int calls;
    private int nextCallId = 1;
    private int activeHandlers;
    private long activeSince;
    private long activeTotal;
    private long programStart = -1;
    private boolean eof;
    private boolean received;

    SandboxRun(
            OutputStream stdin,
            SandboxSession.Handler handler,
            Signatures.Result signatures,
            long startNanos,
            long programLimitMs,
            long totalLimitMs,
            int callLimit) {
        this.stdin = stdin;
        this.handler = handler;
        this.signatures = signatures;
        this.startNanos = startNanos;
        this.programLimitMs = programLimitMs;
        this.totalLimitMs = totalLimitMs;
        this.callLimit = callLimit;
    }

    // Sends the run line and starts the program's clock.
    void start(String code, Map<String, List<String>> runnerTools) {
        programStart = System.nanoTime();
        ObjectNode message = JSON.createObjectNode();
        message.put("type", "run");
        message.put("code", code == null ? "" : code);
        message.set("tools", JSON.valueToTree(runnerTools));
        writeLine(JSON.writeValueAsString(message));
    }

    // Waits for done or a limit while the program runs; returns whether the program sent done.
    boolean awaitEnd() {
        while (true) {
            synchronized (lock) {
                if (status != null || eof) {
                    return status == SandboxSession.Status.FINISHED || status == SandboxSession.Status.FAILED;
                }
                String limit = limitReason(System.nanoTime());
                if (limit != null) {
                    stop(SandboxSession.Status.STOPPED, limit);
                    return false;
                }
            }
            try {
                Thread.sleep(50);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                synchronized (lock) {
                    if (status == null) {
                        stop(SandboxSession.Status.STOPPED, "interrupted");
                    }
                    return status == SandboxSession.Status.FINISHED || status == SandboxSession.Status.FAILED;
                }
            }
        }
    }

    SandboxSession.Status status() {
        synchronized (lock) {
            return status;
        }
    }

    boolean receivedAnyLine() {
        synchronized (lock) {
            return received;
        }
    }

    // Records a failure after the process ended without sending done.
    void fail(String failure) {
        synchronized (lock) {
            if (status == null) {
                stop(SandboxSession.Status.FAILED, failure);
            }
        }
    }

    // Stops the handler pool and interrupts handlers left after the program ended.
    void close() {
        handlers.shutdownNow();
        try {
            handlers.awaitTermination(1_000, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    SandboxSession.Result result(long start) {
        synchronized (lock) {
            return new SandboxSession.Result(
                    output,
                    status,
                    reason,
                    calls,
                    (System.nanoTime() - start) / 1_000_000L);
        }
    }

    private void stop(SandboxSession.Status newStatus, String newReason) {
        status = newStatus;
        reason = newReason;
        lock.notifyAll();
    }

    // Reads protocol lines in bounded chunks and marks EOF so awaitEnd can decide the failure.
    void readLoop(BoundedLineReader reader) {
        try {
            while (true) {
                BoundedLineReader.Line line;
                try {
                    line = reader.readLine();
                } catch (IOException e) {
                    break;
                }
                if (line == null) {
                    break;
                }
                if (line.oversized()) {
                    continue;
                }
                synchronized (lock) {
                    if (status != null) {
                        return;
                    }
                    received = true;
                }
                handleLine(line.bytes());
                synchronized (lock) {
                    if (status != null) {
                        return;
                    }
                }
            }
        } finally {
            synchronized (lock) {
                if (status == null) {
                    eof = true;
                }
                lock.notifyAll();
            }
        }
    }

    private void handleLine(byte[] bytes) {
        JsonNode node;
        try {
            node = JSON.readTree(bytes);
        } catch (RuntimeException e) {
            return;
        }
        if (node == null || !node.isObject()) {
            return;
        }
        JsonNode type = node.get("type");
        if (type == null || !type.isString()) {
            return;
        }
        if ("call".equals(type.stringValue())) {
            handleCall(node);
        } else if ("done".equals(type.stringValue())) {
            handleDone(node);
        }
    }

    // Accepts only well-formed calls with the next expected id, counts them, and runs the handler off-thread.
    private void handleCall(JsonNode node) {
        JsonNode id = node.get("id");
        JsonNode server = node.get("server");
        JsonNode tool = node.get("tool");
        JsonNode args = node.get("arguments");
        if (id == null
                || !id.isIntegralNumber()
                || !id.canConvertToInt()
                || server == null
                || !server.isString()
                || tool == null
                || !tool.isString()
                || args == null
                || !args.isObject()) {
            return;
        }
        Map<String, Object> arguments;
        try {
            arguments = JSON.treeToValue(args, new TypeReference<Map<String, Object>>() {});
        } catch (RuntimeException e) {
            return;
        }
        int callId = id.intValue();
        synchronized (lock) {
            if (status != null || callId != nextCallId) {
                return;
            }
            nextCallId++;
            if (calls >= callLimit) {
                stop(SandboxSession.Status.STOPPED, "call limit of " + callLimit);
                return;
            }
            calls++;
            if (activeHandlers == 0) {
                activeSince = System.nanoTime();
            }
            activeHandlers++;
        }
        Signatures.Function function = signatures.original(server.stringValue(), tool.stringValue());
        String serverName;
        String toolName;
        if (function == null) {
            serverName = server.stringValue();
            toolName = tool.stringValue();
        } else {
            serverName = function.server();
            toolName = function.tool() == null ? tool.stringValue() : function.tool().name();
        }
        try {
            handlers.submit(() -> answerCall(callId, serverName, toolName, arguments));
        } catch (RejectedExecutionException e) {
            finishHandler();
        }
    }

    // Accepts the first valid done line and records its output and Python error, if any.
    private void handleDone(JsonNode node) {
        JsonNode outputNode = node.get("output");
        JsonNode errorNode = node.get("error");
        if (outputNode == null || !outputNode.isString()) {
            return;
        }
        SandboxSession.Status nextStatus;
        String nextReason;
        if (errorNode == null || errorNode.isNull()) {
            nextStatus = SandboxSession.Status.FINISHED;
            nextReason = "";
        } else if (errorNode.isObject()) {
            nextStatus = SandboxSession.Status.FAILED;
            nextReason = pythonError(errorNode);
        } else {
            return;
        }
        synchronized (lock) {
            if (status != null) {
                return;
            }
            stop(nextStatus, nextReason);
            output = limitOutput(outputNode.stringValue());
        }
    }

    // Calls the handler, turns failures into Python ToolError answers, checks the line limit, then replies.
    private void answerCall(int id, String server, String tool, Map<String, Object> arguments) {
        try {
            String line;
            try {
                ObjectNode message = JSON.createObjectNode();
                message.put("type", "result");
                message.put("id", id);
                Object value = handler.call(server, tool, arguments);
                if (value == null) {
                    message.putNull("value");
                } else {
                    message.set("value", JSON.valueToTree(value));
                }
                line = JSON.writeValueAsString(message);
            } catch (Throwable failure) {
                line = errorLine(id, simpleMessage(failure));
                if (failure instanceof VirtualMachineError fatal) {
                    writeLine(line);
                    throw fatal;
                }
            }
            if (line.length() >= BoundedLineReader.MAX_LINE_BYTES
                    || (line.length() >= BoundedLineReader.MAX_LINE_BYTES / 3
                            && line.getBytes(StandardCharsets.UTF_8).length
                                    >= BoundedLineReader.MAX_LINE_BYTES)) {
                line = errorLine(id, "tool result is too large");
            }
            writeLine(line);
        } finally {
            finishHandler();
        }
    }

    private void finishHandler() {
        synchronized (lock) {
            activeHandlers--;
            if (activeHandlers == 0) {
                activeTotal += System.nanoTime() - activeSince;
                lock.notifyAll();
            }
        }
    }

    private String errorLine(int id, String message) {
        ObjectNode answer = JSON.createObjectNode();
        answer.put("type", "error");
        answer.put("id", id);
        answer.put("message", message == null ? "" : message);
        return JSON.writeValueAsString(answer);
    }

    private void writeLine(String line) {
        byte[] bytes = (line + "\n").getBytes(StandardCharsets.UTF_8);
        writeLock.lock();
        try {
            try {
                stdin.write(bytes);
                stdin.flush();
            } catch (IOException ignored) {
                // The process ended; the reader's EOF decides the outcome.
            }
        } finally {
            writeLock.unlock();
        }
    }

    // Returns the limit reached, if any; time inside our handlers does not count for the program clock.
    private String limitReason(long now) {
        if (programStart >= 0) {
            long handlerNanos = activeTotal;
            if (activeHandlers > 0) {
                handlerNanos += now - activeSince;
            }
            if (now - programStart - handlerNanos >= programLimitMs * 1_000_000L) {
                return "program time limit of " + programLimitMs + " ms";
            }
        }
        if (now - startNanos >= totalLimitMs * 1_000_000L) {
            return "total time limit of " + totalLimitMs + " ms";
        }
        return null;
    }

    private static String pythonError(JsonNode error) {
        String type = clean(error.get("type"));
        String message = clean(error.get("message"));
        if (type.length() > 80) {
            type = type.substring(0, 77) + "...";
        }
        if (message.length() > 200) {
            message = message.substring(0, 197) + "...";
        }
        if (type.isEmpty()) {
            type = "Error";
        }
        if (message.isEmpty()) {
            message = type;
        }
        JsonNode line = error.get("line");
        boolean hasLine = line != null && line.isIntegralNumber() && line.canConvertToInt();
        if (hasLine) {
            return type + ": " + message + " (line " + line.intValue() + ")";
        }
        return type + ": " + message;
    }

    private static String clean(JsonNode node) {
        if (node == null || !node.isString()) {
            return "";
        }
        return node.stringValue().replaceAll("[\\p{C}\\p{Z}\\s]+", " ").strip();
    }

    // Keeps the runner's own truncation note intact, and caps forged output at the runner's 20,000 characters.
    private static String limitOutput(String output) {
        int length = output.codePointCount(0, output.length());
        Matcher note = RUNNER_NOTE.matcher(output);
        if (length <= OUTPUT_LIMIT
                || (length <= OUTPUT_LIMIT + 60
                        && note.find()
                        && output.codePointCount(0, note.start()) <= OUTPUT_LIMIT)) {
            return output;
        }
        int end = output.offsetByCodePoints(0, OUTPUT_LIMIT);
        int missing = output.codePointCount(end, output.length());
        return output.substring(0, end) + "\n[output truncated: " + missing + " more characters]";
    }

    private static String simpleMessage(Throwable failure) {
        String message = failure.getMessage();
        if (message == null || message.isBlank()) {
            return failure.getClass().getSimpleName();
        }
        return message;
    }
}
