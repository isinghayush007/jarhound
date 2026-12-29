package io.github.isinghayush007.jarhound.rawclient;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

class MainTest {

    private record CliResult(int exitCode, String stdout, String stderr) {
    }

    @Test
    void runsDiscoverAndListAndPrintsThemReadably() throws Exception {
        CliResult result = runCliWithServer("happy");

        assertThat(result.exitCode()).isZero();
        assertThat(result.stdout())
                .contains("server/discover")
                .contains("fake-server 1.2.3")
                .contains("supportedVersions: 2026-07-28")
                .contains("tools/list (2 tools)")
                .contains("alpha \"Alpha Tool\"")
                .contains("First tool")
                .contains("beta")
                .contains("Second tool");
        assertThat(result.stderr())
                .doesNotContain("sent: {")
                .contains("diagnostics")
                .contains("status=\"Success\"")
                .contains("downstream-mcp-calls=\"3\"")
                .contains("downstream-mcp-failures=\"0\"");
    }

    @Test
    void callsAToolWithJsonArguments() throws Exception {
        CliResult result = runCliWithServer("happy", "--call", "alpha", "{\"message\":\"hello\"}");

        assertThat(result.exitCode()).isZero();
        assertThat(result.stdout())
                .contains("tools/call alpha")
                .contains("text: echo: hello")
                .contains("text: second line")
                .contains("structuredContent:");
        assertThat(result.stderr())
                .contains("tool=\"alpha\"")
                .contains("downstream-mcp-calls=\"4\"")
                .contains("status=\"Success\"");
    }

    @Test
    void listenPrintsAcknowledgementAndResourceUpdate() throws Exception {
        CliResult result = runCliWithServer("listen", "--listen", "repo://orders/pom.xml");

        assertThat(result.exitCode()).isZero();
        assertThat(result.stdout())
                .contains("subscriptions/listen")
                .contains("repo://orders/pom.xml")
                .contains("notification: notifications/subscriptions/acknowledged")
                .contains("notification: notifications/resources/updated")
                .contains("\"uri\" : \"repo://orders/pom.xml\"");
        assertThat(result.stderr()).contains("diagnostics");
    }

    @Test
    void tracesRawMessagesAndPassesServerStderrThrough() throws Exception {
        CliResult result = runCliWithServer("stderr", "--trace");

        assertThat(result.exitCode()).isZero();
        assertThat(result.stdout()).contains("server/discover").contains("tools/list (2 tools)");
        assertThat(result.stderr())
                .contains("sent: {\"jsonrpc\":\"2.0\"")
                .contains("received: {\"jsonrpc\":\"2.0\"")
                .contains("fake-server-stderr-marker");
    }

    @Test
    void reportsProtocolErrorAndExitsNonZero() throws Exception {
        CliResult result = runCliWithServer("protocol-error", "--call", "nope");

        assertThat(result.exitCode()).isEqualTo(1);
        assertThat(result.stderr())
                .contains("Protocol error: JSON-RPC error -32602: Unknown tool: nope")
                .doesNotContain("Tool error")
                .contains("status=\"Failure\"")
                .contains("downstream-mcp-failures=\"1\"");
    }

    @Test
    void reportsToolErrorDifferentlyAndExitsNonZero() throws Exception {
        CliResult result = runCliWithServer("tool-error", "--call", "check");

        assertThat(result.exitCode()).isEqualTo(1);
        assertThat(result.stderr())
                .contains("Tool error (isError=true):")
                .contains("text: Invalid date: must be in the future")
                .doesNotContain("Protocol error")
                .contains("status=\"Failure\"")
                .contains("downstream-mcp-failures=\"1\"")
                .contains("downstream-mcp-errors=\"Tool error\"");
    }

    @Test
    void exitsNonZeroWhenTheServerDies() throws Exception {
        CliResult result = runCliWithServer("die-one");

        assertThat(result.exitCode()).isEqualTo(1);
        assertThat(result.stderr())
                .contains("Protocol error:")
                .contains("exit code 7")
                .contains("status=\"Failure\"");
    }

    @Test
    void rejectsBadCommandLinesWithUsageExitCode() throws Exception {
        CliResult missingSeparator = runCli();
        assertThat(missingSeparator.exitCode()).isEqualTo(2);
        assertThat(missingSeparator.stderr()).contains("Usage:").contains("Missing '--'");

        CliResult badJson = runCliWithServer("happy", "--call", "alpha", "not-json");
        assertThat(badJson.exitCode()).isEqualTo(2);
        assertThat(badJson.stderr()).contains("Invalid JSON arguments");
    }

    private static CliResult runCliWithServer(String scenario, String... options) throws Exception {
        List<String> command = new ArrayList<>();
        command.add(TestSupport.javaExecutable());
        command.add("-cp");
        command.add(System.getProperty("java.class.path"));
        command.add(Main.class.getName());
        command.addAll(List.of(options));
        command.add("--");
        command.addAll(TestSupport.fakeServerCommand(scenario, TestSupport.tempReadyFile()));
        return run(command);
    }

    private static CliResult runCli(String... args) throws Exception {
        List<String> command = new ArrayList<>();
        command.add(TestSupport.javaExecutable());
        command.add("-cp");
        command.add(System.getProperty("java.class.path"));
        command.add(Main.class.getName());
        command.addAll(List.of(args));
        return run(command);
    }

    private static CliResult run(List<String> command) throws Exception {
        Path out = Files.createTempFile("cli-out", ".txt");
        Path err = Files.createTempFile("cli-err", ".txt");
        try {
            Process process = new ProcessBuilder(command)
                    .redirectOutput(out.toFile())
                    .redirectError(err.toFile())
                    .start();
            assertThat(process.waitFor(30, TimeUnit.SECONDS)).isTrue();
            return new CliResult(process.exitValue(), Files.readString(out), Files.readString(err));
        } finally {
            Files.deleteIfExists(out);
            Files.deleteIfExists(err);
        }
    }
}
