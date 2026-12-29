package io.github.isinghayush007.jarhound.advisory;

import static org.assertj.core.api.Assertions.assertThat;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import io.github.isinghayush007.jarhound.common.diagnostics.DiagnosticContext;
import io.github.isinghayush007.jarhound.common.diagnostics.DiagnosticLogger;
import io.github.isinghayush007.jarhound.common.diagnostics.RestClientInterceptor;
import io.modelcontextprotocol.json.McpJsonDefaults;
import io.modelcontextprotocol.modern.McpSchema;
import io.modelcontextprotocol.modern.McpSchema.CallToolResult;
import io.modelcontextprotocol.modern.McpSchema.CacheScope;
import io.modelcontextprotocol.modern.McpSchema.TextContent;
import io.modelcontextprotocol.modern.client.McpClient;
import io.modelcontextprotocol.modern.client.McpSyncClient;
import io.modelcontextprotocol.modern.client.transport.HttpClientMcpTransport;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockserver.integration.ClientAndServer;
import org.mockserver.matchers.MatchType;
import org.mockserver.model.Delay;
import org.mockserver.model.HttpError;
import org.mockserver.model.HttpRequest;
import org.mockserver.model.HttpResponse;
import org.mockserver.model.JsonBody;
import org.mockserver.model.MediaType;
import org.slf4j.LoggerFactory;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.json.JsonMapper;

@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"jarhound.advisory.timeout=300"})
class AdvisoryServerTest {

    private static final ClientAndServer SOURCE = ClientAndServer.startClientAndServer(
            org.mockserver.configuration.Configuration.configuration()
                    .localBoundIP("127.0.0.1")
                    .attemptToProxyIfNoMatchingExpectation(false),
            0);
    private static final ListAppender<ILoggingEvent> LOGS = new ListAppender<>();

    static {
        LOGS.start();
    }

    @DynamicPropertySource
    static void sourceUrls(DynamicPropertyRegistry registry) {
        registry.add("jarhound.advisory.osv-url", () -> "http://127.0.0.1:" + SOURCE.getPort() + "/v1/query");
        registry.add(
                "jarhound.advisory.deps-dev-url",
                () -> "http://127.0.0.1:" + SOURCE.getPort() + "/v3/systems/maven/packages");
    }

    @LocalServerPort
    int port;

    @BeforeEach
    void resetSource() {
        SOURCE.reset();
        // Spring Boot resets Logback when the test context starts, so attach after that.
        Logger logger = (Logger) LoggerFactory.getLogger(DiagnosticLogger.class);
        if (!logger.isAttached(LOGS)) {
            logger.addAppender(LOGS);
        }
        LOGS.list.clear();
    }

    @AfterAll
    static void stopSource() {
        SOURCE.stop();
    }

    @Test
    void listsToolWithSchemasCacheSettingsAndInstructions() {
        McpSyncClient client = client();
        McpSchema.ListToolsResult listing = client.listTools().list();

        assertThat(listing.tools()).hasSize(1);
        McpSchema.Tool tool = listing.tools().get(0);
        assertThat(tool.name()).isEqualTo("query_vulnerabilities");
        assertThat(tool.description())
                .contains("unknown")
                .contains("not that the package is safe");
        assertThat(tool.annotations().readOnlyHint()).isTrue();
        assertThat(tool.annotations().destructiveHint()).isFalse();
        assertThat(tool.annotations().idempotentHint()).isTrue();
        assertThat(tool.inputSchema()).containsEntry("type", "object");
        assertThat(asMap(tool.inputSchema().get("properties"))).containsKeys("package", "version");
        assertThat(asStrings(tool.inputSchema().get("required"))).containsExactly("package", "version");
        assertThat(asMap(tool.outputSchema().get("properties")))
                .containsKeys("package", "version", "status", "vulnerabilities");
        assertThat(asStrings(tool.outputSchema().get("required")))
                .containsExactlyInAnyOrder("package", "version", "status", "vulnerabilities");
        assertThat(asMap(asMap(tool.outputSchema().get("properties")).get("status")).get("enum"))
                .isEqualTo(List.of("vulnerable", "none_known", "unknown"));
        assertThat(listing.ttlMs()).isEqualTo(300_000L);
        assertThat(listing.cacheScope()).isEqualTo(CacheScope.PUBLIC);

        McpSchema.DiscoverResult discovered = client.discover();
        assertThat(discovered.instructions()).isNotBlank();
        assertThat(discovered.supportedVersions()).contains("2026-07-28");
    }

