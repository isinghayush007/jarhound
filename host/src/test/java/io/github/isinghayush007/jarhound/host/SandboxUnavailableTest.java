package io.github.isinghayush007.jarhound.host;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Checks that a missing or stopped Docker gives a clear error quickly, without needing Docker. */
class SandboxUnavailableTest {

    @TempDir
    private Path workDir;

    private record Attempt(long elapsedMs, String type, String message) {
    }

    private Attempt attempt(Map<String, String> environment) throws IOException, InterruptedException {
        Path outFile = workDir.resolve("probe-out.txt");
        Path errFile = workDir.resolve("probe-err.txt");
        ProcessBuilder builder = new ProcessBuilder(
                Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-cp",
                System.getProperty("java.class.path"),
                Probe.class.getName());
        builder.directory(workDir.toFile());
        builder.redirectOutput(outFile.toFile());
        builder.redirectError(errFile.toFile());
        builder.environment().remove("DOCKER_HOST");
        builder.environment().putAll(environment);
        Process process = builder.start();
        try {
            assertThat(process.waitFor(15, TimeUnit.SECONDS)).as("probe finished").isTrue();
        } finally {
            if (process.isAlive()) {
                process.destroyForcibly();
            }
        }
        String out = Files.readString(outFile);
        String err = Files.readString(errFile);
        String line = out.lines()
                .filter(candidate -> candidate.startsWith("ERROR ") || candidate.equals("NO_ERROR"))
                .findFirst()
                .orElse("");
        assertThat(line).as("probe output: %s; stderr: %s", out, err).isNotBlank().isNotEqualTo("NO_ERROR");
        String[] parts = line.split(" ", 4);
        assertThat(parts).as("probe line: %s", line).hasSize(4);
        assertThat(parts[0]).isEqualTo("ERROR");
        return new Attempt(Long.parseLong(parts[1]), parts[2], parts[3]);
    }

    @Test
    void missingDockerGivesAClearErrorWithinTwoSeconds() throws Exception {
        Path emptyPath = Files.createDirectories(workDir.resolve("empty-path"));

        Attempt attempt = attempt(Map.of(
                "PATH", emptyPath.toString(),
                "DOCKER_CLI_HINTS", "false"));

        assertThat(attempt.elapsedMs()).isLessThan(2000);
        assertThat(attempt.message())
                .contains("Docker")
                .containsIgnoringCase("not found");
    }

    @Test
    void DockerThatIsNotRunningGivesAClearErrorWithinTwoSeconds() throws Exception {
        Attempt attempt = attempt(Map.of(
                "DOCKER_HOST", "tcp://127.0.0.1:1",
                "DOCKER_CLI_HINTS", "false"));

        assertThat(attempt.elapsedMs()).isLessThan(2000);
        String lower = attempt.message().toLowerCase(Locale.ROOT);
        assertThat(attempt.message()).contains("Docker");
        assertThat(lower).satisfiesAnyOf(
                message -> assertThat(message).contains("daemon"),
                message -> assertThat(message).contains("connect"),
                message -> assertThat(message).contains("not found"));
    }

    public static class Probe {
        public static void main(String[] args) {
            long start = System.nanoTime();
            try {
                new SandboxSession().run("print('x')", List.of(), (server, tool, arguments) -> null);
                System.out.println("NO_ERROR");
            } catch (RuntimeException e) {
                long elapsed = (System.nanoTime() - start) / 1_000_000;
                String message = String.valueOf(e.getMessage()).replace('\n', ' ').replace('\r', ' ');
                System.out.println("ERROR " + elapsed + " " + e.getClass().getName() + " " + message);
            }
        }
    }
}
