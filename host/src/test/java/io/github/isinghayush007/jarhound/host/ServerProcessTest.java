package io.github.isinghayush007.jarhound.host;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ServerProcessTest {

    @TempDir
    private Path workDir;

    private static List<String> envProbeCommand(Path output) {
        List<String> command = new ArrayList<>();
        command.add(Path.of(System.getProperty("java.home"), "bin", "java").toString());
        command.add("-cp");
        command.add(System.getProperty("java.class.path"));
        command.add(FakeMcpServer.class.getName());
        command.add("envProbe");
        command.add(output.toString());
        return command;
    }

    private String probe(List<String> envNames) throws Exception {
        Path output = workDir.resolve("env-" + System.nanoTime() + ".txt");
        ServerProcess process = ServerProcess.start("probe", envProbeCommand(output), envNames);
        try {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
            while (!Files.exists(output) && System.nanoTime() < deadline) {
                Thread.sleep(20);
            }
            assertThat(output).exists();
            return Files.readString(output, StandardCharsets.UTF_8);
        } finally {
            process.close();
        }
    }

    @Test
    void childGetsHarmlessVariablesAndNoOthers() throws Exception {
        String extra = System.getenv().keySet().stream()
                .filter(name -> !ServerProcess.isAllowed(name, List.of()))
                .findFirst()
                .orElse(null);
        Assumptions.assumeTrue(extra != null, "no environment variable outside the allowlist to check");

        String environment = probe(List.of());

        assertThat(environment)
                .contains("PATH=" + System.getenv("PATH"))
                .doesNotContain("\n" + extra + "=")
                .doesNotContain("\nGEMINI_API_KEY=")
                .doesNotContain("\nJARHOUND_LLM_API_KEY=")
                .doesNotContain("\nJARHOUND_LLM_APIKEY=");
    }

    @Test
    void childGetsNamesItsOwnEnvListNames() throws Exception {
        String extra = System.getenv().keySet().stream()
                .filter(name -> !ServerProcess.isAllowed(name, List.of()))
                .findFirst()
                .orElse(null);
        Assumptions.assumeTrue(extra != null, "no environment variable outside the allowlist to check");

        String environment = probe(List.of(extra));

        assertThat(environment)
                .contains("\n" + extra + "=" + System.getenv(extra) + "\n")
                .contains("PATH=");
    }

    @Test
    void allowlistNamesAndPrefixesAreReusable() {
        assertThat(ServerProcess.isAllowed("PATH", List.of())).isTrue();
        assertThat(ServerProcess.isAllowed("LC_ALL", List.of())).isTrue();
        assertThat(ServerProcess.isAllowed("MAVEN_ARGS", List.of())).isTrue();
        assertThat(ServerProcess.isAllowed("DOCKER_HOST", List.of())).isTrue();
        assertThat(ServerProcess.isAllowed("HTTPS_PROXY", List.of())).isTrue();
        assertThat(ServerProcess.isAllowed("https_proxy", List.of())).isTrue();
        assertThat(ServerProcess.isAllowed("GITHUB_PERSONAL_ACCESS_TOKEN", List.of())).isFalse();
        assertThat(ServerProcess.isAllowed("GITHUB_PERSONAL_ACCESS_TOKEN", List.of("GITHUB_PERSONAL_ACCESS_TOKEN")))
                .isTrue();
        assertThat(ServerProcess.isAllowed("GEMINI_API_KEY", List.of())).isFalse();
        assertThat(ServerProcess.isAllowed("OTHER_SECRET", List.of("GITHUB_PERSONAL_ACCESS_TOKEN")))
                .isFalse();
    }

    private Path fakeDocker(String body) throws Exception {
        Path fake = workDir.resolve("docker");
        Files.writeString(fake, "#!/bin/bash\n" + body);
        assertThat(fake.toFile().setExecutable(true)).isTrue();
        return fake;
    }

    private static void awaitDead(long pid) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false) && System.nanoTime() < deadline) {
            Thread.sleep(20);
        }
        assertThat(ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false)).isFalse();
    }

    @Test
    void closingStopsTheChildAndRemovesItsNamedDockerContainer() throws Exception {
        Path log = workDir.resolve("docker-run.log");
        Path pidFile = workDir.resolve("docker-run.pid");
        Path fakeDocker = fakeDocker("""
                echo "$*" >> "%s"
                if [ "$1" = "run" ]; then
                  echo $$ > "%s"
                  exec sleep 30
                fi
                exit 0
                """.formatted(log, pidFile));
        List<String> command = List.of(
                fakeDocker.toString(), "run", "-i", "--rm", "--name", "jarhound-github-one", "image", "stdio");

        ServerProcess process = ServerProcess.start("github", command, List.of());
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        while (!Files.exists(pidFile) && System.nanoTime() < deadline) {
            Thread.sleep(20);
        }
        assertThat(pidFile).exists();
        long pid = Long.parseLong(Files.readString(pidFile).trim());
        process.close();

        awaitDead(pid);
        assertThat(Files.readString(log).lines().toList())
                .containsExactly(
                        "run -i --rm --name jarhound-github-one image stdio",
                        "rm -f jarhound-github-one");
    }

    @Test
    void closingRemovesTheNamedContainerEvenAfterItsCliProcessWasKilled() throws Exception {
        Path log = workDir.resolve("docker-kill.log");
        Path pidFile = workDir.resolve("docker.pid");
        Path fakeDocker = fakeDocker("""
                echo "$*" >> "%s"
                if [ "$1" = "run" ]; then
                  echo $$ > "%s"
                  exec sleep 30
                fi
                exit 0
                """.formatted(log, pidFile));
        List<String> command = List.of(
                fakeDocker.toString(), "run", "-i", "--rm", "--name", "jarhound-github-killed", "image", "stdio");

        ServerProcess process = ServerProcess.start("github", command, List.of());
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        while (!Files.exists(pidFile) && System.nanoTime() < deadline) {
            Thread.sleep(20);
        }
        assertThat(pidFile).exists();
        long pid = Long.parseLong(Files.readString(pidFile).trim());
        ProcessHandle.of(pid).ifPresent(ProcessHandle::destroyForcibly);
        awaitDead(pid);
        process.close();

        assertThat(Files.readString(log).lines().toList())
                .containsExactly(
                        "run -i --rm --name jarhound-github-killed image stdio",
                        "rm -f jarhound-github-killed");
    }
}
