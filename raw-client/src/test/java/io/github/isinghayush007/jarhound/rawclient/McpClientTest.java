package io.github.isinghayush007.jarhound.rawclient;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

class McpClientTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final Duration TIMEOUT = Duration.ofSeconds(5);

    @Test
    void matchesAnswersToRequestsByIdWhenAnsweredOutOfOrder() throws Exception {
        try (StdioConnection connection = TestSupport.connect("reverse", TIMEOUT)) {
            McpClient client = new McpClient(connection);
            try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
                Future<McpClient.DiscoverResult> discover = executor.submit(client::discover);
                Future<List<McpClient.Tool>> tools = executor.submit(client::listTools);

                assertThat(discover.get(5, TimeUnit.SECONDS).serverInfo().name()).isEqualTo("fake-server");
                assertThat(tools.get(5, TimeUnit.SECONDS))
                        .extracting(McpClient.Tool::name)
                        .containsExactly("alpha");
            }
        }
    }

    @Test
    void ignoresNotificationsBetweenAnswers() throws Exception {
        try (StdioConnection connection = TestSupport.connect("notify", TIMEOUT)) {
            McpClient client = new McpClient(connection);

            assertThat(client.discover().serverInfo().version()).isEqualTo("1.2.3");
            assertThat(client.listTools()).extracting(McpClient.Tool::name).containsExactly("alpha", "beta");
            assertThat(client.callTool("alpha", JSON.createObjectNode()).isError()).isFalse();
        }
    }

    @Test
    void reportsJsonRpcErrorAsProtocolError() throws Exception {
        try (StdioConnection connection = TestSupport.connect("protocol-error", TIMEOUT)) {
            McpClient client = new McpClient(connection);

            assertThatThrownBy(() -> client.callTool("nope", JSON.createObjectNode()))
                    .isInstanceOf(McpException.class)
                    .hasMessage("JSON-RPC error -32602: Unknown tool: nope");
        }
    }

    @Test
    void reportsToolErrorAsResultWithIsError() throws Exception {
        try (StdioConnection connection = TestSupport.connect("tool-error", TIMEOUT)) {
            McpClient client = new McpClient(connection);

            McpClient.ToolResult result = client.callTool("check", JSON.createObjectNode());

            assertThat(result.isError()).isTrue();
            assertThat(result.content().get(0).get("text").asString())
                    .isEqualTo("Invalid date: must be in the future");
        }
    }

    @Test
    void reportsInputRequiredAsNotSupported() throws Exception {
        try (StdioConnection connection = TestSupport.connect("input-required", TIMEOUT)) {
            McpClient client = new McpClient(connection);

            assertThatThrownBy(() -> client.callTool("alpha", JSON.createObjectNode()))
                    .isInstanceOf(McpException.class)
                    .hasMessageContaining("input_required")
                    .hasMessageContaining("not supported by this client");
        }
    }

    @Test
    void failsEveryOpenRequestWhenServerDies() {
        assertTimeoutPreemptively(Duration.ofSeconds(5), () -> {
            try (StdioConnection connection = TestSupport.connect("die", Duration.ofSeconds(20))) {
                McpClient client = new McpClient(connection);
                try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
                    Future<McpClient.DiscoverResult> discover = executor.submit(client::discover);
                    Future<List<McpClient.Tool>> tools = executor.submit(client::listTools);

                    assertThat(executionFailure(discover))
                            .isInstanceOf(McpException.class)
                            .hasMessageContaining("Server ended")
                            .hasMessageContaining("exit code 7")
                            .hasMessageContaining("server/discover");
                    assertThat(executionFailure(tools))
                            .isInstanceOf(McpException.class)
                            .hasMessageContaining("Server ended")
                            .hasMessageContaining("exit code 7")
                            .hasMessageContaining("tools/list");
                }
            }
        });
    }

    @Test
    void timesOutARequest() {
        assertTimeoutPreemptively(Duration.ofSeconds(5), () -> {
            try (StdioConnection connection = TestSupport.connect("silent", Duration.ofMillis(300))) {
                McpClient client = new McpClient(connection);

                assertThatThrownBy(client::discover)
                        .isInstanceOf(McpException.class)
                        .hasMessage("Request server/discover (id 1) timed out after 300 ms");
            }
        });
    }

    @Test
    void ignoresLateAnswersAfterATimeout() {
        assertTimeoutPreemptively(Duration.ofSeconds(5), () -> {
            try (StdioConnection connection = TestSupport.connect("late", Duration.ofMillis(300))) {
                McpClient client = new McpClient(connection);

                assertThatThrownBy(() -> client.callTool("alpha", JSON.createObjectNode()))
                        .isInstanceOf(McpException.class)
                        .hasMessageContaining("timed out after 300 ms");
                assertThat(client.discover().serverInfo().name()).isEqualTo("fake-server");
                Thread.sleep(700);
                assertThat(client.discover().serverInfo().name()).isEqualTo("fake-server");
            }
        });
    }

    @Test
    void deliversAnAnswerSentJustBeforeTheServerExits() throws Exception {
        try (StdioConnection connection = TestSupport.connect("answer-and-exit", TIMEOUT)) {
            McpClient client = new McpClient(connection);

            assertThat(client.discover().serverInfo().name()).isEqualTo("fake-server");
        }
    }

    @Test
    void deliversALargeAnswerSentJustBeforeTheServerExits() throws Exception {
        try (StdioConnection connection = TestSupport.connect("answer-large-and-exit", TIMEOUT)) {
            McpClient client = new McpClient(connection);

            List<McpClient.Tool> tools = client.listTools();

            assertThat(tools).hasSize(1);
            assertThat(tools.get(0).description()).hasSize(500_000);
        }
    }

    @Test
    void reportsInvalidJsonFromTheServerAsAProtocolError() throws Exception {
        try (StdioConnection connection = TestSupport.connect("invalid-json", TIMEOUT)) {
            McpClient client = new McpClient(connection);

            assertThatThrownBy(client::discover)
                    .isInstanceOf(McpException.class)
                    .hasMessageContaining("Server sent invalid JSON")
                    .hasMessageNotContaining("Server ended");
        }
    }

    @Test
    void followsNextCursorAcrossPages() throws Exception {
        try (StdioConnection connection = TestSupport.connect("happy", TIMEOUT)) {
            List<JsonNode> sent = new CopyOnWriteArrayList<>();
            McpClient client = new McpClient(request -> {
                sent.add(request.deepCopy());
                return connection.send(request);
            });

            List<McpClient.Tool> tools = client.listTools();

            assertThat(tools).extracting(McpClient.Tool::name).containsExactly("alpha", "beta");
            List<JsonNode> listRequests = sent.stream()
                    .filter(request -> request.path("method").asString().equals("tools/list"))
                    .toList();
            assertThat(listRequests).hasSize(2);
            assertThat(listRequests.get(0).path("params").has("cursor")).isFalse();
            assertThat(listRequests.get(1).path("params").get("cursor").asString()).isEqualTo("page-2");
        }
    }

    @Test
    void everyRequestCarriesTheExactMetaFields() throws Exception {
        try (StdioConnection connection = TestSupport.connect("happy", TIMEOUT)) {
            List<JsonNode> sent = new CopyOnWriteArrayList<>();
            McpClient client = new McpClient(request -> {
                sent.add(request.deepCopy());
                return connection.send(request);
            });

            client.discover();
            client.listTools();
            client.callTool("alpha", JSON.createObjectNode().put("message", "hi"));

            assertThat(sent).hasSize(4);
            for (JsonNode request : sent) {
                assertThat(request.get("jsonrpc").asString()).isEqualTo("2.0");
                assertThat(request.get("id").isIntegralNumber()).isTrue();
                JsonNode meta = request.path("params").path("_meta");
                assertThat(meta.properties().stream().map(Map.Entry::getKey))
                        .containsExactlyInAnyOrder(
                                "io.modelcontextprotocol/protocolVersion",
                                "io.modelcontextprotocol/clientInfo",
                                "io.modelcontextprotocol/clientCapabilities");
                assertThat(meta.get("io.modelcontextprotocol/protocolVersion").asString())
                        .isEqualTo("2026-07-28");
                JsonNode clientInfo = meta.get("io.modelcontextprotocol/clientInfo");
                assertThat(clientInfo.path("name").asString()).isNotBlank();
                assertThat(clientInfo.path("version").asString()).isNotBlank();
                JsonNode capabilities = meta.get("io.modelcontextprotocol/clientCapabilities");
                assertThat(capabilities.isObject()).isTrue();
                assertThat(capabilities.size()).isZero();
            }
        }
    }

    @Test
    void listenAsksForAllListChangesAndTheGivenUris() {
        List<JsonNode> sent = new CopyOnWriteArrayList<>();
        McpClient client = new McpClient(new RequestSender() {
            @Override
            public JsonNode send(JsonNode request) {
                throw new UnsupportedOperationException();
            }

            @Override
            public CompletableFuture<JsonNode> sendAsync(JsonNode request) {
                sent.add(request.deepCopy());
                return CompletableFuture.completedFuture(JSON.createObjectNode());
            }
        });

        client.listen(List.of("repo://orders/pom.xml", "repo://services")).join();

        assertThat(sent).hasSize(1);
        JsonNode request = sent.get(0);
        assertThat(request.path("method").asString()).isEqualTo("subscriptions/listen");
        assertThat(request.path("params").path("_meta").path("io.modelcontextprotocol/protocolVersion").asString())
                .isEqualTo("2026-07-28");
        JsonNode notifications = request.path("params").path("notifications");
        assertThat(notifications.path("toolsListChanged").asBoolean()).isTrue();
        assertThat(notifications.path("promptsListChanged").asBoolean()).isTrue();
        assertThat(notifications.path("resourcesListChanged").asBoolean()).isTrue();
        assertThat(notifications.path("resourceSubscriptions").values().stream().map(JsonNode::asString))
                .containsExactly("repo://orders/pom.xml", "repo://services");
    }

    @Test
    void keepsLineBreaksInsideJsonStringsOnOneWireLine() throws Exception {
        try (StdioConnection connection = TestSupport.connect("happy", TIMEOUT)) {
            McpClient client = new McpClient(connection);

            String text = client.callTool("echo", JSON.createObjectNode().put("message", "line one\nline two"))
                    .content().get(0).get("text").asString();

            assertThat(text).isEqualTo("echo: line one\nline two\nsecond line");
        }
    }

    private static Throwable executionFailure(Future<?> future) throws Exception {
        try {
            future.get(4, TimeUnit.SECONDS);
            throw new AssertionError("Expected the request to fail");
        } catch (ExecutionException e) {
            return e.getCause();
        }
    }
}
