package io.github.isinghayush007.jarhound.rawclient;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

final class TestSupport {

    private TestSupport() {
    }

    static String javaExecutable() {
        return Path.of(System.getProperty("java.home"), "bin", "java").toString();
    }

    static List<String> fakeServerCommand(String scenario, Path ready, String... extra) {
        List<String> command = new ArrayList<>();
        command.add(javaExecutable());
        command.add("-cp");
        command.add(System.getProperty("java.class.path"));
        command.add(FakeMcpServer.class.getName());
        command.add(scenario);
        command.add(ready.toString());
        command.addAll(List.of(extra));
        return List.copyOf(command);
    }

    /** Starts a fake server and waits until its JVM is up, so request timeouts start after startup. */
    static StdioConnection connect(String scenario, Duration timeout) throws Exception {
        Path ready = tempReadyFile();
        StdioConnection connection = StdioConnection.start(fakeServerCommand(scenario, ready), timeout, null);
        awaitFile(ready);
        return connection;
    }

    static Path tempReadyFile() throws IOException {
        Path ready = Files.createTempFile("jarhound-fake-ready", ".txt");
        Files.delete(ready);
        return ready;
    }

    static void awaitFile(Path path) throws InterruptedException {
        long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        while (!Files.exists(path)) {
            if (System.nanoTime() > deadline) {
                throw new AssertionError("Timed out waiting for " + path);
            }
            Thread.sleep(10);
        }
    }
}
