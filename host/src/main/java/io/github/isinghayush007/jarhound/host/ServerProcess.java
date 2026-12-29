package io.github.isinghayush007.jarhound.host;

import io.modelcontextprotocol.modern.McpException;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Starts one MCP server process, sends its stderr to the log and stops it and its children. */
final class ServerProcess implements AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(ServerProcess.class);
    private static final long STOP_WAIT_MS = 2000;

    private final Process process;
    private final Thread stderrPump;
    private final AtomicReference<String> lastStderrLine = new AtomicReference<>();

    private ServerProcess(String serverName, Process process) {
        this.process = process;
        this.stderrPump = Thread.ofVirtual().name("mcp-stderr-" + serverName).start(() -> {
            try (var reader =
                    new BufferedReader(new InputStreamReader(process.getErrorStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    lastStderrLine.set(line);
                    LOG.info("{} stderr: {}", serverName, line);
                }
            } catch (IOException e) {
                // The process ended and closed its stderr.
            }
        });
    }

    // The SDK's ServerParameters adds variables to the inherited environment, so the process is
    // started here to remove the API key, whatever name it was configured under.
    static ServerProcess start(String serverName, List<String> command, String apiKey) throws IOException {
        ProcessBuilder builder = new ProcessBuilder(command);
        Map<String, String> environment = builder.environment();
        environment.remove("GEMINI_API_KEY");
        environment.remove("JARHOUND_LLM_API_KEY");
        environment.remove("JARHOUND_LLM_APIKEY");
        if (apiKey != null && !apiKey.isBlank()) {
            List<String> withKey = environment.entrySet().stream()
                    .filter(entry -> entry.getValue() != null && entry.getValue().contains(apiKey))
                    .map(Map.Entry::getKey)
                    .toList();
            withKey.forEach(environment::remove);
        }
        return new ServerProcess(serverName, builder.start());
    }

    static String describeStartFailure(Throwable failure) {
        return LlmErrors.oneLine(reason(failure));
    }

    InputStream stdout() {
        return process.getInputStream();
    }

    OutputStream stdin() {
        return process.getOutputStream();
    }

    /** Explains why a server failed to answer, using its last stderr line and exit code if it stopped. */
    String describeFailure(Throwable failure) {
        String failureMessage = LlmErrors.oneLine(reason(failure));
        // A server can close stdout a moment before its process ends; give it time to report
        // its stderr and exit code. A timeout of a server that is still alive returns at once.
        if (process.isAlive() && failureMessage.toLowerCase(Locale.ROOT).contains("closed")) {
            try {
                process.waitFor(500, TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        if (!process.isAlive()) {
            joinStderrPump();
            String exit = "exited with code " + process.exitValue();
            String last = lastStderrLine.get();
            if (last == null || last.isBlank()) {
                return exit;
            }
            return LlmErrors.oneLine(last) + " (" + exit + ")";
        }
        return failureMessage;
    }

    @Override
    public void close() {
        stopTree(process);
        joinStderrPump();
    }

    /** Stops a process and its children, first politely and then forcibly. */
    static void stopTree(Process process) {
        List<ProcessHandle> descendants = process.descendants().toList();
        if (process.isAlive()) {
            process.destroy();
            try {
                if (!process.waitFor(STOP_WAIT_MS, TimeUnit.MILLISECONDS)) {
                    process.destroyForcibly();
                    process.waitFor(STOP_WAIT_MS, TimeUnit.MILLISECONDS);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                process.destroyForcibly();
            }
        }
        for (ProcessHandle descendant : descendants) {
            if (descendant.isAlive()) {
                descendant.destroyForcibly();
                awaitExit(descendant);
            }
        }
    }

    private void joinStderrPump() {
        try {
            stderrPump.join(500);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static String reason(Throwable failure) {
        if (failure instanceof McpException mcp && mcp.getMessage() != null && !mcp.getMessage().isBlank()) {
            return mcp.getMessage();
        }
        return LlmErrors.redactedRootCause(failure, null);
    }

    private static void awaitExit(ProcessHandle handle) {
        try {
            handle.onExit().get(STOP_WAIT_MS, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (ExecutionException | TimeoutException ignored) {
            // Best effort: destroyForcibly was already sent.
        }
    }
}
