package io.github.isinghayush007.jarhound.host;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.isinghayush007.jarhound.common.diagnostics.DiagnosticContext;
import io.modelcontextprotocol.modern.McpSchema.CallToolResult;
import io.modelcontextprotocol.modern.McpSchema.TextContent;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class ServerConnectionsTest {

    private static HostConfig config(Map<String, HostConfig.Server> servers) {
        return new HostConfig(
                new HostConfig.Llm("http://localhost:1", "", "model", 1000), servers, 10000, 10, 200000);
    }

    private static Terminal terminal(ByteArrayOutputStream out, ByteArrayOutputStream err) {
        return new Terminal(
                InputStream.nullInputStream(),
                new PrintStream(out, true, StandardCharsets.UTF_8),
                new PrintStream(err, true, StandardCharsets.UTF_8));
    }

    @Test
    void sameToolNameOnTwoServersIsQualifiedAndOrderFollowsConfigurationWhenSlowerServerIsFirst() throws Exception {
        try (FakeHttpMcpServer slow = new FakeHttpMcpServer(
                        List.of(FakeHttpMcpServer.Tool.noArgs("echo", "Slow echo", () -> "slow echo")),
                        "Slow instructions.");
                FakeHttpMcpServer fast = new FakeHttpMcpServer(
                        List.of(FakeHttpMcpServer.Tool.noArgs("echo", "Fast echo", () -> "fast echo")),
                        "Fast instructions.")) {
            slow.delayEveryRequest(1500);
            Map<String, HostConfig.Server> servers = new LinkedHashMap<>();
            servers.put("slow", new HostConfig.Server(null, slow.url(), List.of("echo"), List.of(), Map.of()));
            servers.put("fast", new HostConfig.Server(null, fast.url(), List.of("echo"), List.of(), Map.of()));
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            ByteArrayOutputStream err = new ByteArrayOutputStream();
            DiagnosticContext diagnostics = new DiagnosticContext();

            try (ServerConnections connections = new ServerConnections()) {
                connections.connect(config(servers), terminal(out, err), diagnostics);

                assertThat(connections.tools())
                        .extracting(ServerConnections.ExposedTool::qualifiedName)
                        .containsExactly("slow__echo", "fast__echo");
                assertThat(connections.instructions())
                        .extracting(ServerConnections.ServerInstructions::server)
                        .containsExactly("slow", "fast");
                assertThat(connections.instructions())
                        .extracting(ServerConnections.ServerInstructions::text)
                        .containsExactly("Slow instructions.", "Fast instructions.");
                assertThat(Math.abs(slow.firstRequestAt() - fast.firstRequestAt())).isLessThan(1000);

                CallToolResult slowResult = connections.callTool("slow", "echo", Map.of(), diagnostics);
                CallToolResult fastResult = connections.callTool("fast", "echo", Map.of(), diagnostics);
                assertThat(((TextContent) slowResult.content().get(0)).text()).isEqualTo("slow echo");
                assertThat(((TextContent) fastResult.content().get(0)).text()).isEqualTo("fast echo");
            }

            assertThat(err.toString(StandardCharsets.UTF_8)).isEmpty();
            assertThat(diagnostics.snapshot())
                    .containsEntry("status", "Success")
                    .containsEntry("downstream-slow-calls", "3")
                    .containsEntry("downstream-fast-calls", "3");
        }
    }

    @Test
    void silentServerDoesNotHoldStartupPastTheStartupLimitAndOtherServersStay() throws Exception {
        try (FakeHttpMcpServer silent = new FakeHttpMcpServer(
                        List.of(FakeHttpMcpServer.Tool.noArgs("echo", "Silent echo", () -> "silent echo")),
                        "Silent instructions.");
                FakeHttpMcpServer fast = new FakeHttpMcpServer(
                        List.of(FakeHttpMcpServer.Tool.noArgs("echo", "Fast echo", () -> "fast echo")),
                        "Fast instructions.")) {
            silent.delayEveryRequest(60_000);
            Map<String, HostConfig.Server> servers = new LinkedHashMap<>();
            servers.put("silent", new HostConfig.Server(null, silent.url(), List.of("echo"), List.of(), Map.of()));
            servers.put("fast", new HostConfig.Server(null, fast.url(), List.of("echo"), List.of(), Map.of()));
            HostConfig config = new HostConfig(
                    new HostConfig.Llm("http://localhost:1", "", "model", 1000), servers, 120_000, 10, 200000);
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            ByteArrayOutputStream err = new ByteArrayOutputStream();
            DiagnosticContext diagnostics = new DiagnosticContext();
            long started = System.nanoTime();

            try (ServerConnections connections = new ServerConnections(500)) {
                connections.connect(config, terminal(out, err), diagnostics);
                long elapsedMs = (System.nanoTime() - started) / 1_000_000;

                assertThat(ServerConnections.DEFAULT_STARTUP_TIMEOUT_MS).isEqualTo(20_000);
                assertThat(elapsedMs).isGreaterThanOrEqualTo(400L).isLessThan(5000L);
                assertThat(connections.tools())
                        .extracting(ServerConnections.ExposedTool::qualifiedName)
                        .containsExactly("fast__echo");
                assertThat(connections.instructions())
                        .extracting(ServerConnections.ServerInstructions::server)
                        .containsExactly("fast");
            }

            assertThat(err.toString(StandardCharsets.UTF_8).lines().toList())
                    .singleElement()
                    .asString()
                    .startsWith("Server silent did not answer:")
                    .contains("timeout");
            assertThat(diagnostics.snapshot())
                    .containsEntry("status", "Partial Success")
                    .containsEntry("downstream-silent-failures", "1")
                    .containsEntry("downstream-fast-failures", "0");
        }
    }

    @Test
    void serverWithInvalidNameIsRefusedWithOneClearLineAndLeftOut() throws Exception {
        try (FakeHttpMcpServer server = new FakeHttpMcpServer(
                List.of(FakeHttpMcpServer.Tool.noArgs("echo", "Echo", () -> "echo")), "Instructions.")) {
            Map<String, HostConfig.Server> servers = new LinkedHashMap<>();
            servers.put("Bad_Name", new HostConfig.Server(null, server.url(), List.of("echo"), List.of(), Map.of()));
            servers.put("a".repeat(21), new HostConfig.Server(null, server.url(), List.of("echo"), List.of(), Map.of()));
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            ByteArrayOutputStream err = new ByteArrayOutputStream();
            DiagnosticContext diagnostics = new DiagnosticContext();

            try (ServerConnections connections = new ServerConnections()) {
                connections.connect(config(servers), terminal(out, err), diagnostics);

                assertThat(connections.tools()).isEmpty();
                assertThat(connections.instructions()).isEmpty();
            }

            assertThat(err.toString(StandardCharsets.UTF_8).lines().toList())
                    .containsExactlyInAnyOrder(
                            "Server name \"Bad_Name\" is not allowed: names must match ^[a-z0-9-]{1,20}$",
                            "Server name \"" + "a".repeat(21)
                                    + "\" is not allowed: names must match ^[a-z0-9-]{1,20}$");
            assertThat(out.toString(StandardCharsets.UTF_8)).isEmpty();
            assertThat(diagnostics.snapshot()).containsEntry("status", "Partial Success");
        }
    }

    @Test
    void serverWithBothCommandAndUrlOrNeitherIsLeftOutWithOneClearLine() throws Exception {
        try (FakeHttpMcpServer server = new FakeHttpMcpServer(
                List.of(FakeHttpMcpServer.Tool.noArgs("echo", "Echo", () -> "echo")), "Instructions.")) {
            Map<String, HostConfig.Server> servers = new LinkedHashMap<>();
            servers.put("both", new HostConfig.Server(List.of("/no/such/server"), server.url(), List.of("echo"), List.of(), Map.of()));
            servers.put("neither", new HostConfig.Server(null, null, List.of("echo"), List.of(), Map.of()));
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            ByteArrayOutputStream err = new ByteArrayOutputStream();
            DiagnosticContext diagnostics = new DiagnosticContext();

            try (ServerConnections connections = new ServerConnections()) {
                connections.connect(config(servers), terminal(out, err), diagnostics);

                assertThat(connections.tools()).isEmpty();
                assertThat(connections.instructions()).isEmpty();
            }

            assertThat(err.toString(StandardCharsets.UTF_8).lines().toList())
                    .containsExactlyInAnyOrder(
                            "Server both could not start: set either command or url, not both",
                            "Server neither could not start: neither command nor url is configured");
            assertThat(out.toString(StandardCharsets.UTF_8)).isEmpty();
            assertThat(diagnostics.snapshot()).containsEntry("status", "Partial Success");
        }
    }
}
