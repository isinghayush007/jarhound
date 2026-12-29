package io.github.isinghayush007.jarhound.host;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.CodeSource;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * Runs one untrusted Python program in the locked sandbox container and talks to it in lines of
 * JSON over stdin and stdout, answering its tool calls through a handler.
 */
final class SandboxSession {

    static final long DEFAULT_PROGRAM_LIMIT_MS = 60_000;
    static final long DEFAULT_TOTAL_LIMIT_MS = 180_000;
    static final int DEFAULT_CALL_LIMIT = 300;

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final int MAX_LINE_BYTES = 4 * 1024 * 1024;
    private static final long CLEANUP_WAIT_MS = 2_000;

    @FunctionalInterface
    interface Handler {
        Object call(String server, String tool, Map<String, Object> arguments) throws Exception;
    }

    sealed interface Ending permits Finished, Failed, Stopped {
    }

    record Finished() implements Ending {
    }

    record Failed(String type, String message, Integer line) implements Ending {
    }

    record Stopped(String reason) implements Ending {
    }

    record Result(String output, Ending ending, int calls, long elapsedMs) {
    }

    private final long programLimitMs;
    private final long totalLimitMs;
    private final int callLimit;
    private final long programLimitNanos;
    private final long totalLimitNanos;

    SandboxSession() {
        this(DEFAULT_PROGRAM_LIMIT_MS, DEFAULT_TOTAL_LIMIT_MS, DEFAULT_CALL_LIMIT);
    }

    SandboxSession(long programLimitMs, long totalLimitMs, int callLimit) {
        this.programLimitMs = programLimitMs;
        this.totalLimitMs = totalLimitMs;
        this.callLimit = callLimit;
        this.programLimitNanos = TimeUnit.MILLISECONDS.toNanos(programLimitMs);
        this.totalLimitNanos = TimeUnit.MILLISECONDS.toNanos(totalLimitMs);
    }

    // Starts the container, runs the protocol loop and always removes every process, stream and thread.
    Result run(String code, List<Signatures.Function> functions, Handler handler) {
        long totalStart = System.nanoTime();
        Signatures.Result signatures = Signatures.of(functions == null ? List.of() : functions);
        String containerName = "jarhound-sandbox-" + UUID.randomUUID();
        Path runScript = findRunScript();
        Process process = null;
        Thread stderrPump = null;
        Thread reader = null;
        Thread shutdownHook = null;
        ActiveRun active = null;
        try {
            shutdownHook = new Thread(() -> dockerQuietly("rm", "-f", containerName), "sandbox-shutdown");
            Runtime.getRuntime().addShutdownHook(shutdownHook);
            try {
                process = new ProcessBuilder("/bin/sh", runScript.toString(), containerName)
                        .start();
            } catch (IOException e) {
                throw new IllegalStateException(
                        "Could not start Docker sandbox: " + Terminal.withoutControl(e.getMessage()), e);
            }
            StderrBuffer stderr = new StderrBuffer(process.getErrorStream());
            stderrPump = Thread.ofVirtual().name("sandbox-stderr-" + containerName).start(stderr::pump);
            active = new ActiveRun(process, handler, signatures, totalStart);
            ActiveRun current = active;
            BoundedLineReader stdout = new BoundedLineReader(process.getInputStream());
            reader = Thread.ofVirtual()
                    .name("sandbox-protocol-" + containerName)
                    .start(() -> current.readLoop(stdout));
            String runLine = runLine(code, signatures.runnerTools());
            synchronized (active.lock) {
                active.programStartNanos = System.nanoTime();
            }
            active.writeLine(runLine);
            waitForEnding(active, process, stderr, stderrPump, containerName);
        } finally {
            cleanup(active, process, stderrPump, reader, containerName, shutdownHook);
        }
        return active.result(totalStart);
    }

