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
import java.util.Set;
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
    private static final Set<String> HARMLESS_NAMES = Set.of(
            "PATH",
            "HOME",
            "USER",
            "LANG",
            "TMPDIR",
            "JAVA_HOME",
            "HTTP_PROXY",
            "HTTPS_PROXY",
            "NO_PROXY",
            "ALL_PROXY",
            "FTP_PROXY",
            "http_proxy",
            "https_proxy",
            "no_proxy",
            "all_proxy",
            "ftp_proxy");
    private static final List<String> HARMLESS_PREFIXES = List.of("LC_", "MAVEN_", "DOCKER_");

    private final Process process;
    private final Thread stderrPump;
    private final AtomicReference<String> lastStderrLine = new AtomicReference<>();
    private final String dockerExecutable;
    private final String containerName;

    private ServerProcess(String serverName, Process process, String dockerExecutable, String containerName) {
        this.process = process;
        this.dockerExecutable = dockerExecutable;
        this.containerName = containerName;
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

    // A server process gets only harmless variables plus the names its configuration lists, so
    // secrets such as the LLM key or a GitHub token never reach a server that did not ask for them.
    static ServerProcess start(String serverName, List<String> command, List<String> envNames) throws IOException {
        ProcessBuilder builder = allowedBuilder(command, envNames);
        DockerRun docker = dockerRun(command);
        return new ServerProcess(
                serverName,
                builder.start(),
                docker == null ? null : docker.executable(),
                docker == null ? null : docker.containerName());
    }

    private record DockerRun(String executable, String containerName) {
    }

    private static DockerRun dockerRun(List<String> command) {
        if (command == null || command.size() < 3) {
            return null;
        }
        String executable = command.get(0);
        String fileName = executable.substring(executable.lastIndexOf('/') + 1);
        if (!fileName.equals("docker") || !"run".equals(command.get(1))) {
            return null;
        }
        String name = null;
        for (int i = 2; i < command.size(); i++) {
            String argument = command.get(i);
            if ("--name".equals(argument) && i + 1 < command.size()) {
                name = command.get(i + 1);
            } else if (argument.startsWith("--name=")) {
                name = argument.substring("--name=".length());
            }
        }
        return name == null ? null : new DockerRun(executable, name);
    }

    private static ProcessBuilder allowedBuilder(List<String> command, List<String> envNames) {
        ProcessBuilder builder = new ProcessBuilder(command);
        Map<String, String> environment = builder.environment();
        environment.clear();
        System.getenv().forEach((key, value) -> {
            if (isAllowed(key, envNames)) {
                environment.put(key, value);
            }
        });
        return builder;
    }

    static boolean isAllowed(String name, List<String> envNames) {
        return HARMLESS_NAMES.contains(name)
                || HARMLESS_PREFIXES.stream().anyMatch(name::startsWith)
                || (envNames != null && envNames.contains(name));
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
        if (containerName != null) {
            removeContainer();
        }
        joinStderrPump();
    }

    // A killed docker CLI can leave its container running; removing it by name makes the container
    // end with the host even when the CLI stopped answering signals.
    private void removeContainer() {
        try {
            Process remove = allowedBuilder(List.of(dockerExecutable, "rm", "-f", containerName), List.of())
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                    .redirectError(ProcessBuilder.Redirect.DISCARD)
                    .start();
            if (!remove.waitFor(STOP_WAIT_MS, TimeUnit.MILLISECONDS)) {
                remove.destroyForcibly();
            }
        } catch (IOException e) {
            // Docker is not available any more; the container cannot be removed by name.
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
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
