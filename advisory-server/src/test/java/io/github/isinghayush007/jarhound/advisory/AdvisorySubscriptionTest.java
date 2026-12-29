package io.github.isinghayush007.jarhound.advisory;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import io.github.isinghayush007.jarhound.common.diagnostics.DiagnosticLogger;
import io.modelcontextprotocol.json.McpJsonDefaults;
import io.modelcontextprotocol.modern.McpSchema.CallToolResult;
import io.modelcontextprotocol.modern.McpSchema.ReadResourceResult;
import io.modelcontextprotocol.modern.McpSchema.TextResourceContents;
import io.modelcontextprotocol.modern.client.McpClient;
import io.modelcontextprotocol.modern.client.McpSyncClient;
import io.modelcontextprotocol.modern.client.McpSyncSubscriptionListener;
import io.modelcontextprotocol.modern.client.SubscriptionEvent;
import io.modelcontextprotocol.modern.client.transport.HttpClientMcpTransport;
import java.io.IOException;
import java.net.Socket;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockserver.integration.ClientAndServer;
import org.mockserver.matchers.MatchType;
import org.mockserver.model.Delay;
import org.mockserver.model.HttpRequest;
import org.mockserver.model.HttpResponse;
import org.mockserver.model.JsonBody;
import org.mockserver.model.MediaType;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "jarhound.advisory.timeout=500",
            "jarhound.advisory.recheck-interval=200",
            "spring.ai.mcp.server.modern.keep-alive-interval=100ms"
        })
class AdvisorySubscriptionTest {

    private static final ClientAndServer SOURCE = ClientAndServer.startClientAndServer(
            org.mockserver.configuration.Configuration.configuration()
                    .localBoundIP("127.0.0.1")
                    .attemptToProxyIfNoMatchingExpectation(false),
            0);
    private static final ListAppender<ILoggingEvent> LOGS = new ListAppender<>();
    private static final Path RECORDED_FILE = createRecordedFile();

