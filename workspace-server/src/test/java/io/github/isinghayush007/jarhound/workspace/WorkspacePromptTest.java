package io.github.isinghayush007.jarhound.workspace;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.modelcontextprotocol.json.McpJsonDefaults;
import io.modelcontextprotocol.json.McpJsonMapper;
import io.modelcontextprotocol.modern.McpException;
import io.modelcontextprotocol.modern.McpSchema.CompleteReference;
import io.modelcontextprotocol.modern.McpSchema.CompleteResult;
import io.modelcontextprotocol.modern.McpSchema.ErrorCodes;
import io.modelcontextprotocol.modern.McpSchema.GetPromptResult;
import io.modelcontextprotocol.modern.McpSchema.ListPromptsResult;
import io.modelcontextprotocol.modern.McpSchema.Prompt;
import io.modelcontextprotocol.modern.McpSchema.PromptArgument;
import io.modelcontextprotocol.modern.McpSchema.PromptMessage;
import io.modelcontextprotocol.modern.McpSchema.PromptReference;
import io.modelcontextprotocol.modern.McpSchema.ResourceLink;
import io.modelcontextprotocol.modern.McpSchema.ResourceReference;
import io.modelcontextprotocol.modern.McpSchema.Role;
import io.modelcontextprotocol.modern.McpSchema.TextContent;
import io.modelcontextprotocol.modern.client.McpSyncClient;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class WorkspacePromptTest {

    @TempDir
    Path tempDir;

    @Test
    void listsAndReturnsThePlanUpgradesPrompt() throws Exception {
        Path workspace = tempDir.resolve("workspace");
        writePom(workspace.resolve("orders"), pom("orders"));
        writePom(workspace.resolve("payments"), pom("payments"));

        try (var server = McpWorkspaceServer.start(workspace)) {
            McpSyncClient client = server.client();

            ListPromptsResult prompts = client.prompts().list();
            assertThat(prompts.ttlMs()).isEqualTo(300_000L);
            assertThat(prompts.cacheScope()).isNotNull();
            assertThat(prompts.prompts()).hasSize(1);
            Prompt prompt = prompts.prompts().get(0);
            assertThat(prompt.name()).isEqualTo("plan_upgrades");
            assertThat(prompt.description()).isNotBlank();
            assertThat(prompt.arguments()).hasSize(1);
            PromptArgument argument = prompt.arguments().get(0);
            assertThat(argument.name()).isEqualTo("service");
            assertThat(argument.required()).isTrue();
            assertThat(argument.description()).isNotBlank();

            GetPromptResult result = client.prompt("plan_upgrades")
                    .arguments(Map.of("service", "orders"))
                    .get();
            assertThat(result.description()).isNotBlank();
            assertThat(result.messages()).hasSize(3);
            assertThat(result.messages()).allSatisfy(message -> assertThat(message.role()).isEqualTo(Role.USER));
            PromptMessage message = result.messages().get(0);
            assertThat(message.content()).isInstanceOf(TextContent.class);
            String text = ((TextContent) message.content()).text();
            assertThat(text)
                    .contains("orders")
                    .contains("attached")
                    .contains("available tools")
                    .contains("known vulnerabilities")
                    .contains("closest safe version")
                    .contains("ordered")
                    .contains("new version")
                    .contains("reason")
                    .contains("Do not change any file")
                    .doesNotContain("list_services")
                    .doesNotContain("list_dependencies");

            PromptMessage pomMessage = result.messages().get(1);
            assertThat(pomMessage.content()).isInstanceOf(ResourceLink.class);
            ResourceLink pomLink = (ResourceLink) pomMessage.content();
            assertThat(pomLink.uri()).isEqualTo("repo://orders/pom.xml");
            assertThat(pomLink.name()).isEqualTo("pom.xml");
            assertThat(pomLink.mimeType()).isEqualTo("application/xml");

            PromptMessage dependenciesMessage = result.messages().get(2);
            assertThat(dependenciesMessage.content()).isInstanceOf(ResourceLink.class);
            ResourceLink dependenciesLink = (ResourceLink) dependenciesMessage.content();
            assertThat(dependenciesLink.uri()).isEqualTo("repo://orders/dependencies");
            assertThat(dependenciesLink.name()).isEqualTo("dependencies");
            assertThat(dependenciesLink.mimeType()).isEqualTo("application/json");
            assertStdoutIsOnlyJsonRpc(server);
        }
    }

    @Test
    void rejectsUnknownAmbiguousMissingServiceAndUnknownPrompt() throws Exception {
        Path workspace = tempDir.resolve("workspace");
        writePom(workspace.resolve("a/orders"), pom("orders"));
        writePom(workspace.resolve("b/orders"), pom("orders"));
        writePom(workspace.resolve("other"), pom("other"));

        try (var server = McpWorkspaceServer.start(workspace)) {
            McpSyncClient client = server.client();

            assertThePromptFails(
                    () -> client.prompt("plan_upgrades").arguments(Map.of("service", "missing")).get(),
                    "Unknown service",
                    "orders",
                    "other");
            assertThePromptFails(
                    () -> client.prompt("plan_upgrades").arguments(Map.of("service", "orders")).get(),
                    "a/orders",
                    "b/orders");
            assertThePromptFails(
                    () -> client.prompt("plan_upgrades").get(),
                    "Missing required argument: service");
            assertThePromptFails(
                    () -> client.prompt("unknown_prompt").get(),
                    "Unknown prompt: unknown_prompt");
        }
    }

    @Test
    void completesServiceNamesIgnoringCaseForPromptAndTemplates() throws Exception {
        Path workspace = tempDir.resolve("workspace");
        writePom(workspace.resolve("Orders-Service"), pom("orders"));
        writePom(workspace.resolve("orders-admin"), pom("admin"));
        writePom(workspace.resolve("payments-service"), pom("payments"));
        writePom(workspace.resolve("a/orders"), pom("orders"));
        writePom(workspace.resolve("b/orders"), pom("orders"));

        try (var server = McpWorkspaceServer.start(workspace)) {
            McpSyncClient client = server.client();
            List<String> expected = List.of("Orders-Service", "a/orders", "b/orders", "orders-admin");
            assertCompletion(client, new PromptReference("plan_upgrades"), "ORD", expected, 4, false);
            assertCompletion(
                    client,
                    new ResourceReference("repo://{service}/pom.xml"),
                    "ORD",
                    expected,
                    4,
                    false);
            assertCompletion(
                    client,
                    new ResourceReference("repo://{service}/dependencies"),
                    "ord",
                    expected,
                    4,
                    false);
            assertCompletion(client, new PromptReference("plan_upgrades"), "zzz", List.of(), 0, false);
            client.prompt("plan_upgrades").arguments(Map.of("service", "a/orders")).get();
            assertThat(client.resource("repo://a%2Forders/pom.xml").read().contents()).isNotEmpty();
            assertStdoutIsOnlyJsonRpc(server);
        }
    }

    @Test
    void completesAtMostOneHundredServiceNames() throws Exception {
        Path workspace = tempDir.resolve("workspace");
        for (int i = 0; i < 150; i++) {
            String name = "svc-%03d".formatted(i);
            writePom(workspace.resolve(name), pom(name));
        }

        try (var server = McpWorkspaceServer.start(workspace)) {
            McpSyncClient client = server.client();
            CompleteResult result = client.completion(new PromptReference("plan_upgrades"), "service", "SVC")
                    .complete();
            assertThat(result.completion().values()).hasSize(100);
            assertThat(result.completion().values().get(0)).isEqualTo("svc-000");
            assertThat(result.completion().values().get(99)).isEqualTo("svc-099");
            assertThat(result.completion().total()).isEqualTo(150);
            assertThat(result.completion().hasMore()).isTrue();
            assertStdoutIsOnlyJsonRpc(server);
        }
    }

    @Test
    void logsOneDiagnosticLineForEachResourceReadPromptAndCompletion() throws Exception {
        Path workspace = tempDir.resolve("workspace");
        writePom(workspace.resolve("orders"), pom("orders"));

        try (var server = McpWorkspaceServer.start(workspace)) {
            McpSyncClient client = server.client();
            client.resources().list();
            client.resourceTemplates().list();
            client.prompts().list();
            assertThat(server.diagnosticLines()).isEmpty();

            client.resource("repo://orders/pom.xml").read();
            List<String> afterRead = server.awaitDiagnosticLines(1);
            assertThat(afterRead).hasSize(1);
            assertThat(afterRead.get(0))
                    .contains("method=\"resources/read\"")
                    .contains("uri=\"repo://orders/pom.xml\"")
                    .contains("status=\"Success\"");

            assertThatThrownBy(() -> client.resource("repo://missing/pom.xml").read())
                    .isInstanceOf(McpException.class);
            List<String> afterFailedRead = server.awaitDiagnosticLines(2);
            assertThat(afterFailedRead).hasSize(2);
            assertThat(afterFailedRead.get(1))
                    .contains("method=\"resources/read\"")
                    .contains("uri=\"repo://missing/pom.xml\"")
                    .contains("status=\"Failure\"")
                    .contains("Unknown service");

            client.prompt("plan_upgrades").arguments(Map.of("service", "orders")).get();
            List<String> afterPrompt = server.awaitDiagnosticLines(3);
            assertThat(afterPrompt).hasSize(3);
            assertThat(afterPrompt.get(2))
                    .contains("method=\"prompts/get\"")
                    .contains("name=\"plan_upgrades\"")
                    .contains("status=\"Success\"");

            assertThatThrownBy(() -> client.prompt("plan_upgrades")
                            .arguments(Map.of("service", "missing"))
                            .get())
                    .isInstanceOf(McpException.class);
            List<String> afterFailedPrompt = server.awaitDiagnosticLines(4);
            assertThat(afterFailedPrompt).hasSize(4);
            assertThat(afterFailedPrompt.get(3))
                    .contains("method=\"prompts/get\"")
                    .contains("name=\"plan_upgrades\"")
                    .contains("status=\"Failure\"")
                    .contains("Unknown service");

            client.completion(new PromptReference("plan_upgrades"), "service", "ord").complete();
            List<String> afterPromptCompletion = server.awaitDiagnosticLines(5);
            assertThat(afterPromptCompletion).hasSize(5);
            assertThat(afterPromptCompletion.get(4))
                    .contains("method=\"completion/complete\"")
                    .contains("name=\"plan_upgrades\"")
                    .contains("status=\"Success\"");

            client.completion(new ResourceReference("repo://{service}/pom.xml"), "service", "ord").complete();
            List<String> afterTemplateCompletion = server.awaitDiagnosticLines(6);
            assertThat(afterTemplateCompletion).hasSize(6);
            assertThat(afterTemplateCompletion.get(5))
                    .contains("method=\"completion/complete\"")
                    .contains("uri=\"repo://{service}/pom.xml\"")
                    .contains("status=\"Success\"");

            assertThatThrownBy(() -> client.completion(
                            new ResourceReference("repo://{service}/unknown"), "service", "ord")
                    .complete())
                    .isInstanceOf(McpException.class);
            List<String> afterFailedCompletion = server.awaitDiagnosticLines(7);
            assertThat(afterFailedCompletion).hasSize(7);
            assertThat(afterFailedCompletion.get(6))
                    .contains("method=\"completion/complete\"")
                    .contains("uri=\"repo://{service}/unknown\"")
                    .contains("status=\"Failure\"");

            assertStdoutIsOnlyJsonRpc(server);
        }
    }

    private static void assertCompletion(
            McpSyncClient client,
            CompleteReference reference,
            String value,
            List<String> expectedValues,
            int expectedTotal,
            boolean expectedHasMore) {
        CompleteResult result = client.completion(reference, "service", value).complete();
        assertThat(result.completion().values()).containsExactlyElementsOf(expectedValues);
        assertThat(result.completion().total()).isEqualTo(expectedTotal);
        assertThat(result.completion().hasMore()).isEqualTo(expectedHasMore);
    }

    private void assertThePromptFails(Runnable call, String... expectedParts) {
        assertThatThrownBy(call::run)
                .isInstanceOf(McpException.class)
                .satisfies(error -> {
                    McpException exception = (McpException) error;
                    assertThat(exception.error().code()).isEqualTo(ErrorCodes.INVALID_PARAMS);
                    assertThat(exception.getMessage()).doesNotContain(tempDir.toString());
                    for (String part : expectedParts) {
                        assertThat(exception.getMessage()).contains(part);
                    }
                });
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
            assertThat(line).doesNotContain("tool=").doesNotContain("method=\"");
        }
    }

    private static Path writePom(Path folder, String content) throws IOException {
        Files.createDirectories(folder);
        Path pom = folder.resolve("pom.xml");
        Files.writeString(pom, content);
        return pom;
    }

    private static String pom(String artifactId) {
        return """
                <?xml version="1.0" encoding="UTF-8"?>
                <project xmlns="http://maven.apache.org/POM/4.0.0">
                  <modelVersion>4.0.0</modelVersion>
                  <groupId>com.example</groupId>
                  <artifactId>%s</artifactId>
                  <version>1.0.0</version>
                </project>
                """
                .formatted(artifactId);
    }
}
