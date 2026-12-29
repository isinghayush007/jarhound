package io.github.isinghayush007.jarhound.workspace;

import io.modelcontextprotocol.modern.McpSchema.Implementation;
import io.modelcontextprotocol.modern.McpSchema.ProgressParams;
import io.modelcontextprotocol.modern.client.McpClient;
import io.modelcontextprotocol.modern.client.McpSyncClient;
import io.modelcontextprotocol.modern.client.transport.StdioMcpClientTransport;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/** Runs the real workspace server as a child process and talks to it with the SDK's stdio client. */
final class McpWorkspaceServer implements AutoCloseable {

    private final Process process;
    private final StdioMcpClientTransport transport;
    private final McpSyncClient client;
    private final List<String> stdoutLines = Collections.synchronizedList(new ArrayList<>());
    private final List<String> stderrLines = Collections.synchronizedList(new ArrayList<>());
    private final Thread stdoutPump;
    private final Thread stderrPump;

    static McpWorkspaceServer start(Path folder) throws IOException {
        return new McpWorkspaceServer(folder, null, Map.of(), List.of(), null);
    }

    static McpWorkspaceServer start(Path folder, Map<String, String> environment) throws IOException {
        return new McpWorkspaceServer(folder, null, environment, List.of(), null);
    }

    static McpWorkspaceServer start(Path folder, Map<String, String> environment, List<String> jvmOptions)
            throws IOException {
        return new McpWorkspaceServer(folder, null, environment, jvmOptions, null);
    }

    static McpWorkspaceServer start(Path folder, Path configFolder) throws IOException {
        return new McpWorkspaceServer(folder, configFolder, Map.of(), List.of(), null);
    }

    static McpWorkspaceServer start(Path folder, Path configFolder, List<String> jvmOptions) throws IOException {
        return new McpWorkspaceServer(folder, configFolder, Map.of(), jvmOptions, null);
    }

    static McpWorkspaceServer start(
            Path folder, Path configFolder, Map<String, String> environment, List<String> jvmOptions)
            throws IOException {
        return new McpWorkspaceServer(folder, configFolder, environment, jvmOptions, null);
    }

    static McpWorkspaceServer start(
            Path folder,
            Path configFolder,
            Map<String, String> environment,
            List<String> jvmOptions,
            Consumer<ProgressParams> progress)
            throws IOException {
        return new McpWorkspaceServer(folder, configFolder, environment, jvmOptions, progress);
    }

    /** Starts the server process with the given environment and JVM options, then connects the stdio client. */
    private McpWorkspaceServer(
            Path folder,
            Path configFolder,
            Map<String, String> environment,
            List<String> jvmOptions,
            Consumer<ProgressParams> progress)
            throws IOException {
        List<String> command = new ArrayList<>();
        command.add(javaExecutable());
        command.addAll(jvmOptions);
        command.addAll(List.of(
                "-cp",
                testClasspath(),
                WorkspaceServer.class.getName(),
                folder.toString()));
        if (configFolder != null) {
            command.add(configFolder.toString());
        }
        ProcessBuilder builder = new ProcessBuilder(command);
        builder.environment().putAll(environment);
        this.process = builder.start();

        var toClient = new PipedOutputStream();
        var fromServer = new PipedInputStream(toClient, 1 << 16);

        this.stdoutPump = new Thread(() -> pumpStdout(toClient), "server-stdout-pump");
        this.stderrPump = new Thread(this::pumpStderr, "server-stderr-pump");
        stdoutPump.setDaemon(true);
        stderrPump.setDaemon(true);
        stdoutPump.start();
        stderrPump.start();

        this.transport =
                StdioMcpClientTransport.builder(fromServer, process.getOutputStream()).start();
        McpClient.SyncBuilder clientBuilder = McpClient.sync(transport)
                .clientInfo(Implementation.builder("jarhound-test-client", "1.0.0").build())
                .roundTimeout(Duration.ofSeconds(10));
        if (progress != null) {
            clientBuilder.progress(progress);
        }
        this.client = clientBuilder.build();
    }

    McpSyncClient client() {
        return client;
    }

    List<String> stdoutLines() {
        synchronized (stdoutLines) {
            return List.copyOf(stdoutLines);
        }
    }

    List<String> stderrLines() {
        synchronized (stderrLines) {
            return List.copyOf(stderrLines);
        }
    }

    List<String> diagnosticLines() {
        synchronized (stderrLines) {
            return stderrLines.stream()
                    .filter(line -> line.contains(" - diagnostics "))
                    .toList();
        }
    }

    /** Waits up to five seconds for the expected number of diagnostic lines and returns those that arrived. */
    List<String> awaitDiagnosticLines(int expected) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (System.nanoTime() < deadline) {
            List<String> lines = diagnosticLines();
            if (lines.size() >= expected) {
                return lines;
            }
            Thread.sleep(20);
        }
        return diagnosticLines();
    }

    /** Copies the server's stdout to the client while keeping every line for assertions. */
    private void pumpStdout(PipedOutputStream toClient) {
        try (var reader = new BufferedReader(
                new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                stdoutLines.add(line);
                toClient.write((line + "\n").getBytes(StandardCharsets.UTF_8));
                toClient.flush();
            }
        } catch (IOException e) {
            // The pipe closed or the server ended.
        } finally {
            try {
                toClient.close();
            } catch (IOException ignored) {
                // Nothing to forward any more.
            }
        }
    }

    /** Keeps every line the server writes to stderr so tests can inspect diagnostics. */
    private void pumpStderr() {
        try (var reader = new BufferedReader(
                new InputStreamReader(process.getErrorStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                stderrLines.add(line);
            }
        } catch (IOException e) {
            // The server ended.
        }
    }

    /** Closes the transport, stops the server process and waits for the output pumps to finish. */
    @Override
    public void close() throws InterruptedException {
        transport.close();
        if (!process.waitFor(5, TimeUnit.SECONDS)) {
            process.destroyForcibly();
            process.waitFor(5, TimeUnit.SECONDS);
        }
        stdoutPump.join(2_000);
        stderrPump.join(2_000);
    }

    static String javaExecutable() {
        return Path.of(System.getProperty("java.home"), "bin", "java").toString();
    }

    static String testClasspath() {
        String surefire = System.getProperty("surefire.test.class.path");
        return surefire != null && !surefire.isBlank() ? surefire : System.getProperty("java.class.path");
    }
}