    @Test
    void returnsRecordedLog4jAdvisories() throws IOException {
        stubOsv(jsonResponse(fixture("log4j-core-2.14.1-osv.json")));
        stubDeps("org.apache.logging.log4j:log4j-core", "2.14.1", 200, fixture("log4j-core-2.14.1-deps-dev.json"));

        CallToolResult result = call("org.apache.logging.log4j:log4j-core", "2.14.1");

        assertThat(result.isError()).isNotEqualTo(true);
        Map<String, Object> content = content(result);
        assertThat(content.get("package")).isEqualTo("org.apache.logging.log4j:log4j-core");
        assertThat(content.get("version")).isEqualTo("2.14.1");
        assertThat(content.get("status")).isEqualTo("vulnerable");
        List<Map<String, Object>> vulnerabilities = vulnerabilities(content);
        assertThat(vulnerabilities).hasSize(8);
        assertThat(vulnerabilities)
                .extracting(entry -> entry.get("id"))
                .containsExactly(
                        "GHSA-7rjr-3q55-vv33",
                        "GHSA-jfh8-c2jp-5v3q",
                        "GHSA-p6xc-xr62-6r2g",
                        "GHSA-3pxv-7cmr-fjr4",
                        "GHSA-6hg6-v5c8-fphq",
                        "GHSA-8489-44mv-ggj8",
                        "GHSA-h383-gmxw-35v2",
                        "GHSA-vc5p-v9hr-52mj");
        assertThat(vulnerabilities)
                .filteredOn(entry -> ((List<?>) entry.get("aliases")).contains("CVE-2021-44228"))
                .singleElement()
                .extracting(entry -> entry.get("fixedIn"))
                .isEqualTo("2.15.0");
        assertThat(vulnerabilities)
                .filteredOn(entry -> ((List<?>) entry.get("aliases")).contains("CVE-2021-45046"))
                .singleElement()
                .extracting(entry -> entry.get("fixedIn"))
                .isEqualTo("2.16.0");
        assertSortedBySeverity(vulnerabilities);
        assertConformsToOutputSchema(result);
        assertThat(serializedSize(content)).isLessThan(2_000);

        Map<String, String> line = singleDiagnosticsLine();
        assertThat(line)
                .containsEntry("method", "tools/call")
                .containsEntry("tool", "query_vulnerabilities")
                .containsEntry("status", "Success")
                .containsEntry("downstream-osv-calls", "1")
                .containsEntry("downstream-osv-failures", "0")
                .containsEntry("downstream-deps-dev-calls", "1")
                .containsEntry("downstream-deps-dev-failures", "0");
    }

    @Test
    void returnsRecordedJacksonAdvisories() throws IOException {
        stubOsv(jsonResponse(fixture("jackson-databind-2.9.8-osv.json")));
        stubDeps(
                "com.fasterxml.jackson.core:jackson-databind",
                "2.9.8",
                200,
                fixture("jackson-databind-2.9.8-deps-dev.json"));

        CallToolResult result = call("com.fasterxml.jackson.core:jackson-databind", "2.9.8");

        assertThat(result.isError()).isNotEqualTo(true);
        Map<String, Object> content = content(result);
        assertThat(content.get("status")).isEqualTo("vulnerable");
        List<Map<String, Object>> vulnerabilities = vulnerabilities(content);
        assertThat(vulnerabilities).hasSize(60);
        assertThat(vulnerabilities.get(0))
                .containsEntry("id", "GHSA-4w82-r329-3q67")
                .containsEntry("severity", "CRITICAL")
                .containsEntry("fixedIn", "2.9.10.3");
        assertThat(vulnerabilities.get(59))
                .containsEntry("id", "GHSA-wjgm-6hv5-3cvf")
                .containsEntry("severity", "MODERATE")
                .containsEntry("fixedIn", "2.18.10");
        assertSortedBySeverity(vulnerabilities);
        assertConformsToOutputSchema(result);
        assertThat(serializedSize(content)).isLessThan(12_000);
        assertThat(vulnerabilities)
                .allSatisfy(entry -> assertThat(entry).containsKeys("id", "aliases", "severity", "summary", "fixedIn"));
    }