    // Waits until the program sends done, hits a limit, or ends without done, enforcing the limits while it sleeps.
    private void waitForEnding(
            ActiveRun active, Process process, StderrBuffer stderr, Thread stderrPump, String containerName) {
        boolean noDone;
        synchronized (active.lock) {
            while (active.ending == null && !active.eofSeen) {
                String reason = active.limitReason(System.nanoTime());
                if (reason != null) {
                    active.ending = new Stopped(reason);
                    active.lock.notifyAll();
                    break;
                }
                try {
                    active.lock.wait(50);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    active.ending = new Stopped("interrupted");
                    break;
                }
            }
            noDone = active.ending == null && active.eofSeen;
        }
        if (active.ending instanceof Stopped) {
            dockerQuietly("kill", "--signal=KILL", containerName);
        } else if (noDone) {
            Ending failure = runWithoutDone(active, process, stderr, stderrPump, containerName);
            synchronized (active.lock) {
                if (active.ending == null) {
                    active.ending = failure;
                }
                active.lock.notifyAll();
            }
        }
    }

    // Turns a closed stdout into a failed result, or a clear Docker error when the container never started.
    private Ending runWithoutDone(
            ActiveRun active, Process process, StderrBuffer stderr, Thread stderrPump, String containerName) {
        boolean exited = waitFor(process, CLEANUP_WAIT_MS);
        if (!exited) {
            dockerQuietly("rm", "-f", containerName);
            exited = waitFor(process, CLEANUP_WAIT_MS);
        }
        if (!exited) {
            ServerProcess.stopTree(process);
            exited = waitFor(process, 500);
        }
        join(stderrPump, 500);
        int exitCode = exited ? process.exitValue() : -1;
        String errorText = stderr.text();
        boolean anyLine;
        synchronized (active.lock) {
            anyLine = active.receivedAnyLine;
        }
        if (!anyLine && !errorText.isBlank() && isDockerStartupFailure(exitCode, errorText)) {
            throw new IllegalStateException("Could not start sandbox container with Docker: " + errorText);
        }
        return new Failed(
                "ProcessExit", "program exited with code " + exitCode + " without sending done", null);
    }

