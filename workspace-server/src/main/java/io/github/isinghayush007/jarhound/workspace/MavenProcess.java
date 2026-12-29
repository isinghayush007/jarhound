package io.github.isinghayush007.jarhound.workspace;

import io.github.isinghayush007.jarhound.workspace.MavenCommand.BuildResult;
import io.github.isinghayush007.jarhound.workspace.MavenCommand.MavenResult;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;
import java.util.regex.Pattern;

/** Runs Maven as a child process, drains its output, and stops it and its children after a timeout. */
final class MavenProcess implements MavenCommand {

    static final long DEFAULT_TIMEOUT_MS = 60_000;
    private static final int MAX_OUTPUT_LINES = 500;
    private static final int MAX_ERROR_LENGTH = 240;
    private static final long JOIN_TIMEOUT_MS = 2_000;
    private static final long STOP_TIMEOUT_SECONDS = 5;
    private static final Pattern HELP_SUFFIX = Pattern.compile("\\s*->\\s*\\[Help \\d+]$");
    private static final Set<Process> ACTIVE = ConcurrentHashMap.newKeySet();

    static {
        // A stopped server must not leave Maven running behind it.
        Runtime.getRuntime()
                .addShutdownHook(new Thread(() -> ACTIVE.forEach(MavenProcess::stop), "maven-process-shutdown"));
    }

    private final long timeoutMs;

    MavenProcess(long timeoutMs) {
        this.timeoutMs = timeoutMs;
    }

    /** Starts Maven in the directory, drains its output and waits for it, stopping it at the timeout. */
    @Override
    public MavenResult run(List<String> arguments, Path directory) {
        Run run = execute(arguments, directory, timeoutMs, null);
        if (run.startError() != null) {
            return new MavenResult(run.startError(), List.of());
        }
        if (run.interrupted()) {
            return new MavenResult("Maven was interrupted.", run.warnings());
        }
        if (run.timedOut()) {
            return new MavenResult("Maven did not finish within " + timeoutMs + " ms.", run.warnings());
        }
        if (run.exitCode() != 0) {
            return new MavenResult(summarizeFailure(run.exitCode(), run.output()), run.warnings());
        }
        return new MavenResult(null, run.warnings());
    }

    /** Runs Maven for a build, telling the listener each line and reporting pass, fail or timeout. */
    @Override
    public BuildResult build(
            List<String> arguments, Path directory, long buildTimeoutMs, Consumer<String> lineListener) {
        Run run = execute(arguments, directory, buildTimeoutMs, lineListener);
        if (run.startError() != null) {
            return new BuildResult(BuildResult.Status.START_FAILED, run.startError(), run.durationMs(), List.of());
        }
        if (run.interrupted()) {
            return new BuildResult(
                    BuildResult.Status.FAILED, "Maven was interrupted.", run.durationMs(), run.warnings());
        }
        if (run.timedOut()) {
            return new BuildResult(
                    BuildResult.Status.TIMED_OUT,
                    "Maven did not finish within " + buildTimeoutMs + " ms.",
                    run.durationMs(),
                    run.warnings());
        }
        if (run.exitCode() != 0) {
            return new BuildResult(
                    BuildResult.Status.FAILED,
                    "Maven exited with code " + run.exitCode() + ".",
                    run.durationMs(),
                    run.warnings());
        }
        return new BuildResult(BuildResult.Status.PASSED, null, run.durationMs(), run.warnings());
    }

    private record Run(
            String startError,
            boolean timedOut,
            boolean interrupted,
            int exitCode,
            List<String> output,
            List<String> warnings,
            long durationMs) {
    }

