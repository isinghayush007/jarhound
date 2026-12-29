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
                "jarhound.advisory.osv-batch-url",
                () -> "http://127.0.0.1:" + SOURCE.getPort() + "/v1/querybatch");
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
    void listsToolsWithSchemasCacheSettingsAndInstructions() {
        McpSyncClient client = client();
        McpSchema.ListToolsResult listing = client.listTools().list();

        assertThat(listing.tools())
                .extracting(McpSchema.Tool::name)
                .containsExactlyInAnyOrder("query_vulnerabilities", "list_versions", "find_safe_version");

        McpSchema.Tool tool = tool(listing, "query_vulnerabilities");
        assertThat(tool.description())
                .contains("unknown")
                .contains("not that the package is safe");
        assertThat(tool.annotations().readOnlyHint()).isTrue();
        assertThat(tool.annotations().destructiveHint()).isFalse();
        assertThat(tool.annotations().idempotentHint()).isTrue();
        assertThat(tool.inputSchema()).containsEntry("type", "object").containsEntry("additionalProperties", false);
        assertThat(asMap(tool.inputSchema().get("properties"))).containsOnlyKeys("package", "version");
        assertThat(asStrings(tool.inputSchema().get("required"))).containsExactly("package", "version");
        assertThat(asMap(tool.outputSchema().get("properties")))
                .containsKeys("package", "version", "status", "vulnerabilities");
        assertThat(asStrings(tool.outputSchema().get("required")))
                .containsExactlyInAnyOrder("package", "version", "status", "vulnerabilities");
        assertThat(asMap(asMap(tool.outputSchema().get("properties")).get("status")).get("enum"))
                .isEqualTo(List.of("vulnerable", "none_known", "unknown"));

        McpSchema.Tool listVersions = tool(listing, "list_versions");
        assertThat(listVersions.description()).contains("newest first").contains("unknown");
        assertThat(listVersions.annotations().readOnlyHint()).isTrue();
        assertThat(listVersions.inputSchema()).containsEntry("additionalProperties", false);
        assertThat(asMap(listVersions.inputSchema().get("properties"))).containsOnlyKeys("package");
        assertThat(asStrings(listVersions.inputSchema().get("required"))).containsExactly("package");
        assertThat(asMap(listVersions.outputSchema().get("properties")))
                .containsOnlyKeys("package", "status", "latestStable", "latestPrerelease", "total", "versions");
        assertThat(asStrings(listVersions.outputSchema().get("required")))
                .containsExactlyInAnyOrder(
                        "package", "status", "latestStable", "latestPrerelease", "total", "versions");
        assertThat(asMap(asMap(listVersions.outputSchema().get("properties")).get("status")).get("enum"))
                .isEqualTo(List.of("found", "unknown"));

        McpSchema.Tool findSafeVersion = tool(listing, "find_safe_version");
        assertThat(findSafeVersion.description()).contains("upgrade_available").contains("Pre-releases");
        assertThat(findSafeVersion.annotations().readOnlyHint()).isTrue();
        assertThat(findSafeVersion.inputSchema()).containsEntry("additionalProperties", false);
        assertThat(asMap(findSafeVersion.inputSchema().get("properties"))).containsOnlyKeys("package", "version");
        assertThat(asStrings(findSafeVersion.inputSchema().get("required"))).containsExactly("package", "version");
        assertThat(asMap(findSafeVersion.outputSchema().get("properties")))
                .containsOnlyKeys(
                        "package", "version", "status", "safeVersion", "majorChange", "newestSafeVersion", "reason");
        assertThat(asStrings(findSafeVersion.outputSchema().get("required")))
                .containsExactlyInAnyOrder(
                        "package", "version", "status", "safeVersion", "majorChange", "newestSafeVersion", "reason");
        assertThat(asMap(asMap(findSafeVersion.outputSchema().get("properties")).get("status")).get("enum"))
                .isEqualTo(List.of("already_safe", "upgrade_available", "no_safe_version", "unknown"));

        assertThat(listing.ttlMs()).isEqualTo(300_000L);
        assertThat(listing.cacheScope()).isEqualTo(CacheScope.PUBLIC);

        McpSchema.DiscoverResult discovered = client.discover();
        assertThat(discovered.instructions())
                .contains("query_vulnerabilities")
                .contains("list_versions")
                .contains("find_safe_version");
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
        stubQueryBatch(200, "{\"results\":[{}]}");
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
                "http://127.0.0.1:" + SOURCE.getPort() + "/v1/querybatch",
                1_000);
        DepsDevClient depsDev = new DepsDevClient(
                restClient,
                mapper,
                "http://127.0.0.1:" + SOURCE.getPort() + "/v3/systems/maven/packages",
                1_000);

        osv.query("org.example:demo", "1.0.0", diagnostics);
        osv.safeVersions("org.example:demo", List.of("1.0.0"), diagnostics);
        depsDev.knows("org.example:demo", "1.0.0", diagnostics);
        clock.advance(1_000);

        assertThat(diagnostics.snapshot())
                .containsEntry("downstream-osv-calls", "2")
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

    @Test
    void schemaRejectedVersionToolCallsReturnCleanErrorsWithoutDiagnostics() {
        List<Map<String, Object>> listVersionsInvalid = List.of(
                Map.of(),
                Map.of("package", 2),
                Map.of("package", "org.example:demo", "extra", true),
                Map.of("packageName", "org.example:demo"));
        List<Map<String, Object>> findSafeVersionInvalid = List.of(
                Map.of(),
                Map.of("package", "org.example:demo"),
                Map.of("package", "org.example:demo", "version", 2),
                Map.of("package", "org.example:demo", "version", "1.0.0", "extra", true),
                Map.of("packageName", "org.example:demo", "version", "1.0.0"));

        for (Map<String, Object> arguments : listVersionsInvalid) {
            assertRejectedCleanly("list_versions", arguments);
        }
        for (Map<String, Object> arguments : findSafeVersionInvalid) {
            assertRejectedCleanly("find_safe_version", arguments);
        }
        assertThat(SOURCE.retrieveRecordedRequests(HttpRequest.request())).isEmpty();
        assertThat(diagnosticsLines()).isEmpty();
    }

    private void assertRejectedCleanly(String toolName, Map<String, Object> arguments) {
        CallToolResult result = client().tool(toolName).arguments(arguments).call();
        assertThat(result.isError()).isTrue();
        String text = ((TextContent) result.content().get(0)).text();
        assertThat(text).isNotBlank().doesNotContain("http://", "https://", "127.0.0.1", "Exception");
    }

    @Test
    void listVersionsReturnsNewestFiftyOfRecordedLog4jCorePackage() throws IOException {
        String packageName = "org.apache.logging.log4j:log4j-core";
        stubPackageList(packageName, 200, fixture("log4j-core-package-deps-dev.json"));

        CallToolResult result = listVersions(packageName);

        Map<String, Object> content = content(result);
        assertThat(content)
                .containsEntry("package", packageName)
                .containsEntry("status", "found")
                .containsEntry("latestStable", "2.26.1")
                .containsEntry("latestPrerelease", "3.0.0-beta3")
                .containsEntry("total", 79);
        List<Map<String, Object>> versions = versions(content);
        assertThat(versions).hasSize(50);
        assertThat(versions.get(0))
                .containsEntry("version", "3.0.0-beta3")
                .containsEntry("prerelease", true);
        assertThat(versions.get(4))
                .containsEntry("version", "2.26.1")
                .containsEntry("prerelease", false);
        assertThat(versions).allSatisfy(entry -> assertThat(entry).containsKeys("version", "publishedAt", "prerelease"));
        assertSortedNewestFirst(versions);
        assertConformsToOutputSchema("list_versions", result);
        assertThat(singleDiagnosticsLine())
                .containsEntry("method", "tools/call")
                .containsEntry("tool", "list_versions")
                .containsEntry("status", "Success")
                .containsEntry("downstream-deps-dev-calls", "1")
                .containsEntry("downstream-deps-dev-failures", "0")
                .doesNotContainKey("downstream-osv-calls");
    }

    @Test
    void listVersionsLeavesLatestPrereleaseNullWhenStableIsNewer() throws IOException {
        String packageName = "org.springframework:spring-core";
        stubPackageList(packageName, 200, fixture("spring-core-package-deps-dev.json"));

        CallToolResult result = listVersions(packageName);

        Map<String, Object> content = content(result);
        assertThat(content)
                .containsEntry("status", "found")
                .containsEntry("latestStable", "7.1.1")
                .containsEntry("total", 347);
        assertThat(content.get("latestPrerelease")).isNull();
        List<Map<String, Object>> versions = versions(content);
        assertThat(versions).hasSize(50);
        assertThat(versions.get(0)).containsEntry("version", "7.1.1").containsEntry("prerelease", false);
        assertThat(versions)
                .filteredOn(entry -> entry.get("version").equals("7.1.0-RC2"))
                .singleElement()
                .satisfies(entry -> assertThat(entry).containsEntry("prerelease", true));
        assertConformsToOutputSchema("list_versions", result);
    }

    @Test
    void listVersionsReturnsGuavaLatestStableInMavenOrder() throws IOException {
        String packageName = "com.google.guava:guava";
        stubPackageList(packageName, 200, fixture("guava-package-deps-dev.json"));

        CallToolResult result = listVersions(packageName);

        Map<String, Object> content = content(result);
        assertThat(content)
                .containsEntry("status", "found")
                .containsEntry("latestStable", "33.8.0-jre")
                .containsEntry("total", 162);
        assertThat(content.get("latestPrerelease")).isNull();
        List<Map<String, Object>> versions = versions(content);
        assertThat(versions.get(0)).containsEntry("version", "33.8.0-jre").containsEntry("prerelease", false);
        assertConformsToOutputSchema("list_versions", result);
    }

    @Test
    void listVersionsReturnsUnknownWhenDepsDevDoesNotKnowPackage() {
        stubPackageList("org.example:banana", 404, "package not found");

        CallToolResult result = listVersions("org.example:banana");

        Map<String, Object> content = content(result);
        assertThat(content)
                .containsEntry("package", "org.example:banana")
                .containsEntry("status", "unknown")
                .containsEntry("total", 0);
        assertThat(content.get("latestStable")).isNull();
        assertThat(content.get("latestPrerelease")).isNull();
        assertThat(versions(content)).isEmpty();
        assertConformsToOutputSchema("list_versions", result);
        assertThat(singleDiagnosticsLine())
                .containsEntry("status", "Success")
                .containsEntry("downstream-deps-dev-calls", "1")
                .containsEntry("downstream-deps-dev-failures", "0");
    }

    @Test
    void listVersionsOnPackageWithOnlyPrereleasesHasNoLatestStable() {
        String packageName = "org.example:preview";
        stubPackageList(
                packageName,
                200,
                syntheticPackageList(packageName, List.of("1.0-alpha1", "2.0-beta1")));

        CallToolResult result = listVersions(packageName);

        Map<String, Object> content = content(result);
        assertThat(content)
                .containsEntry("status", "found")
                .containsEntry("latestPrerelease", "2.0-beta1")
                .containsEntry("total", 2);
        assertThat(content.get("latestStable")).isNull();
        assertThat(versions(content))
                .extracting(entry -> entry.get("version"))
                .containsExactly("2.0-beta1", "1.0-alpha1");
        assertThat(versions(content)).allSatisfy(entry -> assertThat(entry).containsEntry("prerelease", true));
        assertConformsToOutputSchema("list_versions", result);
    }

    @ParameterizedTest
    @ValueSource(strings = {"org.example", "org.example:..", "org.example:bad name"})
    void listVersionsRejectsBadPackageNamesWithoutCallingSources(String packageName) {
        CallToolResult result = listVersions(packageName);

        assertThat(assertCleanError(result)).contains("Invalid package");
        assertThat(SOURCE.retrieveRecordedRequests(HttpRequest.request())).isEmpty();
        assertThat(singleDiagnosticsLine())
                .containsEntry("status", "Failure")
                .doesNotContainKey("downstream-deps-dev-calls");
    }

    @ParameterizedTest
    @ValueSource(strings = {"1..0", "1.0/2", "-1", "bad version"})
    void findSafeVersionRejectsBadVersionWithoutCallingSources(String version) {
        CallToolResult result = findSafeVersion("org.example:demo", version);

        assertThat(assertCleanError(result)).contains("Invalid version");
        assertThat(SOURCE.retrieveRecordedRequests(HttpRequest.request())).isEmpty();
        assertThat(singleDiagnosticsLine())
                .containsEntry("status", "Failure")
                .doesNotContainKey("downstream-deps-dev-calls");
    }

    @Test
    void findSafeVersionStaysOnNormalLineForCommonsIo() {
        String packageName = "commons-io:commons-io";
        stubPackageList(
                packageName,
                200,
                syntheticPackageList(packageName, List.of("2.6", "2.14.0", "2.22.0", "20030203.000550")));
        stubQueryBatch(200, "{\"results\":[{\"vulns\":[{\"id\":\"OSV-1\"}]},{},{},{}]}");

        CallToolResult result = findSafeVersion(packageName, "2.6");

        Map<String, Object> content = content(result);
        assertThat(content)
                .containsEntry("status", "upgrade_available")
                .containsEntry("safeVersion", "2.14.0")
                .containsEntry("newestSafeVersion", "2.22.0");
        assertConformsToOutputSchema("find_safe_version", result);
        String batchBody = singleRecordedRequestBody("POST", "/v1/querybatch");
        assertThat(batchBody).contains("\"version\":\"20030203.000550\"");
    }

    @Test
    void listVersionsIgnoresDateVersionsForLatestStableWhenNormalVersionsExist() {
        String packageName = "commons-io:commons-io";
        stubPackageList(
                packageName,
                200,
                syntheticPackageList(packageName, List.of("2.6", "2.14.0", "2.22.0", "20030203.000550")));

        CallToolResult result = listVersions(packageName);

        Map<String, Object> content = content(result);
        assertThat(content)
                .containsEntry("status", "found")
                .containsEntry("latestStable", "2.22.0")
                .containsEntry("total", 4);
        assertThat(content.get("latestPrerelease")).isNull();
        assertThat(versions(content))
                .extracting(entry -> entry.get("version"))
                .containsExactly("20030203.000550", "2.22.0", "2.14.0", "2.6");
        assertConformsToOutputSchema("list_versions", result);
    }

    @Test
    void allDatePackageStillUsesDateFamilyForLatestAndSafeVersion() {
        String packageName = "org.json:json";
        stubPackageList(
                packageName,
                200,
                syntheticPackageList(packageName, List.of("20220320", "20250107", "20260101", "20260201-beta1")));
        stubQueryBatch(200, "{\"results\":[{\"vulns\":[{\"id\":\"OSV-1\"}]},{},{}]}");

        Map<String, Object> listed = content(listVersions(packageName));
        assertThat(listed)
                .containsEntry("status", "found")
                .containsEntry("latestStable", "20260101")
                .containsEntry("latestPrerelease", "20260201-beta1");
        CallToolResult safeResult = findSafeVersion(packageName, "20220320");
        assertThat(content(safeResult))
                .containsEntry("status", "upgrade_available")
                .containsEntry("safeVersion", "20250107")
                .containsEntry("newestSafeVersion", "20260101");
        assertConformsToOutputSchema("find_safe_version", safeResult);
    }

    @Test
    void findSafeVersionFixesRecordedLog4jCore2141() throws IOException {
        String packageName = "org.apache.logging.log4j:log4j-core";
        stubPackageList(packageName, 200, fixture("log4j-core-package-deps-dev.json"));
        stubQueryBatch(200, fixture("log4j-core-2.14.1-batch-osv.json"));

        CallToolResult result = findSafeVersion(packageName, "2.14.1");

        Map<String, Object> content = content(result);
        assertThat(content)
                .containsEntry("package", packageName)
                .containsEntry("version", "2.14.1")
                .containsEntry("status", "upgrade_available")
                .containsEntry("safeVersion", "2.25.4")
                .containsEntry("majorChange", false)
                .containsEntry("newestSafeVersion", "2.26.1");
        assertThat((String) content.get("reason")).isNotBlank().doesNotContain("\n", "\r").endsWith(".");
        assertConformsToOutputSchema("find_safe_version", result);
        String batchBody = singleRecordedRequestBody("POST", "/v1/querybatch");
        assertThat(occurrences(batchBody, "\"version\":")).isEqualTo(28);
        assertThat(batchBody).contains("\"version\":\"2.14.1\"").contains("\"version\":\"2.26.1\"");
        assertThat(batchBody).doesNotContain("3.0.0-beta3").doesNotContain("\"version\":\"2.14.0\"");
        assertThat(singleDiagnosticsLine())
                .containsEntry("method", "tools/call")
                .containsEntry("tool", "find_safe_version")
                .containsEntry("status", "Success")
                .containsEntry("downstream-deps-dev-calls", "1")
                .containsEntry("downstream-deps-dev-failures", "0")
                .containsEntry("downstream-osv-calls", "1")
                .containsEntry("downstream-osv-failures", "0");
    }

    @Test
    void findSafeVersionStaysInGuavaJreLine() throws IOException {
        String packageName = "com.google.guava:guava";
        stubPackageList(packageName, 200, fixture("guava-package-deps-dev.json"));
        stubQueryBatch(200, fixture("guava-31.1-jre-batch-osv.json"));

        CallToolResult result = findSafeVersion(packageName, "31.1-jre");

        Map<String, Object> content = content(result);
        assertThat(content)
                .containsEntry("status", "upgrade_available")
                .containsEntry("safeVersion", "33.7.2-jre")
                .containsEntry("majorChange", true)
                .containsEntry("newestSafeVersion", "33.8.0-jre");
        assertConformsToOutputSchema("find_safe_version", result);
        String batchBody = singleRecordedRequestBody("POST", "/v1/querybatch");
        assertThat(batchBody)
                .contains("\"version\":\"31.1-jre\"")
                .contains("\"version\":\"33.8.0-jre\"")
                .contains("\"version\":\"33.8.0-android\"");
    }

    @Test
    void findSafeVersionNoSafeNamesAnotherLineInReason() throws IOException {
        String packageName = "com.google.guava:guava";
        stubPackageList(packageName, 200, fixture("guava-package-deps-dev.json"));
        stubQueryBatch(200, fixture("guava-20.0-batch-osv.json"));

        CallToolResult result = findSafeVersion(packageName, "20.0");

        Map<String, Object> content = content(result);
        assertThat(content).containsEntry("status", "no_safe_version");
        assertThat(content.get("safeVersion")).isNull();
        assertThat(content.get("newestSafeVersion")).isNull();
        assertThat(content.get("majorChange")).isNull();
        assertThat((String) content.get("reason"))
                .isEqualTo("No stable version above 20.0 in the same line of builds is known to be safe, but "
                        + "33.8.0-jre, from another line of builds, is safe.");
        assertConformsToOutputSchema("find_safe_version", result);
    }

    @Test
    void findSafeVersionDoesNotLeavePostgresqlJreLine() throws IOException {
        String packageName = "org.postgresql:postgresql";
        stubPackageList(packageName, 200, fixture("postgresql-package-deps-dev.json"));
        stubQueryBatch(200, fixture("postgresql-42.2.28.jre7-batch-osv.json"));

        CallToolResult result = findSafeVersion(packageName, "42.2.28.jre7");

        Map<String, Object> content = content(result);
        assertThat(content).containsEntry("status", "no_safe_version");
        assertThat(content.get("safeVersion")).isNull();
        assertThat(content.get("majorChange")).isNull();
        assertThat(content.get("newestSafeVersion")).isNull();
        assertThat((String) content.get("reason"))
                .isEqualTo("No stable version above 42.2.28.jre7 in the same line of builds is known to be safe, but "
                        + "42.7.15, from another line of builds, is safe.");
        assertConformsToOutputSchema("find_safe_version", result);
        String batchBody = singleRecordedRequestBody("POST", "/v1/querybatch");
        assertThat(batchBody)
                .contains("\"version\":\"42.2.30.jre7\"")
                .contains("\"version\":\"42.7.15\"");
    }

    @Test
    void findSafeVersionCrossesSpringCoreMajorVersion() throws IOException {
        String packageName = "org.springframework:spring-core";
        stubPackageList(packageName, 200, fixture("spring-core-package-deps-dev.json"));
        stubQueryBatch(200, fixture("spring-core-5.3.17-batch-osv.json"));

        CallToolResult result = findSafeVersion(packageName, "5.3.17");

        Map<String, Object> content = content(result);
        assertThat(content)
                .containsEntry("status", "upgrade_available")
                .containsEntry("safeVersion", "6.2.19")
                .containsEntry("majorChange", true)
                .containsEntry("newestSafeVersion", "7.1.1");
        assertConformsToOutputSchema("find_safe_version", result);
    }

    @Test
    void findSafeVersionHasNoSafeVersionForLog4j11217() throws IOException {
        String packageName = "log4j:log4j";
        stubPackageList(packageName, 200, fixture("log4j-package-deps-dev.json"));
        stubQueryBatch(200, fixture("log4j-1.2.17-batch-osv.json"));

        CallToolResult result = findSafeVersion(packageName, "1.2.17");

        Map<String, Object> content = content(result);
        assertThat(content).containsEntry("status", "no_safe_version");
        assertThat(content.get("safeVersion")).isNull();
        assertThat(content.get("majorChange")).isNull();
        assertThat(content.get("newestSafeVersion")).isNull();
        assertConformsToOutputSchema("find_safe_version", result);
        assertThat(singleDiagnosticsLine())
                .containsEntry("status", "Success")
                .containsEntry("downstream-deps-dev-calls", "1")
                .containsEntry("downstream-osv-calls", "1");
    }

    @Test
    void findSafeVersionAlreadySafeForLog4jCore2260() throws IOException {
        String packageName = "org.apache.logging.log4j:log4j-core";
        stubPackageList(packageName, 200, fixture("log4j-core-package-deps-dev.json"));
        stubQueryBatch(200, fixture("log4j-core-2.26.0-batch-osv.json"));

        CallToolResult result = findSafeVersion(packageName, "2.26.0");

        Map<String, Object> content = content(result);
        assertThat(content).containsEntry("status", "already_safe").containsEntry("newestSafeVersion", "2.26.1");
        assertThat(content.get("safeVersion")).isNull();
        assertThat(content.get("majorChange")).isNull();
        assertThat((String) content.get("reason")).contains("no known vulnerability");
        assertConformsToOutputSchema("find_safe_version", result);
    }

    @Test
    void findSafeVersionAtHighestStableIsAlreadySafeWithNoNewerVersion() throws IOException {
        String packageName = "org.apache.logging.log4j:log4j-core";
        stubPackageList(packageName, 200, fixture("log4j-core-package-deps-dev.json"));
        stubQueryBatch(200, fixture("log4j-core-2.26.1-batch-osv.json"));

        CallToolResult result = findSafeVersion(packageName, "2.26.1");

        Map<String, Object> content = content(result);
        assertThat(content).containsEntry("status", "already_safe");
        assertThat(content.get("safeVersion")).isNull();
        assertThat(content.get("majorChange")).isNull();
        assertThat(content.get("newestSafeVersion")).isNull();
        assertConformsToOutputSchema("find_safe_version", result);
        String batchBody = singleRecordedRequestBody("POST", "/v1/querybatch");
        assertThat(occurrences(batchBody, "\"version\":")).isEqualTo(1);
    }

    @Test
    void findSafeVersionAtHighestPrereleaseOfAllReturnsNoSafeVersion() throws IOException {
        String packageName = "org.apache.logging.log4j:log4j-core";
        stubPackageList(packageName, 200, fixture("log4j-core-package-deps-dev.json"));
        stubQueryBatch(200, fixture("log4j-core-3.0.0-beta3-batch-osv.json"));

        CallToolResult result = findSafeVersion(packageName, "3.0.0-beta3");

        Map<String, Object> content = content(result);
        assertThat(content).containsEntry("status", "no_safe_version");
        assertThat(content.get("safeVersion")).isNull();
        assertThat(content.get("majorChange")).isNull();
        assertThat(content.get("newestSafeVersion")).isNull();
        assertConformsToOutputSchema("find_safe_version", result);
        String batchBody = singleRecordedRequestBody("POST", "/v1/querybatch");
        assertThat(occurrences(batchBody, "\"version\":")).isEqualTo(1);
    }

    @Test
    void findSafeVersionFromPrereleaseRecommendsStableVersion() {
        String packageName = "org.example:demo";
        stubPackageList(packageName, 200, syntheticPackageList(packageName, List.of("1.0-beta1", "1.0", "1.1")));
        stubQueryBatch(200, "{\"results\":[{\"vulns\":[{\"id\":\"OSV-1\"}]},{},{}]}");

        CallToolResult result = findSafeVersion(packageName, "1.0-beta1");

        Map<String, Object> content = content(result);
        assertThat(content)
                .containsEntry("status", "upgrade_available")
                .containsEntry("safeVersion", "1.0")
                .containsEntry("majorChange", false)
                .containsEntry("newestSafeVersion", "1.1");
        assertConformsToOutputSchema("find_safe_version", result);
    }

    @Test
    void findSafeVersionOnPrereleaseOnlyPackageReturnsNoSafeVersion() {
        String packageName = "org.example:preview";
        stubPackageList(packageName, 200, syntheticPackageList(packageName, List.of("1.0-alpha1", "1.0-beta1")));
        stubQueryBatch(200, "{\"results\":[{\"vulns\":[{\"id\":\"OSV-1\"}]}]}");

        CallToolResult result = findSafeVersion(packageName, "1.0-alpha1");

        Map<String, Object> content = content(result);
        assertThat(content).containsEntry("status", "no_safe_version");
        assertThat(content.get("safeVersion")).isNull();
        assertConformsToOutputSchema("find_safe_version", result);
        String batchBody = singleRecordedRequestBody("POST", "/v1/querybatch");
        assertThat(occurrences(batchBody, "\"version\":")).isEqualTo(1);
    }

    @Test
    void findSafeVersionReturnsUnknownWhenDepsDevDoesNotKnowVersion() throws IOException {
        String packageName = "org.apache.logging.log4j:log4j-core";
        stubPackageList(packageName, 200, fixture("log4j-core-package-deps-dev.json"));

        CallToolResult result = findSafeVersion(packageName, "9.9.9");

        Map<String, Object> content = content(result);
        assertThat(content).containsEntry("status", "unknown").containsEntry("version", "9.9.9");
        assertThat(content.get("safeVersion")).isNull();
        assertThat(content.get("majorChange")).isNull();
        assertThat(content.get("newestSafeVersion")).isNull();
        assertThat((String) content.get("reason")).isNotBlank().doesNotContain("\n", "\r").endsWith(".");
        assertConformsToOutputSchema("find_safe_version", result);
        assertThat(SOURCE.retrieveRecordedRequests(
                        HttpRequest.request().withMethod("POST").withPath("/v1/querybatch")))
                .isEmpty();
        assertThat(singleDiagnosticsLine())
                .containsEntry("status", "Success")
                .containsEntry("downstream-deps-dev-calls", "1")
                .doesNotContainKey("downstream-osv-calls");
    }

    @Test
    void findSafeVersionReturnsUnknownWhenDepsDevDoesNotKnowPackage() {
        stubPackageList("org.example:banana", 404, "package not found");

        CallToolResult result = findSafeVersion("org.example:banana", "1.0.0");

        Map<String, Object> content = content(result);
        assertThat(content).containsEntry("status", "unknown");
        assertThat(content.get("safeVersion")).isNull();
        assertConformsToOutputSchema("find_safe_version", result);
        assertThat(SOURCE.retrieveRecordedRequests(
                        HttpRequest.request().withMethod("POST").withPath("/v1/querybatch")))
                .isEmpty();
    }

    @Test
    void findSafeVersionReportsShortBatchAnswer() {
        String packageName = "org.example:demo";
        stubPackageList(packageName, 200, syntheticPackageList(packageName, List.of("1.0", "1.1", "1.2")));
        stubQueryBatch(200, "{\"results\":[{},{}]}");

        CallToolResult result = findSafeVersion(packageName, "1.0");

        assertThat(assertCleanError(result)).contains("OSV.dev").contains("2 results for 3 queries");
        assertThat(singleDiagnosticsLine())
                .containsEntry("status", "Failure")
                .containsEntry("downstream-osv-calls", "1")
                .containsEntry("downstream-osv-failures", "1");
    }

    @Test
    void findSafeVersionReportsBatchError() {
        String packageName = "org.example:demo";
        stubPackageList(packageName, 200, syntheticPackageList(packageName, List.of("1.0", "1.1")));
        stubQueryBatch(200, "{\"code\":3,\"message\":\"error in query at index 0: bad ecosystem\"}");

        CallToolResult result = findSafeVersion(packageName, "1.0");

        assertThat(assertCleanError(result)).contains("OSV.dev").contains("error");
        assertThat(singleDiagnosticsLine())
                .containsEntry("status", "Failure")
                .containsEntry("downstream-osv-failures", "1");
    }

    @Test
    void findSafeVersionTreatsNextPageTokenOnlyCandidateAsNotSafe() {
        String packageName = "org.example:demo";
        stubPackageList(packageName, 200, syntheticPackageList(packageName, List.of("1.0", "1.1", "1.2")));
        stubQueryBatch(
                200,
                "{\"results\":[{\"vulns\":[{\"id\":\"OSV-1\"}]},{\"next_page_token\":\"page-2\"},{}]}");

        CallToolResult result = findSafeVersion(packageName, "1.0");

        Map<String, Object> content = content(result);
        assertThat(content)
                .containsEntry("status", "upgrade_available")
                .containsEntry("safeVersion", "1.2")
                .containsEntry("newestSafeVersion", "1.2");
        assertConformsToOutputSchema("find_safe_version", result);
    }

    @Test
    void findSafeVersionRejectsMoreThanOneThousandQueries() {
        String packageName = "org.example:many";
        List<String> versions = new ArrayList<>();
        versions.add("1.0");
        for (int number = 1; number <= 1000; number++) {
            versions.add("1." + number);
        }
        stubPackageList(packageName, 200, syntheticPackageList(packageName, versions));

        CallToolResult result = findSafeVersion(packageName, "1.0");

        assertThat(assertCleanError(result)).contains("OSV.dev").contains("1000");
        assertThat(SOURCE.retrieveRecordedRequests(
                        HttpRequest.request().withMethod("POST").withPath("/v1/querybatch")))
                .isEmpty();
        assertThat(singleDiagnosticsLine())
                .containsEntry("status", "Failure")
                .doesNotContainKey("downstream-osv-calls");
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

    private CallToolResult listVersions(String packageName) {
        return client().tool("list_versions")
                .arguments(Map.of("package", packageName))
                .call();
    }

    private CallToolResult findSafeVersion(String packageName, String version) {
        return client().tool("find_safe_version")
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

    private HttpResponse stubPackageList(String packageName, int status, String body) {
        HttpResponse response = HttpResponse.response(body)
                .withStatusCode(status)
                .withContentType(MediaType.APPLICATION_JSON);
        SOURCE.when(HttpRequest.request().withMethod("GET").withPath(packagePath(packageName)))
                .respond(response);
        return response;
    }

    private HttpResponse stubQueryBatch(int status, String body) {
        HttpResponse response = HttpResponse.response(body)
                .withStatusCode(status)
                .withContentType(MediaType.APPLICATION_JSON);
        SOURCE.when(HttpRequest.request().withMethod("POST").withPath("/v1/querybatch"))
                .respond(response);
        return response;
    }

    private static String depsPath(String packageName, String version) {
        return "/v3/systems/maven/packages/" + encode(packageName) + "/versions/" + encode(version);
    }

    private static String packagePath(String packageName) {
        return "/v3/systems/maven/packages/" + encode(packageName);
    }

    private static String syntheticPackageList(String packageName, List<String> versions) {
        String entries = String.join(
                ",",
                versions.stream()
                        .map(version -> "{\"versionKey\":{\"system\":\"MAVEN\",\"name\":\"" + packageName
                                + "\",\"version\":\"" + version + "\"},"
                                + "\"publishedAt\":\"2025-01-01T00:00:00Z\",\"isDefault\":false,"
                                + "\"isDeprecated\":false,\"deprecatedReason\":\"\"}")
                        .toList());
        return "{\"packageKey\":{\"system\":\"MAVEN\",\"name\":\"" + packageName + "\"},\"versions\":["
                + entries + "]}";
    }

    private static List<Map<String, Object>> versions(Map<String, Object> content) {
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> versions = (List<Map<String, Object>>) content.get("versions");
        return versions;
    }

    private static void assertSortedNewestFirst(List<Map<String, Object>> versions) {
        for (int index = 1; index < versions.size(); index++) {
            String previous = (String) versions.get(index - 1).get("version");
            String current = (String) versions.get(index).get("version");
            assertThat(VersionRules.compare(previous, current)).isGreaterThanOrEqualTo(0);
        }
    }

    private String singleRecordedRequestBody(String method, String path) {
        HttpRequest[] requests = SOURCE.retrieveRecordedRequests(
                HttpRequest.request().withMethod(method).withPath(path));
        assertThat(requests).hasSize(1);
        return requests[0].getBodyAsString().replaceAll("\\s+", "");
    }

    private static int occurrences(String text, String token) {
        return text.split(java.util.regex.Pattern.quote(token), -1).length - 1;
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

    private static McpSchema.Tool tool(McpSchema.ListToolsResult listing, String name) {
        return listing.tools().stream()
                .filter(tool -> tool.name().equals(name))
                .findFirst()
                .orElseThrow(() -> new AssertionError("Missing tool: " + name));
    }

    private void assertConformsToOutputSchema(CallToolResult result) {
        assertConformsToOutputSchema("query_vulnerabilities", result);
    }

    private void assertConformsToOutputSchema(String toolName, CallToolResult result) {
        McpSchema.Tool tool = tool(client().listTools().list(), toolName);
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
