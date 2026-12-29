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
            while (System.nanoTime() < deadline) {
                if (Files.exists(output)) {
                    String content = Files.readString(output, StandardCharsets.UTF_8);
                    if (!content.isEmpty() && content.endsWith("\n")) {
                        return content;
                    }
                }
                Thread.sleep(20);
            }
            throw new AssertionError("The environment probe did not write its output in 20 s");
        } finally {
            process.close();
        }
    }

    private static List<String> envNames(String environment) {
        return environment.lines()
                .map(line -> {
                    int equals = line.indexOf('=');
                    return equals < 0 ? line : line.substring(0, equals);
                })
                .toList();
    }

    @Test
    void childGetsHarmlessVariablesAndNoOthers() throws Exception {
        String extra = System.getenv().keySet().stream()
                .filter(name -> !ServerProcess.isAllowed(name, List.of()))
                .findFirst()
                .orElse(null);
        Assumptions.assumeTrue(extra != null, "no environment variable outside the allowlist to check");

        String environment = probe(List.of());

        assertThat(environment.lines().toList()).contains("PATH=" + System.getenv("PATH"));
        assertThat(envNames(environment))
                .contains("PATH")
                .doesNotContain(extra, "GEMINI_API_KEY", "JARHOUND_LLM_API_KEY", "JARHOUND_LLM_APIKEY");
    }

    @Test
    void childGetsNamesItsOwnEnvListNames() throws Exception {
        String extra = System.getenv().keySet().stream()
                .filter(name -> !ServerProcess.isAllowed(name, List.of()))
                .findFirst()
                .orElse(null);
        Assumptions.assumeTrue(extra != null, "no environment variable outside the allowlist to check");

        String environment = probe(List.of(extra));

        assertThat(envNames(environment)).contains(extra, "PATH");
        assertThat(environment.lines().toList()).contains(extra + "=" + System.getenv(extra));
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

    private static long awaitPid(Path pidFile) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        while (System.nanoTime() < deadline) {
            if (Files.exists(pidFile)) {
                String text = Files.readString(pidFile).trim();
                if (!text.isEmpty()) {
                    try {
                        return Long.parseLong(text);
                    } catch (NumberFormatException ignored) {
                        // The shell is still writing the digits.
                    }
                }
            }
            Thread.sleep(20);
        }
        throw new AssertionError("No pid was written to " + pidFile);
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
        long pid = awaitPid(pidFile);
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
        long pid = awaitPid(pidFile);
        ProcessHandle.of(pid).ifPresent(ProcessHandle::destroyForcibly);
        awaitDead(pid);
        process.close();

        assertThat(Files.readString(log).lines().toList())
                .containsExactly(
                        "run -i --rm --name jarhound-github-killed image stdio",
                        "rm -f jarhound-github-killed");
    }
}