    /** Starts the process, drains both streams into a bounded tail, waits up to the timeout, then stops it. */
    private Run execute(List<String> arguments, Path directory, long timeout, Consumer<String> listener) {
        long startNanos = System.nanoTime();
        Process process;
        try {
            process = new ProcessBuilder(arguments).directory(directory.toFile()).start();
        } catch (IOException e) {
            return new Run(
                    "Could not start Maven: " + oneLine(e.getMessage()),
                    false,
                    false,
                    -1,
                    List.of(),
                    List.of(),
                    elapsed(startNanos));
        }
        ACTIVE.add(process);
        try {
            Deque<String> output = new ArrayDeque<>();
            Set<String> warnings = Collections.synchronizedSet(new LinkedHashSet<>());
            Thread stdout = Thread.ofVirtual().start(() -> drain(process.getInputStream(), output, warnings, listener));
            Thread stderr = Thread.ofVirtual().start(() -> drain(process.getErrorStream(), output, warnings, listener));
            boolean finished;
            try {
                finished = process.waitFor(timeout, TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                stop(process);
                Thread.currentThread().interrupt();
                return new Run(
                        null, false, true, -1, List.of(), snapshotWarnings(warnings), elapsed(startNanos));
            }
            if (!finished) {
                stop(process);
                join(stdout);
                join(stderr);
                return new Run(
                        null, true, false, -1, List.of(), snapshotWarnings(warnings), elapsed(startNanos));
            }
            join(stdout);
            join(stderr);
            return new Run(
                    null,
                    false,
                    false,
                    process.exitValue(),
                    snapshot(output),
                    snapshotWarnings(warnings),
                    elapsed(startNanos));
        } finally {
            ACTIVE.remove(process);
        }
    }

    private static long elapsed(long startNanos) {
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
    }

    /** Reads the stream to the end into a bounded tail, so Maven never blocks on a full pipe. */
    private static void drain(
            InputStream stream,
            Deque<String> output,
            Set<String> warnings,
            Consumer<String> listener) {
        try (var reader = new BufferedReader(new InputStreamReader(stream, StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                String warning = dependencyWarning(line);
                if (warning != null) {
                    warnings.add(warning);
                }
                if (listener != null) {
                    listener.accept(line);
                }
                // Keep only the tail for error messages: Maven can print megabytes of download
                // progress, and the useful error line is near the end.
                synchronized (output) {
                    if (output.size() == MAX_OUTPUT_LINES) {
                        output.removeFirst();
                    }
                    output.addLast(line);
                }
            }
        } catch (IOException e) {
            // The process ended or was stopped; nothing more to read.
        }
    }

    /** Returns the short warning text when Maven says a dependency's POM is missing or invalid. */
    private static String dependencyWarning(String line) {
        String trimmed = line.strip();
        if (!trimmed.startsWith("[WARNING]")) {
            return null;
        }
        String message = trimmed.substring("[WARNING]".length()).strip();
        if (message.contains("The POM for ") && (message.contains(" is missing") || message.contains(" is invalid"))) {
            return shorten(message);
        }
        return null;
    }

    private static List<String> snapshot(Deque<String> output) {
        synchronized (output) {
            return new ArrayList<>(output);
        }
    }

    private static List<String> snapshotWarnings(Set<String> warnings) {
        synchronized (warnings) {
            return List.copyOf(warnings);
        }
    }

    private static void join(Thread reader) {
        try {
            reader.join(JOIN_TIMEOUT_MS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** Kills Maven and all its child processes and briefly waits for each to exit. */
    private static void stop(Process process) {
        ProcessHandle handle = process.toHandle();
        List<ProcessHandle> descendants = handle.descendants().toList();
        handle.destroyForcibly();
        descendants.forEach(ProcessHandle::destroyForcibly);
        awaitExit(handle);
        descendants.forEach(MavenProcess::awaitExit);
    }

    private static void awaitExit(ProcessHandle handle) {
        try {
            handle.onExit().get(STOP_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (ExecutionException | TimeoutException e) {
            // Best effort: the process was already sent SIGKILL.
        }
    }

    /** Picks one short error line from Maven's output, preferring a fatal line, or names the exit code. */
    private static String summarizeFailure(int exitCode, List<String> lines) {
        return lines.stream()
                .map(line -> prefixedMessage(line, "[FATAL]"))
                .filter(Objects::nonNull)
                .findFirst()
                .or(() -> lines.stream()
                        .map(line -> prefixedMessage(line, "[ERROR]"))
                        .filter(Objects::nonNull)
                        .findFirst())
                .map(message -> "Maven failed: " + shorten(message))
                .orElse("Maven exited with code " + exitCode + ".");
    }

    /** Extracts the text of a Maven log line with the given prefix, skipping blank and help lines. */
    private static String prefixedMessage(String line, String prefix) {
        String trimmed = line.strip();
        if (!trimmed.startsWith(prefix)) {
            return null;
        }
        String message = trimmed.substring(prefix.length()).strip();
        while (message.startsWith("[ERROR]") || message.startsWith("[FATAL]")) {
            message = message.substring(message.indexOf(']') + 1).strip();
        }
        if (message.isEmpty() || message.startsWith("[Help") || message.startsWith("->")) {
            return null;
        }
        return HELP_SUFFIX.matcher(message).replaceFirst("").strip();
    }

    private static String oneLine(String message) {
        return message == null || message.isBlank() ? "Unknown error" : shorten(message.replaceAll("\\R+", " "));
    }

    private static String shorten(String message) {
        String text = message.strip();
        return text.length() <= MAX_ERROR_LENGTH ? text : text.substring(0, MAX_ERROR_LENGTH - 3) + "...";
    }
}