    static {
        // The server's threads log while a test reads the list.
        LOGS.list = new CopyOnWriteArrayList<>();
        LOGS.start();
    }

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("jarhound.advisory.osv-url", () -> "http://127.0.0.1:" + SOURCE.getPort());
        registry.add("jarhound.advisory.deps-dev-url", () -> "http://127.0.0.1:" + SOURCE.getPort());
        registry.add("jarhound.advisory.recorded-file", RECORDED_FILE::toString);
    }

    @LocalServerPort
    int port;

    @Autowired
    RecordedAdvisories recorded;

    private final List<Subscription> subscriptions = new ArrayList<>();

    @BeforeEach
    void reset() throws IOException {
        SOURCE.reset();
        for (Class<?> logged : List.of(DiagnosticLogger.class, RecordedAdvisories.class)) {
            Logger logger = (Logger) LoggerFactory.getLogger(logged);
            if (!logger.isAttached(LOGS)) {
                logger.addAppender(LOGS);
            }
        }
        LOGS.list.clear();
        writeRecorded("{\"vulns\":[]}");
        awaitUntil(() -> recorded.byId("JARHOUND-DEMO-0001").isEmpty()
                && recorded.byId("JARHOUND-DEMO-0002").isEmpty());
    }

    @AfterEach
    void closeSubscriptions() {
        subscriptions.forEach(Subscription::close);
        subscriptions.clear();
        awaitUntil(AdvisorySubscriptionTest::allStreamsEnded);
    }

    @AfterAll
    static void stopSource() {
        SOURCE.stop();
    }

    @Test
    void findSafeVersionMentionsRecordedAdvisoryWhenItAffectsAnotherVersion() {
        String packageName = "org.example:demo";
        stubPackageList(packageName, "1.1.0", "1.2.0");
        stubQueryBatch(queryBatchResponse("{}", "{}"));
        writeRecorded(recordedFile(recordedAdvisory("JARHOUND-DEMO-0002", packageName, "1.2.0", "1.3.0")));
        awaitUntil(() -> recorded.byId("JARHOUND-DEMO-0002").isPresent());

        CallToolResult result = client().tool("find_safe_version")
                .arguments(Map.of("package", packageName, "version", "1.1.0"))
                .call();

        @SuppressWarnings("unchecked")
        Map<String, Object> content = (Map<String, Object>) result.structuredContent();
        assertThat(content.get("status")).isEqualTo("already_safe");
        assertThat(content.get("newestSafeVersion")).isNull();
        assertThat((String) content.get("reason")).contains("recorded demo advisory");
    }

    @Test
    void unreadableRecordedPathIsWarnedOnce() throws Exception {
        Files.deleteIfExists(RECORDED_FILE);
        Files.createDirectory(RECORDED_FILE);
        try {
            String loggerName = RecordedAdvisories.class.getName();
            awaitUntil(() -> LOGS.list.stream()
                    .anyMatch(event -> loggerName.equals(event.getLoggerName())
                            && event.getFormattedMessage().contains("Could not read the recorded advisory file")));
            Thread.sleep(500);
            assertThat(LOGS.list.stream()
                            .filter(event -> loggerName.equals(event.getLoggerName())
                                    && event.getFormattedMessage().contains("Could not read the recorded advisory file"))
                            .count())
                    .isEqualTo(1);
        } finally {
            Files.deleteIfExists(RECORDED_FILE);
            writeRecorded("{\"vulns\":[]}");
        }
    }

    @Test
    void exampleRecordedFileLoadsAndAffectsCommonsCollections322() throws Exception {
        Path example = Path.of("..", "config", "advisory", "recorded.json");
        if (!Files.exists(example)) {
            example = Path.of("config", "advisory", "recorded.json");
        }
        assertThat(example).exists();
        writeRecorded(Files.readString(example));
        awaitUntil(() -> recorded.byId("JARHOUND-DEMO-0001").isPresent());
        assertThat(recorded.affecting("commons-collections:commons-collections", "3.2.2"))
                .singleElement()
                .satisfies(advisory -> {
                    assertThat(advisory.recorded()).isTrue();
                    assertThat(advisory.id()).isEqualTo("JARHOUND-DEMO-0001");
                });
        assertThat(recorded.affecting("commons-collections:commons-collections", "3.2.3")).isEmpty();
    }

    @Test
    void discoverSaysResourceSubscribeWorks() {
        io.modelcontextprotocol.modern.McpSchema.DiscoverResult discovered = client().discover();
        assertThat(discovered.capabilities().resources().subscribe()).isTrue();
    }

    @Test
    void sendsNoticeWhenAnswerChangesAndReadGivesTheNewAnswer() throws Exception {
        String uri = "vulns://org.example/demo/1.0";
        stubQueryBatch(queryBatchResponse(batchRef("GHSA-old-0001", "2026-01-01T00:00:00Z")));
        stubQuery(advisory("GHSA-old-0001", "org.example:demo", "0", "1.1"));
        stubDeps("org.example:demo", "1.0", 200, "{}");

        Subscription subscription = open(uri);
        awaitSubscribed(subscription);
        awaitRecheck(1);
        assertNoNotice(subscription, 500);

        stubQuery(advisory("GHSA-new-0001", "org.example:demo", "0", "1.1"));
        stubDeps("org.example:demo", "1.0", 200, "{}");
        restubQueryBatch(queryBatchResponse(batchRef("GHSA-new-0001", "2026-01-02T00:00:00Z")));
        awaitNotice(subscription, uri);

        ReadResourceResult resource = client().resource(uri).read();
        String text = resourceText(resource).text();
        assertThat(text).contains("GHSA-new-0001").doesNotContain("GHSA-old-0001");
        Map<?, ?> json = McpJsonDefaults.getMapper().readValue(text, Map.class);
        CallToolResult tool = call("org.example:demo", "1.0");
        assertThat(json).isEqualTo(tool.structuredContent());

        List<Map<String, String>> checks = checkLines();
        assertThat(checks).anySatisfy(line -> assertThat(line)
                .containsEntry("uris", "1")
                .containsEntry("changed", "1")
                .containsEntry("downstream-osv-calls", "2")
                .containsEntry("downstream-deps-dev-calls", "1"));
        subscription.close();
        awaitUntil(() -> streamPhases().contains("stream-end"));
        assertThat(streamPhases()).contains("stream-start", "stream-end");
    }

    @Test
    void sendsNoNoticeWhenIdsAndTimesAreTheSame() throws Exception {
        String uri = "vulns://org.example/demo/1.0";
        stubQueryBatch(queryBatchResponse(batchRef("GHSA-same-0001", "2026-01-01T00:00:00Z")));

        Subscription subscription = open(uri);
        awaitSubscribed(subscription);
        awaitRecheck(1);
        awaitRecheckCount(2);
        assertNoNotice(subscription, 300);
        assertThat(SOURCE.retrieveRecordedRequests(
                        HttpRequest.request().withMethod("POST").withPath("/v1/query")))
                .isEmpty();
    }

    @Test
    void sendsNoticeWhenAdvisoryIsWithdrawn() throws Exception {
        String uri = "vulns://org.example/demo/1.0";
        stubQueryBatch(queryBatchResponse(batchRef("GHSA-gone-0001", "2026-01-01T00:00:00Z")));
        stubQuery(advisory("GHSA-gone-0001", "org.example:demo", "0", "1.1"));
        stubDeps("org.example:demo", "1.0", 200, "{}");

        Subscription subscription = open(uri);
        awaitSubscribed(subscription);
        awaitRecheck(1);

        stubQuery("{}");
        stubDeps("org.example:demo", "1.0", 200, "{}");
        restubQueryBatch(queryBatchResponse(batchRef("GHSA-gone-0001", "2026-01-02T00:00:00Z")));
        awaitNotice(subscription, uri);

        ReadResourceResult resource = client().resource(uri).read();
        Map<?, ?> json = McpJsonDefaults.getMapper().readValue(resourceText(resource).text(), Map.class);
        assertThat(json.get("status")).isEqualTo("none_known");
        assertThat(json.get("vulnerabilities")).asList().isEmpty();
    }

    @Test
    void sourceDownForTwoChecksKeepsKnownAnswerAndRecoversWithChange() throws Exception {
        String uri = "vulns://org.example/demo/1.0";
        stubQueryBatch(queryBatchResponse(batchRef("GHSA-first-0001", "2026-01-01T00:00:00Z")));
        stubQuery(advisory("GHSA-first-0001", "org.example:demo", "0", "1.1"));
        stubDeps("org.example:demo", "1.0", 200, "{}");

        Subscription subscription = open(uri);
        awaitSubscribed(subscription);
        awaitRecheck(1);

        stubQuery(advisory("GHSA-second-0001", "org.example:demo", "0", "1.1"));
        stubDeps("org.example:demo", "1.0", 200, "{}");
        restubQueryBatch(queryBatchResponse(batchRef("GHSA-second-0001", "2026-01-02T00:00:00Z")));
        awaitNotice(subscription, uri);
        String beforeOutage = resourceText(client().resource(uri).read()).text();
        assertThat(beforeOutage).contains("GHSA-second-0001");

        restubQueryBatch(HttpResponse.response("down").withStatusCode(500));
        awaitFailedChecks(2);
        assertNoNotice(subscription, 300);
        assertThat(resourceText(client().resource(uri).read()).text()).isEqualTo(beforeOutage);

        stubQuery(advisory("GHSA-third-0001", "org.example:demo", "0", "1.1"));
        stubDeps("org.example:demo", "1.0", 200, "{}");
        restubQueryBatch(queryBatchResponse(batchRef("GHSA-third-0001", "2026-01-03T00:00:00Z")));
        awaitNotice(subscription, uri);
        assertThat(resourceText(client().resource(uri).read()).text()).contains("GHSA-third-0001");
    }

    @Test
    void twoClientsOneLeavesThenAllLeaveMakesNoMoreRequests() throws Exception {
        String uri = "vulns://org.example/demo/1.0";
        stubQueryBatch(queryBatchResponse(batchRef("GHSA-one-0001", "2026-01-01T00:00:00Z")));
        stubQuery(advisory("GHSA-one-0001", "org.example:demo", "0", "1.1"));
        stubDeps("org.example:demo", "1.0", 200, "{}");

        Subscription first = open(uri);
        Subscription second = open(uri);
        awaitSubscribed(first);
        awaitSubscribed(second);
        awaitRecheck(1);

        first.close();
        awaitUntil(() -> streamEndCount() == 1);
        stubQuery(advisory("GHSA-two-0001", "org.example:demo", "0", "1.1"));
        stubDeps("org.example:demo", "1.0", 200, "{}");
        restubQueryBatch(queryBatchResponse(batchRef("GHSA-two-0001", "2026-01-02T00:00:00Z")));
        awaitNotice(second, uri);

        second.close();
        awaitUntil(AdvisorySubscriptionTest::allStreamsEnded);
        int requestsAfterAllLeft = queryBatchRequestCount();
        Thread.sleep(700);
        assertThat(queryBatchRequestCount()).isEqualTo(requestsAfterAllLeft);
    }

    @Test
    void clientWhoseConnectionBreaksWithoutGoodbyeIsFreed() throws Exception {
        String uri = "vulns://org.example/broken/1.0";
        stubQueryBatch(queryBatchResponse("{}"));
        Socket socket = rawListen(uri);
        awaitSubscribedLine();
        awaitRecheck(1);
        socket.close();
        awaitUntil(() -> streamEndCount() == 1);
        int requestsAfterBreak = queryBatchRequestCount();
        Thread.sleep(700);
        assertThat(queryBatchRequestCount()).isEqualTo(requestsAfterBreak);
    }

    @Test
    void rejectsInvalidUriInFilterAndChecksOnlyValidOnes() throws Exception {
        String valid = "vulns://org.example/demo/1.0";
        stubQueryBatch(queryBatchResponse("{}"));

        Subscription subscription = open(valid, "vulns://bad", "advisory://GHSA-jfh8-c2jp-5v3q", "http://example.test");
        SubscriptionEvent.Subscribed subscribed = awaitSubscribed(subscription);
        assertThat(subscribed.honoured().resourceSubscriptionsOrEmpty()).containsExactly(valid);
        awaitRecheck(1);
        HttpRequest[] requests = SOURCE.retrieveRecordedRequests(
                HttpRequest.request().withMethod("POST").withPath("/v1/querybatch"));
        assertThat(requests).isNotEmpty();
        assertThat(requests[0].getBodyAsString()).contains("org.example:demo").doesNotContain("bad");
    }

    @Test
    void replacingLastListenerDuringReloadDoesNotNotifyTheNewOne() throws Exception {
        String uri = "vulns://org.example/demo/1.0";
        stubQueryBatch(queryBatchResponse(batchRef("GHSA-race-0001", "2026-01-01T00:00:00Z")));
        stubQuery(advisory("GHSA-race-0001", "org.example:demo", "0", "1.1"));
        stubDeps("org.example:demo", "1.0", 200, "{}");
        Subscription first = open(uri);
        awaitSubscribed(first);
        awaitRecheck(1);

        HttpRequest queryRequest = HttpRequest.request().withMethod("POST").withPath("/v1/query");
        SOURCE.clear(queryRequest);
        SOURCE.when(queryRequest)
                .respond(jsonResponse(advisory("GHSA-race-0002", "org.example:demo", "0", "1.1"))
                        .withDelay(Delay.milliseconds(800)));
        stubDeps("org.example:demo", "1.0", 200, "{}");
        restubQueryBatch(queryBatchResponse(batchRef("GHSA-race-0002", "2026-01-02T00:00:00Z")));
        awaitUntil(() -> SOURCE.retrieveRecordedRequests(queryRequest).length > 0);
        first.close();
        awaitUntil(() -> streamEndCount() == 1);
        Subscription second = open(uri);
        awaitSubscribed(second);
        assertNoNotice(second, 1_000);
    }

    @Test
    void batches1500SubscribedUrisIntoTwoQueryBatchRequests() throws Exception {
        List<String> uris = new ArrayList<>();
        List<List<String>> pairs = new ArrayList<>();
        for (int index = 0; index < 1500; index++) {
            String version = "1.0." + index;
            uris.add("vulns://org.example/big/" + version);
            pairs.add(List.of("org.example:big", version));
        }
        uris.sort(String::compareTo);
        pairs.sort(java.util.Comparator.comparing(pair -> pair.get(1)));
        stubExactQueryBatch(
                pairs.subList(0, 1000),
                queryBatchResponse(java.util.Collections.nCopies(1000, "{}").toArray(String[]::new)),
                null);
        stubExactQueryBatch(
                pairs.subList(1000, 1500),
                queryBatchResponse(java.util.Collections.nCopies(500, "{}").toArray(String[]::new)),
                null);

        Subscription subscription = open(uris.toArray(String[]::new));
        awaitSubscribed(subscription);
        awaitRecheck(1500);

        HttpRequest[] requests = SOURCE.retrieveRecordedRequests(
                HttpRequest.request().withMethod("POST").withPath("/v1/querybatch"));
        assertThat(requests.length).isGreaterThanOrEqualTo(2);
        assertThat(occurrences(requests[0].getBodyAsString().replaceAll("\\s+", ""), "\"version\":")).isEqualTo(1000);
        assertThat(occurrences(requests[1].getBodyAsString().replaceAll("\\s+", ""), "\"version\":")).isEqualTo(500);
    }

    @Test
    void subscriptionDuringRunningCheckIsPickedUp() throws Exception {
        String firstUri = "vulns://org.example/first/1.0";
        String secondUri = "vulns://org.example/second/2.0";
        stubExactQueryBatch(
                List.of(List.of("org.example:first", "1.0")),
                queryBatchResponse("{}"),
                Delay.milliseconds(500));
        stubExactQueryBatch(
                List.of(
                        List.of("org.example:first", "1.0"),
                        List.of("org.example:second", "2.0")),
                queryBatchResponse("{}", "{}"),
                null);
        Subscription first = open(firstUri);
        awaitSubscribed(first);
        // Wait for the slow first check to start, then subscribe while it is still running.
        awaitUntil(() -> queryBatchRequestCount() >= 1);
        Subscription second = open(secondUri);
        awaitSubscribed(second);
        awaitRecheck(2);
    }

    @Test
    void recordedAdvisoryIsMarkedEverywhereAndFileChangeNotifiesWithinTwoSeconds() throws Exception {
        String uri = "vulns://commons-collections/commons-collections/3.2.2";
        stubQuery("{}");
        stubDeps("commons-collections:commons-collections", "3.2.2", 200, "{}");
        stubQueryBatch(queryBatchResponse("{}"));

        CallToolResult result = call("commons-collections:commons-collections", "3.2.2");
        ReadResourceResult resource = client().resource(uri).read();
        assertThat(resourceText(resource).text()).doesNotContain("JARHOUND-DEMO-0001");

        Subscription subscription = open(uri);
        awaitSubscribed(subscription);
        awaitRecheck(1);

        long start = System.currentTimeMillis();
        writeRecorded(recordedFile(recordedAdvisory("JARHOUND-DEMO-0001", "commons-collections:commons-collections", "0", "3.2.3")));
        awaitNotice(subscription, uri);
        assertThat(System.currentTimeMillis() - start).isLessThan(2_000);

        Map<?, ?> json = McpJsonDefaults.getMapper().readValue(resourceText(client().resource(uri).read()).text(), Map.class);
        assertThat(json.get("vulnerabilities").toString()).contains("JARHOUND-DEMO-0001").contains("recorded=true");
        CallToolResult toolResult = call("commons-collections:commons-collections", "3.2.2");
        assertThat(toolResult.structuredContent().toString()).contains("JARHOUND-DEMO-0001").contains("recorded=true");
        String markdown = resourceText(client().resource("advisory://JARHOUND-DEMO-0001").read()).text();
        assertThat(markdown).contains("Recorded");

        writeRecorded("{\"vulns\":[");
        Thread.sleep(400);
        assertThat(resourceText(client().resource(uri).read()).text()).contains("JARHOUND-DEMO-0001");
        writeRecorded("");
        Thread.sleep(400);
        assertThat(resourceText(client().resource(uri).read()).text()).contains("JARHOUND-DEMO-0001");

        Files.delete(RECORDED_FILE);
        awaitNotice(subscription, uri);
        writeRecorded("{\"vulns\":[]}");
    }

    @Test
    void fiftyRecordedFileSavesInASecondStayHealthy() throws Exception {
        stubQuery("{}");
        stubDeps("commons-collections:commons-collections", "3.2.2", 200, "{}");
        stubQueryBatch(queryBatchResponse("{}"));

        for (int index = 0; index < 50; index++) {
            writeRecorded(recordedFile(recordedAdvisory("JARHOUND-DEMO-0001", "commons-collections:commons-collections", "0", "3.2.3")));
            Thread.sleep(20);
        }
        awaitUntil(() -> recorded.byId("JARHOUND-DEMO-0001").isPresent());
        CallToolResult result = call("commons-collections:commons-collections", "3.2.2");
        assertThat(result.isError()).isNotEqualTo(true);
        assertThat(result.structuredContent().toString()).contains("JARHOUND-DEMO-0001").contains("recorded=true");
    }

    private Subscription open(String... uris) {
        McpSyncClient client = client();
        BlockingQueue<SubscriptionEvent> events = new LinkedBlockingQueue<>();
        List<Throwable> errors = new CopyOnWriteArrayList<>();
        McpSyncClient.Listening listening = client.listen()
                .resourceUpdates(uris)
                .open(new McpSyncSubscriptionListener() {
                    @Override
                    public void onEvent(SubscriptionEvent event) {
                        events.add(event);
                    }

                    @Override
                    public void onError(Throwable error) {
                        errors.add(error);
                    }
                });
        Subscription subscription = new Subscription(listening, events, errors);
        subscriptions.add(subscription);
        return subscription;
    }

    private static SubscriptionEvent.Subscribed awaitSubscribed(Subscription subscription) throws InterruptedException {
        SubscriptionEvent event = subscription.events().poll(5, TimeUnit.SECONDS);
        assertThat(event).as("errors: %s", subscription.errors()).isInstanceOf(SubscriptionEvent.Subscribed.class);
        return (SubscriptionEvent.Subscribed) event;
    }

    private static void awaitNotice(Subscription subscription, String uri) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 5_000;
        while (System.currentTimeMillis() < deadline) {
            SubscriptionEvent event = subscription.events().poll(50, TimeUnit.MILLISECONDS);
            if (event instanceof SubscriptionEvent.ResourceUpdated updated && updated.uri().equals(uri)) {
                return;
            }
            assertThat(subscription.errors()).isEmpty();
        }
        fail("No resources/updated for " + uri + " within 5 seconds");
    }

    private static void assertNoNotice(Subscription subscription, long millis) throws InterruptedException {
        long deadline = System.currentTimeMillis() + millis;
        while (System.currentTimeMillis() < deadline) {
            SubscriptionEvent event = subscription.events().poll(20, TimeUnit.MILLISECONDS);
            if (event instanceof SubscriptionEvent.ResourceUpdated updated) {
                fail("Unexpected notice for " + updated.uri());
            }
        }
    }

    private void awaitRecheck(int uris) {
        awaitUntil(() -> checkLines().stream()
                .anyMatch(line -> String.valueOf(uris).equals(line.get("uris"))
                        && "Success".equals(line.get("status"))));
    }

    private void awaitRecheckCount(int count) {
        awaitUntil(() -> checkLines().size() >= count);
    }

    private void awaitFailedChecks(int count) {
        awaitUntil(() -> checkLines().stream()
                .filter(line -> "Failure".equals(line.get("status")))
                .count() >= count);
    }

    private void awaitSubscribedLine() {
        awaitUntil(() -> streamPhases().contains("stream-start"));
    }

    private static void awaitUntil(BooleanSupplier condition) {
        long deadline = System.currentTimeMillis() + 5_000;
        while (System.currentTimeMillis() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            try {
                Thread.sleep(25);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                fail("Interrupted while waiting");
            }
        }
        fail("Condition was not met within 5 seconds");
    }

    private static List<Map<String, String>> diagnosticsLines() {
        return LOGS.list.stream()
                .filter(event -> "diagnostics".equals(event.getFormattedMessage()))
                .map(event -> {
                    Map<String, String> line = new LinkedHashMap<>();
                    event.getKeyValuePairs().forEach(pair -> line.put(pair.key, String.valueOf(pair.value)));
                    return line;
                })
                .toList();
    }

    private static List<Map<String, String>> checkLines() {
        return diagnosticsLines().stream()
                .filter(line -> "recheck".equals(line.get("phase")))
                .toList();
    }

    private static List<String> streamPhases() {
        return diagnosticsLines().stream()
                .map(line -> line.get("phase"))
                .filter(phase -> phase != null && phase.startsWith("stream-"))
                .toList();
    }

    private static long streamEndCount() {
        return streamPhases().stream().filter("stream-end"::equals).count();
    }

    private static boolean allStreamsEnded() {
        long starts = streamPhases().stream().filter("stream-start"::equals).count();
        return starts == streamEndCount();
    }

    private CallToolResult call(String packageName, String version) {
        return client().tool("query_vulnerabilities")
                .arguments(Map.of("package", packageName, "version", version))
                .call();
    }

    private McpSyncClient client() {
        HttpClientMcpTransport transport =
                HttpClientMcpTransport.builder("http://127.0.0.1:" + port + "/mcp").build();
        return McpClient.sync(transport).build();
    }

    private static TextResourceContents resourceText(ReadResourceResult result) {
        assertThat(result.contents()).hasSize(1);
        return (TextResourceContents) result.contents().get(0);
    }

    private static HttpResponse jsonResponse(String body) {
        return HttpResponse.response(body)
                .withStatusCode(200)
                .withContentType(MediaType.APPLICATION_JSON);
    }

    private static String queryBatchResponse(String... results) {
        return "{\"results\":[" + String.join(",", results) + "]}";
    }

    private static String batchRef(String id, String modified) {
        return "{\"vulns\":[{\"id\":\"" + id + "\",\"modified\":\"" + modified + "\"}]}";
    }

    private static String advisory(String id, String packageName, String introduced, String fixed) {
        return "{\"vulns\":[{\"id\":\"" + id + "\",\"summary\":\"Advisory " + id + "\",\"aliases\":[],"
                + "\"database_specific\":{\"severity\":\"HIGH\"},"
                + "\"affected\":[{\"package\":{\"ecosystem\":\"Maven\",\"name\":\"" + packageName + "\"},"
                + "\"ranges\":[{\"type\":\"ECOSYSTEM\",\"events\":[{\"introduced\":\"" + introduced + "\"},"
                + "{\"fixed\":\"" + fixed + "\"}]}]}]}]}";
    }

    private static String recordedFile(String... advisories) {
        return "{\"vulns\":[" + String.join(",", advisories) + "]}";
    }

    private static String recordedAdvisory(String id, String packageName, String introduced, String fixed) {
        return "{\"id\":\"" + id + "\",\"summary\":\"Recorded " + id + "\",\"aliases\":[],"
                + "\"modified\":\"2026-01-01T00:00:00Z\","
                + "\"database_specific\":{\"severity\":\"HIGH\"},"
                + "\"affected\":[{\"package\":{\"ecosystem\":\"Maven\",\"name\":\"" + packageName + "\"},"
                + "\"ranges\":[{\"type\":\"ECOSYSTEM\",\"events\":[{\"introduced\":\"" + introduced + "\"},"
                + "{\"fixed\":\"" + fixed + "\"}]}]}]}";
    }

    private void stubQueryBatch(String response) {
        stubQueryBatchStatus(200, response);
    }

    private void stubQueryBatchStatus(int status, String response) {
        restubQueryBatchStatus(status, response);
    }

    private void restubQueryBatch(String response) {
        restubQueryBatchStatus(200, response);
    }

    private void restubQueryBatchStatus(int status, String body) {
        restubQueryBatch(HttpResponse.response(body)
                .withStatusCode(status)
                .withContentType(MediaType.APPLICATION_JSON));
    }

    // Call this after stubbing the details: a recheck that sees the new batch answer asks for them at once.
    private void restubQueryBatch(HttpResponse response) {
        SOURCE.clear(HttpRequest.request().withMethod("POST").withPath("/v1/querybatch"));
        SOURCE.when(HttpRequest.request().withMethod("POST").withPath("/v1/querybatch")).respond(response);
    }

    private void stubExactQueryBatch(
            List<List<String>> packageVersions,
            String response,
            Delay delay) {
        List<Map<String, Object>> queries = packageVersions.stream()
                .map(parts -> {
                    Map<String, Object> query = new LinkedHashMap<>();
                    query.put("package", Map.of("ecosystem", "Maven", "name", parts.get(0)));
                    query.put("version", parts.get(1));
                    return query;
                })
                .toList();
        String body;
        try {
            body = McpJsonDefaults.getMapper().writeValueAsString(Map.of("queries", queries));
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
        HttpResponse httpResponse = jsonResponse(response);
        if (delay != null) {
            httpResponse.withDelay(delay);
        }
        SOURCE.when(HttpRequest.request()
                        .withMethod("POST")
                        .withPath("/v1/querybatch")
                        .withBody(JsonBody.json(body, MatchType.STRICT)))
                .respond(httpResponse);
    }

    private void stubQuery(String response) {
        HttpRequest request = HttpRequest.request().withMethod("POST").withPath("/v1/query");
        SOURCE.clear(request);
        SOURCE.when(request).respond(jsonResponse(response));
    }

    private void stubDeps(String packageName, String version, int status, String body) {
        HttpRequest request =
                HttpRequest.request().withMethod("GET").withPath(depsPath(packageName, version));
        SOURCE.clear(request);
        SOURCE.when(request)
                .respond(HttpResponse.response(body)
                        .withStatusCode(status)
                        .withContentType(MediaType.APPLICATION_JSON));
    }

    private void stubPackageList(String packageName, String... versions) {
        StringBuilder body = new StringBuilder("{\"packageKey\":{\"system\":\"MAVEN\",\"name\":\"")
                .append(packageName)
                .append("\"},\"versions\":[");
        for (int index = 0; index < versions.length; index++) {
            if (index > 0) {
                body.append(',');
            }
            body.append("{\"versionKey\":{\"system\":\"MAVEN\",\"name\":\"")
                    .append(packageName)
                    .append("\",\"version\":\"")
                    .append(versions[index])
                    .append("\"},\"publishedAt\":\"2025-01-01T00:00:00Z\"}");
        }
        body.append("]}");
        HttpRequest request = HttpRequest.request()
                .withMethod("GET")
                .withPath("/v3/systems/maven/packages/" + encode(packageName));
        SOURCE.clear(request);
        SOURCE.when(request).respond(jsonResponse(body.toString()));
    }

    private static String depsPath(String packageName, String version) {
        return "/v3/systems/maven/packages/" + encode(packageName) + "/versions/" + encode(version);
    }

    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20");
    }

    private static int occurrences(String text, String token) {
        return text.split(java.util.regex.Pattern.quote(token), -1).length - 1;
    }

    private int queryBatchRequestCount() {
        return SOURCE.retrieveRecordedRequests(
                        HttpRequest.request().withMethod("POST").withPath("/v1/querybatch"))
                .length;
    }

    private static void writeRecorded(String json) {
        try {
            Files.writeString(RECORDED_FILE, json, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private static Path createRecordedFile() {
        try {
            Path path = Files.createTempFile("jarhound-recorded-", ".json");
            Files.writeString(path, "{\"vulns\":[]}", StandardCharsets.UTF_8);
            return path;
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private Socket rawListen(String uri) throws IOException {
        String body = "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"subscriptions/listen\",\"params\":{"
                + "\"_meta\":{\"io.modelcontextprotocol/protocolVersion\":\"2026-07-28\","
                + "\"io.modelcontextprotocol/clientCapabilities\":{}},"
                + "\"notifications\":{\"resourceSubscriptions\":[\"" + uri + "\"]}}}";
        Socket socket = new Socket("127.0.0.1", port);
        String headers = "POST /mcp HTTP/1.1\r\n"
                + "Host: 127.0.0.1:" + port + "\r\n"
                + "Content-Type: application/json\r\n"
                + "Accept: text/event-stream\r\n"
                + "Mcp-Method: subscriptions/listen\r\n"
                + "Mcp-Protocol-Version: 2026-07-28\r\n"
                + "Content-Length: " + body.getBytes(StandardCharsets.UTF_8).length + "\r\n\r\n";
        socket.getOutputStream().write((headers + body).getBytes(StandardCharsets.UTF_8));
        socket.getOutputStream().flush();
        return socket;
    }

    private record Subscription(
            McpSyncClient.Listening listening,
            BlockingQueue<SubscriptionEvent> events,
            List<Throwable> errors) {

        void close() {
            listening.close();
        }
    }
}
