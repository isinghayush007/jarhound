package io.github.isinghayush007.jarhound.host;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * Runs one untrusted Python program in the locked sandbox container over JSON lines on stdin and
 * stdout, answering its tool calls through a handler.
 */
final class SandboxSession {

    static final long DEFAULT_PROGRAM_LIMIT_MS = 60_000;
    static final long DEFAULT_TOTAL_LIMIT_MS = 180_000;
    static final int DEFAULT_CALL_LIMIT = 300;
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final int MAX_LINE_BYTES = 4 * 1024 * 1024;
    private static final int OUTPUT_LIMIT = 20_000;
    private static final int MAX_HANDLERS = 8;
    private static final long CLEANUP_WAIT_MS = 2_000;

    @FunctionalInterface
    interface Handler {
        Object call(String server, String tool, Map<String, Object> arguments) throws Exception;
    }

    enum Status {
        FINISHED, FAILED, STOPPED
    }

    record Result(String output, Status status, String reason, int calls, long elapsedMs) {
    }

    private final long programLimitMs;
    private final long totalLimitMs;
    private final int callLimit;

    SandboxSession() {
        this(DEFAULT_PROGRAM_LIMIT_MS, DEFAULT_TOTAL_LIMIT_MS, DEFAULT_CALL_LIMIT);
    }

    SandboxSession(long programLimitMs, long totalLimitMs, int callLimit) {
        this.programLimitMs = programLimitMs;
        this.totalLimitMs = totalLimitMs;
        this.callLimit = callLimit;
    }

    // Starts the container, runs the protocol loop and always removes every process, stream and thread.
    Result run(String code, List<Signatures.Function> functions, Handler handler) {
        long totalStart = System.nanoTime();
        Signatures.Result signatures = Signatures.of(functions == null ? List.of() : functions);
        String name = "jarhound-sandbox-" + ProcessHandle.current().pid() + "-" + UUID.randomUUID();
        Thread hook = new Thread(() -> docker("rm", "-f", name), "sandbox-shutdown");
        Runtime.getRuntime().addShutdownHook(hook);
        Process process = null;
        Run run = null;
        Thread pump = null;
        Thread reader = null;
        AtomicReference<String> stderr = new AtomicReference<>("");
        try {
            try { process = new ProcessBuilder("/bin/sh", findRunScript().toString(), name).start(); }
            catch (IOException e) { throw new IllegalStateException("Could not start Docker sandbox: " + simpleMessage(e), e); }
            Process p = process;
            pump = Thread.ofVirtual().name("sandbox-stderr-" + name).start(() -> stderr.set(drain(p.getErrorStream())));
            run = new Run(name, p, handler, signatures, totalStart);
            Run r = run;
            BoundedLineReader stdout = new BoundedLineReader(p.getInputStream());
            reader = Thread.ofVirtual().name("sandbox-protocol-" + name).start(() -> r.readLoop(stdout));
            run.programStart = System.nanoTime();
            run.writeLine(runLine(code, signatures.runnerTools()));
            waitForEnd(run, process, pump, stderr);
        } finally {
            cleanup(run, process, reader, pump, name, hook);
        }
        return run.result(totalStart);
    }

