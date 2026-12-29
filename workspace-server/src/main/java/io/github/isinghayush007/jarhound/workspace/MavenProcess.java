package io.github.isinghayush007.jarhound.workspace;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

/** Runs Maven as a child process, drains its output, and stops it and its children after a timeout. */
final class MavenProcess implements MavenCommand {

    static final long DEFAULT_TIMEOUT_MS = 60_000;
    private static final int MAX_OUTPUT_LINES = 500;
    private static final int MAX_ERROR_LENGTH = 240;
    private static final long JOIN_TIMEOUT_MS = 2_000;
    private static final Pattern HELP_SUFFIX = Pattern.compile("\\s*->\\s*\\[Help \\d+]$");

    private final long timeoutMs;

    MavenProcess(long timeoutMs) {
        this.timeoutMs = timeoutMs;
    }

    /** Starts Maven in the directory, drains its output and waits for it, stopping it at the timeout. */
    @Override
    public String run(List<String> arguments, Path directory) {
        Process process;
        try {
            process = new ProcessBuilder(arguments).directory(directory.toFile()).start();
        } catch (IOException e) {
            return "Could not start Maven: " + oneLine(e.getMessage());
        }

        Deque<String> output = new ArrayDeque<>();
        Thread stdout = Thread.ofVirtual().start(() -> drain(process.getInputStream(), output));
        Thread stderr = Thread.ofVirtual().start(() -> drain(process.getErrorStream(), output));

        boolean finished;
        try {
            finished = process.waitFor(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            stop(process);
            Thread.currentThread().interrupt();
            return "Maven was interrupted.";
        }
        if (!finished) {
            stop(process);
            join(stdout);
            join(stderr);
            return "Maven did not finish within " + timeoutMs + " ms.";
        }

        join(stdout);
        join(stderr);
        int exitCode = process.exitValue();
        if (exitCode != 0) {
            return summarizeFailure(exitCode, snapshot(output));
        }
        return null;
    }

    /** Reads the stream to the end into a bounded tail, so Maven never blocks on a full pipe. */
    private static void drain(InputStream stream, Deque<String> output) {
        try (var reader = new BufferedReader(new InputStreamReader(stream, StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                // Keep only the tail: Maven can print megabytes of download progress, and the useful
                // error line is near the end.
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

    private static List<String> snapshot(Deque<String> output) {
        synchronized (output) {
            return new ArrayList<>(output);
        }
    }

    private static void join(Thread reader) {
        try {
            reader.join(JOIN_TIMEOUT_MS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** Kills Maven and all its child processes, then waits for Maven to exit. */
    private static void stop(Process process) {
        ProcessHandle handle = process.toHandle();
        List<ProcessHandle> descendants = handle.descendants().toList();
        handle.destroyForcibly();
        descendants.forEach(ProcessHandle::destroyForcibly);
        try {
            process.waitFor(5, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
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
