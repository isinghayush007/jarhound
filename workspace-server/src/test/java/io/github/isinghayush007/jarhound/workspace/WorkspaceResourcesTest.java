package io.github.isinghayush007.jarhound.workspace;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.modelcontextprotocol.json.McpJsonDefaults;
import io.modelcontextprotocol.json.McpJsonMapper;
import io.modelcontextprotocol.modern.McpException;
import io.modelcontextprotocol.modern.McpSchema.CallToolResult;
import io.modelcontextprotocol.modern.McpSchema.ErrorCodes;
import io.modelcontextprotocol.modern.McpSchema.ListResourceTemplatesResult;
import io.modelcontextprotocol.modern.McpSchema.ListResourcesResult;
import io.modelcontextprotocol.modern.McpSchema.ReadResourceResult;
import io.modelcontextprotocol.modern.McpSchema.Resource;
import io.modelcontextprotocol.modern.McpSchema.ResourceContents;
import io.modelcontextprotocol.modern.McpSchema.ResourceTemplate;
import io.modelcontextprotocol.modern.McpSchema.TextResourceContents;
import io.modelcontextprotocol.modern.client.McpSyncClient;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class WorkspaceResourcesTest {

    @TempDir
    Path tempDir;

    @Test
    void listsResourcesAndTemplatesAndReadsEachResource() throws Exception {
        Path workspace = tempDir.resolve("workspace");
        Path ordersPom = writePom(workspace.resolve("orders"), pom("com.example", "orders", "1.0.0"));
        Path servicesPom = writePom(workspace.resolve("services"), pom("com.example", "services", "2.0.0"));
        Path spacedPom = writePom(workspace.resolve("team a/orders-app"), pom("com.example", "orders-app", "3.0.0"));

        try (var server = McpWorkspaceServer.start(workspace)) {
            McpSyncClient client = server.client();
            var capabilities = client.discover().capabilities();
            assertThat(capabilities.resources()).isNotNull();
            assertThat(capabilities.resources().subscribe()).isTrue();
            assertThat(capabilities.resources().listChanged()).isTrue();
            assertThat(capabilities.prompts().listChanged()).isTrue();
            assertThat(capabilities.tools().listChanged()).isTrue();
            assertThat(capabilities.prompts()).isNotNull();
            assertThat(capabilities.completions()).isNotNull();

            ListResourcesResult resources = client.resources().list();
            assertThat(resources.ttlMs()).isEqualTo(300_000L);
            assertThat(resources.cacheScope()).isNotNull();
            assertThat(resources.resources())
                    .extracting(Resource::uri)
                    .containsExactly(
                            "repo://services",
                            "repo://orders/pom.xml",
                            "repo://services/pom.xml",
                            "repo://team%20a%2Forders-app/pom.xml");
            assertThat(resources.resources()).allSatisfy(resource -> assertThat(resource.name()).isNotBlank());
            assertThat(resources.resources())
                    .filteredOn(resource -> resource.uri().startsWith("repo://services") && !resource.uri().equals("repo://services"))
                    .singleElement()
                    .satisfies(resource -> assertThat(resource.mimeType()).isEqualTo("application/xml"));

            ListResourceTemplatesResult templates = client.resourceTemplates().list();
            assertThat(templates.ttlMs()).isEqualTo(300_000L);
            assertThat(templates.cacheScope()).isNotNull();
            assertThat(templates.resourceTemplates())
                    .extracting(ResourceTemplate::uriTemplate)
                    .containsExactly("repo://{service}/pom.xml", "repo://{service}/dependencies");
            assertThat(templates.resourceTemplates())
                    .extracting(ResourceTemplate::mimeType)
                    .containsExactly("application/xml", "application/json");

            McpJsonMapper mapper = McpJsonDefaults.getMapper();
            ReadResourceResult services = client.resource("repo://services").read();
            assertThat(services.ttlMs()).isEqualTo(300_000L);
            assertThat(services.cacheScope()).isNotNull();
            TextResourceContents servicesContents = text(services);
            assertThat(servicesContents.uri()).isEqualTo("repo://services");
            assertThat(servicesContents.mimeType()).isEqualTo("application/json");
            Map<?, ?> servicesJson = mapper.readValue(servicesContents.text(), Map.class);
            CallToolResult listed = client.tool("list_services").call();
            assertThat(servicesJson).isEqualTo(listed.structuredContent());

            ReadResourceResult orders = client.resource("repo://orders/pom.xml").read();
            assertThat(orders.ttlMs()).isEqualTo(600_000L);
            assertThat(text(orders).uri()).isEqualTo("repo://orders/pom.xml");
            assertThat(text(orders).mimeType()).isEqualTo("application/xml");
            assertThat(text(orders).text()).isEqualTo(Files.readString(ordersPom));

            ReadResourceResult spaced = client.resource("repo://team%20a%2Forders-app/pom.xml").read();
            assertThat(text(spaced).text()).isEqualTo(Files.readString(spacedPom));
            ReadResourceResult spacedByName = client.resource("repo://orders-app/pom.xml").read();
            assertThat(text(spacedByName).text()).isEqualTo(Files.readString(spacedPom));

            ReadResourceResult realServices = client.resource("repo://services/pom.xml").read();
            assertThat(text(realServices).text()).isEqualTo(Files.readString(servicesPom));
            assertStdoutIsOnlyJsonRpc(server);
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void readsDependencyListMatchingTheToolIncludingWarnings() throws Exception {
        Path workspace = tempDir.resolve("workspace");
        writePom(workspace.resolve("orders"), pom("com.example", "orders", "1.0.0"));
        Path bin = fakeMvn(
                """
                #!/bin/sh
                for arg in "$@"; do
                  case "$arg" in
                    -DoutputFile=*) out="${arg#-DoutputFile=}" ;;
                  esac
                done
                echo "[WARNING] The POM for com.example:lost:jar:1.0 is invalid" >&2
                cat > "$out" <<'JSON'
                {"groupId":"com.example","artifactId":"orders","version":"1.0.0",
                 "children":[{"groupId":"org.example","artifactId":"from-fake","version":"2.0.0","scope":"compile"}]}
                JSON
                exit 0
                """);

        try (var server = McpWorkspaceServer.start(workspace, Map.of("PATH", bin + File.pathSeparator + System.getenv("PATH")))) {
            McpSyncClient client = server.client();
            CallToolResult toolResult = client.tool("list_dependencies")
                    .arguments(Map.of("service", "orders"))
                    .call();
            assertThat(toolResult.isError()).isNotEqualTo(Boolean.TRUE);

            ReadResourceResult resource = client.resource("repo://orders/dependencies").read();
            assertThat(resource.ttlMs()).isEqualTo(600_000L);
            TextResourceContents contents = text(resource);
            assertThat(contents.uri()).isEqualTo("repo://orders/dependencies");
            assertThat(contents.mimeType()).isEqualTo("application/json");
            Map<String, Object> json = McpJsonDefaults.getMapper().readValue(contents.text(), Map.class);
            assertThat(json).isEqualTo(toolResult.structuredContent());
            assertThat(json).containsEntry("service", "orders").containsEntry("path", "orders");
            assertThat(json.get("warnings"))
                    .isEqualTo(List.of("The POM for com.example:lost:jar:1.0 is invalid"));
            assertThat(json.get("dependencies"))
                    .isEqualTo(List.of(Map.of(
                            "package", "org.example:from-fake",
                            "version", "2.0.0",
                            "scope", "compile",
                            "direct", true)));

            List<String> diagnostics = server.awaitDiagnosticLines(2);
            assertThat(diagnostics).hasSize(2);
            assertThat(diagnostics.get(1))
                    .contains("method=\"resources/read\"")
                    .contains("uri=\"repo://orders/dependencies\"")
                    .contains("status=\"Success\"");
            assertStdoutIsOnlyJsonRpc(server);
        }
    }

    @Test
    void roundTripsAwkwardServiceNamesInResourceUris() throws Exception {
        Path workspace = tempDir.resolve("workspace");
        List<Map.Entry<String, String>> names = List.of(
                Map.entry("plus+name", "plus%2Bname"),
                Map.entry("percent%name", "percent%25name"),
                Map.entry("caf\u00e9", "caf%C3%A9"),
                Map.entry("amp&name", "amp%26name"),
                Map.entry("a%2Fb", "a%252Fb"));
        for (var entry : names) {
            writePom(workspace.resolve(entry.getKey()), pom("com.example", "svc", "1.0.0"));
        }

        try (var server = McpWorkspaceServer.start(workspace)) {
            McpSyncClient client = server.client();
            assertThat(client.resources().list().resources())
                    .extracting(Resource::uri)
                    .containsExactly(
                            "repo://services",
                            "repo://a%252Fb/pom.xml",
                            "repo://amp%26name/pom.xml",
                            "repo://caf%C3%A9/pom.xml",
                            "repo://percent%25name/pom.xml",
                            "repo://plus%2Bname/pom.xml");
            for (var entry : names) {
                ReadResourceResult result = client.resource("repo://" + entry.getValue() + "/pom.xml")
                        .read();
                assertThat(text(result).text()).isEqualTo(pom("com.example", "svc", "1.0.0"));
            }
            assertStdoutIsOnlyJsonRpc(server);
        }
    }

    @Test
    void rejectsTraversalMalformedAndUnknownUris() throws Exception {
        Path workspace = tempDir.resolve("workspace");
        writePom(workspace.resolve("orders"), pom("com.example", "orders", "1.0.0"));
        Path outside = tempDir.resolve("outside");
        writePom(outside, pom("com.example", "outside", "1.0.0"));
        Files.writeString(tempDir.resolve("secret.txt"), "JARHOUND-SECRET");

        try (var server = McpWorkspaceServer.start(workspace)) {
            McpSyncClient client = server.client();
            assertInvalid(client, "repo://%2e%2e%2foutside/pom.xml", "Unknown service");
            assertInvalid(client, "repo://../pom.xml", "Unknown service");
            assertInvalid(client, "repo://%2e%2e%2fsecret/pom.xml", "Unknown service");
            assertInvalid(client, "repo://%252e%252e%252f/pom.xml", "Unknown service");
            assertInvalid(client, "repo://orders/../pom.xml", "percent-encode");

            assertInvalid(client, "repo://", "Unsupported resource URI");
            assertInvalid(client, "repo://orders", "Unsupported resource URI");
            assertInvalid(client, "repo://orders/other", "Unsupported resource URI");
            assertInvalid(client, "http://orders/pom.xml", "Unsupported resource URI");
            assertInvalid(client, "repo://orders%2/pom.xml", "invalid percent escape");
            assertInvalid(client, "repo://bad%ZZ/pom.xml", "invalid percent escape");
            assertInvalid(client, "repo://%ff/pom.xml", "invalid percent-encoded UTF-8");
            assertInvalid(client, "repo://team a/pom.xml", "percent-encode");
            assertStdoutIsOnlyJsonRpc(server);
        }
    }

    @Test
    void doesNotReturnBrokenOrLinkedPomContent() throws Exception {
        Path workspace = tempDir.resolve("workspace");
        writePom(workspace.resolve("good"), pom("com.example", "good", "1.0.0"));
        writePom(
                workspace.resolve("broken"),
                """
                <?xml version="1.0" encoding="UTF-8"?>
                <project xmlns="http://maven.apache.org/POM/4.0.0">
                  <artifactId>BROKEN-SECRET-MARKER</project>
                """);
        Path outsidePom = tempDir.resolve("outside-pom.xml");
        Files.writeString(outsidePom, pom("com.example", "LINKED-SECRET-MARKER", "1.0.0"));
        Files.createDirectories(workspace.resolve("linked"));
        Files.createSymbolicLink(workspace.resolve("linked/pom.xml"), outsidePom);

        try (var server = McpWorkspaceServer.start(workspace)) {
            McpSyncClient client = server.client();

            ListResourcesResult resources = client.resources().list();
            assertThat(resources.resources())
                    .extracting(Resource::uri)
                    .containsExactly("repo://services", "repo://good/pom.xml");

            assertInvalid(client, "repo://broken/pom.xml", "Unknown service");
            assertInvalid(client, "repo://broken/dependencies", "Unknown service");
            assertInvalid(client, "repo://linked/pom.xml", "Unknown service");
            assertInvalid(client, "repo://linked/dependencies", "Unknown service");
            assertStdoutIsOnlyJsonRpc(server);
        }
    }

    private static void assertInvalid(McpSyncClient client, String uri, String expectedMessagePart) {
        assertThatThrownBy(() -> client.resource(uri).read())
                .isInstanceOf(McpException.class)
                .satisfies(error -> {
                    McpException exception = (McpException) error;
                    assertThat(exception.error().code()).isEqualTo(ErrorCodes.INVALID_PARAMS);
                    assertThat(exception.getMessage())
                            .contains(expectedMessagePart)
                            .doesNotContain("JARHOUND-SECRET")
                            .doesNotContain("BROKEN-SECRET-MARKER")
                            .doesNotContain("LINKED-SECRET-MARKER");
                });
    }

    private static TextResourceContents text(ReadResourceResult result) {
        assertThat(result.contents()).hasSize(1);
        ResourceContents contents = result.contents().get(0);
        assertThat(contents).isInstanceOf(TextResourceContents.class);
        return (TextResourceContents) contents;
    }

    private static void assertStdoutIsOnlyJsonRpc(McpWorkspaceServer server) throws IOException {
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
            assertThat(line).doesNotContain("tool=").doesNotContain("BROKEN-SECRET-MARKER");
        }
    }

    private Path fakeMvn(String script) throws IOException {
        Path bin = Files.createDirectories(tempDir.resolve("fake-bin"));
        Path mvn = bin.resolve("mvn");
        Files.writeString(mvn, script);
        assertThat(mvn.toFile().setExecutable(true)).isTrue();
        return bin;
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
}