    // Stops the local process and container if still alive, then joins the reader, stderr pump and handlers.
    private void cleanup(
            ActiveRun active,
            Process process,
            Thread stderrPump,
            Thread reader,
            String containerName,
            Thread shutdownHook) {
        if (process != null) {
            try {
                process.getOutputStream().close();
            } catch (IOException ignored) {
                // The process already closed its input.
            }
            if (process.isAlive() && !waitFor(process, CLEANUP_WAIT_MS)) {
                dockerQuietly("kill", "--signal=KILL", containerName);
                if (!waitFor(process, CLEANUP_WAIT_MS)) {
                    dockerQuietly("rm", "-f", containerName);
                    if (!waitFor(process, CLEANUP_WAIT_MS)) {
                        ServerProcess.stopTree(process);
                    }
                }
            }
            try {
                process.getInputStream().close();
            } catch (IOException ignored) {
                // Already closed.
            }
            try {
                process.getErrorStream().close();
            } catch (IOException ignored) {
                // Already closed.
            }
        }
        join(reader, 1_000);
        join(stderrPump, 1_000);
        if (active != null) {
            active.handlerPool.shutdownNow();
            try {
                active.handlerPool.awaitTermination(1_000, TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        if (shutdownHook != null) {
            try {
                Runtime.getRuntime().removeShutdownHook(shutdownHook);
            } catch (IllegalStateException ignored) {
                // The JVM is already shutting down and the hook is running or about to run.
            }
        }
    }

    private static boolean isDockerStartupFailure(int exitCode, String errorText) {
        String lower = errorText.toLowerCase(Locale.ROOT);
        if (lower.contains("cannot connect to the docker daemon")
                || lower.contains("failed to connect to the docker api")
                || lower.contains("is the docker daemon running")
                || lower.contains("docker: not found")
                || lower.contains("exec: docker: not found")
                || lower.contains("unable to find image")
                || lower.contains("error response from daemon")
                || lower.contains("permission denied while trying to connect to the docker daemon socket")
                || lower.contains("docker daemon")) {
            return true;
        }
        return (exitCode == 125 || exitCode == 126 || exitCode == 127) && !errorText.isBlank();
    }

    private static String runLine(String code, Map<String, List<String>> runnerTools) {
        ObjectNode message = JSON.createObjectNode();
        message.put("type", "run");
        message.put("code", code == null ? "" : code);
        message.set("tools", JSON.valueToTree(runnerTools));
        return JSON.writeValueAsString(message);
    }

    // Finds sandbox/run.sh from the working folder or by walking up from where the classes or jar live.
    private static Path findRunScript() {
        List<Path> candidates = new ArrayList<>();
        candidates.add(Path.of("sandbox", "run.sh"));
        candidates.add(Path.of("..", "sandbox", "run.sh"));
        try {
            CodeSource source = SandboxSession.class.getProtectionDomain().getCodeSource();
            if (source != null && source.getLocation() != null) {
                Path location = Path.of(source.getLocation().toURI());
                for (Path dir = location; dir != null; dir = dir.getParent()) {
                    candidates.add(dir.resolve("sandbox").resolve("run.sh"));
                }
            }
        } catch (Exception ignored) {
            // Fall back to the working-folder candidates.
        }
        for (Path candidate : candidates) {
            if (Files.isRegularFile(candidate)) {
                return candidate.toAbsolutePath().normalize();
            }
        }
        throw new IllegalStateException("Could not find sandbox/run.sh; run JarHound from its repository");
    }

    // Runs one docker kill or remove command for our own container and ignores all failures.
    private static void dockerQuietly(String... args) {
        List<String> command = new ArrayList<>();
        command.add("docker");
        command.addAll(List.of(args));
        try {
            Process process = new ProcessBuilder(command)
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                    .redirectError(ProcessBuilder.Redirect.DISCARD)
                    .start();
            try {
                process.getOutputStream().close();
            } catch (IOException ignored) {
                // The process already exited.
            }
            if (!process.waitFor(5, TimeUnit.SECONDS)) {
                process.destroyForcibly();
            }
        } catch (IOException ignored) {
            // Docker is missing or stopped; the local process cleanup still continues.
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static boolean waitFor(Process process, long millis) {
        try {
            return process.waitFor(millis, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    private static void join(Thread thread, long millis) {
        if (thread == null) {
            return;
        }
        try {
            thread.join(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private final class ActiveRun {
        final Process process;
        final OutputStream stdin;
        final Handler handler;
        final Signatures.Result signatures;
        final long totalStartNanos;
        final Object lock = new Object();
        final Object writeLock = new Object();
        final ExecutorService handlerPool = Executors.newVirtualThreadPerTaskExecutor();

        Ending ending;
        String output = "";
        int calls;
        int nextCallId = 1;
        int activeHandlers;
        long handlerActiveSinceNanos;
        long handlerActiveTotalNanos;
        long programStartNanos = -1;
        boolean eofSeen;
        boolean receivedAnyLine;

        ActiveRun(Process process, Handler handler, Signatures.Result signatures, long totalStartNanos) {
            this.process = process;
            this.stdin = process.getOutputStream();
            this.handler = handler;
            this.signatures = signatures;
            this.totalStartNanos = totalStartNanos;
        }

        // Reads protocol lines in bounded chunks and marks EOF so the waiting thread can decide the failure.
        void readLoop(BoundedLineReader reader) {
            try {
                while (true) {
                    BoundedLineReader.Line line;
                    try {
                        line = reader.readLine();
                    } catch (IOException e) {
                        line = null;
                    }
                    if (line == null) {
                        break;
                    }
                    if (line.oversized()) {
                        continue;
                    }
                    synchronized (lock) {
                        if (ending != null) {
                            break;
                        }
                        receivedAnyLine = true;
                    }
                    handleLine(line.bytes());
                    synchronized (lock) {
                        if (ending != null) {
                            break;
                        }
                    }
                }
            } finally {
                synchronized (lock) {
                    if (ending == null) {
                        eofSeen = true;
                    }
                    lock.notifyAll();
                }
            }
        }

        private void handleLine(byte[] bytes) {
            String text = new String(bytes, StandardCharsets.UTF_8);
            JsonNode node;
            try {
                node = JSON.readTree(text);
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
            JsonNode idNode = node.get("id");
            JsonNode serverNode = node.get("server");
            JsonNode toolNode = node.get("tool");
            JsonNode argumentsNode = node.get("arguments");
            if (idNode == null
                    || !idNode.isIntegralNumber()
                    || !idNode.canConvertToInt()
                    || serverNode == null
                    || !serverNode.isString()
                    || toolNode == null
                    || !toolNode.isString()
                    || argumentsNode == null
                    || !argumentsNode.isObject()) {
                return;
            }
            int id = idNode.intValue();
            Map<String, Object> arguments;
            try {
                arguments = JSON.treeToValue(argumentsNode, new TypeReference<Map<String, Object>>() {});
            } catch (RuntimeException e) {
                return;
            }
            if (arguments == null) {
                return;
            }
            synchronized (lock) {
                if (ending != null || id != nextCallId) {
                    return;
                }
                nextCallId++;
                if (calls >= callLimit) {
                    ending = new Stopped("call limit of " + callLimit);
                    lock.notifyAll();
                    return;
                }
                calls++;
                activeHandlers++;
                if (activeHandlers == 1) {
                    handlerActiveSinceNanos = System.nanoTime();
                }
            }
            String runnerServer = serverNode.stringValue();
            String runnerTool = toolNode.stringValue();
            Signatures.Function function = signatures.original(runnerServer, runnerTool);
            String server = function == null ? runnerServer : function.server();
            String tool = function == null ? runnerTool : function.tool().name();
            try {
                handlerPool.submit(() -> answerCall(id, server, tool, arguments));
            } catch (RejectedExecutionException e) {
                finishHandler();
            }
        }

        // Accepts the first valid done line and records its output and Python error, if any.
        private void handleDone(JsonNode node) {
            JsonNode outputNode = node.get("output");
            if (outputNode == null || !outputNode.isString()) {
                return;
            }
            JsonNode errorNode = node.get("error");
            Ending parsed;
            if (errorNode == null || errorNode.isNull()) {
                parsed = new Finished();
            } else if (errorNode.isObject()) {
                String type = stringField(errorNode.get("type"), "Error");
                String message = stringField(errorNode.get("message"), type);
                Integer line = null;
                JsonNode lineNode = errorNode.get("line");
                if (lineNode != null && lineNode.isIntegralNumber() && lineNode.canConvertToInt()) {
                    line = lineNode.intValue();
                }
                parsed = new Failed(type, message, line);
            } else {
                return;
            }
            synchronized (lock) {
                if (ending != null) {
                    return;
                }
                ending = parsed;
                output = outputNode.stringValue();
                lock.notifyAll();
            }
        }

        private String stringField(JsonNode node, String fallback) {
            return node != null && node.isString() ? node.stringValue() : fallback;
        }

        // Calls the handler, turns exceptions and serialization failures into Python ToolError answers, then replies.
        private void answerCall(int id, String server, String tool, Map<String, Object> arguments) {
            try {
                String line;
                try {
                    Object value = handler.call(server, tool, arguments);
                    try {
                        line = resultLine(id, value);
                    } catch (RuntimeException e) {
                        line = errorLine(id, "could not serialize tool result: " + errorMessage(e));
                    }
                } catch (Exception e) {
                    line = errorLine(id, errorMessage(e));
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
                    handlerActiveTotalNanos += System.nanoTime() - handlerActiveSinceNanos;
                    lock.notifyAll();
                }
            }
        }

        private String resultLine(int id, Object value) {
            ObjectNode message = JSON.createObjectNode();
            message.put("type", "result");
            message.put("id", id);
            if (value == null) {
                message.putNull("value");
            } else {
                message.set("value", JSON.valueToTree(value));
            }
            return JSON.writeValueAsString(message);
        }

        private String errorLine(int id, String message) {
            ObjectNode answer = JSON.createObjectNode();
            answer.put("type", "error");
            answer.put("id", id);
            answer.put("message", message == null ? "" : message);
            return JSON.writeValueAsString(answer);
        }

        private String errorMessage(Throwable failure) {
            String message = failure.getMessage();
            return message == null || message.isBlank() ? failure.getClass().getSimpleName() : message;
        }

        void writeLine(String line) {
            byte[] bytes = (line + "\n").getBytes(StandardCharsets.UTF_8);
            synchronized (writeLock) {
                try {
                    stdin.write(bytes);
                    stdin.flush();
                } catch (IOException ignored) {
                    // The process ended; the reader's EOF decides the outcome.
                }
            }
        }

        // Returns the limit that has been reached, if any; time spent inside our handlers does not count for the program.
        private String limitReason(long now) {
            if (programStartNanos >= 0) {
                long handlerNanos = handlerActiveTotalNanos
                        + (activeHandlers > 0 ? now - handlerActiveSinceNanos : 0);
                long programElapsed = now - programStartNanos - handlerNanos;
                if (programElapsed >= programLimitNanos) {
                    return "program time limit of " + programLimitMs + " ms";
                }
            }
            if (now - totalStartNanos >= totalLimitNanos) {
                return "total time limit of " + totalLimitMs + " ms";
            }
            return null;
        }

        // Builds the final result under the lock and reports the wall time from the start of run.
        Result result(long totalStartNanos) {
            String finalOutput;
            Ending finalEnding;
            int finalCalls;
            synchronized (lock) {
                finalOutput = output;
                finalEnding = ending == null
                        ? new Failed("ProcessExit", "program did not finish", null)
                        : ending;
                finalCalls = calls;
            }
            long elapsedMs = (System.nanoTime() - totalStartNanos) / 1_000_000L;
            return new Result(finalOutput, finalEnding, finalCalls, elapsedMs);
        }
    }

    private static final class StderrBuffer {
        private final BoundedLineReader reader;
        private final List<String> lines = new ArrayList<>();

        StderrBuffer(InputStream input) {
            this.reader = new BoundedLineReader(input);
        }

        void pump() {
            try {
                while (true) {
                    BoundedLineReader.Line line = reader.readLine();
                    if (line == null) {
                        break;
                    }
                    if (line.oversized()) {
                        continue;
                    }
                    String text = Terminal.withoutControl(new String(line.bytes(), StandardCharsets.UTF_8))
                            .strip();
                    if (text.isEmpty()) {
                        continue;
                    }
                    synchronized (this) {
                        if (lines.size() < 4) {
                            lines.add(text.length() > 200 ? text.substring(0, 200) + "..." : text);
                        }
                    }
                }
            } catch (IOException ignored) {
                // The process ended and closed its stderr.
            }
        }

        synchronized String text() {
            return String.join(" ", lines);
        }
    }

    private static final class BoundedLineReader {
        static final int LIMIT = MAX_LINE_BYTES;

        record Line(byte[] bytes, boolean oversized) {
        }

        private final InputStream in;
        private final byte[] buffer = new byte[65536];
        private int position;
        private int limit;
        private boolean eof;

        BoundedLineReader(InputStream in) {
            this.in = in;
        }

        // Reads one line without its newline, skipping the rest of a line over LIMIT without keeping it.
        Line readLine() throws IOException {
            ByteArrayOutputStream out = null;
            boolean oversized = false;
            while (true) {
                if (position >= limit) {
                    if (eof) {
                        if (oversized) {
                            return new Line(null, true);
                        }
                        return out == null ? null : new Line(out.toByteArray(), false);
                    }
                    limit = in.read(buffer);
                    position = 0;
                    if (limit <= 0) {
                        limit = 0;
                        eof = true;
                        continue;
                    }
                }
                int start = position;
                while (position < limit && buffer[position] != '\n') {
                    position++;
                }
                int chunkLength = position - start;
                if (!oversized) {
                    if (out == null) {
                        out = new ByteArrayOutputStream(Math.min(chunkLength + 16, 1024));
                    }
                    if (out.size() + chunkLength > LIMIT) {
                        oversized = true;
                        out = null;
                    } else {
                        out.write(buffer, start, chunkLength);
                    }
                }
                if (position < limit && buffer[position] == '\n') {
                    position++;
                    if (oversized) {
                        return new Line(null, true);
                    }
                    return new Line(out == null ? new byte[0] : out.toByteArray(), false);
                }
            }
        }
    }
}
