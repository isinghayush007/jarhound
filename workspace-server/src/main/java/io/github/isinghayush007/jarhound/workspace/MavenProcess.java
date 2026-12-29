package io.github.isinghayush007.jarhound.workspace;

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
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.regex.Pattern;

/** Runs Maven as a child process, drains its output, and stops it and its children after a timeout. */
final class MavenProcess implements MavenCommand {

    static final long DEFAULT_TIMEOUT_MS = 60_000;
    private static final int MAX_OUTPUT_LINES = 500;
    private static final int MAX_ERROR_LENGTH = 240;
    private static final long JOIN_TIMEOUT_MS = 2_000;
    private static final long STOP_TIMEOUT_SECONDS = 5;
    private static final Pattern HELP_SUFFIX = Pattern.compile("\\s*->\\s*\\[Help \\d+]$");

    private final long timeoutMs;

    MavenProcess(long timeoutMs) {
        this.timeoutMs = timeoutMs;
    }

    /** Starts Maven in the directory, drains its output and waits for it, stopping it at the timeout. */
    @Override
    public MavenResult run(List<String> arguments, Path directory) {
        Process process;
        try {
            process = new ProcessBuilder(arguments).directory(directory.toFile()).start();
        } catch (IOException e) {
            return new MavenResult("Could not start Maven: " + oneLine(e.getMessage()), List.of());
        }

        Deque<String> output = new ArrayDeque<>();
        Set<String> warnings = Collections.synchronizedSet(new LinkedHashSet<>());
        Thread stdout = Thread.ofVirtual().start(() -> drain(process.getInputStream(), output, warnings));
        Thread stderr = Thread.ofVirtual().start(() -> drain(process.getErrorStream(), output, warnings));

        boolean finished;
        try {
            finished = process.waitFor(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            stop(process);
            Thread.currentThread().interrupt();
            return new MavenResult("Maven was interrupted.", snapshotWarnings(warnings));
        }
        if (!finished) {
            stop(process);
            join(stdout);
            join(stderr);
            return new MavenResult(
                    "Maven did not finish within " + timeoutMs + " ms.", snapshotWarnings(warnings));
        }

        join(stdout);
        join(stderr);
        int exitCode = process.exitValue();
        if (exitCode != 0) {
            return new MavenResult(summarizeFailure(exitCode, snapshot(output)), snapshotWarnings(warnings));
        }
        return new MavenResult(null, snapshotWarnings(warnings));
    }

    /** Reads the stream to the end into a bounded tail, so Maven never blocks on a full pipe. */
    private static void drain(InputStream stream, Deque<String> output, Set<String> warnings) {
        try (var reader = new BufferedReader(new InputStreamReader(stream, StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                String warning = dependencyWarning(line);
                if (warning != null) {
                    warnings.add(warning);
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
