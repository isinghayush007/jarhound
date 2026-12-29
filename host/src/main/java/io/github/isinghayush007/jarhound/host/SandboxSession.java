package io.github.isinghayush007.jarhound.host;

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
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/** Starts, waits for and cleans up the Docker container that runs one untrusted Python program. */
final class SandboxSession {

    static final long DEFAULT_PROGRAM_LIMIT_MS = 60_000;
    static final long DEFAULT_TOTAL_LIMIT_MS = 180_000;
    static final int DEFAULT_CALL_LIMIT = 300;

    private static final long CLEANUP_WAIT_MS = 2_000;

    @FunctionalInterface
    interface Handler {
        Object call(String server, String tool, Map<String, Object> arguments) throws Exception;
    }

    enum Status {
        FINISHED,
        FAILED,
        STOPPED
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
        SandboxRun run = null;
        Thread pump = null;
        Thread reader = null;
        AtomicReference<String> stderr = new AtomicReference<>("");
        try {
            try {
                process = new ProcessBuilder("/bin/sh", findRunScript().toString(), name).start();
            } catch (IOException e) {
                throw new IllegalStateException("Could not start Docker sandbox: " + simpleMessage(e), e);
            }
            Process started = process;
            pump = Thread.ofVirtual()
                    .name("sandbox-stderr-" + name)
                    .start(() -> stderr.set(drain(started.getErrorStream())));
            run = new SandboxRun(
                    started.getOutputStream(),
                    handler,
                    signatures,
                    totalStart,
                    programLimitMs,
                    totalLimitMs,
                    callLimit);
            SandboxRun active = run;
            BoundedLineReader stdout = new BoundedLineReader(started.getInputStream());
            reader = Thread.ofVirtual()
                    .name("sandbox-protocol-" + name)
                    .start(() -> active.readLoop(stdout));
            run.start(code, signatures.runnerTools());
            if (!run.awaitEnd()) {
                handleWithoutDone(run, process, pump, stderr, name);
            }
        } finally {
            cleanup(run, process, reader, pump, name, hook);
        }
        return run.result(totalStart);
    }

    // Turns a closed stdout into a failed result, or a clear Docker error when the container never started.
    private static void handleWithoutDone(
            SandboxRun run, Process process, Thread pump, AtomicReference<String> stderr, String name) {
        if (run.status() == Status.STOPPED) {
            return;
        }
        endProcess(process, name, false);
        join(pump, 500);
        String text = stderr.get();
        int code = process.isAlive() ? -1 : process.exitValue();
        if (!run.receivedAnyLine() && !text.isBlank() && code != 0) {
            throw new IllegalStateException("Could not start sandbox container with Docker: " + text);
        }
        run.fail("program exited with code " + code + " without sending done");
    }

    // Waits for the process to end by itself (unless stopNow), otherwise removes the container and kills it.
    private static void endProcess(Process process, String containerName, boolean stopNow) {
        if (process == null) {
            return;
        }
        try {
            process.getOutputStream().close();
        } catch (IOException ignored) {
            // The process already closed its input.
        }
        if (process.isAlive() && (stopNow || !waitFor(process, CLEANUP_WAIT_MS))) {
            docker("rm", "-f", containerName);
            process.destroyForcibly();
            waitFor(process, CLEANUP_WAIT_MS);
        }
    }

    // Ends the container process, joins its threads, stops handlers and removes the shutdown hook.
    private static void cleanup(
            SandboxRun run, Process process, Thread reader, Thread pump, String name, Thread hook) {
        boolean stopNow = run != null && run.status() == Status.STOPPED;
        endProcess(process, name, stopNow);
        if (process != null) {
            try {
                process.getInputStream().close();
                process.getErrorStream().close();
            } catch (IOException ignored) {
                // The streams are already closed.
            }
        }
        join(reader, 1_000);
        join(pump, 1_000);
        if (run != null) {
            run.close();
        }
        try {
            Runtime.getRuntime().removeShutdownHook(hook);
        } catch (IllegalStateException ignored) {
            // The JVM is already shutting down.
        }
    }

    // Reads the first 2,000 bytes of stderr and drains the rest so Docker never blocks on a full pipe.
    private static String drain(InputStream input) {
        try {
            byte[] head = input.readNBytes(2000);
            String text = new String(head, StandardCharsets.UTF_8)
                    .replaceAll("[\\p{C}\\p{Z}\\s]+", " ")
                    .strip();
            input.transferTo(OutputStream.nullOutputStream());
            return text;
        } catch (IOException e) {
            return "";
        }
    }

    // Finds sandbox/run.sh in the working folder or up from where the classes or jar live.
    private static Path findRunScript() {
        Path direct = Path.of("sandbox", "run.sh");
        if (Files.isRegularFile(direct)) {
            return direct.toAbsolutePath().normalize();
        }
        try {
            Path location = Path.of(
                    SandboxSession.class.getProtectionDomain().getCodeSource().getLocation().toURI());
            for (Path dir = location; dir != null; dir = dir.getParent()) {
                Path candidate = dir.resolve("sandbox/run.sh");
                if (Files.isRegularFile(candidate)) {
                    return candidate.toAbsolutePath().normalize();
                }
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
            Process process = new ProcessBuilder(command)
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                    .redirectError(ProcessBuilder.Redirect.DISCARD)
                    .start();
            process.getOutputStream().close();
            if (!process.waitFor(5, TimeUnit.SECONDS)) {
                process.destroyForcibly();
            }
        } catch (IOException ignored) {
            // Docker is missing or stopped; process cleanup still continues.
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

    private static String simpleMessage(Throwable failure) {
        String message = failure.getMessage();
        if (message == null || message.isBlank()) {
            return failure.getClass().getSimpleName();
        }
        return message;
    }
}
