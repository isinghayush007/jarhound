package io.github.isinghayush007.jarhound.workspace;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.modelcontextprotocol.modern.McpException;
import io.modelcontextprotocol.modern.McpSchema.CallToolOutcome;
import io.modelcontextprotocol.modern.McpSchema.CallToolResult;
import io.modelcontextprotocol.modern.McpSchema.ElicitFormRequest;
import io.modelcontextprotocol.modern.McpSchema.ElicitInputRequest;
import io.modelcontextprotocol.modern.McpSchema.ElicitResult;
import io.modelcontextprotocol.modern.McpSchema.InputRequiredResult;
import io.modelcontextprotocol.modern.McpSchema.TextContent;
import io.modelcontextprotocol.modern.McpSchema.Tool;
import io.modelcontextprotocol.modern.client.McpSyncClient;
import io.modelcontextprotocol.modern.client.McpSyncElicitationHandler;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Set;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ApplyUpgradeToolTest {

    private static final String JACKSON = "com.fasterxml.jackson.core:jackson-databind";
    private static final String LOG4J = "org.apache.logging.log4j:log4j-core";
    private static final String LOG4J_API = "org.apache.logging.log4j:log4j-api";

    @TempDir
    Path tempDir;

    @Test
    void appliesDirectUpgradeWithoutQuestionsAndLogsOutcome() throws Exception {
        Path workspace = workspaceWith("svc", directPom("com.fasterxml.jackson.core", "jackson-databind", "2.9.10"));
        Path config = enabledConfig();
        Path bin = fakeMvn(this.tempDir.resolve("bin"), JACKSON + ":2.9.10");

        try (var server = McpWorkspaceServer.start(workspace, config, withPath(bin), List.of())) {
            CallToolResult result = call(server.client(), Map.of(
                    "service", "svc", "package", JACKSON, "version", "2.15.0"));

            assertThat(result.isError()).isNotEqualTo(Boolean.TRUE);
            Map<String, Object> content = structuredContent(result);
            assertThat(content).containsOnlyKeys(
                    "service", "package", "status", "fromVersion", "toVersion", "file", "changedIn",
                    "alsoChanges", "message");
            assertThat(content)
                    .containsEntry("service", "svc")
                    .containsEntry("package", JACKSON)
                    .containsEntry("status", "applied")
                    .containsEntry("fromVersion", "2.9.10")
                    .containsEntry("toVersion", "2.15.0")
                    .containsEntry("file", "svc/pom.xml")
                    .containsEntry("changedIn", "dependency")
                    .containsEntry("alsoChanges", List.of());
            assertThat(content.get("message").toString()).contains(JACKSON).contains("2.15.0");

            String pom = Files.readString(workspace.resolve("svc/pom.xml"));
            assertThat(pom).contains("<version>2.15.0</version>").doesNotContain("<version>2.9.10</version>");

            List<String> diagnostics = server.awaitDiagnosticLines(1);
            assertThat(diagnostics).hasSize(1);
            assertThat(diagnostics.get(0))
                    .contains("tool=\"apply_upgrade\"")
                    .contains("status=\"Success\"")
                    .contains("outcome=\"applied\"")
                    .doesNotContain("<dependency>")
                    .doesNotContain("2.15.0");
            assertStdoutIsOnlyJsonRpc(server);
        }
    }

    @Test
    void asksWhichVersionAndAppliesTheChosenMinorVersion() throws Exception {
        Path workspace = workspaceWith("svc", directPom("org.apache.logging.log4j", "log4j-core", "2.14.1"));
        Path config = enabledConfig();
        Path bin = fakeMvn(this.tempDir.resolve("bin"), LOG4J + ":2.14.1");
        List<ElicitFormRequest> forms = new ArrayList<>();

        try (var server = McpWorkspaceServer.start(workspace, config, withPath(bin), List.of())) {
            CallToolResult result = call(server.client(), Map.of(
                    "service", "svc", "package", LOG4J, "options", List.of("2.15.0", "2.25.4")),
                    form -> {
                        forms.add(form);
                        return ElicitResult.accept(Map.of("version", "2.25.4"));
                    });

            assertThat(result.isError()).isNotEqualTo(Boolean.TRUE);
            Map<String, Object> content = structuredContent(result);
            assertThat(content)
                    .containsEntry("status", "applied")
                    .containsEntry("fromVersion", "2.14.1")
                    .containsEntry("toVersion", "2.25.4")
                    .containsEntry("changedIn", "dependency");
            assertThat(forms).hasSize(1);
            ElicitFormRequest question = forms.get(0);
            assertThat(question.message()).contains(LOG4J).contains("2.14.1");
            Map<String, Object> field = property(question, "version");
            assertThat(field).containsEntry("type", "string");
            @SuppressWarnings("unchecked")
            List<Map<String, String>> choices = (List<Map<String, String>>) field.get("oneOf");
            assertThat(choices).containsExactly(
                    Map.of("const", "2.15.0", "title", "2.15.0 (from 2.14.1)"),
                    Map.of("const", "2.25.4", "title", "2.25.4 (from 2.14.1)"));
            assertThat(Files.readString(workspace.resolve("svc/pom.xml")))
                    .contains("<version>2.25.4</version>");

            List<String> diagnostics = server.awaitDiagnosticLines(2);
            assertThat(diagnostics).hasSize(2);
            assertThat(diagnostics.get(0))
                    .contains("status=\"Success\"")
                    .contains("outcome=\"asked_version\"");
            assertThat(diagnostics.get(1))
                    .contains("status=\"Success\"")
                    .contains("outcome=\"applied\"");
        }
    }

    @Test
    void asksContinueAloneForAMajorVersionArgument() throws Exception {
        Path workspace = workspaceWith("svc", directPom("org.apache.logging.log4j", "log4j-core", "2.14.1"));
        Path config = enabledConfig();
        Path bin = fakeMvn(this.tempDir.resolve("bin"), LOG4J + ":2.14.1");
        List<ElicitFormRequest> forms = new ArrayList<>();

        try (var server = McpWorkspaceServer.start(workspace, config, withPath(bin), List.of())) {
            CallToolResult result = call(server.client(), Map.of(
                    "service", "svc", "package", LOG4J, "version", "3.0.0"),
                    form -> {
                        forms.add(form);
                        return ElicitResult.accept(Map.of("continue", true));
                    });

            assertThat(result.isError()).isNotEqualTo(Boolean.TRUE);
            assertThat(structuredContent(result))
                    .containsEntry("status", "applied")
                    .containsEntry("toVersion", "3.0.0");
            assertThat(forms).hasSize(1);
            ElicitFormRequest question = forms.get(0);
            assertThat(question.message())
                    .contains(LOG4J)
                    .contains("2.14.1")
                    .contains("3.0.0")
                    .contains("major version")
                    .contains("may break");
            assertThat(property(question, "continue"))
                    .containsEntry("type", "boolean");
            assertThat(Files.readString(workspace.resolve("svc/pom.xml")))
                    .contains("<version>3.0.0</version>");

            List<String> diagnostics = server.awaitDiagnosticLines(2);
            assertThat(diagnostics.get(0)).contains("outcome=\"asked_major\"").contains("status=\"Success\"");
            assertThat(diagnostics.get(1)).contains("outcome=\"applied\"");
        }
    }

    @Test
    void asksVersionThenContinueInOneCallAndApplies() throws Exception {
        Path workspace = workspaceWith("svc", directPom("org.apache.logging.log4j", "log4j-core", "2.14.1"));
        Path config = enabledConfig();
        Path bin = fakeMvn(this.tempDir.resolve("bin"), LOG4J + ":2.14.1");
        List<ElicitFormRequest> forms = new ArrayList<>();
        AtomicInteger round = new AtomicInteger();

        try (var server = McpWorkspaceServer.start(workspace, config, withPath(bin), List.of())) {
            CallToolResult result = call(server.client(), Map.of(
                    "service", "svc", "package", LOG4J, "options", List.of("2.15.0", "3.0.0")),
                    form -> {
                        forms.add(form);
                        if (round.getAndIncrement() == 0) {
                            return ElicitResult.accept(Map.of("version", "3.0.0"));
                        }
                        return ElicitResult.accept(Map.of("continue", true));
                    });

            assertThat(result.isError()).isNotEqualTo(Boolean.TRUE);
            assertThat(structuredContent(result))
                    .containsEntry("status", "applied")
                    .containsEntry("toVersion", "3.0.0");
            assertThat(forms).hasSize(2);
            @SuppressWarnings("unchecked")
            List<Map<String, String>> choices =
                    (List<Map<String, String>>) property(forms.get(0), "version").get("oneOf");
            assertThat(choices.get(1).get("title")).contains("3.0.0 (from 2.14.1)").contains("major");
            assertThat(property(forms.get(1), "continue")).containsEntry("type", "boolean");

            List<String> diagnostics = server.awaitDiagnosticLines(3);
            assertThat(diagnostics).hasSize(3);
            assertThat(diagnostics.get(0)).contains("outcome=\"asked_version\"");
            assertThat(diagnostics.get(1)).contains("outcome=\"asked_major\"");
            assertThat(diagnostics.get(2)).contains("outcome=\"applied\"");
        }
    }

    @Test
    void declinedAndCancelledAtVersionQuestionChangeNothing() throws Exception {
        Path workspace = workspaceWith("svc", directPom("org.apache.logging.log4j", "log4j-core", "2.14.1"));
        byte[] before = Files.readAllBytes(workspace.resolve("svc/pom.xml"));
        Path config = enabledConfig();
        Path bin = fakeMvn(this.tempDir.resolve("bin"), LOG4J + ":2.14.1");

        try (var server = McpWorkspaceServer.start(workspace, config, withPath(bin), List.of())) {
            CallToolResult declined = call(server.client(), Map.of(
                    "service", "svc", "package", LOG4J, "options", List.of("2.25.4")),
                    form -> ElicitResult.decline());
            CallToolResult cancelled = call(server.client(), Map.of(
                    "service", "svc", "package", LOG4J, "options", List.of("2.25.4")),
                    form -> ElicitResult.cancel());

            assertThat(structuredContent(declined))
                    .containsEntry("status", "declined")
                    .containsEntry("toVersion", null)
                    .containsEntry("changedIn", null)
                    .containsEntry("alsoChanges", List.of());
            assertThat(structuredContent(declined).get("message").toString())
                    .contains("Do not try again on your own");
            assertThat(structuredContent(cancelled))
                    .containsEntry("status", "cancelled")
                    .containsEntry("toVersion", null);
            assertThat(structuredContent(cancelled).get("message").toString())
                    .contains("Do not try again on your own");
            assertThat(Files.readAllBytes(workspace.resolve("svc/pom.xml"))).isEqualTo(before);
        }
    }

    @Test
    void declinedAtContinueAfterChoosingAMajorVersionChangesNothing() throws Exception {
        Path workspace = workspaceWith("svc", directPom("org.apache.logging.log4j", "log4j-core", "2.14.1"));
        byte[] before = Files.readAllBytes(workspace.resolve("svc/pom.xml"));
        Path config = enabledConfig();
        Path bin = fakeMvn(this.tempDir.resolve("bin"), LOG4J + ":2.14.1");
        AtomicInteger round = new AtomicInteger();

        try (var server = McpWorkspaceServer.start(workspace, config, withPath(bin), List.of())) {
            CallToolResult result = call(server.client(), Map.of(
                    "service", "svc", "package", LOG4J, "options", List.of("2.15.0", "3.0.0")),
                    form -> {
                        if (round.getAndIncrement() == 0) {
                            return ElicitResult.accept(Map.of("version", "3.0.0"));
                        }
                        return ElicitResult.cancel();
                    });

            assertThat(structuredContent(result))
                    .containsEntry("status", "cancelled")
                    .containsEntry("toVersion", "3.0.0");
            assertThat(structuredContent(result).get("message").toString())
                    .contains("Do not try again on your own");
            assertThat(Files.readAllBytes(workspace.resolve("svc/pom.xml"))).isEqualTo(before);
        }
    }

    @Test
    void declinedCancelledAndNoAtContinueQuestionChangeNothing() throws Exception {
        Path workspace = workspaceWith("svc", directPom("org.apache.logging.log4j", "log4j-core", "2.14.1"));
        byte[] before = Files.readAllBytes(workspace.resolve("svc/pom.xml"));
        Path config = enabledConfig();
        Path bin = fakeMvn(this.tempDir.resolve("bin"), LOG4J + ":2.14.1");

        try (var server = McpWorkspaceServer.start(workspace, config, withPath(bin), List.of())) {
            CallToolResult declined = call(server.client(), majorArgs(),
                    form -> ElicitResult.decline());
            CallToolResult cancelled = call(server.client(), majorArgs(),
                    form -> ElicitResult.cancel());
            CallToolResult no = call(server.client(), majorArgs(),
                    form -> ElicitResult.accept(Map.of("continue", false)));

            assertThat(structuredContent(declined))
                    .containsEntry("status", "declined")
                    .containsEntry("toVersion", "3.0.0");
            assertThat(structuredContent(cancelled))
                    .containsEntry("status", "cancelled")
                    .containsEntry("toVersion", "3.0.0");
            assertThat(structuredContent(no))
                    .containsEntry("status", "declined")
                    .containsEntry("toVersion", "3.0.0");
            assertThat(structuredContent(no).get("message").toString())
                    .contains("Do not try again on your own");
            assertThat(Files.readAllBytes(workspace.resolve("svc/pom.xml"))).isEqualTo(before);
        }
    }

    @Test
    void refusesAnswersThatDoNotFitTheForm() throws Exception {
        Path workspace = workspaceWith("svc", directPom("org.apache.logging.log4j", "log4j-core", "2.14.1"));
        byte[] before = Files.readAllBytes(workspace.resolve("svc/pom.xml"));
        Path config = enabledConfig();
        Path bin = fakeMvn(this.tempDir.resolve("bin"), LOG4J + ":2.14.1");

        try (var server = McpWorkspaceServer.start(workspace, config, withPath(bin), List.of())) {
            Map<String, Object> optionsArgs = Map.of(
                    "service", "svc", "package", LOG4J, "options", List.of("2.15.0", "2.25.4"));

            assertRefused(call(server.client(), optionsArgs,
                    form -> ElicitResult.accept(Map.of("version", "9.9.9"))), "offered versions");
            assertRefused(call(server.client(), optionsArgs,
                    form -> ElicitResult.accept(Map.of())), "offered versions");
            assertRefused(call(server.client(), optionsArgs,
                    form -> ElicitResult.accept(Map.of("version", 2.25))), "offered versions");
            assertRefused(call(server.client(), majorArgs(),
                    form -> ElicitResult.accept(Map.of("continue", "yes"))), "true or false");
            assertRefused(call(server.client(), majorArgs(),
                    form -> ElicitResult.accept(Map.of())), "true or false");
            assertRefused(call(server.client(), majorArgs(),
                    form -> ElicitResult.accept(Map.of("continue", true, "extra", true))), "does not fit the form");
            assertThat(Files.readAllBytes(workspace.resolve("svc/pom.xml"))).isEqualTo(before);
        }
    }

    @Test
    void refusesWhenThePomChangedWhileTheQuestionWasOpen() throws Exception {
        Path workspace = workspaceWith("svc", directPom("org.apache.logging.log4j", "log4j-core", "2.14.1"));
        Path pom = workspace.resolve("svc/pom.xml");
        Path config = enabledConfig();
        Path bin = fakeMvn(this.tempDir.resolve("bin"), LOG4J + ":2.14.1");
        String external = Files.readString(pom).replace("2.14.1", "2.14.2");

        try (var server = McpWorkspaceServer.start(workspace, config, withPath(bin), List.of())) {
            CallToolResult result = call(server.client(), Map.of(
                    "service", "svc", "package", LOG4J, "options", List.of("2.25.4")),
                    form -> {
                        try {
                            Files.writeString(pom, external);
                        } catch (IOException e) {
                            throw new RuntimeException(e);
                        }
                        return ElicitResult.accept(Map.of("version", "2.25.4"));
                    });

            assertRefused(result, "changed while the question was open");
            assertThat(resultText(result)).contains("start again");
            assertThat(Files.readString(pom)).isEqualTo(external);
        }
    }

    @Test
    void refusesWhenTheServiceIsDeletedMeanwhile() throws Exception {
        Path workspace = workspaceWith("svc", directPom("org.apache.logging.log4j", "log4j-core", "2.14.1"));
        Path serviceDir = workspace.resolve("svc");
        Path config = enabledConfig();
        Path bin = fakeMvn(this.tempDir.resolve("bin"), LOG4J + ":2.14.1");

        try (var server = McpWorkspaceServer.start(workspace, config, withPath(bin), List.of())) {
            CallToolResult result = call(server.client(), Map.of(
                    "service", "svc", "package", LOG4J, "options", List.of("2.25.4")),
                    form -> {
                        try {
                            Files.delete(serviceDir.resolve("pom.xml"));
                            Files.delete(serviceDir);
                        } catch (IOException e) {
                            throw new RuntimeException(e);
                        }
                        return ElicitResult.accept(Map.of("version", "2.25.4"));
                    });

            assertRefused(result, "no longer there");
            assertThat(resultText(result)).contains("start again");
            assertThat(serviceDir).doesNotExist();
        }
    }

    @Test
    void tamperedAndWrongCallStatesAreRefused() throws Exception {
        Path workspace = workspaceWith("svc", directPom("org.apache.logging.log4j", "log4j-core", "2.14.1"));
        Path config = enabledConfig();
        Path bin = fakeMvn(this.tempDir.resolve("bin"), LOG4J + ":2.14.1");

        try (var server = McpWorkspaceServer.start(workspace, config, withPath(bin), List.of())) {
            McpSyncClient client = server.client();
            Map<String, Object> args = Map.of(
                    "service", "svc", "package", LOG4J, "options", List.of("2.25.4"));
            InputRequiredResult inputRequired = (InputRequiredResult) client.tool("apply_upgrade")
                    .arguments(args)
                    .formElicitation(form -> ElicitResult.cancel())
                    .callOnce();
            String sealed = inputRequired.requestState();

            String tampered = (sealed.charAt(0) == 'A' ? "B" : "A") + sealed.substring(1);
            assertThatThrownBy(() -> client.tool("apply_upgrade")
                            .arguments(args)
                            .requestState(tampered)
                            .inputResponses(Map.of("version",
                                    ElicitResult.accept(Map.of("version", "2.25.4"))))
                            .formElicitation(form -> ElicitResult.cancel())
                    .callOnce())
                    .isInstanceOf(McpException.class)
                    .hasMessageContaining("Invalid or expired requestState");

            assertThatThrownBy(() -> client.tool("list_dependencies")
                            .arguments(Map.of("service", "svc"))
                            .requestState(sealed)
                            .inputResponses(Map.of())
                            .formElicitation(form -> ElicitResult.cancel())
                    .callOnce())
                    .isInstanceOf(McpException.class)
                    .hasMessageContaining("Invalid or expired requestState");

            CallToolResult wrongArguments = (CallToolResult) client.tool("apply_upgrade")
                    .arguments(Map.of("service", "svc", "package", LOG4J, "options", List.of("2.15.0", "2.25.4")))
                    .requestState(sealed)
                    .inputResponses(Map.of("version", ElicitResult.accept(Map.of("version", "2.25.4"))))
                    .formElicitation(form -> ElicitResult.cancel())
                    .callOnce();
            assertRefused(wrongArguments, "do not belong to the request state");

            CallToolResult wrongService = (CallToolResult) client.tool("apply_upgrade")
                    .arguments(Map.of("service", "other", "package", LOG4J, "options", List.of("2.25.4")))
                    .requestState(sealed)
                    .inputResponses(Map.of("version", ElicitResult.accept(Map.of("version", "2.25.4"))))
                    .formElicitation(form -> ElicitResult.cancel())
                    .callOnce();
            assertRefused(wrongService, "do not belong to the request state");
            assertThat(Files.readString(workspace.resolve("svc/pom.xml"))).contains("<version>2.14.1</version>");
        }
    }

    @Test
    void expiredStateIsRefused() throws Exception {
        Path workspace = workspaceWith("svc", directPom("org.apache.logging.log4j", "log4j-core", "2.14.1"));
        Path config = enabledConfig();
        Path bin = fakeMvn(this.tempDir.resolve("bin"), LOG4J + ":2.14.1");
        byte[] before = Files.readAllBytes(workspace.resolve("svc/pom.xml"));

        try (var server = McpWorkspaceServer.start(
                workspace, config, withPath(bin), List.of("-Djarhound.state.ttlMs=150"))) {
            McpSyncClient client = server.client();
            Map<String, Object> args = Map.of(
                    "service", "svc", "package", LOG4J, "options", List.of("2.25.4"));
            InputRequiredResult inputRequired = (InputRequiredResult) client.tool("apply_upgrade")
                    .arguments(args)
                    .formElicitation(form -> ElicitResult.cancel())
                    .callOnce();
            String sealed = inputRequired.requestState();
            Thread.sleep(400);

            assertThatThrownBy(() -> client.tool("apply_upgrade")
                            .arguments(args)
                            .requestState(sealed)
                            .inputResponses(Map.of("version",
                                    ElicitResult.accept(Map.of("version", "2.25.4"))))
                            .formElicitation(form -> ElicitResult.cancel())
                    .callOnce())
                    .isInstanceOf(McpException.class)
                    .hasMessageContaining("Invalid or expired requestState");
            assertThat(Files.readAllBytes(workspace.resolve("svc/pom.xml"))).isEqualTo(before);
        }
    }

    @Test
    void sameStateUsedTwiceDoesNotApplyTwice() throws Exception {
        Path workspace = workspaceWith("svc", directPom("org.apache.logging.log4j", "log4j-core", "2.14.1"));
        Path config = enabledConfig();
        Path bin = fakeMvn(this.tempDir.resolve("bin"), LOG4J + ":2.14.1");

        try (var server = McpWorkspaceServer.start(workspace, config, withPath(bin), List.of())) {
            McpSyncClient client = server.client();
            Map<String, Object> args = Map.of(
                    "service", "svc", "package", LOG4J, "options", List.of("2.25.4"));
            InputRequiredResult inputRequired = (InputRequiredResult) client.tool("apply_upgrade")
                    .arguments(args)
                    .formElicitation(form -> ElicitResult.cancel())
                    .callOnce();
            String sealed = inputRequired.requestState();
            Map<String, Object> response = Map.of(
                    "version", ElicitResult.accept(Map.of("version", "2.25.4")));

            CallToolOutcome first = client.tool("apply_upgrade")
                    .arguments(args).requestState(sealed).inputResponses(response).formElicitation(form -> ElicitResult.cancel())
                    .callOnce();
            assertThat(((CallToolResult) first).isError()).isNotEqualTo(Boolean.TRUE);
            byte[] applied = Files.readAllBytes(workspace.resolve("svc/pom.xml"));

            CallToolResult second = (CallToolResult) client.tool("apply_upgrade")
                    .arguments(args).requestState(sealed).inputResponses(response).formElicitation(form -> ElicitResult.cancel())
                    .callOnce();
            assertRefused(second, "changed while the question was open");
            assertThat(Files.readAllBytes(workspace.resolve("svc/pom.xml"))).isEqualTo(applied);
        }
    }

    @Test
    void clientWithoutElicitationGetsAUsefulToolError() throws Exception {
        Path workspace = workspaceWith("svc", directPom("org.apache.logging.log4j", "log4j-core", "2.14.1"));
        byte[] before = Files.readAllBytes(workspace.resolve("svc/pom.xml"));
        Path config = enabledConfig();
        Path bin = fakeMvn(this.tempDir.resolve("bin"), LOG4J + ":2.14.1");

        try (var server = McpWorkspaceServer.start(workspace, config, withPath(bin), List.of())) {
            CallToolResult optionsOnly = call(server.client(), Map.of(
                    "service", "svc", "package", LOG4J, "options", List.of("2.15.0", "2.25.4")));
            assertRefused(optionsOnly, "2.15.0");
            assertThat(resultText(optionsOnly))
                    .contains("2.25.4")
                    .contains("cannot ask")
                    .contains("version");

            CallToolResult major = call(server.client(), Map.of(
                    "service", "svc", "package", LOG4J, "version", "3.0.0"));
            assertRefused(major, "needs a client that can ask");
            assertThat(Files.readAllBytes(workspace.resolve("svc/pom.xml"))).isEqualTo(before);
        }
    }

    @Test
    void editsAreOffUntilSwitchedOnAndAreReReadEveryTime() throws Exception {
        Path workspace = workspaceWith("svc", directPom("com.fasterxml.jackson.core", "jackson-databind", "2.9.10"));
        Path config = Files.createDirectories(tempDir.resolve("config"));
        Path properties = config.resolve("workspace.properties");

        try (var server = McpWorkspaceServer.start(workspace, config, withPath(
                fakeMvn(tempDir.resolve("bin"), JACKSON + ":2.9.10")), List.of())) {
            McpSyncClient client = server.client();
            assertThat(toolNames(client)).containsExactly("list_services", "list_dependencies");

            Tool applyDefinition = Tool.builder("apply_upgrade", Map.of(
                            "type", "object",
                            "properties", Map.of(
                                    "service", Map.of("type", "string"),
                                    "package", Map.of("type", "string"),
                                    "version", Map.of("type", "string")),
                            "required", List.of("service", "package"),
                            "additionalProperties", false))
                    .build();
            assertUnknownTool(() -> client.tool(applyDefinition).arguments(Map.of(
                    "service", "svc", "package", JACKSON, "version", "2.15.0")).call());

            Files.writeString(properties, "# comment\n");// no edits line
            assertThat(toolNames(client)).containsExactly("list_services", "list_dependencies");

            Files.writeString(properties, "# comment\nedits=off\n");
            assertThat(toolNames(client)).containsExactly("list_services", "list_dependencies");

            Files.writeString(properties, "# comment\nedits=on\n");
            List<Tool> tools = client.tools().list().tools();
            assertThat(tools).extracting(Tool::name)
                    .containsExactly("list_services", "list_dependencies", "apply_upgrade", "check_build");
            Tool apply = tools.get(2);
            assertThat(apply.description())
                    .contains("find_safe_version")
                    .contains("advisory")
                    .contains("service")
                    .contains("options");
            assertThat(apply.inputSchema())
                    .containsEntry("type", "object")
                    .containsEntry("additionalProperties", false)
                    .containsEntry("required", List.of("service", "package"));
            assertThat(apply.outputSchema()).containsEntry("type", "object");
            assertThat(apply.annotations().readOnlyHint()).isFalse();
            assertThat(apply.annotations().destructiveHint()).isTrue();
            assertThat(apply.annotations().idempotentHint()).isTrue();
            for (Tool readOnly : tools.subList(0, 2)) {
                assertThat(readOnly.annotations().readOnlyHint()).isTrue();
            }

            CallToolResult applied = client.tool(apply).arguments(Map.of(
                    "service", "svc", "package", JACKSON, "version", "2.15.0")).call();
            assertThat(structuredContent(applied)).containsEntry("status", "applied");

            Files.writeString(properties, "edits=off\n");
            assertThat(toolNames(client)).containsExactly("list_services", "list_dependencies");
            assertUnknownTool(() -> client.tool(apply).arguments(Map.of(
                    "service", "svc", "package", JACKSON, "version", "2.15.0")).call());
        }
    }

    @Test
    void refusesHostileArgumentsWithoutChangingTheFile() throws Exception {
        Path workspace = workspaceWith("svc", directPom("com.fasterxml.jackson.core", "jackson-databind", "2.9.10"));
        byte[] before = Files.readAllBytes(workspace.resolve("svc/pom.xml"));
        Path config = enabledConfig();
        Path bin = fakeMvn(this.tempDir.resolve("bin"), JACKSON + ":2.9.10");

        try (var server = McpWorkspaceServer.start(workspace, config, withPath(bin), List.of())) {
            McpSyncClient client = server.client();

            assertRefused(call(client, Map.of("service", "../etc", "package", JACKSON, "version", "2.15.0")),
                    "Unknown service");
            assertRefused(call(client, Map.of("service", "svc", "package", "g:a:b", "version", "2.15.0")),
                    "groupId:artifactId");
            assertRefused(call(client, Map.of("service", "svc", "package", "g:", "version", "2.15.0")),
                    "groupId:artifactId");
            assertRefused(call(client, Map.of("service", "svc", "package", "a<br>:y", "version", "2.15.0")),
                    "groupId:artifactId");
            assertRefused(call(client, Map.of("service", "svc", "package", "org.example:nope", "version", "2.15.0")),
                    "not in the resolved dependencies");
            assertRefused(call(client, Map.of("service", "svc", "package", JACKSON, "version", "${x}")),
                    "plain version");
            assertRefused(call(client, Map.of("service", "svc", "package", JACKSON, "version", "[2,3)")),
                    "plain version");
            assertRefused(call(client, Map.of("service", "svc", "package", JACKSON, "version", "2.15.0 <x>")),
                    "plain version");
            assertRefused(call(client, Map.of("service", "svc", "package", JACKSON, "version", "1.0")),
                    "lower version is refused");
            assertRefused(call(client, Map.of("service", "svc", "package", JACKSON)),
                    "Pass `version`");
            assertRefused(call(client, Map.of("service", "svc", "package", JACKSON, "options", List.of())),
                    "Pass `version`");
            assertRefused(call(client, Map.of("service", "svc", "package", JACKSON, "options", List.of("${x}"))),
                    "plain version");
            assertRefused(call(client, Map.of("service", "svc", "package", JACKSON, "options", List.of("bad version"))),
                    "plain version");
            assertRefused(call(client, Map.of(
                    "service", "svc", "package", JACKSON, "options", List.of("2.15.0", "1.0"))),
                    "lower version is refused");

            CallToolResult equal = call(client, Map.of(
                    "service", "svc", "package", JACKSON, "version", "2.9.10"));
            assertThat(structuredContent(equal))
                    .containsEntry("status", "no_change")
                    .containsEntry("changedIn", null);
            assertThat(Files.readAllBytes(workspace.resolve("svc/pom.xml"))).isEqualTo(before);
        }
    }

    @Test
    void refusesChangesInAModulePomOrProfile() throws Exception {
        Path workspace = tempDir.resolve("workspace");
        Path svc = Files.createDirectories(workspace.resolve("svc"));
        Files.writeString(svc.resolve("pom.xml"), """
                <?xml version="1.0" encoding="UTF-8"?>
                <project xmlns="http://maven.apache.org/POM/4.0.0">
                  <modelVersion>4.0.0</modelVersion>
                  <groupId>com.example</groupId>
                  <artifactId>svc</artifactId>
                  <version>1.0.0</version>
                  <modules><module>app</module></modules>
                </project>
                """);
        Path app = Files.createDirectories(svc.resolve("app"));
        String modulePom = directPom("com.fasterxml.jackson.core", "jackson-databind", "2.9.10");
        Files.writeString(app.resolve("pom.xml"), modulePom);
        Path config = enabledConfig();
        Path bin = fakeMvn(tempDir.resolve("bin"), JACKSON + ":2.9.10");

        try (var server = McpWorkspaceServer.start(workspace, config, withPath(bin), List.of())) {
            CallToolResult result = call(server.client(), Map.of(
                    "service", "svc", "package", JACKSON, "version", "2.15.0"));
            assertRefused(result, "module pom");
            assertThat(Files.readString(svc.resolve("pom.xml"))).doesNotContain("dependencyManagement");
            assertThat(Files.readString(app.resolve("pom.xml"))).isEqualTo(modulePom);
        }
    }

    @Test
    void concurrentUpgradesOfTheSameFileDoNotLoseAChange() throws Exception {
        Path workspace = tempDir.resolve("workspace");
        Path pom = Files.createDirectories(workspace.resolve("svc")).resolve("pom.xml");
        Files.writeString(pom, """
                <?xml version="1.0" encoding="UTF-8"?>
                <project xmlns="http://maven.apache.org/POM/4.0.0">
                  <modelVersion>4.0.0</modelVersion>
                  <groupId>com.example</groupId>
                  <artifactId>svc</artifactId>
                  <version>1.0.0</version>
                  <dependencies>
                    <dependency>
                      <groupId>com.fasterxml.jackson.core</groupId>
                      <artifactId>jackson-databind</artifactId>
                      <version>2.9.10</version>
                    </dependency>
                    <dependency>
                      <groupId>org.apache.logging.log4j</groupId>
                      <artifactId>log4j-core</artifactId>
                      <version>2.14.1</version>
                    </dependency>
                  </dependencies>
                </project>
                """);
        Path config = enabledConfig();
        Path bin = fakeMvn(tempDir.resolve("bin"), JACKSON + ":2.9.10", LOG4J + ":2.14.1");

        try (var server = McpWorkspaceServer.start(workspace, config, withPath(bin), List.of())) {
            McpSyncClient client = server.client();
            var first = new java.util.concurrent.CompletableFuture<CallToolResult>();
            var second = new java.util.concurrent.CompletableFuture<CallToolResult>();
            Thread t1 = Thread.ofVirtual().start(() -> first.complete(call(client, Map.of(
                    "service", "svc", "package", JACKSON, "version", "2.15.0"))));
            Thread t2 = Thread.ofVirtual().start(() -> second.complete(call(client, Map.of(
                    "service", "svc", "package", LOG4J, "version", "2.15.0"))));
            t1.join();
            t2.join();

            assertThat(structuredContent(first.join())).containsEntry("status", "applied");
            assertThat(structuredContent(second.join())).containsEntry("status", "applied");
            String pomText = Files.readString(pom);
            assertThat(pomText)
                    .contains("<artifactId>jackson-databind</artifactId>\n      <version>2.15.0</version>")
                    .contains("<artifactId>log4j-core</artifactId>\n      <version>2.15.0</version>");
        }
    }


    @Test
    void refusesToWriteWhenTheFileChangedWhileTheEditWasInFlight() throws Exception {
        Path workspace = workspaceWith("svc", directPom("com.fasterxml.jackson.core", "jackson-databind", "2.9.10"));
        PomFile pom = PomFile.read(workspace, "svc");
        PomEdit.Result edit = PomEdit.apply(pom.text(), JACKSON, "2.9.10", "2.15.0");
        String external = pom.text().replace("2.9.10", "2.14.1");
        Files.writeString(pom.path(), external);

        assertThatThrownBy(() -> pom.write(edit.text(), pom.fingerprint()))
                .isInstanceOf(EditException.class)
                .hasMessageContaining("changed while the upgrade was being made");
        assertThat(Files.readString(pom.path())).isEqualTo(external);
        try (var files = Files.list(pom.path().getParent())) {
            assertThat(files.map(path -> path.getFileName().toString()).toList())
                    .containsExactly("pom.xml");
        }
    }

    @Test
    void preservesBomAndLatin1EncodingAndPermissions() throws Exception {
        Path workspace = tempDir.resolve("workspace");
        Path svc = Files.createDirectories(workspace.resolve("svc"));
        String pomText = "<?xml version=\"1.0\" encoding=\"ISO-8859-1\"?>\n"
                + "<project>\n"
                + "  <modelVersion>4.0.0</modelVersion>\n"
                + "  <groupId>com.example</groupId>\n"
                + "  <artifactId>svc</artifactId>\n"
                + "  <version>1.0.0</version>\n"
                + "  <!-- caf\u00e9 -->\n"
                + "  <dependencies>\n"
                + "    <dependency>\n"
                + "      <groupId>com.fasterxml.jackson.core</groupId>\n"
                + "      <artifactId>jackson-databind</artifactId>\n"
                + "      <version>2.9.10</version>\n"
                + "    </dependency>\n"
                + "  </dependencies>\n"
                + "</project>\n";
        Path pom = svc.resolve("pom.xml");
        Files.write(pom, pomText.getBytes(StandardCharsets.ISO_8859_1));
        Set<PosixFilePermission> permissions = PosixFilePermissions.fromString("r--r--r--");
        Files.setPosixFilePermissions(pom, permissions);
        Path config = enabledConfig();
        Path bin = fakeMvn(tempDir.resolve("bin"), JACKSON + ":2.9.10");

        try (var server = McpWorkspaceServer.start(workspace, config, withPath(bin), List.of())) {
            CallToolResult result = call(server.client(), Map.of(
                    "service", "svc", "package", JACKSON, "version", "2.15.0"));
            assertThat(structuredContent(result)).containsEntry("status", "applied");
            byte[] bytes = Files.readAllBytes(pom);
            String decoded = new String(bytes, StandardCharsets.ISO_8859_1);
            assertThat(decoded)
                    .contains("<!-- caf\u00e9 -->")
                    .contains("<version>2.15.0</version>")
                    .contains("encoding=\"ISO-8859-1\"");
            assertThat(Files.getPosixFilePermissions(pom)).isEqualTo(permissions);
        }
        Files.setPosixFilePermissions(pom, PosixFilePermissions.fromString("rw-r--r--"));

        // UTF-8 with BOM keeps the BOM.
        Files.writeString(pom, "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"
                + "<project>\n"
                + "  <modelVersion>4.0.0</modelVersion>\n"
                + "  <groupId>com.example</groupId>\n"
                + "  <artifactId>svc</artifactId>\n"
                + "  <version>1.0.0</version>\n"
                + "  <dependencies><dependency>\n"
                + "    <groupId>com.fasterxml.jackson.core</groupId>\n"
                + "    <artifactId>jackson-databind</artifactId>\n"
                + "    <version>2.15.0</version>\n"
                + "  </dependency></dependencies>\n"
                + "</project>\n");
        byte[] body = Files.readAllBytes(pom);
        byte[] withBom = new byte[body.length + 3];
        withBom[0] = (byte) 0xEF;
        withBom[1] = (byte) 0xBB;
        withBom[2] = (byte) 0xBF;
        System.arraycopy(body, 0, withBom, 3, body.length);
        Files.write(pom, withBom);

        Path binAfterFirst = fakeMvn(tempDir.resolve("bin-2"), JACKSON + ":2.15.0");
        try (var server = McpWorkspaceServer.start(workspace, config, withPath(binAfterFirst), List.of())) {
            CallToolResult result = call(server.client(), Map.of(
                    "service", "svc", "package", JACKSON, "version", "2.16.0"));
            assertThat(structuredContent(result)).containsEntry("status", "applied");
            byte[] bytes = Files.readAllBytes(pom);
            assertThat(bytes[0]).isEqualTo((byte) 0xEF);
            assertThat(bytes[1]).isEqualTo((byte) 0xBB);
            assertThat(bytes[2]).isEqualTo((byte) 0xBF);
            assertThat(new String(bytes, 3, bytes.length - 3, StandardCharsets.UTF_8))
                    .contains("<version>2.16.0</version>");
        }
    }


    @Test
    void refusesRareDependencyManagementFormsWithoutChangingTheFile() throws Exception {
        Path workspace = tempDir.resolve("workspace");
        Path svc = Files.createDirectories(workspace.resolve("svc"));
        Path pom = svc.resolve("pom.xml");
        Path config = enabledConfig();
        Path bin = fakeMvn(tempDir.resolve("bin"), JACKSON + ":2.9.10");

        String emptyManagement = """
                <?xml version="1.0" encoding="UTF-8"?>
                <project xmlns="http://maven.apache.org/POM/4.0.0">
                  <modelVersion>4.0.0</modelVersion>
                  <groupId>com.example</groupId>
                  <artifactId>svc</artifactId>
                  <version>1.0.0</version>
                  <dependencyManagement></dependencyManagement>
                </project>
                """;
        Files.writeString(pom, emptyManagement);
        try (var server = McpWorkspaceServer.start(workspace, config, withPath(bin), List.of())) {
            assertRefused(call(server.client(), Map.of("service", "svc", "package", JACKSON, "version", "2.15.0")),
                    "by hand");
            assertThat(Files.readString(pom)).isEqualTo(emptyManagement);
        }

        String managedWithoutVersion = """
                <?xml version="1.0" encoding="UTF-8"?>
                <project xmlns="http://maven.apache.org/POM/4.0.0">
                  <modelVersion>4.0.0</modelVersion>
                  <groupId>com.example</groupId>
                  <artifactId>svc</artifactId>
                  <version>1.0.0</version>
                  <dependencyManagement>
                    <dependencies>
                      <dependency>
                        <groupId>com.fasterxml.jackson.core</groupId>
                        <artifactId>jackson-databind</artifactId>
                      </dependency>
                    </dependencies>
                  </dependencyManagement>
                </project>
                """;
        Files.writeString(pom, managedWithoutVersion);
        try (var server = McpWorkspaceServer.start(workspace, config, withPath(bin), List.of())) {
            assertRefused(call(server.client(), Map.of("service", "svc", "package", JACKSON, "version", "2.15.0")),
                    "managed entry");
            assertThat(Files.readString(pom)).isEqualTo(managedWithoutVersion);
        }
    }


    @Test
    void doesNotAskAQuestionWhenTheEditWouldBeRefused() throws Exception {
        Path workspace = workspaceWith("svc", """
                <?xml version="1.0" encoding="UTF-8"?>
                <project xmlns="http://maven.apache.org/POM/4.0.0">
                  <modelVersion>4.0.0</modelVersion>
                  <groupId>com.example</groupId>
                  <artifactId>svc</artifactId>
                  <version>1.0.0</version>
                  <dependencies>
                    <dependency>
                      <groupId>com.fasterxml.jackson.core</groupId>
                      <artifactId>jackson-databind</artifactId>
                      <version>${missing.version}</version>
                    </dependency>
                  </dependencies>
                </project>
                """);
        byte[] before = Files.readAllBytes(workspace.resolve("svc/pom.xml"));
        Path config = enabledConfig();
        Path bin = fakeMvn(this.tempDir.resolve("bin"), JACKSON + ":2.9.10");

        try (var server = McpWorkspaceServer.start(workspace, config, withPath(bin), List.of())) {
            AtomicInteger asked = new AtomicInteger();
            McpSyncElicitationHandler<ElicitFormRequest> handler = form -> {
                asked.incrementAndGet();
                return ElicitResult.cancel();
            };

            assertRefused(call(server.client(), Map.of(
                    "service", "svc", "package", JACKSON, "version", "3.0.0"), handler), "not defined");
            assertRefused(call(server.client(), Map.of(
                    "service", "svc", "package", JACKSON, "options", List.of("2.15.0", "3.0.0")), handler), "not defined");
            assertThat(asked.get()).isZero();
            assertThat(Files.readAllBytes(workspace.resolve("svc/pom.xml"))).isEqualTo(before);
        }
    }

    private Map<String, Object> majorArgs() {
        return Map.of("service", "svc", "package", LOG4J, "version", "3.0.0");
    }

    private static CallToolResult call(McpSyncClient client, Map<String, Object> arguments) {
        return client.tool("apply_upgrade").arguments(arguments).call();
    }

    private static CallToolResult call(
            McpSyncClient client,
            Map<String, Object> arguments,
            McpSyncElicitationHandler<ElicitFormRequest> handler) {
        return client.tool("apply_upgrade").arguments(arguments).formElicitation(handler).call();
    }

    private static void assertRefused(CallToolResult result, String message) {
        assertThat(result.isError()).as("error result for: %s", resultText(result)).isTrue();
        assertThat(resultText(result)).contains(message);
    }

    private static void assertUnknownTool(org.assertj.core.api.ThrowableAssert.ThrowingCallable call) {
        assertThatThrownBy(call)
                .isInstanceOf(McpException.class)
                .hasMessageContaining("Unknown tool: apply_upgrade");
    }

    private static List<String> toolNames(McpSyncClient client) {
        return client.tools().list().tools().stream().map(Tool::name).toList();
    }

    private static String resultText(CallToolResult result) {
        return result.content().stream()
                .filter(TextContent.class::isInstance)
                .map(TextContent.class::cast)
                .map(TextContent::text)
                .findFirst()
                .orElse("");
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> structuredContent(CallToolResult result) {
        assertThat(result.isError()).isNotEqualTo(Boolean.TRUE);
        return (Map<String, Object>) result.structuredContent();
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> property(ElicitFormRequest form, String name) {
        Map<String, Object> schema = form.requestedSchema();
        Map<String, Object> properties = (Map<String, Object>) schema.get("properties");
        return (Map<String, Object>) properties.get(name);
    }

    private Path enabledConfig() throws IOException {
        Path config = Files.createDirectories(tempDir.resolve("config-" + System.nanoTime()));
        Files.writeString(config.resolve("workspace.properties"), "# test config\nedits=on\n");
        return config;
    }

    private Path workspaceWith(String service, String pom) throws IOException {
        Path workspace = tempDir.resolve("workspace");
        Path folder = Files.createDirectories(workspace.resolve(service));
        Files.writeString(folder.resolve("pom.xml"), pom);
        return workspace;
    }

    private static String directPom(String groupId, String artifactId, String version) {
        return """
                <?xml version="1.0" encoding="UTF-8"?>
                <project xmlns="http://maven.apache.org/POM/4.0.0">
                  <modelVersion>4.0.0</modelVersion>
                  <groupId>com.example</groupId>
                  <artifactId>svc</artifactId>
                  <version>1.0.0</version>
                  <dependencies>
                    <dependency>
                      <groupId>%s</groupId>
                      <artifactId>%s</artifactId>
                      <version>%s</version>
                    </dependency>
                  </dependencies>
                </project>
                """.formatted(groupId, artifactId, version);
    }

    /** Writes an executable fake {@code mvn} that answers dependency:tree with the given packages. */
    private static Path fakeMvn(Path bin, String... packages) throws IOException {
        Files.createDirectories(bin);
        StringBuilder children = new StringBuilder();
        for (int i = 0; i < packages.length; i++) {
            String[] parts = packages[i].split(":");
            if (i > 0) {
                children.append(",");
            }
            children.append("{\"groupId\":\"").append(parts[0])
                    .append("\",\"artifactId\":\"").append(parts[1])
                    .append("\",\"version\":\"").append(parts[2])
                    .append("\",\"scope\":\"compile\"}");
        }
        String json = "{\"groupId\":\"com.example\",\"artifactId\":\"svc\",\"version\":\"1.0.0\","
                + "\"children\":[" + children + "]}";
        Path mvn = bin.resolve("mvn");
        Files.writeString(mvn, """
                #!/bin/sh
                out=""
                for arg in "$@"; do
                  case "$arg" in
                    -DoutputFile=*) out="${arg#-DoutputFile=}" ;;
                  esac
                done
                cat > "$out" <<'JSON'
                %s
                JSON
                exit 0
                """.formatted(json));
        assertThat(mvn.toFile().setExecutable(true)).isTrue();
        return bin;
    }

    private static Map<String, String> withPath(Path first) {
        return Map.of("PATH", first + File.pathSeparator + System.getenv("PATH"));
    }

    private static void assertStdoutIsOnlyJsonRpc(McpWorkspaceServer server) {
        for (String line : server.stdoutLines()) {
            assertThat(line).as("stdout line").startsWith("{").endsWith("}");
            assertThat(line).doesNotContain("tool=\"apply_upgrade\"");
        }
    }
}