    @Test
    void returnsNoneKnownWhenBothSourcesKnowVersionAndNoAdvisoryMatches() throws IOException {
        stubOsv(jsonResponse("{}"));
        stubDeps("org.apache.logging.log4j:log4j-core", "2.14.1", 200, fixture("log4j-core-2.14.1-deps-dev.json"));

        CallToolResult result = call("org.apache.logging.log4j:log4j-core", "2.14.1");

        Map<String, Object> content = content(result);
        assertThat(content.get("status")).isEqualTo("none_known");
        assertThat(vulnerabilities(content)).isEmpty();
        assertConformsToOutputSchema(result);
        assertThat(singleDiagnosticsLine())
                .containsEntry("status", "Success")
                .containsEntry("downstream-deps-dev-failures", "0");
    }

    @Test
    void returnsUnknownWhenDepsDevDoesNotKnowVersionEvenIfOsvHasMatches() throws IOException {
        stubOsv(jsonResponse(fixture("log4j-core-banana-osv.json")));
        stubDeps("org.apache.logging.log4j:log4j-core", "banana", 404, "");

        CallToolResult result = call("org.apache.logging.log4j:log4j-core", "banana");

        Map<String, Object> content = content(result);
        assertThat(content.get("status")).isEqualTo("unknown");
        assertThat(vulnerabilities(content)).isEmpty();
        assertConformsToOutputSchema(result);
        assertThat(singleDiagnosticsLine())
                .containsEntry("status", "Success")
                .containsEntry("downstream-osv-failures", "0")
                .containsEntry("downstream-deps-dev-calls", "1")
                .containsEntry("downstream-deps-dev-failures", "0");
    }

