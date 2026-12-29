package io.github.isinghayush007.jarhound.host;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.isinghayush007.jarhound.common.diagnostics.DiagnosticContext;
import io.modelcontextprotocol.modern.McpSchema.ReadResourceResult;
import io.modelcontextprotocol.modern.McpSchema.TextResourceContents;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.PrintStream;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;

class ServerStreamsTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final HttpClient HTTP = HttpClient.newHttpClient();

    @TempDir
    private Path workDir;

    private static final class ControlledServer implements AutoCloseable {
        final ServerConnections connections;
        final Terminal terminal;
        final ByteArrayOutputStream err;
        private final int port;

        private ControlledServer(
                ServerConnections connections, Terminal terminal, ByteArrayOutputStream err, int port) {
            this.connections = connections;
            this.terminal = terminal;
            this.err = err;
            this.port = port;
        }

        static ControlledServer start(Path directory) throws Exception {
            return start(directory, true, true, List.of("ping", "mutate", "extra"), List.of());
        }

        static ControlledServer start(Path directory, boolean cache, boolean notices) throws Exception {
            return start(directory, cache, notices, List.of("ping", "mutate", "extra"), List.of());
        }

        static ControlledServer start(
                Path directory,
                boolean cache,
                boolean notices,
                List<String> readOnlyTools,
                List<String> approvalTools)
                throws Exception {
            return start(directory, cache, notices, readOnlyTools, approvalTools, 0);
        }

        static ControlledServer start(
                Path directory,
                boolean cache,
                boolean notices,
                List<String> readOnlyTools,
                List<String> approvalTools,
                long initialSubscribeDelayMs)
                throws Exception {
            Path portFile = directory.resolve("control-port-" + System.nanoTime());
            List<String> command = command(portFile, directory, initialSubscribeDelayMs);
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            ByteArrayOutputStream err = new ByteArrayOutputStream();
            Terminal terminal = new Terminal(
                    InputStream.nullInputStream(),
                    new PrintStream(out, true, StandardCharsets.UTF_8),
                    new PrintStream(err, true, StandardCharsets.UTF_8));
            Map<String, HostConfig.Server> servers = new LinkedHashMap<>();
            servers.put("test", new HostConfig.Server(
                    command, null, readOnlyTools, approvalTools, Map.of(), List.of(), true));
            HostConfig config = new HostConfig(
                    new HostConfig.Llm("http://localhost:1", "", "model", 1000),
                    servers,
                    5000,
                    10,
                    200_000,
                    "off",
                    "off",
                    128_000,
                    cache,
                    notices);
            ServerConnections connections = new ServerConnections(5000);
            connections.connect(config, terminal, new DiagnosticContext());
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (System.nanoTime() < deadline) {
                if (Files.exists(portFile) && !Files.readString(portFile).trim().isEmpty()) {
                    int port = Integer.parseInt(Files.readString(portFile).trim());
                    return new ControlledServer(connections, terminal, err, port);
                }
                Thread.sleep(25);
            }
            connections.close();
            throw new AssertionError("Controlled server did not start");
        }

        private static List<String> command(Path portFile, Path directory, long initialSubscribeDelayMs) {
            Path workspace = Path.of(System.getProperty("user.dir"), "..", "workspace-server")
                    .toAbsolutePath()
                    .normalize();
            List<String> command = new ArrayList<>();
            command.add(Path.of(System.getProperty("java.home"), "bin", "java").toString());
            Path logback = workspace.resolve("src/main/resources/logback.xml");
            if (Files.exists(logback)) {
                command.add("-Dlogback.configurationFile=" + logback);
                command.add("-Dlogback.statusListenerClass=ch.qos.logback.core.status.NopStatusListener");
            }
            command.add("-cp");
            command.add(System.getProperty("java.class.path"));
            command.add(ControlledNoticesServer.class.getName());
            command.add(portFile.toString());
            if (initialSubscribeDelayMs > 0) {
                command.add(Long.toString(initialSubscribeDelayMs));
            }
            return command;
        }

        JsonNode stats() {
            try {
                HttpResponse<String> response = HTTP.send(
                        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/stats"))
                                .GET()
                                .build(),
                        HttpResponse.BodyHandlers.ofString());
                return JSON.readTree(response.body());
            } catch (IOException | InterruptedException e) {
                throw new IllegalStateException(e);
            }
        }

        void get(String path) {
            try {
                HttpResponse<String> response = HTTP.send(
                        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                                .GET()
                                .build(),
                        HttpResponse.BodyHandlers.ofString());
                if (response.statusCode() != 200) {
                    throw new IllegalStateException("Control call " + path + " failed: " + response.body());
                }
            } catch (IOException | InterruptedException e) {
                throw new IllegalStateException(e);
            }
        }

        void setText(String uri, String text) {
            get("/set?uri=" + encode(uri) + "&text=" + encode(text));
        }

        String stderr() {
            return err.toString(StandardCharsets.UTF_8);
        }

        void flush() {
            connections.flushNotices(terminal);
        }

        void awaitStreamOpen() {
            await("stream open", 3000, () -> stats().path("activeStreams").intValue() > 0);
        }

        @Override
        public void close() {
            connections.close();
        }
    }

    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    private static String text(ReadResourceResult result) {
        return ((TextResourceContents) result.contents().get(0)).text();
    }

    private static void await(String description, long timeoutMs, BooleanSupplier condition) {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            try {
                Thread.sleep(25);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(e);
            }
        }
        assertThat(condition.getAsBoolean()).as(description).isTrue();
    }

    @Test
    void attachingTwiceReadsOnceAndANoticeDropsOnlyThatUri() throws Exception {
        try (ControlledServer server = ControlledServer.start(workDir)) {
            DiagnosticContext diagnostics = new DiagnosticContext();
            ResultCache.Read<ReadResourceResult> first =
                    server.connections.readResource("test", "res://a", diagnostics);
            ResultCache.Read<ReadResourceResult> second =
                    server.connections.readResource("test", "res://a", diagnostics);
            assertThat(text(first.value())).isEqualTo("alpha one");
            assertThat(second.fromCache()).isTrue();
            assertThat(server.stats().path("readsByUri").path("res://a").intValue()).isEqualTo(1);

            server.get("/notify?uri=res://a");
            await("notice printed", 3000, () -> {
                server.flush();
                return server.stderr().contains("test: res://a changed");
            });

            ResultCache.Read<ReadResourceResult> third =
                    server.connections.readResource("test", "res://a", diagnostics);
            assertThat(text(third.value())).isEqualTo("alpha one");
            assertThat(third.fromCache()).isFalse();
            assertThat(server.stats().path("readsByUri").path("res://a").intValue()).isEqualTo(2);
        }
        await("listen thread ended", 3000, ServerStreamsTest::noListenThreads);
    }

    @Test
    void aNoticeDuringAReadUsesTheOldAnswerOnceAndIsNotKept() throws Exception {
        try (ControlledServer server = ControlledServer.start(workDir)) {
            ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
            try {
                Future<ResultCache.Read<ReadResourceResult>> reading = executor.submit(
                        () -> server.connections.readResource("test", "res://held", new DiagnosticContext()));
                await("server holds the read", 5000, () -> server.stats().path("heldReads").intValue() == 1);

                server.get("/notify?uri=res://held");
                Thread.sleep(250);
                server.setText("res://held", "held two");
                server.get("/release");

                ResultCache.Read<ReadResourceResult> old = reading.get(5, TimeUnit.SECONDS);
                assertThat(text(old.value())).isEqualTo("held one");
                assertThat(old.invalidated()).isTrue();

                server.get("/release");
                ResultCache.Read<ReadResourceResult> fresh =
                        server.connections.readResource("test", "res://held", new DiagnosticContext());
                assertThat(text(fresh.value())).isEqualTo("held two");
                assertThat(fresh.fromCache()).isFalse();
                assertThat(server.stats().path("readsByUri").path("res://held").intValue()).isEqualTo(2);
            } finally {
                executor.shutdownNow();
            }
        }
    }

    @Test
    void aBrokenStreamReopensAndDropsEverythingFromThatServer() throws Exception {
        try (ControlledServer server = ControlledServer.start(workDir)) {
            server.connections.readResource("test", "res://a", new DiagnosticContext());
            server.awaitStreamOpen();
            int listensBefore = server.stats().path("listenRequests").intValue();

            server.get("/break?mode=error");
            await("stream broke", 3000, () -> server.stats().path("activeStreams").intValue() == 0);
            server.setText("res://a", "alpha two");
            server.get("/notify?uri=res://a");

            await("stream reopened", 6000, () -> server.stats().path("listenRequests").intValue()
                    > listensBefore && server.stats().path("activeStreams").intValue() > 0);
            await("cache dropped on reopen", 3000, () -> "alpha two".equals(text(server.connections
                    .readResource("test", "res://a", new DiagnosticContext())
                    .value())));
        }
        await("listen thread ended", 3000, ServerStreamsTest::noListenThreads);
    }

    @Test
    void aServerWhoseStreamNeverOpensAgainKeepsRetryingWithoutHoldingTheHostOpen() throws Exception {
        try (ControlledServer server = ControlledServer.start(workDir)) {
            server.connections.readResource("test", "res://a", new DiagnosticContext());
            server.awaitStreamOpen();
            int before = server.stats().path("listenRequests").intValue();

            server.get("/break?never=1&mode=error");
            await("two retries", 6000, () -> server.stats().path("listenRequests").intValue() >= before + 2);
            assertThat(server.stats().path("activeStreams").intValue()).isZero();
        }
        await("listen thread ended", 3000, ServerStreamsTest::noListenThreads);
    }

    @Test
    void tenThousandNoticesAreHandledAndCoalesced() throws Exception {
        try (ControlledServer server = ControlledServer.start(workDir)) {
            server.connections.readResource("test", "res://a", new DiagnosticContext());
            server.awaitStreamOpen();
            server.get("/notices?uri=res://a&count=10000");
            Thread.sleep(1000);
            server.setText("res://a", "after many");
            ResultCache.Read<ReadResourceResult> read =
                    server.connections.readResource("test", "res://a", new DiagnosticContext());
            assertThat(text(read.value())).isEqualTo("after many");
            await("coalesced line", 3000, () -> {
                server.flush();
                List<String> lines = server.stderr().lines().toList();
                return !lines.isEmpty()
                        && lines.stream().allMatch(line -> line.equals("test: res://a changed"));
            });
            assertThat(server.stderr().lines().count()).isLessThan(20);
        }
    }

    @Test
    void noNoticeArrivesButTtlStillEndsTheCachedResult() throws Exception {
        ControlledServer server = null;
        try {
            server = ControlledServer.start(workDir);
            server.get("/ttl?ms=300");
            server.connections.readResource("test", "res://a", new DiagnosticContext());
            ResultCache.Read<ReadResourceResult> cached =
                    server.connections.readResource("test", "res://a", new DiagnosticContext());
            assertThat(cached.fromCache()).isTrue();
            assertThat(server.stats().path("readsByUri").path("res://a").intValue()).isEqualTo(1);
            Thread.sleep(400);
            ResultCache.Read<ReadResourceResult> expired =
                    server.connections.readResource("test", "res://a", new DiagnosticContext());
            assertThat(expired.fromCache()).isFalse();
            assertThat(server.stats().path("readsByUri").path("res://a").intValue()).isEqualTo(2);
        } finally {
            if (server != null) {
                server.close();
            }
        }
    }

    @Test
    void aResultAfterAMultiRoundReadIsNotCached() throws Exception {
        try (ControlledServer server = ControlledServer.start(workDir)) {
            ResultCache.Read<ReadResourceResult> first =
                    server.connections.readResource("test", "res://round", new DiagnosticContext());
            ResultCache.Read<ReadResourceResult> second =
                    server.connections.readResource("test", "res://round", new DiagnosticContext());
            assertThat(text(first.value())).isEqualTo("round-1");
            assertThat(text(second.value())).isEqualTo("round-2");
            assertThat(second.fromCache()).isFalse();
            assertThat(server.stats().path("roundReads").intValue()).isEqualTo(2);
        }
    }

    @Test
    void bothSwitchesOffSendsEveryReadToTheServerAndOpensNoStream() throws Exception {
        try (ControlledServer server = ControlledServer.start(workDir, false, false)) {
            server.connections.readResource("test", "res://a", new DiagnosticContext());
            server.connections.readResource("test", "res://a", new DiagnosticContext());
            server.connections.readResource("test", "res://b", new DiagnosticContext());
            assertThat(server.stats().path("readsByUri").path("res://a").intValue()).isEqualTo(2);
            assertThat(server.stats().path("readsByUri").path("res://b").intValue()).isEqualTo(1);
            assertThat(server.stats().path("listenRequests").intValue()).isZero();
        }
    }

    @Test
    void noticesSwitchedOffUsesTheCacheByTtlOnly() throws Exception {
        try (ControlledServer server = ControlledServer.start(workDir, true, false)) {
            server.connections.readResource("test", "res://a", new DiagnosticContext());
            assertThat(server.connections.readResource("test", "res://a", new DiagnosticContext())
                            .fromCache())
                    .isTrue();
            assertThat(server.stats().path("readsByUri").path("res://a").intValue()).isEqualTo(1);
            assertThat(server.stats().path("listenRequests").intValue()).isZero();
        }
    }

    @Test
    void runningAToolThatIsNotReadOnlyDropsTheServersResources() throws Exception {
        try (ControlledServer server = ControlledServer.start(
                workDir, true, true, List.of("ping", "extra"), List.of("mutate"))) {
            assertThat(text(server.connections
                            .readResource("test", "res://a", new DiagnosticContext())
                            .value()))
                    .isEqualTo("alpha one");
            server.connections.callTool("test", "mutate", Map.of("text", "mutated one"), new DiagnosticContext());
            ResultCache.Read<ReadResourceResult> read =
                    server.connections.readResource("test", "res://a", new DiagnosticContext());
            assertThat(read.fromCache()).isFalse();
            assertThat(text(read.value())).isEqualTo("mutated one");
            assertThat(server.stats().path("readsByUri").path("res://a").intValue()).isEqualTo(2);
        }
    }

    @Test
    void toolsListChangedUpdatesOfferedTools() throws Exception {
        try (ControlledServer server = ControlledServer.start(workDir)) {
            ToolCalls tools = new ToolCalls(
                    server.connections, server.terminal, HostConfig.ToolSearchMode.OFF, 128_000);
            assertThat(toolNames(tools.definitions())).containsExactly("test__ping", "test__mutate");
            server.awaitStreamOpen();

            server.get("/extra?on=on");
            server.get("/notify?kind=tools_list");
            await("new tool offered", 3000, () -> toolNames(tools.definitions()).contains("test__extra"));
            assertThat(toolNames(tools.definitions()))
                    .containsExactly("test__ping", "test__mutate", "test__extra");

            server.get("/extra?on=off");
            server.get("/notify?kind=tools_list");
            await("gone tool removed", 3000, () -> !toolNames(tools.definitions()).contains("test__extra"));
            assertThat(toolNames(tools.definitions())).containsExactly("test__ping", "test__mutate");
            assertThat(tools.definitions().toString()).doesNotContain("test__extra");
        }
    }

    @Test
    void listNoticesDropListsAndTemplatesWhilePromptsAreDroppedSeparately() throws Exception {
        try (ControlledServer server = ControlledServer.start(workDir)) {
            server.awaitStreamOpen();
            DiagnosticContext diagnostics = new DiagnosticContext();
            server.connections.listResources("test", null, diagnostics);
            server.connections.listResourceTemplates("test", null, diagnostics);
            server.connections.listPrompts("test", null, diagnostics);
            assertThat(server.stats().path("resourcesList").intValue()).isEqualTo(1);
            assertThat(server.stats().path("templatesList").intValue()).isEqualTo(1);
            assertThat(server.stats().path("promptsList").intValue()).isEqualTo(1);
            assertThat(server.connections.listResources("test", null, diagnostics).fromCache())
                    .isTrue();

            server.get("/notify?kind=resources_list");
            await("resource list notice printed", 3000, () -> {
                server.flush();
                return server.stderr().contains("test: resource list changed");
            });
            server.connections.listResources("test", null, diagnostics);
            server.connections.listResourceTemplates("test", null, diagnostics);
            assertThat(server.stats().path("resourcesList").intValue()).isEqualTo(2);
            assertThat(server.stats().path("templatesList").intValue()).isEqualTo(2);
            assertThat(server.connections.listPrompts("test", null, diagnostics).fromCache())
                    .isTrue();

            server.get("/notify?kind=prompts_list");
            await("prompt list notice printed", 3000, () -> {
                server.flush();
                return server.stderr().contains("test: prompt list changed");
            });
            server.connections.listPrompts("test", null, diagnostics);
            assertThat(server.stats().path("promptsList").intValue()).isEqualTo(2);
        }
    }

    @Test
    void aRejectedSubscriptionLivesByTtlAlone() throws Exception {
        try (ControlledServer server = ControlledServer.start(workDir)) {
            server.connections.readResource("test", "res://rejected", new DiagnosticContext());
            ResultCache.Read<ReadResourceResult> cached =
                    server.connections.readResource("test", "res://rejected", new DiagnosticContext());
            assertThat(cached.fromCache()).isTrue();
            assertThat(server.stats().path("readsByUri").path("res://rejected").intValue()).isEqualTo(1);
            assertThat(server.stats().path("lastHonouredUris").toString()).doesNotContain("res://rejected");
        }
    }

    @Test
    void atMostFiftyUrisAreSubscribedAndTheOldestGoes() throws Exception {
        try (ControlledServer server = ControlledServer.start(workDir)) {
            for (int i = 0; i < 51; i++) {
                server.connections.readResource("test", "res://n/" + i, new DiagnosticContext());
            }
            JsonNode requested = server.stats().path("lastRequestedUris");
            assertThat(requested.size()).isEqualTo(50);
            assertThat(requested.toString()).doesNotContain("res://n/0\"").contains("res://n/50");
        }
    }

    @Test
    void noListenThreadIsLeftAfterClose() throws Exception {
        ControlledServer server = ControlledServer.start(workDir);
        try {
            server.connections.readResource("test", "res://a", new DiagnosticContext());
            server.awaitStreamOpen();
        } finally {
            server.close();
        }
        await("listen thread ended", 3000, ServerStreamsTest::noListenThreads);
    }

    @Test
    void attachingASecondResourceKeepsTheFirstCached() throws Exception {
        try (ControlledServer server = ControlledServer.start(workDir)) {
            server.connections.readResource("test", "res://a", new DiagnosticContext());
            server.connections.readResource("test", "res://b", new DiagnosticContext());
            ResultCache.Read<ReadResourceResult> again =
                    server.connections.readResource("test", "res://a", new DiagnosticContext());
            assertThat(again.fromCache()).isTrue();
            assertThat(server.stats().path("readsByUri").path("res://a").intValue()).isEqualTo(1);
            assertThat(server.stats().path("readsByUri").path("res://b").intValue()).isEqualTo(1);
        }
    }

    @Test
    void anApprovalToolCountsAsNotReadOnlyEvenWhenTheServerClaimsReadOnly() throws Exception {
        try (ControlledServer server = ControlledServer.start(
                workDir, true, true, List.of("ping"), List.of("approved"))) {
            server.connections.readResource("test", "res://a", new DiagnosticContext());
            assertThat(server.stats().path("readsByUri").path("res://a").intValue()).isEqualTo(1);
            server.connections.callTool("test", "approved", Map.of(), new DiagnosticContext());
            ResultCache.Read<ReadResourceResult> again =
                    server.connections.readResource("test", "res://a", new DiagnosticContext());
            assertThat(again.fromCache()).isFalse();
            assertThat(server.stats().path("readsByUri").path("res://a").intValue()).isEqualTo(2);
        }
    }

    @Test
    void aReopenedStreamRefreshesToolsEvenWhenTheNoticeWasLost() throws Exception {
        try (ControlledServer server = ControlledServer.start(workDir)) {
            ToolCalls tools = new ToolCalls(
                    server.connections, server.terminal, HostConfig.ToolSearchMode.OFF, 128_000);
            assertThat(toolNames(tools.definitions())).doesNotContain("test__extra");
            server.awaitStreamOpen();
            int beforeList = server.stats().path("toolsList").intValue();
            server.get("/extra?on=on");
            server.get("/break?mode=error");
            await("tools refreshed after reopen", 6000, () -> toolNames(tools.definitions()).contains("test__extra"));
            assertThat(server.stats().path("toolsList").intValue()).isGreaterThan(beforeList);
        }
    }

    @Test
    void aSlowSubscriptionStaysWantedAndIsSentOnTheNextOpen() throws Exception {
        try (ControlledServer server = ControlledServer.start(workDir)) {
            server.awaitStreamOpen();
            server.get("/subscribe-delay?ms=2500");
            ResultCache.Read<ReadResourceResult> read =
                    server.connections.readResource("test", "res://a", new DiagnosticContext());
            assertThat(text(read.value())).isEqualTo("alpha one");
            server.get("/subscribe-delay?ms=0");
            server.connections.readResource("test", "res://a", new DiagnosticContext());
            await("uri requested on the next open", 4000, () ->
                    server.stats().path("lastRequestedUris").toString().contains("res://a"));
        }
    }

    @Test
    void unchangedTextIsNotReplacedButChangedTextIs() throws Exception {
        try (ControlledServer server = ControlledServer.start(workDir)) {
            ServerCatalog catalog = new ServerCatalog(server.connections);
            assertThat(attach(catalog, "Check @test:res://a"))
                    .singleElement()
                    .satisfies(attachment -> {
                        assertThat(attachment.text()).isEqualTo("alpha one");
                        assertThat(attachment.replacesEarlier()).isFalse();
                    });
            server.awaitStreamOpen();
            breakAndWaitReopen(server);
            assertThat(attach(catalog, "Again?")).isEmpty();
            assertThat(server.stats().path("readsByUri").path("res://a").intValue()).isEqualTo(2);

            server.setText("res://a", "alpha two");
            breakAndWaitReopen(server);
            assertThat(attach(catalog, "Again?"))
                    .singleElement()
                    .satisfies(attachment -> {
                        assertThat(attachment.text()).isEqualTo("alpha two");
                        assertThat(attachment.replacesEarlier()).isTrue();
                    });
        }
    }

    @Test
    void aVanishedAttachmentIsReportedOnceAndForgotten() throws Exception {
        try (ControlledServer server = ControlledServer.start(workDir)) {
            ServerCatalog catalog = new ServerCatalog(server.connections);
            attach(catalog, "Check @test:res://a");
            server.get("/gone?uri=res://a&on=on");
            server.connections.resourceUpdated("test", "res://a");
            assertThat(attach(catalog, "Again?"))
                    .singleElement()
                    .satisfies(attachment -> {
                        assertThat(attachment.text()).contains("no longer exists");
                        assertThat(attachment.replacesEarlier()).isTrue();
                    });
            assertThat(attach(catalog, "Again?")).isEmpty();
        }
    }

    @Test
    void aFailedRefreshPrintsOneLinePerServerAndTriesAgainOnTheNextQuestion() throws Exception {
        try (ControlledServer server = ControlledServer.start(workDir)) {
            ServerCatalog catalog = new ServerCatalog(server.connections);
            assertThat(attach(catalog, "Check @test:res://a and @test:res://b")).hasSize(2);
            server.get("/read-error?uri=res://a&on=on");
            server.get("/read-error?uri=res://b&on=on");
            server.connections.resourceUpdated("test", "res://a");
            server.connections.resourceUpdated("test", "res://b");
            assertThat(attach(catalog, "Again?")).isEmpty();
            assertThat(server.stderr().lines().toList())
                    .singleElement()
                    .asString()
                    .contains("Could not refresh");
            assertThat(attach(catalog, "Again?")).isEmpty();
            assertThat(server.stderr().lines().count()).isEqualTo(1);

            server.get("/read-error?uri=res://a&on=off");
            server.get("/read-error?uri=res://b&on=off");
            server.setText("res://a", "alpha two");
            server.setText("res://b", "beta two");
            assertThat(attach(catalog, "Again?"))
                    .hasSize(2)
                    .allSatisfy(attachment -> {
                        assertThat(attachment.text()).contains("two");
                        assertThat(attachment.replacesEarlier()).isTrue();
                    });

            server.get("/read-error?uri=res://a&on=on");
            server.get("/read-error?uri=res://b&on=on");
            server.connections.resourceUpdated("test", "res://a");
            server.connections.resourceUpdated("test", "res://b");
            assertThat(attach(catalog, "Again?")).isEmpty();
            assertThat(server.stderr().lines().count()).isEqualTo(2);
        }
    }

    @Test
    void resourcesListChangedDropsReadsAndMarksAttachmentsStale() throws Exception {
        try (ControlledServer server = ControlledServer.start(workDir)) {
            ServerCatalog catalog = new ServerCatalog(server.connections);
            attach(catalog, "Check @test:res://a");
            server.setText("res://a", "alpha two");
            server.get("/notify?kind=resources_list");
            await("list notice applied", 3000, () -> {
                server.flush();
                return server.stderr().contains("test: resource list changed");
            });
            assertThat(attach(catalog, "Again?"))
                    .singleElement()
                    .satisfies(attachment -> {
                        assertThat(attachment.text()).isEqualTo("alpha two");
                        assertThat(attachment.replacesEarlier()).isTrue();
                    });
        }
    }

    @Test
    void attachWhileBrokenOnlyAddsToWantedAndKeepsTheBackoff() throws Exception {
        try (ControlledServer server = ControlledServer.start(workDir)) {
            server.connections.readResource("test", "res://a", new DiagnosticContext());
            server.awaitStreamOpen();
            server.get("/subscribe-delay?ms=2500");
            server.get("/break?mode=error");
            await("stream broke", 3000, () -> server.stats().path("activeStreams").intValue() == 0);
            int before = server.stats().path("listenRequests").intValue();

            long started = System.nanoTime();
            ResultCache.Read<ReadResourceResult> read =
                    server.connections.readResource("test", "res://b", new DiagnosticContext());
            long elapsedMs = (System.nanoTime() - started) / 1_000_000;
            assertThat(text(read.value())).isEqualTo("beta one");
            assertThat(elapsedMs).isLessThan(1000);
            assertThat(server.stats().path("listenRequests").intValue()).isEqualTo(before);

            Thread.sleep(2200);
            assertThat(server.stats().path("listenRequests").intValue() - before).isLessThanOrEqualTo(1);
        }
    }

    @Test
    void twoConcurrentToolRefreshesFinishInOrder() throws Exception {
        try (ControlledServer server = ControlledServer.start(workDir)) {
            ToolCalls tools = new ToolCalls(
                    server.connections, server.terminal, HostConfig.ToolSearchMode.OFF, 128_000);
            server.awaitStreamOpen();
            int beforeList = server.stats().path("toolsList").intValue();
            server.get("/tools-delay?ms=1500");
            ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
            try {
                Future<?> slow = executor.submit(() -> server.connections.refreshTools("test", new DiagnosticContext()));
                await("first listing started", 3000, () -> server.stats().path("toolsList").intValue() > beforeList);
                server.get("/extra?on=on");
                server.get("/tools-delay?ms=0");
                Future<?> fast = executor.submit(() -> server.connections.refreshTools("test", new DiagnosticContext()));
                slow.get(5, TimeUnit.SECONDS);
                fast.get(5, TimeUnit.SECONDS);
            } finally {
                executor.shutdownNow();
            }
            assertThat(toolNames(tools.definitions())).contains("test__extra");
        }
    }

    @Test
    void aToolChangeInTheSameQuestionMarksThePendingAttachmentStale() throws Exception {
        try (ControlledServer server = ControlledServer.start(
                workDir, true, false, List.of("ping"), List.of("mutate"))) {
            ServerCatalog catalog = new ServerCatalog(server.connections);
            catalog.beginQuestion();
            DiagnosticContext diagnostics = new DiagnosticContext();
            TypedLine.Question question = (TypedLine.Question) TypedLine.parse("Check @test:res://a");
            List<LlmMessages.Attachment> first = catalog.questionAttachments(question, diagnostics);
            assertThat(first).singleElement().satisfies(attachment ->
                    assertThat(attachment.text()).isEqualTo("alpha one"));
            server.connections.callTool("test", "mutate", Map.of("text", "mutated"), diagnostics);
            catalog.commitQuestion();

            assertThat(attach(catalog, "Again?"))
                    .singleElement()
                    .satisfies(attachment -> {
                        assertThat(attachment.text()).isEqualTo("mutated");
                        assertThat(attachment.replacesEarlier()).isTrue();
                    });
        }
    }

    @Test
    void anOlderServerNotFoundCodeIsAlsoReportedOnceAndForgotten() throws Exception {
        try (ControlledServer server = ControlledServer.start(workDir)) {
            ServerCatalog catalog = new ServerCatalog(server.connections);
            attach(catalog, "Check @test:res://b");
            server.get("/gone?uri=res://b&on=on&legacy=on");
            server.connections.resourceUpdated("test", "res://b");
            assertThat(attach(catalog, "Again?"))
                    .singleElement()
                    .satisfies(attachment -> assertThat(attachment.text()).contains("no longer exists"));
            assertThat(attach(catalog, "Again?")).isEmpty();
        }
    }

    @Test
    void aNoticeQueuedOnAReplacedStreamIsNotLost() throws Exception {
        try (ControlledServer server = ControlledServer.start(workDir)) {
            server.connections.readResource("test", "res://a", new DiagnosticContext());
            server.awaitStreamOpen();
            int beforeList = server.stats().path("toolsList").intValue();
            server.get("/tools-delay?ms=2000");
            server.get("/notify?kind=tools_list");
            await("old listener blocked in refresh", 3000, () -> server.stats().path("toolsList").intValue() > beforeList);
            server.setText("res://a", "alpha two");
            server.get("/notify?uri=res://a");
            server.connections.readResource("test", "res://b", new DiagnosticContext());
            Thread.sleep(2500);
            ResultCache.Read<ReadResourceResult> read =
                    server.connections.readResource("test", "res://a", new DiagnosticContext());
            assertThat(text(read.value())).isEqualTo("alpha two");
            assertThat(read.fromCache()).isFalse();
            assertThat(server.stats().path("readsByUri").path("res://a").intValue()).isEqualTo(2);
        }
    }

    @Test
    void aNoticeForAUriNobodyAskedForIsIgnored() throws Exception {
        try (ControlledServer server = ControlledServer.start(workDir)) {
            server.connections.readResource("test", "res://a", new DiagnosticContext());
            server.awaitStreamOpen();
            server.get("/notify?uri=res://nobody");
            Thread.sleep(300);
            server.flush();
            assertThat(server.stderr()).isEmpty();
            assertThat(server.connections.readResource("test", "res://a", new DiagnosticContext())
                            .fromCache())
                    .isTrue();
        }
    }

    @Test
    void attachWaitsForTheInitialSubscriptionBeforeReading() throws Exception {
        try (ControlledServer server = ControlledServer.start(
                workDir, true, true, List.of("ping"), List.of(), 500)) {
            long started = System.nanoTime();
            ResultCache.Read<ReadResourceResult> read =
                    server.connections.readResource("test", "res://a", new DiagnosticContext());
            long elapsedMs = (System.nanoTime() - started) / 1_000_000;
            assertThat(text(read.value())).isEqualTo("alpha one");
            assertThat(elapsedMs).isGreaterThanOrEqualTo(450);
        }
    }

    @Test
    void aNewAlwaysLoadedToolIsCallableByRunCodeWhileItsDescriptionStaysFixed() throws Exception {
        try (ControlledServer server = ControlledServer.start(workDir)) {
            ToolCalls tools = new ToolCalls(
                    server.connections, server.terminal, HostConfig.ToolSearchMode.OFF, 128_000);
            RunCode runCode = new RunCode(tools, server.terminal);
            HostTool hostTool = runCode.hostTool();
            tools.addHostTool(hostTool);
            String description = hostTool.definition().description();
            assertThat(tools.readOnlyFunctions())
                    .noneMatch(function -> function.tool().name().equals("extra"));
            server.awaitStreamOpen();

            server.get("/extra?on=on");
            server.get("/notify?kind=tools_list");
            await("new tool offered", 3000, () -> toolNames(tools.definitions()).contains("test__extra"));
            assertThat(hostTool.definition().description()).isEqualTo(description);
            assertThat(toolDefinition(tools.definitions(), "run_code").path("description").stringValue())
                    .isEqualTo(description);
            assertThat(tools.readOnlyFunctions())
                    .anyMatch(function -> function.tool().name().equals("extra"));
            ToolCalls.Outcome outcome = tools.invoke("test__extra", Map.of(), new DiagnosticContext());
            assertThat(outcome.error()).isNull();
            assertThat(outcome.directText()).isEqualTo("extra result");
        }
    }

    private static java.util.List<LlmMessages.Attachment> attach(ServerCatalog catalog, String line) {
        catalog.beginQuestion();
        try {
            TypedLine.Question question = (TypedLine.Question) TypedLine.parse(line);
            DiagnosticContext diagnostics = new DiagnosticContext();
            java.util.List<LlmMessages.Attachment> attachments =
                    new ArrayList<>(catalog.questionAttachments(question, diagnostics));
            attachments.addAll(catalog.refreshStaleAttachments(diagnostics));
            catalog.commitQuestion();
            return attachments;
        } catch (RuntimeException e) {
            catalog.discardQuestion();
            throw e;
        }
    }

    private static void breakAndWaitReopen(ControlledServer server) {
        int before = server.stats().path("listenRequests").intValue();
        server.get("/break?mode=error");
        await("stream reopened", 6000, () -> server.stats().path("listenRequests").intValue() > before
                && server.stats().path("activeStreams").intValue() > 0);
        try {
            Thread.sleep(150);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static boolean noListenThreads() {
        return Thread.getAllStackTraces().keySet().stream()
                .noneMatch(thread -> thread.getName().startsWith("jarhound-listen-"));
    }

    private static JsonNode toolDefinition(ArrayNode definitions, String name) {
        for (int i = 0; i < definitions.size(); i++) {
            if (name.equals(definitions.get(i).path("function").path("name").stringValue())) {
                return definitions.get(i).path("function");
            }
        }
        throw new AssertionError("Tool " + name + " was not offered");
    }

    private static List<String> toolNames(ArrayNode definitions) {
        List<String> names = new ArrayList<>();
        for (int i = 0; i < definitions.size(); i++) {
            names.add(definitions.get(i).path("function").path("name").stringValue());
        }
        return names;
    }
}