    // Waits until the program sends done, hits a limit, or ends without done, checking limits while it sleeps.
    private void waitForEnd(Run run, Process process, Thread pump, AtomicReference<String> stderr) {
        boolean noDone;
        synchronized (run.lock) {
            while (run.status == null && !run.eof) {
                String reason = run.limitReason(System.nanoTime());
                if (reason != null) {
                    run.stop(Status.STOPPED, reason);
                    break;
                }
                try { run.lock.wait(50); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); run.stop(Status.STOPPED, "interrupted"); break; }
            }
            noDone = run.status == null;
        }
        if (!noDone) return;
        endProcess(process, run.name, false);
        join(pump, 500);
        String text = stderr.get();
        synchronized (run.lock) {
            if (!run.received && !text.isBlank()) {
                throw new IllegalStateException("Could not start sandbox container with Docker: " + text);
            }
            int code = process.isAlive() ? -1 : process.exitValue();
            run.stop(Status.FAILED, "program exited with code " + code + " without sending done");
        }
    }

    // Waits for the process to end by itself (unless stopNow), otherwise removes the container and kills it.
    private static void endProcess(Process process, String containerName, boolean stopNow) {
        if (process == null) return;
        try { process.getOutputStream().close(); } catch (IOException ignored) { /* already closed */ }
        if (process.isAlive() && (stopNow || !waitFor(process, CLEANUP_WAIT_MS))) {
            docker("rm", "-f", containerName);
            process.destroyForcibly();
            waitFor(process, CLEANUP_WAIT_MS);
        }
    }

    // Ends the container process, joins its threads, stops handlers and removes the shutdown hook.
    private static void cleanup(Run run, Process process, Thread reader, Thread pump, String name, Thread hook) {
        endProcess(process, name, run != null && run.status == Status.STOPPED);
        if (process != null) {
            try { process.getInputStream().close(); process.getErrorStream().close(); } catch (IOException ignored) { /* already closed */ }
        }
        join(reader, 1_000);
        join(pump, 1_000);
        if (run != null) {
            run.handlers.shutdownNow();
            try { run.handlers.awaitTermination(1_000, TimeUnit.MILLISECONDS); }
            catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        }
        try { Runtime.getRuntime().removeShutdownHook(hook); } catch (IllegalStateException ignored) { /* shutting down */ }
    }

    private static String pythonError(JsonNode error) {
        String type = clean(error.get("type")), message = clean(error.get("message"));
        if (type.length() > 80) type = type.substring(0, 77) + "...";
        if (message.length() > 200) message = message.substring(0, 197) + "...";
        if (type.isEmpty()) type = "Error";
        if (message.isEmpty()) message = type;
        JsonNode line = error.get("line");
        return type + ": " + message + (line != null && line.isIntegralNumber() && line.canConvertToInt()
                ? " (line " + line.intValue() + ")" : "");
    }

    private static String clean(JsonNode node) {
        return node != null && node.isString()
                ? node.stringValue().replaceAll("[\\p{C}\\p{Z}\\s]+", " ").strip()
                : "";
    }

    // Keeps the runner's own truncation note intact, and caps forged output at the runner's 20,000 characters.
    private static String limitOutput(String output) {
        int note = output.lastIndexOf("\n[output truncated: ");
        if (output.codePointCount(0, output.length()) <= OUTPUT_LIMIT
                || (note >= 0 && output.endsWith(" more characters]")
                        && output.codePointCount(0, note) <= OUTPUT_LIMIT)) {
            return output;
        }
        int end = output.offsetByCodePoints(0, OUTPUT_LIMIT);
        return output.substring(0, end) + "\n[output truncated: "
                + output.codePointCount(end, output.length()) + " more characters]";
    }

    // Reads the first 2,000 bytes of stderr and drains the rest so Docker never blocks on a full pipe.
    private static String drain(InputStream input) {
        try {
            byte[] head = input.readNBytes(2000);
            String text = new String(head, StandardCharsets.UTF_8).replaceAll("[\\p{C}\\p{Z}\\s]+", " ").strip();
            input.transferTo(OutputStream.nullOutputStream());
            return text;
        } catch (IOException e) {
            return "";
        }
    }

    private static String runLine(String code, Map<String, List<String>> runnerTools) {
        return JSON.writeValueAsString(JSON.createObjectNode().put("type", "run").put("code", code == null ? "" : code)
                .set("tools", JSON.valueToTree(runnerTools)));
    }

    // Finds sandbox/run.sh in the working folder or up from where the classes or jar live.
    private static Path findRunScript() {
        Path direct = Path.of("sandbox", "run.sh");
        if (Files.isRegularFile(direct)) return direct.toAbsolutePath().normalize();
        try {
            Path location = Path.of(SandboxSession.class.getProtectionDomain().getCodeSource().getLocation().toURI());
            for (Path dir = location; dir != null; dir = dir.getParent()) {
                Path candidate = dir.resolve("sandbox/run.sh");
                if (Files.isRegularFile(candidate)) return candidate.toAbsolutePath().normalize();
            }
        } catch (Exception ignored) {
            // Fall through to the clear error below.
        }
        throw new IllegalStateException("Could not find sandbox/run.sh; run JarHound from its repository");
    }

    private static void docker(String... args) {
        List<String> command = new ArrayList<>(List.of("docker"));
        command.addAll(List.of(args));
        try {
            Process process = new ProcessBuilder(command).redirectOutput(ProcessBuilder.Redirect.DISCARD)
                    .redirectError(ProcessBuilder.Redirect.DISCARD).start();
            process.getOutputStream().close();
            if (!process.waitFor(5, TimeUnit.SECONDS)) process.destroyForcibly();
        } catch (IOException ignored) {
            // Docker is missing or stopped; process cleanup still continues.
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static boolean waitFor(Process process, long millis) {
        try { return process.waitFor(millis, TimeUnit.MILLISECONDS); }
        catch (InterruptedException e) { Thread.currentThread().interrupt(); return false; }
    }

    private static void join(Thread thread, long millis) {
        try { if (thread != null) thread.join(millis); }
        catch (InterruptedException e) { Thread.currentThread().interrupt(); }
    }

    private static String simpleMessage(Throwable failure) {
        String message = failure.getMessage();
        return message == null || message.isBlank() ? failure.getClass().getSimpleName() : message;
    }

    private final class Run {
        final String name;
        final OutputStream stdin;
        final Handler handler;
        final Signatures.Result signatures;
        final long startNanos;
        final Object lock = new Object();
        final Object writeLock = new Object();
        final ExecutorService handlers =
                Executors.newFixedThreadPool(MAX_HANDLERS, Thread.ofVirtual().factory());
        volatile Status status;
        String reason = "", output = "";
        int calls, nextCallId = 1, activeHandlers;
        long activeSince, activeTotal, programStart = -1;
        boolean eof, received;

        Run(String name, Process process, Handler handler, Signatures.Result signatures, long startNanos) {
            this.name = name;
            this.stdin = process.getOutputStream();
            this.handler = handler;
            this.signatures = signatures;
            this.startNanos = startNanos;
        }

        void stop(Status newStatus, String newReason) {
            status = newStatus;
            reason = newReason;
            lock.notifyAll();
        }

        // Reads protocol lines in bounded chunks and marks EOF so the waiting thread can decide the failure.
        void readLoop(BoundedLineReader reader) {
            try {
                while (true) {
                    BoundedLineReader.Line line;
                    try { line = reader.readLine(); } catch (IOException e) { break; }
                    if (line == null) break;
                    if (line.oversized()) continue;
                    synchronized (lock) {
                        if (status != null) return;
                        received = true;
                    }
                    handleLine(line.bytes());
                    synchronized (lock) {
                        if (status != null) return;
                    }
                }
            } finally {
                synchronized (lock) {
                    if (status == null) eof = true;
                    lock.notifyAll();
                }
            }
        }

        private void handleLine(byte[] bytes) {
            JsonNode node;
            try { node = JSON.readTree(bytes); } catch (RuntimeException e) { return; }
            if (node == null || !node.isObject()) return;
            JsonNode type = node.get("type");
            if (type == null || !type.isString()) return;
            if ("call".equals(type.stringValue())) handleCall(node);
            else if ("done".equals(type.stringValue())) handleDone(node);
        }

        // Accepts only well-formed calls with the next expected id, counts them, and runs the handler off-thread.
        private void handleCall(JsonNode node) {
            JsonNode id = node.get("id"), server = node.get("server"), tool = node.get("tool"), args = node.get("arguments");
            if (id == null || !id.isIntegralNumber() || !id.canConvertToInt() || server == null || !server.isString()
                    || tool == null || !tool.isString() || args == null || !args.isObject()) return;
            Map<String, Object> arguments;
            try { arguments = JSON.treeToValue(args, new TypeReference<Map<String, Object>>() {}); }
            catch (RuntimeException e) { return; }
            int callId = id.intValue();
            synchronized (lock) {
                if (status != null || callId != nextCallId) return;
                nextCallId++;
                if (calls >= callLimit) {
                    stop(Status.STOPPED, "call limit of " + callLimit);
                    return;
                }
                calls++;
                if (activeHandlers++ == 0) activeSince = System.nanoTime();
            }
            Signatures.Function function = signatures.original(server.stringValue(), tool.stringValue());
            String serverName = function == null ? server.stringValue() : function.server();
            String toolName = function == null || function.tool() == null ? tool.stringValue() : function.tool().name();
            try { handlers.submit(() -> answerCall(callId, serverName, toolName, arguments)); }
            catch (RejectedExecutionException e) { finishHandler(); }
        }

        // Accepts the first valid done line and records its output and Python error, if any.
        private void handleDone(JsonNode node) {
            JsonNode outputNode = node.get("output"), errorNode = node.get("error");
            if (outputNode == null || !outputNode.isString()) return;
            Status nextStatus;
            String nextReason;
            if (errorNode == null || errorNode.isNull()) { nextStatus = Status.FINISHED; nextReason = ""; }
            else if (errorNode.isObject()) { nextStatus = Status.FAILED; nextReason = pythonError(errorNode); }
            else return;
            synchronized (lock) {
                if (status != null) return;
                stop(nextStatus, nextReason);
                output = limitOutput(outputNode.stringValue());
            }
        }

        // Calls the handler, turns failures into Python ToolError answers, checks the line limit, then replies.
        private void answerCall(int id, String server, String tool, Map<String, Object> arguments) {
            try {
                String line;
                try {
                    ObjectNode message = JSON.createObjectNode().put("type", "result").put("id", id);
                    Object value = handler.call(server, tool, arguments);
                    if (value == null) message.putNull("value");
                    else message.set("value", JSON.valueToTree(value));
                    line = JSON.writeValueAsString(message);
                } catch (Throwable failure) {
                    line = errorLine(id, simpleMessage(failure));
                    if (failure instanceof VirtualMachineError fatal) { writeLine(line); throw fatal; }
                }
                if (line.length() >= MAX_LINE_BYTES
                        || (line.length() >= MAX_LINE_BYTES / 3
                                && line.getBytes(StandardCharsets.UTF_8).length >= MAX_LINE_BYTES)) {
                    line = errorLine(id, "tool result is too large");
                }
                writeLine(line);
            } finally {
                finishHandler();
            }
        }

        private void finishHandler() {
            synchronized (lock) {
                if (--activeHandlers == 0) {
                    activeTotal += System.nanoTime() - activeSince;
                    lock.notifyAll();
                }
            }
        }

        private String errorLine(int id, String message) {
            return JSON.writeValueAsString(JSON.createObjectNode()
                    .put("type", "error").put("id", id).put("message", message == null ? "" : message));
        }

        void writeLine(String line) {
            byte[] bytes = (line + "\n").getBytes(StandardCharsets.UTF_8);
            synchronized (writeLock) {
                try { stdin.write(bytes); stdin.flush(); }
                catch (IOException ignored) { /* the process ended; EOF decides the outcome */ }
            }
        }

        // Returns the limit reached, if any; time inside our handlers does not count for the program clock.
        private String limitReason(long now) {
            if (programStart >= 0) {
                long handlerNanos = activeTotal + (activeHandlers > 0 ? now - activeSince : 0);
                if (now - programStart - handlerNanos >= programLimitMs * 1_000_000L) {
                    return "program time limit of " + programLimitMs + " ms";
                }
            }
            if (now - startNanos >= totalLimitMs * 1_000_000L) {
                return "total time limit of " + totalLimitMs + " ms";
            }
            return null;
        }

        Result result(long start) {
            synchronized (lock) {
                return new Result(output, status, reason, calls, (System.nanoTime() - start) / 1_000_000L);
            }
        }
    }

    private static final class BoundedLineReader {
        record Line(byte[] bytes, boolean oversized) {
        }

        private final InputStream in;
        private final byte[] buffer = new byte[65536];
        private int position, limit;
        private boolean eof;

        BoundedLineReader(InputStream in) {
            this.in = in;
        }

        // Reads one line without its newline, skipping the rest of a line over MAX_LINE_BYTES without keeping it.
        Line readLine() throws IOException {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            boolean oversized = false;
            while (true) {
                if (position >= limit) {
                    if (eof) break;
                    limit = in.read(buffer);
                    position = 0;
                    if (limit <= 0) { eof = true; break; }
                }
                while (position < limit && buffer[position] != '\n') {
                    if (out.size() < MAX_LINE_BYTES) out.write(buffer[position]);
                    else oversized = true;
                    position++;
                }
                if (position < limit && buffer[position++] == '\n') {
                    return new Line(oversized ? null : out.toByteArray(), oversized);
                }
            }
            if (out.size() == 0 && !oversized) return null;
            return new Line(oversized ? null : out.toByteArray(), oversized);
        }
    }
}