    @Test
    void returnsUnknownForBananaPackageName() {
        stubOsv(jsonResponse("{}"));
        stubDeps("org.example:banana", "1.2.3", 404, "");

        CallToolResult result = call("org.example:banana", "1.2.3");

        Map<String, Object> content = content(result);
        assertThat(content.get("status")).isEqualTo("unknown");
        assertThat(vulnerabilities(content)).isEmpty();
        assertConformsToOutputSchema(result);
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "org.apache.logging.log4j/log4j-core",
                "org.apache.logging.log4j:..",
                "org.apache.logging.log4j:log4j core",
                "org.apache%2Flogging.log4j:log4j-core",
                "org.apache.logging.log4j:log4j-core\n",
                "org.apache.logging.log4j:",
                "org.apache.logging.log4j:log4j-core:extra"
            })
    void rejectsBadPackageNamesWithoutCallingSources(String packageName) {
        CallToolResult result = call(packageName, "2.14.1");

        String message = assertCleanError(result);
        assertThat(message).contains("Invalid package");
        assertThat(SOURCE.retrieveRecordedRequests(HttpRequest.request())).isEmpty();
        assertThat(singleDiagnosticsLine())
                .containsEntry("status", "Failure")
                .doesNotContainKey("downstream-osv-calls")
                .doesNotContainKey("downstream-deps-dev-calls");
    }

    @Test
    void errorsWhenOsvIsSlow() throws IOException {
        stubOsv(jsonResponse(fixture("log4j-core-2.14.1-osv.json")).withDelay(Delay.milliseconds(2_000)));
        stubDeps("org.apache.logging.log4j:log4j-core", "2.14.1", 200, fixture("log4j-core-2.14.1-deps-dev.json"));

        CallToolResult result = call("org.apache.logging.log4j:log4j-core", "2.14.1");

        assertThat(assertCleanError(result)).contains("OSV.dev").contains("timed out");
        assertThat(singleDiagnosticsLine())
                .containsEntry("status", "Failure")
                .containsEntry("downstream-osv-failures", "1");
    }

    @Test
    void errorsWhenOsvIsDown() {
        SOURCE.when(HttpRequest.request().withMethod("POST").withPath("/v1/query"))
                .error(HttpError.error().withDropConnection(true));
        stubDeps("org.apache.logging.log4j:log4j-core", "2.14.1", 200, "{}");

        CallToolResult result = call("org.apache.logging.log4j:log4j-core", "2.14.1");

        assertThat(assertCleanError(result)).contains("OSV.dev").contains("could not be reached");
    }

    @Test
    void errorsWhenOsvSendsTextThatIsNotJson() {
        stubOsv(HttpResponse.response("this is not json").withStatusCode(200).withContentType(MediaType.TEXT_PLAIN));
        stubDeps("org.apache.logging.log4j:log4j-core", "2.14.1", 200, "{}");

        CallToolResult result = call("org.apache.logging.log4j:log4j-core", "2.14.1");

        assertThat(assertCleanError(result)).contains("OSV.dev").contains("not valid JSON");
    }

    @Test
    void errorsWhenDepsDevIsSlow() {
        stubOsv(jsonResponse("{}"));
        HttpResponse slow = jsonResponse("{}").withDelay(Delay.milliseconds(2_000));
        SOURCE.when(HttpRequest.request()
                        .withMethod("GET")
                        .withPath(depsPath("org.apache.logging.log4j:log4j-core", "2.14.1")))
                .respond(slow);

        CallToolResult result = call("org.apache.logging.log4j:log4j-core", "2.14.1");

        assertThat(assertCleanError(result)).contains("deps.dev").contains("timed out");
        assertThat(singleDiagnosticsLine())
                .containsEntry("status", "Failure")
                .containsEntry("downstream-deps-dev-failures", "1");
    }

    @Test
    void errorsWhenDepsDevIsDown() {
        stubOsv(jsonResponse("{}"));
        SOURCE.when(HttpRequest.request().withMethod("GET").withPath(depsPath("org.apache.logging.log4j:log4j-core", "2.14.1")))
                .error(HttpError.error().withDropConnection(true));

        CallToolResult result = call("org.apache.logging.log4j:log4j-core", "2.14.1");

        assertThat(assertCleanError(result)).contains("deps.dev").contains("could not be reached");
    }

    @Test
    void errorsWhenDepsDevSendsTextThatIsNotJson() {
        stubOsv(jsonResponse("{}"));
        HttpResponse notJson = HttpResponse.response("this is not json")
                .withStatusCode(200)
                .withContentType(MediaType.TEXT_PLAIN);
        SOURCE.when(HttpRequest.request()
                        .withMethod("GET")
                        .withPath(depsPath("org.apache.logging.log4j:log4j-core", "2.14.1")))
                .respond(notJson);

        CallToolResult result = call("org.apache.logging.log4j:log4j-core", "2.14.1");

        assertThat(assertCleanError(result)).contains("deps.dev").contains("not valid JSON");
    }

    @Test
    void followsNextPageToken() throws IOException {
        String packageName = "org.example:demo";
        String version = "1.2.0";
        String page1 = """
                {"vulns":[{"id":"OSV-1","summary":"first","aliases":["CVE-1"],
                  "database_specific":{"severity":"HIGH"},
                  "affected":[{"package":{"ecosystem":"Maven","name":"org.example:demo"},
                    "ranges":[{"type":"ECOSYSTEM","events":[{"introduced":"1.0.0"},{"fixed":"1.5.0"}]}]}]}],
                 "next_page_token":"page-2"}
                """;
        String page2 = """
                {"vulns":[{"id":"OSV-2","summary":"second","aliases":["CVE-2"],
                  "database_specific":{"severity":"LOW"},
                  "affected":[{"package":{"ecosystem":"Maven","name":"org.example:demo"},
                    "ranges":[{"type":"ECOSYSTEM","events":[{"introduced":"1.0.0"},{"fixed":"2.0.0"}]}]}]}]}
                """;
        Map<String, Object> baseBody = Map.of(
                "package", Map.of("ecosystem", "Maven", "name", packageName),
                "version", version);
        Map<String, Object> secondBody = new LinkedHashMap<>(baseBody);
        secondBody.put("page_token", "page-2");
        SOURCE.when(HttpRequest.request()
                        .withMethod("POST")
                        .withPath("/v1/query")
                        .withBody(JsonBody.json(baseBody, MatchType.STRICT)))
                .respond(jsonResponse(page1));
        SOURCE.when(HttpRequest.request()
                        .withMethod("POST")
                        .withPath("/v1/query")
                        .withBody(JsonBody.json(secondBody, MatchType.STRICT)))
                .respond(jsonResponse(page2));
        stubDeps(packageName, version, 200, "{}");

        CallToolResult result = call(packageName, version);

        Map<String, Object> content = content(result);
        assertThat(content.get("status")).isEqualTo("vulnerable");
        assertThat(vulnerabilities(content))
                .extracting(entry -> entry.get("id"))
                .containsExactly("OSV-1", "OSV-2");
        assertThat(vulnerabilities(content))
                .extracting(entry -> entry.get("fixedIn"))
                .containsExactly("1.5.0", "2.0.0");
        assertThat(singleDiagnosticsLine()).containsEntry("downstream-osv-calls", "2");
        assertThat(SOURCE.retrieveRecordedRequests(
                        HttpRequest.request().withMethod("POST").withPath("/v1/query")))
                .anySatisfy(request -> assertThat(request.getBodyAsString())
                        .contains("page_token")
                        .contains("page-2"));
    }

    @Test
    void errorsAfterTooManyPages() {
        stubOsv(jsonResponse("{\"vulns\":[],\"next_page_token\":\"more\"}"));
        stubDeps("org.example:demo", "1.0.0", 200, "{}");

        CallToolResult result = call("org.example:demo", "1.0.0");

        assertThat(assertCleanError(result)).contains("OSV.dev").contains("more than 10 pages");
        assertThat(singleDiagnosticsLine())
                .containsEntry("status", "Failure")
                .containsEntry("downstream-osv-calls", "10");
    }

    @Test
    void sourceClientsCloseTheirDownstreamCalls() {
        stubOsv(jsonResponse("{}"));
        stubDeps("org.example:demo", "1.0.0", 200, "{}");
        MutableClock clock = new MutableClock();
        DiagnosticContext diagnostics = new DiagnosticContext(clock);
        RestClient restClient = RestClient.builder()
                .requestInterceptor(new RestClientInterceptor())
                .build();
        JsonMapper mapper = JsonMapper.builder().build();
        OsvClient osv = new OsvClient(
                restClient,
                mapper,
                "http://127.0.0.1:" + SOURCE.getPort() + "/v1/query",
                1_000);
        DepsDevClient depsDev = new DepsDevClient(
                restClient,
                mapper,
                "http://127.0.0.1:" + SOURCE.getPort() + "/v3/systems/maven/packages",
                1_000);

        osv.query("org.example:demo", "1.0.0", diagnostics);
        depsDev.knows("org.example:demo", "1.0.0", diagnostics);
        clock.advance(1_000);

        assertThat(diagnostics.snapshot())
                .containsEntry("downstream-osv-calls", "1")
                .containsEntry("downstream-osv-total-ms", "0")
                .containsEntry("downstream-osv-max-ms", "0")
                .containsEntry("downstream-deps-dev-calls", "1")
                .containsEntry("downstream-deps-dev-total-ms", "0")
                .containsEntry("downstream-deps-dev-max-ms", "0");
    }

    @Test
    void rangeEndingWithLastAffectedHasNoFixedVersion() {
        stubOsv(jsonResponse("""
                {"vulns":[{"id":"OSV-LAST","summary":"last affected","aliases":[],
                  "database_specific":{"severity":"HIGH"},
                  "affected":[{"package":{"ecosystem":"Maven","name":"org.example:demo"},
                    "ranges":[
                      {"type":"ECOSYSTEM","events":[{"introduced":"1.0.0"},{"last_affected":"1.4.0"}]},
                      {"type":"ECOSYSTEM","events":[{"introduced":"2.0.0"},{"fixed":"2.5.0"}]}
                    ]}]}]}
                """));
        stubDeps("org.example:demo", "1.2.0", 200, "{}");

        CallToolResult result = call("org.example:demo", "1.2.0");

        Map<String, Object> content = content(result);
        assertThat(content.get("status")).isEqualTo("vulnerable");
        assertThat(vulnerabilities(content)).singleElement()
                .satisfies(entry -> {
                    assertThat(entry).containsKey("fixedIn");
                    assertThat(entry.get("fixedIn")).isNull();
                });
        assertConformsToOutputSchema(result);
    }

    @Test
    void picksTheRangeForTheAskedPackageWhenAnotherPackageIsListedFirstOrPackageIsListedTwice() {
        stubOsv(jsonResponse("""
                {"vulns":[{"id":"OSV-RANGE","summary":"range selection","aliases":[],
                  "database_specific":{"severity":"HIGH"},
                  "affected":[
                    {"package":{"ecosystem":"Maven","name":"org.example:other"},
                      "ranges":[{"type":"ECOSYSTEM","events":[{"introduced":"0"},{"fixed":"9.9.9"}]}]},
                    {"package":{"ecosystem":"Maven","name":"org.example:demo"},
                      "ranges":[{"type":"ECOSYSTEM","events":[{"introduced":"0.5.0"},{"fixed":"0.9.0"}]}]},
                    {"package":{"ecosystem":"Maven","name":"org.example:demo"},
                      "ranges":[{"type":"ECOSYSTEM","events":[{"introduced":"1.0.0"},{"fixed":"1.2.3"}]}]},
                    {"package":{"ecosystem":"Maven","name":"org.example:demo"},
                      "ranges":[{"type":"ECOSYSTEM","events":[{"introduced":"1.0.0"},{"fixed":"2.0.0"}]}]}
                  ]}]}
                """));
        stubDeps("org.example:demo", "1.1.0", 200, "{}");

        CallToolResult result = call("org.example:demo", "1.1.0");

        assertThat(vulnerabilities(content(result))).singleElement()
                .extracting(entry -> entry.get("fixedIn"))
                .isEqualTo("1.2.3");
    }

    @Test
    void leavesOutWithdrawnAdvisoriesSortsBySeverityAndDefaultsSeverityToUnknown() {
        stubOsv(jsonResponse("""
                {"vulns":[
                  {"id":"OSV-WITHDRAWN","summary":"gone","withdrawn":"2024-01-01T00:00:00Z",
                   "database_specific":{"severity":"CRITICAL"},"affected":[]},
                  {"id":"OSV-NOSEV","summary":"no severity","database_specific":{},"affected":[]},
                  {"id":"OSV-LOW","summary":"low one","database_specific":{"severity":"LOW"},"affected":[]},
                  {"id":"OSV-HIGH","summary":"high one","database_specific":{"severity":"HIGH"},"affected":[]}
                ]}
                """));
        stubDeps("org.example:demo", "1.2.0", 200, "{}");

        CallToolResult result = call("org.example:demo", "1.2.0");

        List<Map<String, Object>> vulnerabilities = vulnerabilities(content(result));
        assertThat(vulnerabilities)
                .extracting(entry -> entry.get("id"))
                .containsExactly("OSV-HIGH", "OSV-LOW", "OSV-NOSEV");
        assertThat(vulnerabilities)
                .extracting(entry -> entry.get("severity"))
                .containsExactly("HIGH", "LOW", "UNKNOWN");
    }

    @Test
    void twentyConcurrentCallsGiveTwentyCorrectDiagnosticsLines() throws Exception {
        stubOsv(jsonResponse(fixture("log4j-core-2.14.1-osv.json")));
        stubDeps("org.apache.logging.log4j:log4j-core", "2.14.1", 200, fixture("log4j-core-2.14.1-deps-dev.json"));
        LOGS.list.clear();

        List<Callable<CallToolResult>> calls = new ArrayList<>();
        for (int i = 0; i < 20; i++) {
            calls.add(() -> call("org.apache.logging.log4j:log4j-core", "2.14.1"));
        }
        List<CallToolResult> results;
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<CallToolResult>> futures = executor.invokeAll(calls);
            results = new ArrayList<>();
            for (Future<CallToolResult> future : futures) {
                results.add(future.get());
            }
        }

        assertThat(results).hasSize(20);
        assertThat(results).allSatisfy(result -> {
            assertThat(result.isError()).isNotEqualTo(true);
            Map<String, Object> content = content(result);
            assertThat(content.get("status")).isEqualTo("vulnerable");
            assertThat(vulnerabilities(content)).hasSize(8);
        });
        List<Map<String, String>> lines = diagnosticsLines();
        assertThat(lines).hasSize(20);
        assertThat(lines).allSatisfy(line -> assertThat(line)
                .containsEntry("method", "tools/call")
                .containsEntry("tool", "query_vulnerabilities")
                .containsEntry("status", "Success")
                .containsEntry("downstream-osv-calls", "1")
                .containsEntry("downstream-osv-failures", "0")
                .containsEntry("downstream-deps-dev-calls", "1")
                .containsEntry("downstream-deps-dev-failures", "0")
                .doesNotContainKey("error"));
    }

    @Test
    void refusesAnyOriginAndForeignHostHeaders() throws IOException {
        String foreignOrigin = rawPost("127.0.0.1:" + port, "Origin: https://evil.example\r\n");
        assertThat(foreignOrigin).startsWith("HTTP/1.1 403");

        String sameOrigin = rawPost("127.0.0.1:" + port, "Origin: http://127.0.0.1:" + port + "\r\n");
        assertThat(sameOrigin).startsWith("HTTP/1.1 403");

        String foreignHost = rawPost("evil.example", "");
        assertThat(foreignHost).startsWith("HTTP/1.1 421");
    }

    @Test
    void schemaRejectedCallsReturnCleanErrorsWithoutDiagnosticsLikeWorkspaceServer() {
        List<Map<String, Object>> invalidArguments = List.of(
                Map.of(),
                Map.of("package", "org.example:demo"),
                Map.of("package", "org.example:demo", "version", 2),
                Map.of("package", "org.example:demo", "version", "1.0.0", "extra", true));

        for (Map<String, Object> arguments : invalidArguments) {
            CallToolResult result = client().tool("query_vulnerabilities")
                    .arguments(arguments)
                    .call();
            assertThat(result.isError()).isTrue();
            String text = ((TextContent) result.content().get(0)).text();
            assertThat(text).isNotBlank().doesNotContain("http://", "https://", "127.0.0.1", "Exception");
        }
        assertThat(SOURCE.retrieveRecordedRequests(HttpRequest.request())).isEmpty();
        // The SDK validates arguments before the tool handler, as in workspace-server; only calls
        // that reach the handler log a diagnostics line.
        assertThat(diagnosticsLines()).isEmpty();
    }

    private McpSyncClient client() {
        HttpClientMcpTransport transport =
                HttpClientMcpTransport.builder("http://127.0.0.1:" + port + "/mcp").build();
        return McpClient.sync(transport).build();
    }

    private CallToolResult call(String packageName, String version) {
        return client().tool("query_vulnerabilities")
                .arguments(Map.of("package", packageName, "version", version))
                .call();
    }

    private void stubOsv(HttpResponse response) {
        SOURCE.when(HttpRequest.request().withMethod("POST").withPath("/v1/query"))
                .respond(response);
    }

    private HttpResponse stubDeps(String packageName, String version, int status, String body) {
        HttpResponse response = HttpResponse.response(body)
                .withStatusCode(status)
                .withContentType(MediaType.APPLICATION_JSON);
        SOURCE.when(HttpRequest.request().withMethod("GET").withPath(depsPath(packageName, version)))
                .respond(response);
        return response;
    }

    private static String depsPath(String packageName, String version) {
        return "/v3/systems/maven/packages/" + encode(packageName) + "/versions/" + encode(version);
    }

    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20");
    }

    private static HttpResponse jsonResponse(String body) {
        return HttpResponse.response(body)
                .withStatusCode(200)
                .withContentType(MediaType.APPLICATION_JSON);
    }

    private static String fixture(String name) throws IOException {
        try (InputStream in = AdvisoryServerTest.class.getResourceAsStream("/fixtures/" + name)) {
            assertThat(in).as("fixture %s", name).isNotNull();
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private static Map<String, Object> content(CallToolResult result) {
        assertThat(result.isError()).isNotEqualTo(true);
        assertThat(result.structuredContent()).isInstanceOf(Map.class);
        @SuppressWarnings("unchecked")
        Map<String, Object> content = (Map<String, Object>) result.structuredContent();
        return content;
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> vulnerabilities(Map<String, Object> content) {
        return (List<Map<String, Object>>) content.get("vulnerabilities");
    }

    private static void assertSortedBySeverity(List<Map<String, Object>> vulnerabilities) {
        for (int i = 1; i < vulnerabilities.size(); i++) {
            Map<String, Object> previous = vulnerabilities.get(i - 1);
            Map<String, Object> current = vulnerabilities.get(i);
            int previousRank = severityRank((String) previous.get("severity"));
            int currentRank = severityRank((String) current.get("severity"));
            assertThat(previousRank).isGreaterThanOrEqualTo(currentRank);
            if (previousRank == currentRank) {
                assertThat((String) previous.get("id")).isLessThanOrEqualTo((String) current.get("id"));
            }
        }
    }

    private static int severityRank(String severity) {
        return switch (severity) {
            case "CRITICAL" -> 5;
            case "HIGH" -> 4;
            case "MODERATE", "MEDIUM" -> 3;
            case "LOW" -> 2;
            default -> 1;
        };
    }

    private void assertConformsToOutputSchema(CallToolResult result) {
        McpSchema.Tool tool = client().listTools().list().tools().get(0);
        var validation = McpJsonDefaults.getSchemaValidator().validate(
                tool.outputSchema(), result.structuredContent());
        assertThat(validation.valid()).as("schema validation: %s", validation.errorMessage()).isTrue();
    }

    private static String assertCleanError(CallToolResult result) {
        assertThat(result.isError()).isTrue();
        assertThat(result.content()).hasSize(1);
        String text = ((TextContent) result.content().get(0)).text();
        assertThat(text).isNotBlank();
        assertThat(text).doesNotContain("\n", "\r");
        assertThat(text).doesNotContain("http://", "https://", "127.0.0.1", "Exception", "at ");
        return text;
    }

    private static int serializedSize(Map<String, Object> content) {
        try {
            return McpJsonDefaults.getMapper().writeValueAsString(content).length();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asMap(Object value) {
        return (Map<String, Object>) value;
    }

    @SuppressWarnings("unchecked")
    private static List<String> asStrings(Object value) {
        return (List<String>) value;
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

    private static Map<String, String> singleDiagnosticsLine() {
        List<Map<String, String>> lines = diagnosticsLines();
        assertThat(lines).hasSize(1);
        return lines.get(0);
    }

    private String rawPost(String host, String extraHeaders) throws IOException {
        String body = "{}";
        String request = "POST /mcp HTTP/1.1\r\n"
                + "Host: " + host + "\r\n"
                + extraHeaders
                + "Content-Type: application/json\r\n"
                + "Content-Length: " + body.length() + "\r\n"
                + "Connection: close\r\n\r\n"
                + body;
        try (Socket socket = new Socket("127.0.0.1", port)) {
            socket.setSoTimeout(5_000);
            OutputStream out = socket.getOutputStream();
            out.write(request.getBytes(StandardCharsets.US_ASCII));
            out.flush();
            return new String(socket.getInputStream().readAllBytes(), StandardCharsets.ISO_8859_1);
        }
    }

    private static final class MutableClock extends Clock {

        private long millis;

        void advance(long amount) {
            millis += amount;
        }

        @Override
        public long millis() {
            return millis;
        }

        @Override
        public Instant instant() {
            return Instant.ofEpochMilli(millis);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }
    }
}
