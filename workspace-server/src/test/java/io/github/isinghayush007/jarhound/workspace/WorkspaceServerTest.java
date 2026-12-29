package io.github.isinghayush007.jarhound.workspace;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.modelcontextprotocol.json.McpJsonDefaults;
import io.modelcontextprotocol.json.McpJsonMapper;
import io.modelcontextprotocol.modern.McpException;
import io.modelcontextprotocol.modern.McpSchema.CallToolResult;
import io.modelcontextprotocol.modern.McpSchema.DiscoverResult;
import io.modelcontextprotocol.modern.McpSchema.ListToolsResult;
import io.modelcontextprotocol.modern.McpSchema.TextContent;
import io.modelcontextprotocol.modern.McpSchema.Tool;
import io.modelcontextprotocol.modern.client.McpSyncClient;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class WorkspaceServerTest {

    @TempDir
    Path tempDir;

    @Test
    void discoversServerAndDescribesTheReadOnlyTool() throws Exception {
        Path workspace = tempDir.resolve("workspace");
        writePom(workspace.resolve("orders"), pom("com.example", "orders", "1.0.0"));

        try (var server = McpWorkspaceServer.start(workspace)) {
            McpSyncClient client = server.client();

            DiscoverResult discovered = client.discover();
            assertThat(discovered.supportedVersions()).contains("2026-07-28");
            assertThat(discovered.instructions()).contains("list_services");
            assertThat(discovered.capabilities().tools()).isNotNull();
            assertThat(discovered.meta().get(io.modelcontextprotocol.modern.McpSchema.MetaKeys.SERVER_INFO))
                    .asInstanceOf(org.assertj.core.api.InstanceOfAssertFactories.MAP)
                    .containsEntry("name", "jarhound-workspace-server")
                    .containsEntry("version", "0.1.0-SNAPSHOT");

            ListToolsResult page = client.tools().list();
            assertThat(page.tools())
                    .extracting(Tool::name)
                    .containsExactly("list_services", "list_dependencies");
            Tool tool = page.tools().get(0);
            assertThat(tool.name()).isEqualTo("list_services");
            assertThat(tool.description()).isNotBlank().contains("Example arguments");
            assertThat(tool.inputSchema())
                    .containsEntry("type", "object")
                    .containsEntry("additionalProperties", false);
            assertThat(tool.outputSchema()).containsEntry("type", "object");
            assertThat(tool.annotations().readOnlyHint()).isTrue();
            assertThat(page.ttlMs()).isEqualTo(300_000L);
            assertThat(page.cacheScope()).isNotNull();

            Tool dependenciesTool = page.tools().get(1);
            assertThat(dependenciesTool.name()).isEqualTo("list_dependencies");
            assertThat(dependenciesTool.description()).isNotBlank().contains("Example arguments");
            assertThat(dependenciesTool.inputSchema())
                    .containsEntry("type", "object")
                    .containsEntry("additionalProperties", false)
                    .containsEntry("required", List.of("service"));
            assertThat(dependenciesTool.outputSchema()).containsEntry("type", "object");
            assertThat(dependenciesTool.annotations().readOnlyHint()).isTrue();
            assertThat(dependenciesTool.annotations().openWorldHint()).isTrue();
        }
    }

    @Test
    void listsTopMostServicesSortedAndIgnoresHiddenNestedAndLinkedDirectories() throws Exception {
        Path workspace = tempDir.resolve("workspace");
        writePom(workspace.resolve("zeta"), pom("com.example", "zeta", "1.0.0"));
        writePom(workspace.resolve("alpha"), pomWithParent("com.example.parent", "parent", "2.0.0", "alpha"));
        writePom(workspace.resolve("alpha/nested"), pom("com.example", "nested", "1.0.0"));
        writePom(workspace.resolve("beta"), pom("com.example", "beta", "1.0.0"));
        writePom(workspace.resolve("beta/submodule"), pom("com.example", "submodule", "1.0.0"));
        writePom(workspace.resolve(".hidden"), pom("com.example", "hidden", "1.0.0"));
        writePom(workspace.resolve(".secret/hidden-svc"), pom("com.example", "hidden-svc", "1.0.0"));
        writePom(workspace.resolve("orders"), pom("com.example", "orders", "1.0.0"));
        writePom(workspace.resolve("orders/module-a"), pom("com.example", "module-a", "1.0.0"));
        writePom(workspace.resolve("multi/child"), pom("com.example", "child", "1.0.0"));
        Files.writeString(
                workspace.resolve("multi/pom.xml"),
                """
                <?xml version="1.0" encoding="UTF-8"?>
                <project xmlns="http://maven.apache.org/POM/4.0.0">
                  <modelVersion>4.0.0</modelVersion>
                  <groupId>com.example</groupId>
                  <artifactId>multi</artifactId>
                  <version>1.0.0</version>
                  <modules>
                    <module>child</module>
                  </modules>
                </project>
                """);

        Path outside = tempDir.resolve("outside-service");
        writePom(outside, pom("com.example", "outside", "1.0.0"));
        Files.createSymbolicLink(workspace.resolve("linked-out"), outside);
        Files.createSymbolicLink(workspace.resolve("link-to-module"), workspace.resolve("orders/module-a"));
        Files.createSymbolicLink(workspace.resolve("link-to-hidden"), workspace.resolve(".secret/hidden-svc"));
        Files.createSymbolicLink(workspace.resolve("alias-of-zeta"), workspace.resolve("zeta"));

        Path escapedPom = tempDir.resolve("escaped-pom.xml");
        Files.writeString(escapedPom, pom("com.example", "escaped", "1.0.0"));
        Files.createDirectories(workspace.resolve("escaped"));
        Files.createSymbolicLink(workspace.resolve("escaped/pom.xml"), escapedPom);
        Files.createDirectories(workspace.resolve("inner-link"));
        Files.createSymbolicLink(workspace.resolve("inner-link/pom.xml"), workspace.resolve("alpha/pom.xml"));

        try (var server = McpWorkspaceServer.start(workspace)) {
            CallToolResult result = server.client().tool("list_services").call();
            assertThat(result.isError()).isNotEqualTo(Boolean.TRUE);
            Map<String, Object> content = structuredContent(result);

            assertThat(content).containsOnlyKeys("services", "problems");
            assertThat(services(content))
                    .containsExactly(
                            service("alpha", "alpha", "com.example.parent", "alpha", "2.0.0"),
                            service("beta", "beta", "com.example", "beta", "1.0.0"),
                            service("multi", "multi", "com.example", "multi", "1.0.0"),
                            service("orders", "orders", "com.example", "orders", "1.0.0"),
                            service("zeta", "zeta", "com.example", "zeta", "1.0.0"));
            assertThat(problems(content))
                    .containsExactly(
                            Map.of("path", "escaped/pom.xml", "message", "pom.xml is a symbolic link"),
                            Map.of("path", "inner-link/pom.xml", "message", "pom.xml is a symbolic link"));
        }
    }

    @Test
    void reportsBrokenPomBesideGoodOnesAndStillListsTheOtherServices() throws Exception {
        Path workspace = tempDir.resolve("workspace");
        writePom(workspace.resolve("good-a"), pom("com.example", "good-a", "1.0.0"));
        writePom(workspace.resolve("good-b"), pom("com.example", "good-b", "1.0.0"));
        writePom(
                workspace.resolve("broken"),
                """
                <?xml version="1.0" encoding="UTF-8"?>
                <project xmlns="http://maven.apache.org/POM/4.0.0">
                  <modelVersion>4.0.0</modelVersion>
                  <artifactId>broken</project>
                """);
        writePom(
                workspace.resolve("no-version"),
                """
                <?xml version="1.0" encoding="UTF-8"?>
                <project xmlns="http://maven.apache.org/POM/4.0.0">
                  <modelVersion>4.0.0</modelVersion>
                  <groupId>com.example</groupId>
                  <artifactId>no-version</artifactId>
                </project>
                """);

        try (var server = McpWorkspaceServer.start(workspace)) {
            CallToolResult result = server.client().tool("list_services").call();
            assertThat(result.isError()).isNotEqualTo(Boolean.TRUE);
            Map<String, Object> content = structuredContent(result);

            assertThat(services(content))
                    .extracting(service -> service.get("path"))
                    .containsExactly("good-a", "good-b");
            assertThat(problems(content))
                    .extracting(problem -> problem.get("path"))
                    .containsExactly("broken/pom.xml", "no-version/pom.xml");
            assertThat(problems(content).get(0).get("message").toString()).contains("Invalid pom.xml");
            assertThat(problems(content).get(1).get("message").toString()).contains("version");
        }
    }

    @Test
    void rejectsExternalEntitiesWithoutLeakingTheirContent() throws Exception {
        Path workspace = tempDir.resolve("workspace");
        Path secret = tempDir.resolve("secret.txt");
        Files.writeString(secret, "JARHOUND-XXE-SECRET");
        writePom(
                workspace.resolve("xxe"),
                """
                <?xml version="1.0" encoding="UTF-8"?>
                <!DOCTYPE project [<!ENTITY secret SYSTEM "%s">]>
                <project xmlns="http://maven.apache.org/POM/4.0.0">
                  <modelVersion>4.0.0</modelVersion>
                  <groupId>&secret;</groupId>
                  <artifactId>xxe</artifactId>
                  <version>1.0.0</version>
                </project>
                """
                        .formatted(secret.toUri()));

        try (var server = McpWorkspaceServer.start(workspace)) {
            CallToolResult result = server.client().tool("list_services").call();
            assertThat(result.isError()).isNotEqualTo(Boolean.TRUE);
            Map<String, Object> content = structuredContent(result);

            assertThat(services(content)).isEmpty();
            assertThat(problems(content)).hasSize(1);
            assertThat(problems(content).get(0).get("path")).isEqualTo("xxe/pom.xml");
            McpJsonMapper mapper = McpJsonDefaults.getMapper();
            assertThat(mapper.writeValueAsString(result)).doesNotContain("JARHOUND-XXE-SECRET");
            assertThat(content.toString()).doesNotContain("JARHOUND-XXE-SECRET");
        }
    }

    @Test
    void listsAWorkspaceRootProjectAsOneServiceNamedAfterTheFolder() throws Exception {
        Path workspace = tempDir.resolve("root-service");
        writePom(workspace, pom("com.example.root", "root-artifact", "7.0.0"));
        writePom(workspace.resolve("svc"), pom("com.example", "svc", "1.0.0"));

        try (var server = McpWorkspaceServer.start(workspace)) {
            CallToolResult result = server.client().tool("list_services").call();
            assertThat(result.isError()).isNotEqualTo(Boolean.TRUE);
            Map<String, Object> content = structuredContent(result);

            assertThat(services(content))
                    .containsExactly(service("root-service", ".", "com.example.root", "root-artifact", "7.0.0"));
            assertThat(problems(content)).isEmpty();
        }
    }

    @Test
    void listsTheSampleProjects() throws Exception {
        Path samples = Path.of(System.getProperty("user.dir"), "..", "samples").toAbsolutePath().normalize();
        assertThat(samples).isDirectory();

        try (var server = McpWorkspaceServer.start(samples)) {
            CallToolResult result = server.client().tool("list_services").call();
            assertThat(result.isError()).isNotEqualTo(Boolean.TRUE);
            Map<String, Object> content = structuredContent(result);

            assertThat(services(content))
                    .extracting(service -> service.get("path"))
                    .containsExactly(
                            "inventory-service",
                            "notifications-service",
                            "orders-service",
                            "payments-service",
                            "reports-service",
                            "storefront-service");
            assertThat(services(content)
                            .stream()
                            .filter(service -> service.get("path").equals("orders-service"))
                            .findFirst()
                            .orElseThrow())
                    .containsEntry("name", "orders-service")
                    .containsEntry("groupId", "com.example.jarhound")
                    .containsEntry("artifactId", "orders-service")
                    .containsEntry("version", "1.0.0");
            assertThat(problems(content)).isEmpty();
        }
    }

    @Test
    void logsOneDiagnosticLinePerToolCallAndWritesOnlyJsonRpcToStdout() throws Exception {
        Path workspace = tempDir.resolve("workspace");
        writePom(workspace.resolve("orders"), pom("com.example", "orders", "1.0.0"));

        try (var server = McpWorkspaceServer.start(workspace)) {
            McpSyncClient client = server.client();
            client.discover();
            client.listTools().list();
            assertThat(server.diagnosticLines()).isEmpty();

            CallToolResult invalid = client
                    .tool("list_services")
                    .arguments(Map.of("unexpected", true))
                    .call();
            assertThat(invalid.isError()).isTrue();
            assertThat(server.diagnosticLines()).isEmpty();

            CallToolResult success = client.tool("list_services").call();
            assertThat(success.isError()).isNotEqualTo(Boolean.TRUE);
            List<String> afterSuccess = server.awaitDiagnosticLines(1);
            assertThat(afterSuccess).hasSize(1);
            assertThat(afterSuccess.get(0))
                    .contains("tool=\"list_services\"")
                    .contains("status=\"Success\"");

            Files.move(workspace, tempDir.resolve("moved-workspace"));
            CallToolResult failure = client.tool("list_services").call();
            assertThat(failure.isError()).isTrue();
            assertThat(resultText(failure)).contains("Could not read the workspace folder");
            List<String> afterFailure = server.awaitDiagnosticLines(2);
            assertThat(afterFailure).hasSize(2);
            assertThat(afterFailure.get(1))
                    .contains("tool=\"list_services\"")
                    .contains("status=\"Failure\"")
                    .contains("Could not read the workspace folder");

            Tool unknown = Tool.builder("unknown_tool", Map.of("type", "object")).build();
            assertThatThrownBy(() -> client.tool(unknown).call()).isInstanceOf(McpException.class);
            List<String> afterUnknown = server.awaitDiagnosticLines(3);
            assertThat(afterUnknown).hasSize(3);
            assertThat(afterUnknown.get(2))
                    .contains("tool=\"unknown_tool\"")
                    .contains("status=\"Failure\"");

            assertEveryStdoutLineIsJsonRpc(server);
        }
    }

    /** Returns the first text content of a tool result, or an empty string. */
    private static String resultText(CallToolResult result) {
        return result.content().stream()
                .filter(TextContent.class::isInstance)
                .map(TextContent.class::cast)
                .map(TextContent::text)
                .findFirst()
                .orElse("");
    }

    @Test
    void exitsWithClearMessageWhenFolderIsMissingOrWrong() throws Exception {
        Path file = tempDir.resolve("not-a-folder");
        Files.writeString(file, "x");

        assertBadStartup(List.of(), "Usage:");
        assertBadStartup(List.of(""), "must not be empty");
        assertBadStartup(List.of(tempDir.resolve("missing").toString()), "does not exist");
        assertBadStartup(List.of(file.toString()), "not a directory");
    }

    /** Checks that every line the server wrote to stdout is a JSON-RPC response with no diagnostic log. */
    private static void assertEveryStdoutLineIsJsonRpc(McpWorkspaceServer server) throws IOException {
        McpJsonMapper mapper = McpJsonDefaults.getMapper();
        List<String> lines = server.stdoutLines();
        assertThat(lines).isNotEmpty();
        for (String line : lines) {
            assertThat(line).as("stdout line").startsWith("{").endsWith("}");
            Map<?, ?> message = mapper.readValue(line, Map.class);
            assertThat(message.get("jsonrpc")).as("jsonrpc version in %s", line).isEqualTo("2.0");
            assertThat(message.containsKey("id")).as("request id in %s", line).isTrue();
            assertThat(message.containsKey("result") || message.containsKey("error"))
                    .as("result or error in %s", line)
                    .isTrue();
            assertThat(line).doesNotContain("tool=\"list_services\"");
        }
    }

    /** Starts the server with the given arguments and checks it fails cleanly with the expected message. */
    private static void assertBadStartup(List<String> args, String expectedMessage) throws Exception {
        List<String> command = new ArrayList<>();
        command.add(McpWorkspaceServer.javaExecutable());
        command.add("-cp");
        command.add(McpWorkspaceServer.testClasspath());
        command.add(WorkspaceServer.class.getName());
        command.addAll(args);

        Process process = new ProcessBuilder(command).start();
        assertThat(process.waitFor(10, TimeUnit.SECONDS)).isTrue();
        String stdout = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        String stderr = new String(process.getErrorStream().readAllBytes(), StandardCharsets.UTF_8);

        assertThat(process.exitValue()).isNotZero();
        assertThat(stdout).isEmpty();
        assertThat(stderr).contains(expectedMessage);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> structuredContent(CallToolResult result) {
        assertThat(result.structuredContent()).isNotNull();
        return (Map<String, Object>) result.structuredContent();
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> services(Map<String, Object> content) {
        return (List<Map<String, Object>>) content.get("services");
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> problems(Map<String, Object> content) {
        return (List<Map<String, Object>>) content.get("problems");
    }

    private static Map<String, Object> service(
            String name, String path, String groupId, String artifactId, String version) {
        return Map.of(
                "name", name,
                "path", path,
                "groupId", groupId,
                "artifactId", artifactId,
                "version", version);
    }

    private static Path writePom(Path folder, String content) throws IOException {
        Files.createDirectories(folder);
        Path pom = folder.resolve("pom.xml");
        Files.writeString(pom, content);
        return pom;
    }

    private static String pom(String groupId, String artifactId, String version) {
        return """
                <?xml version="1.0" encoding="UTF-8"?>
                <project xmlns="http://maven.apache.org/POM/4.0.0">
                  <modelVersion>4.0.0</modelVersion>
                  <groupId>%s</groupId>
                  <artifactId>%s</artifactId>
                  <version>%s</version>
                </project>
                """
                .formatted(groupId, artifactId, version);
    }

    private static String pomWithParent(
            String parentGroupId, String parentArtifactId, String parentVersion, String artifactId) {
        return """
                <?xml version="1.0" encoding="UTF-8"?>
                <project xmlns="http://maven.apache.org/POM/4.0.0">
                  <modelVersion>4.0.0</modelVersion>
                  <parent>
                    <groupId>%s</groupId>
                    <artifactId>%s</artifactId>
                    <version>%s</version>
                  </parent>
                  <artifactId>%s</artifactId>
                </project>
                """
                .formatted(parentGroupId, parentArtifactId, parentVersion, artifactId);
    }
}
