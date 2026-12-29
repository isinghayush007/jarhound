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
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

class ServerConnectionsTest {


    static final List<String> GITHUB_READ_ONLY_PATTERNS = List.of(
            "get_*",
            "list_*",
            "search_*",
            "!get_secret_scanning_alert",
            "!list_secret_scanning_alerts",
            "issue_read",
            "pull_request_read",
            "custom_properties_read",
            "repository_ruleset_read");

    private static HostConfig config(Map<String, HostConfig.Server> servers) {
        return new HostConfig(
                new HostConfig.Llm("http://localhost:1", "", "model", 1000),
                servers,
                10000,
                10,
                200000,
                "auto",
                "auto",
                "auto",
                128000,
                null,
                null);
    }

    private static HostConfig.Server server(List<String> command, String url, List<String> readOnlyTools) {
        return new HostConfig.Server(command, url, readOnlyTools, List.of(), Map.of(), List.of(), null);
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
            servers.put("slow", server(null, slow.url(), List.of("echo")));
            servers.put("fast", server(null, fast.url(), List.of("echo")));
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
            servers.put("silent", server(null, silent.url(), List.of("echo")));
            servers.put("fast", server(null, fast.url(), List.of("echo")));
            HostConfig config = new HostConfig(
                    new HostConfig.Llm("http://localhost:1", "", "model", 1000),
                    servers,
                    120_000,
                    10,
                    200000,
                    "auto",
                    "auto",
                    "auto",
                    128000,
                    null,
                    null);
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
            servers.put("Bad_Name", server(null, server.url(), List.of("echo")));
            servers.put("a".repeat(21), server(null, server.url(), List.of("echo")));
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
            servers.put("both", server(List.of("/no/such/server"), server.url(), List.of("echo")));
            servers.put("neither", server(null, null, List.of("echo")));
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

    @Test
    void toolPatternsMatchExactNamesAndStarsAnywhere() {
        List<String> patterns = List.of("get_*", "list_*", "search_*", "*_read");

        assertThat(ServerConnections.matches(patterns, "get_commit")).isTrue();
        assertThat(ServerConnections.matches(patterns, "list_issues")).isTrue();
        assertThat(ServerConnections.matches(patterns, "search_code")).isTrue();
        assertThat(ServerConnections.matches(patterns, "issue_read")).isTrue();
        assertThat(ServerConnections.matches(patterns, "issue_write")).isFalse();
        assertThat(ServerConnections.matchesPattern("get_*_alert", "get_code_scanning_alert")).isTrue();
        assertThat(ServerConnections.matchesPattern("get_*_alert", "get_commit")).isFalse();
        assertThat(ServerConnections.matches(List.of("*"), "anything")).isTrue();
        assertThat(ServerConnections.matches(List.of("exact"), "exact")).isTrue();
        assertThat(ServerConnections.matches(List.of("exact"), "exactly")).isFalse();
        assertThat(ServerConnections.matches(null, "exact")).isFalse();
        assertThat(ServerConnections.matches(
                        List.of("get_*", "!get_secret_scanning_alert"), "get_secret_scanning_alert"))
                .isFalse();
        assertThat(ServerConnections.matches(
                        List.of("!get_secret_scanning_alert", "get_*"), "get_secret_scanning_alert"))
                .isFalse();
        assertThat(ServerConnections.matches(List.of("get_*", "!list_*"), "get_commit")).isTrue();
        assertThat(ServerConnections.matches(List.of("get_*", "!get_commit"), "get_commit")).isFalse();
    }

    @Test
    void githubReadOnlySelectionLetsNoChangingToolThrough() {
        JsonNode tools = JsonMapper.builder().build().readTree(ToolIndexTest.resource("/github-tools-v2.4.2.json"));

        List<String> allowed = new java.util.ArrayList<>();
        for (JsonNode tool : tools) {
            String name = tool.path("name").stringValue();
            boolean matched = ServerConnections.matches(GITHUB_READ_ONLY_PATTERNS, name);
            boolean readOnly = tool.path("annotations").path("readOnlyHint").asBoolean(false);
            if (matched) {
                allowed.add(name);
                assertThat(readOnly).as("selected tool %s is read-only", name).isTrue();
            }
        }

        assertThat(allowed).containsExactlyInAnyOrder(
                // get_*
                "get_code_quality_finding",
                "get_code_scanning_alert",
                "get_commit",
                "get_dependabot_alert",
                "get_discussion",
                "get_discussion_comments",
                "get_file_blame",
                "get_file_contents",
                "get_gist",
                "get_global_security_advisory",
                "get_job_logs",
                "get_label",
                "get_latest_release",
                "get_me",
                "get_notification_details",
                "get_release_by_tag",
                "get_repository_tree",
                "get_tag",
                "get_team_members",
                "get_teams",
                // list_*
                "list_branches",
                "list_code_quality_findings",
                "list_code_scanning_alerts",
                "list_commits",
                "list_dependabot_alerts",
                "list_discussion_categories",
                "list_discussions",
                "list_gists",
                "list_global_security_advisories",
                "list_issue_fields",
                "list_issue_types",
                "list_issues",
                "list_label",
                "list_notifications",
                "list_org_repository_security_advisories",
                "list_pull_requests",
                "list_releases",
                "list_repository_collaborators",
                "list_repository_security_advisories",
                "list_starred_repositories",
                "list_tags",
                // search_*
                "search_code",
                "search_commits",
                "search_issues",
                "search_orgs",
                "search_pull_requests",
                "search_repositories",
                "search_users",
                // named read-only tools instead of the unsafe "*_read" pattern
                "custom_properties_read",
                "issue_read",
                "pull_request_read",
                "repository_ruleset_read");
        assertThat(allowed)
                .hasSize(52)
                .doesNotContain(
                        "get_secret_scanning_alert",
                        "list_secret_scanning_alerts",
                        "mark_all_notifications_read",
                        "issue_write",
                        "add_issue_comment",
                        "delete_file");
        for (JsonNode tool : tools) {
            if (!tool.path("annotations").path("readOnlyHint").asBoolean(false)) {
                assertThat(ServerConnections.matches(GITHUB_READ_ONLY_PATTERNS, tool.path("name").stringValue()))
                        .as("changing tool %s is not selected", tool.path("name").stringValue())
                        .isFalse();
            }
        }
    }

    @Test
    void readOnlyPatternsAreAppliedWhenToolsAreRead() throws Exception {
        try (FakeHttpMcpServer server = new FakeHttpMcpServer(
                List.of(
                        FakeHttpMcpServer.Tool.noArgs("get_echo", "Read one.", () -> "one"),
                        FakeHttpMcpServer.Tool.noArgs("list_echo", "Read list.", () -> "list"),
                        FakeHttpMcpServer.Tool.noArgs("search_echo", "Search.", () -> "search"),
                        FakeHttpMcpServer.Tool.noArgs("thing_read", "Read thing.", () -> "thing"),
                        FakeHttpMcpServer.Tool.noArgs("mark_all_notifications_read", "Changes.", () -> "changed"),
                        FakeHttpMcpServer.Tool.noArgs("destroy", "Changes.", () -> "destroyed")),
                "Server instructions.")) {
            Map<String, HostConfig.Server> servers = new LinkedHashMap<>();
            servers.put("github", server(List.of(), server.url(), List.of(
                    "get_*", "list_*", "search_*", "issue_read", "pull_request_read")));
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            ByteArrayOutputStream err = new ByteArrayOutputStream();

            try (ServerConnections connections = new ServerConnections()) {
                connections.connect(config(servers), terminal(out, err), new DiagnosticContext());

                assertThat(connections.tools())
                        .extracting(ServerConnections.ExposedTool::qualifiedName)
                        .containsExactly("github__get_echo", "github__list_echo", "github__search_echo");
                assertThat(connections.isNotAllowed("github__mark_all_notifications_read")).isTrue();
                assertThat(connections.isNotAllowed("github__destroy")).isTrue();
                assertThat(connections.isNotAllowed("github__missing")).isFalse();
            }
        }
    }

    @Test
    void approvalToolsWinOverReadOnlyPatternsAndExclusions() throws Exception {
        try (FakeHttpMcpServer server = new FakeHttpMcpServer(
                List.of(
                        FakeHttpMcpServer.Tool.noArgs("issue_write", "Write issue.", () -> "written"),
                        FakeHttpMcpServer.Tool.noArgs("get_read", "Read thing.", () -> "read"),
                        FakeHttpMcpServer.Tool.noArgs("get_write", "Write thing.", () -> "written")),
                "GitHub instructions.")) {
            Map<String, HostConfig.Server> servers = new LinkedHashMap<>();
            servers.put("github", new HostConfig.Server(
                    null,
                    server.url(),
                    List.of("get_*", "!get_write"),
                    List.of("issue_write", "get_write"),
                    Map.of(),
                    List.of(),
                    null));
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            ByteArrayOutputStream err = new ByteArrayOutputStream();

            try (ServerConnections connections = new ServerConnections()) {
                connections.connect(config(servers), terminal(out, err), new DiagnosticContext());

                assertThat(connections.tools())
                        .extracting(tool -> tool.qualifiedName() + ": approval=" + tool.approval())
                        .containsExactly(
                                "github__issue_write: approval=true",
                                "github__get_read: approval=false",
                                "github__get_write: approval=true");
            }
        }
    }

    @Test
    void longInstructionsAreCutAtTheEndOfALineInsideTheLimit() {
        String manyLines = String.join("\n", java.util.Collections.nCopies(100, "x".repeat(30))) + "\n";
        String cut = ServerConnections.cutInstructions(manyLines, 2000);

        assertThat(cut.length()).isLessThanOrEqualTo(2000);
        assertThat(cut).endsWith("x".repeat(30)).doesNotEndWith("\n");
        assertThat(cut.length() % 31).isEqualTo(30);

        String oneLine = "y".repeat(5000);
        assertThat(ServerConnections.cutInstructions(oneLine, 2000)).hasSize(2000);

        String surrogateAtEdge = "a".repeat(1999) + "\uD83D\uDE00" + "b";
        String cutSurrogate = ServerConnections.cutInstructions(surrogateAtEdge, 2000);
        assertThat(cutSurrogate).hasSize(1999);

        assertThat(ServerConnections.cutInstructions("short", 2000)).isEqualTo("short");
    }
}
