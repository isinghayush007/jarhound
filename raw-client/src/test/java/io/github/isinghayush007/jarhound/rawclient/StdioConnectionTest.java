package io.github.isinghayush007.jarhound.rawclient;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class StdioConnectionTest {

    @Test
    void closeLetsAServerThatExitsOnStdinCloseFinish() throws Exception {
        try (StdioConnection connection = TestSupport.connect("happy", Duration.ofSeconds(5))) {
            new McpClient(connection).discover();

            long start = System.nanoTime();
            connection.close();

            assertThat(Duration.ofNanos(System.nanoTime() - start).toMillis()).isLessThan(2_000);
        }
    }

    @Test
    void closeEndsAServerThatIgnoresStdinClose(@TempDir Path dir) {
        assertTimeoutPreemptively(Duration.ofSeconds(8), () -> {
            Path ready = TestSupport.tempReadyFile();
            Path pidFile = dir.resolve("pid");
            StdioConnection connection = StdioConnection.start(
                    TestSupport.fakeServerCommand("stubborn", ready, pidFile.toString()),
                    Duration.ofSeconds(5), null);
            TestSupport.awaitFile(ready);
            TestSupport.awaitFile(pidFile);
            long pid = Long.parseLong(Files.readString(pidFile).trim());
            assertThat(ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false)).isTrue();

            long start = System.nanoTime();
            connection.close();
            long elapsedMs = Duration.ofNanos(System.nanoTime() - start).toMillis();

            assertThat(elapsedMs).isGreaterThanOrEqualTo(1_900);
            assertThat(ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false)).isFalse();
        });
    }
}
