package io.github.isinghayush007.jarhound.workspace;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;

import io.modelcontextprotocol.json.McpJsonDefaults;
import io.modelcontextprotocol.modern.McpException;
import io.modelcontextprotocol.modern.McpSchema.CallToolResult;
import io.modelcontextprotocol.modern.McpSchema.GetPromptResult;
import io.modelcontextprotocol.modern.McpSchema.ListPromptsResult;
import io.modelcontextprotocol.modern.McpSchema.Prompt;
import io.modelcontextprotocol.modern.McpSchema.PromptArgument;
import io.modelcontextprotocol.modern.McpSchema.PromptMessage;
import io.modelcontextprotocol.modern.McpSchema.ReadResourceResult;
import io.modelcontextprotocol.modern.McpSchema.Resource;
import io.modelcontextprotocol.modern.McpSchema.SubscriptionFilter;
import io.modelcontextprotocol.modern.McpSchema.TextContent;
import io.modelcontextprotocol.modern.McpSchema.TextResourceContents;
import io.modelcontextprotocol.modern.McpSchema.Tool;
import io.modelcontextprotocol.modern.client.McpSyncClient;
import io.modelcontextprotocol.modern.client.McpSyncSubscriptionListener;
import io.modelcontextprotocol.modern.client.SubscriptionEvent;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;
import java.util.function.UnaryOperator;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class WorkspaceNoticesTest {

    private static final long AWAIT_SECONDS = 25;
    private static final String ORDERS_POM = "repo://orders/pom.xml";
    private static final String ORDERS_DEPS = "repo://orders/dependencies";
    private static final String SERVICES = "repo://services";
    private static final String LOG4J = "org.apache.logging.log4j:log4j-core";

    @TempDir
    Path tempDir;

    @Test
    void pomUpdatedForInPlaceMovedOverAndDeletedCreatedSaves() throws Exception {
        Path workspace = workspaceWith("orders", simplePom("orders", "1.0.0"));
        try (var server = McpWorkspaceServer.start(workspace)) {
            McpSyncClient client = server.client();
            Listener listener = open(client, spec -> spec.resourceUpdates(ORDERS_POM));
            awaitSubscribed(listener);

            Path pom = workspace.resolve("orders/pom.xml");
            Files.writeString(pom, simplePom("orders", "1.0.1"));
            await(listener, 1, () -> listener.updated(ORDERS_POM), "in-place save notice");
            assertThat(readText(client, ORDERS_POM)).contains("<version>1.0.1</version>");

            Path replacement = workspace.resolve("orders/pom.new");
            Files.writeString(replacement, simplePom("orders", "1.0.2"));
            Files.move(replacement, pom, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            await(listener, 2, () -> listener.updated(ORDERS_POM), "moved-over save notice");
            assertThat(readText(client, ORDERS_POM)).contains("<version>1.0.2</version>");

            Files.delete(pom);
            Files.writeString(pom, simplePom("orders", "1.0.3"));
            await(listener, 3, () -> listener.updated(ORDERS_POM), "deleted-and-created save notice");
            assertThat(readText(client, ORDERS_POM)).contains("<version>1.0.3</version>");
            listener.assertNoErrors();
        }
    }

    @Test
    void dependenciesUpdatedWhenOwnModuleOrParentPomSaved() throws Exception {
        Path workspace = tempDir.resolve("workspace");
        writePom(workspace.resolve("orders"), pomWithModule("orders", "1.0.0", "module-a"));
        writePom(workspace.resolve("orders/module-a"), simplePom("module-a", "1.0.0"));
        writePom(workspace.resolve("parent-service"), simplePom("parent", "1.0.0"));
        writePom(workspace.resolve("child-service"), pomWithParent("child-service", "parent", "1.0.0"));
        Path bin = dependencyVersionFakeMvn();

        try (var server = McpWorkspaceServer.start(workspace, null, withPath(bin), List.of())) {
            McpSyncClient client = server.client();
            Listener listener = open(client, spec -> spec.resourceUpdates(ORDERS_DEPS, "repo://child-service/dependencies"));
            awaitSubscribed(listener);

            Files.writeString(
                    workspace.resolve("orders/pom.xml"),
                    pomWithModule("orders", "1.1.0", "module-a"));
            await(listener, 1, () -> listener.updated(ORDERS_DEPS), "own pom save");
            assertThat(readText(client, ORDERS_DEPS)).contains("\"version\":\"1.1.0\"");

            Files.writeString(workspace.resolve("orders/module-a/pom.xml"), simplePom("module-a", "1.2.0"));
            await(listener, 2, () -> listener.updated(ORDERS_DEPS), "module pom save");
            assertThat(readText(client, ORDERS_DEPS)).contains("\"version\":\"1.2.0\"");

            Files.writeString(workspace.resolve("parent-service/pom.xml"), simplePom("parent", "1.3.0"));
            await(listener, 1, () -> listener.updated("repo://child-service/dependencies"), "parent pom save");
            assertThat(readText(client, "repo://child-service/dependencies")).contains("\"version\":\"1.3.0\"");
            listener.assertNoErrors();
        }
    }

    @Test
    void servicesListAndUpdatedNoticeWhenProjectAddedRenamedAndRemoved() throws Exception {
        Path workspace = workspaceWith("orders", simplePom("orders", "1.0.0"));
        Path outside = tempDir.resolve("outside/new-project");
        writePom(outside, simplePom("new-project", "2.0.0"));

        try (var server = McpWorkspaceServer.start(workspace)) {
            McpSyncClient client = server.client();
            Listener listener = open(client, spec -> spec.resourcesChanged().resourceUpdates(SERVICES));
            awaitSubscribed(listener);

            Files.move(outside, workspace.resolve("new-project"));
            await(listener, 1, listener::resourcesListChanged, "resources/list_changed on add");
            await(listener, 1, () -> listener.updated(SERVICES), "services updated on add");
            assertThat(readText(client, SERVICES)).contains("new-project");

            Files.move(workspace.resolve("new-project"), workspace.resolve("renamed-project"));
            await(listener, 2, listener::resourcesListChanged, "resources/list_changed on rename");
            await(listener, 2, () -> listener.updated(SERVICES), "services updated on rename");
            String renamed = readText(client, SERVICES);
            assertThat(renamed).contains("\"path\":\"renamed-project\"").doesNotContain("\"path\":\"new-project\"");

            Files.move(workspace.resolve("renamed-project"), tempDir.resolve("outside/moved-out"));
            await(listener, 3, listener::resourcesListChanged, "resources/list_changed on remove");
            await(listener, 3, () -> listener.updated(SERVICES), "services updated on remove");
            assertThat(readText(client, SERVICES)).contains("orders").doesNotContain("renamed-project");

            awaitUntil(
                    () -> server.diagnosticLines().stream()
                            .anyMatch(line -> line.contains("phase=\"notice\"")
                                    && line.contains("method=\"resources/list_changed\"")
                                    && line.contains("uris=\"0\"")
                                    && line.contains("delay-ms=\"")),
                    "notice diagnostics line");
            assertThat(server.diagnosticLines())
                    .anyMatch(line -> line.contains("method=\"resources/updated\"") && line.contains("uris=\"1\""));
            listener.assertNoErrors();
        }
    }

    @Test
    void projectAddedInPreexistingNestedFolderIsAnnounced() throws Exception {
        Path workspace = workspaceWith("orders", simplePom("orders", "1.0.0"));
        Files.createDirectories(workspace.resolve("team/nested"));

        try (var server = McpWorkspaceServer.start(workspace)) {
            McpSyncClient client = server.client();
            Listener listener = open(client, spec -> spec.resourcesChanged().resourceUpdates(SERVICES));
            awaitSubscribed(listener);

            Files.writeString(workspace.resolve("team/nested/pom.xml"), simplePom("nested", "2.0.0"));
            await(listener, 1, listener::resourcesListChanged, "resources/list_changed for nested project");
            await(listener, 1, () -> listener.updated(SERVICES), "services updated for nested project");
            assertThat(readText(client, SERVICES)).contains("\"path\":\"team/nested\"");
            assertThat(readText(client, "repo://team%2Fnested/pom.xml")).contains("<version>2.0.0</version>");
            listener.assertNoErrors();
        }
    }

    @Test
    void hiddenConfigFolderIsWatched() throws Exception {
        Path workspace = workspaceWith("orders", simplePom("orders", "1.0.0"));
        Path config = Files.createDirectories(tempDir.resolve(".hidden-config"));
        Files.writeString(config.resolve("workspace.properties"), "edits=off\n");

        try (var server = McpWorkspaceServer.start(workspace, config)) {
            McpSyncClient client = server.client();
            Listener listener = open(client, spec -> spec.toolsChanged());
            awaitSubscribed(listener);
            assertThat(toolNames(client)).doesNotContain("apply_upgrade");

            Files.writeString(config.resolve("workspace.properties"), "edits=on\n");
            await(listener, 1, listener::toolsChanged, "tools/list_changed for hidden config folder");
            assertThat(toolNames(client)).contains("apply_upgrade");
            listener.assertNoErrors();
        }
    }

    @Test
    void noticeDelayUsesTheChangedFilesModificationTime() throws Exception {
        Path workspace = workspaceWith("orders", simplePom("orders", "1.0.0"));
        try (var server = McpWorkspaceServer.start(workspace)) {
            McpSyncClient client = server.client();
            Listener listener = open(client, spec -> spec.resourceUpdates(ORDERS_POM));
            awaitSubscribed(listener);

            Path pom = workspace.resolve("orders/pom.xml");
            Files.writeString(pom, simplePom("orders", "1.0.1"));
            Files.setLastModifiedTime(pom, FileTime.fromMillis(System.currentTimeMillis() - 5_000));
            await(listener, 1, () -> listener.updated(ORDERS_POM), "notice with an old modification time");
            awaitUntil(
                    () -> server.diagnosticLines().stream()
                            .anyMatch(line -> line.contains("phase=\"notice\"")
                                    && line.contains("method=\"resources/updated\"")),
                    "notice diagnostics line");
            String line = server.diagnosticLines().stream()
                    .filter(diagnostic -> diagnostic.contains("phase=\"notice\"")
                            && diagnostic.contains("method=\"resources/updated\""))
                    .findFirst()
                    .orElseThrow();
            Matcher matcher = Pattern.compile("delay-ms=\"(\\d+)\"").matcher(line);
            assertThat(matcher.find()).isTrue();
            assertThat(Long.parseLong(matcher.group(1))).isGreaterThanOrEqualTo(4_000L);
        }
    }

    @Test
    void toolsListChangedWhenEditsSwitchChangesAndNotForTheSameValue() throws Exception {
        Path workspace = workspaceWith("orders", simplePom("orders", "1.0.0"));
        Path config = Files.createDirectories(tempDir.resolve("config"));
        Path properties = config.resolve("workspace.properties");
        Files.writeString(properties, "edits=off\n");

        try (var server = McpWorkspaceServer.start(workspace, config)) {
            McpSyncClient client = server.client();
            Listener listener = open(client, spec -> spec.toolsChanged().resourceUpdates(ORDERS_POM));
            awaitSubscribed(listener);
            assertThat(toolNames(client)).doesNotContain("apply_upgrade");

            Files.writeString(properties, "edits=on\n");
            await(listener, 1, listener::toolsChanged, "tools/list_changed on edits=on");
            assertThat(toolNames(client)).contains("apply_upgrade");

            Files.writeString(properties, "edits=on\n");
            Files.writeString(workspace.resolve("orders/pom.xml"), simplePom("orders", "1.0.1"));
            await(listener, 1, () -> listener.updated(ORDERS_POM), "control pom notice");
            assertThat(listener.toolsChanged()).as("same workspace.properties sends nothing").isEqualTo(1);

            Files.writeString(properties, "edits=off\n");
            await(listener, 2, listener::toolsChanged, "tools/list_changed on edits=off");
            assertThat(toolNames(client)).doesNotContain("apply_upgrade");
            listener.assertNoErrors();
        }
    }

    @Test
    void configFolderAndPromptsFolderCreatedLaterAreWatched() throws Exception {
        Path workspace = workspaceWith("orders", simplePom("orders", "1.0.0"));
        Path config = tempDir.resolve("later-config");
        try (var server = McpWorkspaceServer.start(workspace, config)) {
            McpSyncClient client = server.client();
            Listener listener = open(client, spec -> spec.toolsChanged().promptsChanged());
            awaitSubscribed(listener);
            assertThat(toolNames(client)).doesNotContain("apply_upgrade");

            Files.createDirectories(config.resolve("prompts"));
            Files.writeString(config.resolve("workspace.properties"), "edits=on\n");
            Files.writeString(config.resolve("prompts/greet.md"), "# Greet\n\nHello.\n");
            await(listener, 1, listener::toolsChanged, "tools/list_changed after config folder created");
            await(listener, 1, listener::promptsChanged, "prompts/list_changed after prompts folder created");
            assertThat(toolNames(client)).contains("apply_upgrade");
            assertThat(client.prompts().list().prompts()).extracting(Prompt::name).containsExactly(
                    "plan_upgrades", "greet");
            listener.assertNoErrors();
        }
    }

    @Test
    void promptsFolderLoadsValidFilesLeavesOutBadOnesAndNoticesChanges() throws Exception {
        Path workspace = workspaceWith("orders", simplePom("orders", "1.0.0"));
        Path config = Files.createDirectories(tempDir.resolve("config"));
        Path prompts = Files.createDirectories(config.resolve("prompts"));
        Files.writeString(prompts.resolve("audit.md"), "# Audit service\n\nCheck {{service}} now.\n");
        Files.writeString(prompts.resolve("Bad Name.md"), "# Bad\n\nIgnored.\n");
        Files.writeString(prompts.resolve("no_title.md"), "There is no heading.\n");
        Files.writeString(prompts.resolve("empty_body.md"), "# Empty\n\n");
        Files.writeString(prompts.resolve("plan_upgrades.md"), "# Replacement\n\nCannot replace it.\n");

        try (var server = McpWorkspaceServer.start(workspace, config)) {
            awaitUntil(
                    () -> server.stderrLines().stream().anyMatch(line -> line.contains("Ignoring prompt file")),
                    "bad prompt log line");
            assertThat(server.stderrLines().stream().filter(line -> line.contains("Ignoring prompt file")).count())
                    .isEqualTo(4);
            assertThat(server.stderrLines())
                    .anyMatch(line -> line.contains("plan_upgrades is built in"))
                    .anyMatch(line -> line.contains("file name must use only"));

            McpSyncClient client = server.client();
            ListPromptsResult promptsPage = client.prompts().list();
            assertThat(promptsPage.ttlMs()).isEqualTo(300_000L);
            assertThat(promptsPage.prompts()).extracting(Prompt::name).containsExactly("plan_upgrades", "audit");
            Prompt audit = promptsPage.prompts().get(1);
            assertThat(audit.description()).isEqualTo("Audit service");
            assertThat(audit.arguments()).extracting(PromptArgument::name).containsExactly("service");
            assertThat(audit.arguments().get(0).required()).isTrue();

            assertThat(promptText(client, "audit", Map.of("service", "orders"))).isEqualTo("Check orders now.");
            assertThat(promptText(client, "plan_upgrades", Map.of("service", "orders")))
                    .contains("orders")
                    .contains("attached");
            assertThat(failure(() -> client.prompt("audit").get()))
                    .isInstanceOf(McpException.class)
                    .hasMessageContaining("Missing required argument: service");

            Listener listener = open(client, spec -> spec.promptsChanged());
            awaitSubscribed(listener);

            Files.writeString(prompts.resolve("greet.md"), "# Greet\n\nHello {{name}}.\n");
            await(listener, 1, listener::promptsChanged, "prompts/list_changed on add");
            assertThat(client.prompts().list().prompts()).extracting(Prompt::name).containsExactly(
                    "plan_upgrades", "audit", "greet");
            assertThat(promptText(client, "greet", Map.of("name", "Bob"))).isEqualTo("Hello Bob.");

            Files.writeString(prompts.resolve("audit.md"), "# Audit service\n\nCheck {{service}} again.\n");
            await(listener, 2, listener::promptsChanged, "prompts/list_changed on change");
            assertThat(promptText(client, "audit", Map.of("service", "orders"))).isEqualTo("Check orders again.");

            Files.delete(prompts.resolve("greet.md"));
            await(listener, 3, listener::promptsChanged, "prompts/list_changed on remove");
            assertThat(client.prompts().list().prompts()).extracting(Prompt::name).containsExactly(
                    "plan_upgrades", "audit");
            listener.assertNoErrors();
        }
    }

    @Test
    void examplePromptInConfigFolderLoads() throws Exception {
        Path workspace = workspaceWith("orders", simplePom("orders", "1.0.0"));
        Path config = Path.of("..", "config", "workspace");
        if (!Files.isDirectory(config.resolve("prompts"))) {
            config = Path.of("config", "workspace");
        }
        assertThat(config.resolve("prompts")).isDirectory();
        try (var server = McpWorkspaceServer.start(workspace, config)) {
            McpSyncClient client = server.client();
            assertThat(client.prompts().list().prompts()).extracting(Prompt::name)
                    .contains("plan_upgrades", "audit_dependencies");
            assertThat(promptText(client, "audit_dependencies", Map.of("service", "orders")))
                    .contains("orders")
                    .doesNotContain("{{service}}");
        }
    }

    @Test
    void fiftySavesInASecondGiveOneNoticeWithTheFinalContent() throws Exception {
        Path workspace = workspaceWith("orders", simplePom("orders", "2.0.0"));
        try (var server = McpWorkspaceServer.start(workspace)) {
            McpSyncClient client = server.client();
            Listener listener = open(client, spec -> spec.resourceUpdates(ORDERS_POM));
            awaitSubscribed(listener);

            Path pom = workspace.resolve("orders/pom.xml");
            for (int i = 1; i <= 50; i++) {
                Files.writeString(pom, simplePom("orders", "2.0." + i));
            }
            await(listener, 1, () -> listener.updated(ORDERS_POM), "burst notice");
            assertThat(readText(client, ORDERS_POM)).contains("<version>2.0.50</version>");

            Files.writeString(pom, simplePom("orders", "2.0.51"));
            await(listener, 2, () -> listener.updated(ORDERS_POM), "notice after burst");
            assertThat(listener.updated(ORDERS_POM)).isEqualTo(2);
            assertThat(readText(client, ORDERS_POM)).contains("<version>2.0.51</version>");
            listener.assertNoErrors();
        }
    }

    @Test
    void gitCheckoutOfTenChangedProjectsSendsTenUpdates() throws Exception {
        Path workspace = tempDir.resolve("workspace");
        List<String> services = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            String name = "svc-" + i;
            services.add(name);
            writePom(workspace.resolve(name), simplePom(name, "1.0.0"));
        }
        git(workspace, "init", "-b", "main");
        git(workspace, "config", "user.email", "test@example.com");
        git(workspace, "config", "user.name", "Test");
        git(workspace, "add", ".");
        git(workspace, "commit", "-m", "initial");
        git(workspace, "checkout", "-b", "other");
        for (String name : services) {
            Files.writeString(workspace.resolve(name).resolve("pom.xml"), simplePom(name, "1.1.0"));
        }
        git(workspace, "add", ".");
        git(workspace, "commit", "-m", "other");
        git(workspace, "checkout", "main");

        List<String> uris = services.stream().map(name -> "repo://" + name + "/pom.xml").toList();
        try (var server = McpWorkspaceServer.start(workspace)) {
            McpSyncClient client = server.client();
            Listener listener = open(client, spec -> spec.resourceUpdates(uris.toArray(String[]::new)));
            awaitSubscribed(listener);

            git(workspace, "checkout", "other");
            await(listener, 10, () -> listener.received.stream()
                    .filter(SubscriptionEvent.ResourceUpdated.class::isInstance)
                    .map(event -> ((SubscriptionEvent.ResourceUpdated) event).uri())
                    .distinct()
                    .count(), "ten pom notices after git checkout");
            for (String uri : uris) {
                assertThat(readText(client, uri)).contains("<version>1.1.0</version>");
            }
            listener.assertNoErrors();
        }
    }

    @Test
    void workspaceWithFiveThousandOtherFilesStillNoticesChanges() throws Exception {
        Path workspace = workspaceWith("orders", simplePom("orders", "1.0.0"));
        for (int i = 0; i < 5_000; i++) {
            Files.writeString(workspace.resolve("other-%04d.txt".formatted(i)), "x");
        }
        try (var server = McpWorkspaceServer.start(workspace)) {
            McpSyncClient client = server.client();
            Listener listener = open(client, spec -> spec.resourceUpdates(ORDERS_POM));
            awaitSubscribed(listener);

            Files.writeString(workspace.resolve("other-0001.txt"), "changed");
            Files.writeString(workspace.resolve("orders/pom.xml"), simplePom("orders", "1.0.1"));
            await(listener, 1, () -> listener.updated(ORDERS_POM), "notice with 5000 other files");
            assertThat(readText(client, ORDERS_POM)).contains("<version>1.0.1</version>");
            listener.assertNoErrors();
        }
    }

    @Test
    void nothingSentForTargetsNoChangeOtherUrisAndUnaskedKinds() throws Exception {
        Path workspace = tempDir.resolve("workspace");
        writePom(workspace.resolve("orders"), simplePom("orders", "1.0.0"));
        writePom(workspace.resolve("control"), simplePom("control", "1.0.0"));
        writePom(workspace.resolve("other"), simplePom("other", "1.0.0"));
        writePom(workspace.resolve("orders/target"), simplePom("target", "1.0.0"));
        String controlUri = "repo://control/pom.xml";

        try (var server = McpWorkspaceServer.start(workspace)) {
            McpSyncClient client = server.client();
            Listener listener = open(client, spec -> spec.resourceUpdates(ORDERS_POM, controlUri));
            awaitSubscribed(listener);

            Files.writeString(workspace.resolve("orders/target/pom.xml"), simplePom("target", "9.9.9"));
            Files.writeString(workspace.resolve("orders/pom.xml"), simplePom("orders", "1.0.1"));
            await(listener, 1, () -> listener.updated(ORDERS_POM), "orders notice after target change");
            assertThat(listener.updated(ORDERS_POM)).isEqualTo(1);
            assertThat(readText(client, ORDERS_POM)).contains("<version>1.0.1</version>");

            Files.writeString(workspace.resolve("orders/pom.xml"), simplePom("orders", "1.0.1"));
            Files.writeString(workspace.resolve("control/pom.xml"), simplePom("control", "1.0.1"));
            await(listener, 1, () -> listener.updated(controlUri), "control notice after same-content save");
            assertThat(listener.updated(ORDERS_POM)).as("save without a change sends nothing").isEqualTo(1);

            writePom(workspace.resolve("other"), simplePom("other", "2.0.0"));
            Files.writeString(workspace.resolve("other/pom.xml"), simplePom("other", "2.0.1"));
            writePom(workspace.resolve("new-project"), simplePom("new-project", "1.0.0"));
            Files.writeString(workspace.resolve("control/pom.xml"), simplePom("control", "1.0.2"));
            await(listener, 2, () -> listener.updated(controlUri), "second control notice");
            assertThat(listener.updated(ORDERS_POM)).isEqualTo(1);
            assertThat(listener.resourcesListChanged()).isZero();
            assertThat(listener.toolsChanged()).isZero();
            assertThat(listener.promptsChanged()).isZero();
            assertThat(listener.received.stream()
                            .filter(SubscriptionEvent.ResourceUpdated.class::isInstance)
                            .map(event -> ((SubscriptionEvent.ResourceUpdated) event).uri()))
                    .containsOnly(ORDERS_POM, controlUri);

            Files.writeString(workspace.resolve("orders/pom.xml"), simplePom("orders", "1.0.3"));
            await(listener, 2, () -> listener.updated(ORDERS_POM), "orders notice after unchanged ones");
            assertThat(readText(client, ORDERS_POM)).contains("<version>1.0.3</version>");

            awaitUntil(
                    () -> server.diagnosticLines().stream()
                            .filter(line -> line.contains("phase=\"notice\""))
                            .count() >= 3,
                    "notice diagnostic lines");
            List<String> noticeLines = server.diagnosticLines().stream()
                    .filter(line -> line.contains("phase=\"notice\""))
                    .toList();
            assertThat(noticeLines)
                    .allMatch(line -> line.contains("method=\"resources/updated\"") && line.contains("uris=\"1\""))
                    .noneMatch(line -> line.contains("method=\"resources/list_changed\""))
                    .noneMatch(line -> line.contains("method=\"tools/list_changed\""))
                    .noneMatch(line -> line.contains("method=\"prompts/list_changed\""))
                    .noneMatch(line -> line.contains("1.0.3") || line.contains("9.9.9"));
            listener.assertNoErrors();
        }
    }

    @Test
    void twoListenersWithDifferentFiltersEachGetOnlyTheirNotices() throws Exception {
        Path workspace = workspaceWith("orders", simplePom("orders", "1.0.0"));
        McpWorkspaceServer server = McpWorkspaceServer.start(workspace);
        try {
            McpSyncClient client = server.client();
            Listener resources = open(client, spec -> spec.resourceUpdates(ORDERS_POM));
            Listener lists = open(client, spec -> spec.resourcesChanged());
            awaitSubscribed(resources);
            awaitSubscribed(lists);

            Files.writeString(workspace.resolve("orders/pom.xml"), simplePom("orders", "1.0.1"));
            await(resources, 1, () -> resources.updated(ORDERS_POM), "pom notice to first listener");
            writePom(workspace.resolve("added-one"), simplePom("added-one", "1.0.0"));
            await(lists, 1, lists::resourcesListChanged, "list notice to second listener");
            assertThat(resources.resourcesListChanged()).isZero();
            assertThat(lists.updated(ORDERS_POM)).isZero();
        } finally {
            server.close();
        }
    }

    @Test
    void listenerThatEndsStopsGettingNoticesAndServerEndLogsStreamEnd() throws Exception {
        Path workspace = workspaceWith("orders", simplePom("orders", "1.0.0"));
        McpWorkspaceServer server = McpWorkspaceServer.start(workspace);
        try {
            McpSyncClient client = server.client();
            Listener first = open(client, spec -> spec.resourceUpdates(ORDERS_POM));
            Listener second = open(client, spec -> spec.resourcesChanged());
            awaitSubscribed(first);
            awaitSubscribed(second);
            Files.writeString(workspace.resolve("orders/pom.xml"), simplePom("orders", "1.0.1"));
            await(first, 1, () -> first.updated(ORDERS_POM), "first listener notice");

            first.close();
            awaitUntil(
                    () -> server.diagnosticLines().stream().anyMatch(line -> line.contains("phase=\"stream-end\"")),
                    "stream-end diagnostic line");

            Files.writeString(workspace.resolve("orders/pom.xml"), simplePom("orders", "1.0.2"));
            writePom(workspace.resolve("added-one"), simplePom("added-one", "1.0.0"));
            await(second, 1, second::resourcesListChanged, "second listener list notice");
            assertThat(second.updated(ORDERS_POM)).isZero();
            assertThat(first.errors).isEmpty();

            server.close();
            awaitUntil(
                    () -> server.diagnosticLines().stream().anyMatch(line -> line.contains("phase=\"stream-end\"")),
                    "stream-end after server ends");
            assertThat(server.diagnosticLines().stream().filter(line -> line.contains("phase=\"stream-end\"")).count())
                    .isEqualTo(2);
        } finally {
            server.close();
        }
    }

    @Test
    void applyUpgradeGivesExactlyOneNoticeForThePom() throws Exception {
        Path workspace = tempDir.resolve("workspace");
        String svcPom = """
                <?xml version="1.0" encoding="UTF-8"?>
                <project xmlns="http://maven.apache.org/POM/4.0.0">
                  <modelVersion>4.0.0</modelVersion>
                  <groupId>com.example</groupId>
                  <artifactId>svc</artifactId>
                  <version>1.0.0</version>
                  <dependencies>
                    <dependency>
                      <groupId>org.apache.logging.log4j</groupId>
                      <artifactId>log4j-core</artifactId>
                      <version>2.14.1</version>
                    </dependency>
                  </dependencies>
                </project>
                """;
        writePom(workspace.resolve("svc"), svcPom);
        writePom(workspace.resolve("control"), simplePom("control", "1.0.0"));
        Path config = Files.createDirectories(tempDir.resolve("config"));
        Files.writeString(config.resolve("workspace.properties"), "edits=on\n");
        Path bin = fakeMvn(LOG4J + ":2.14.1");
        String controlUri = "repo://control/pom.xml";

        try (var server = McpWorkspaceServer.start(workspace, config, withPath(bin), List.of())) {
            McpSyncClient client = server.client();
            Listener real = open(client, spec -> spec.resourceUpdates("repo://svc/pom.xml", controlUri));
            awaitSubscribed(real);

            CallToolResult result = client.tool("apply_upgrade")
                    .arguments(Map.of("service", "svc", "package", LOG4J, "version", "2.25.4"))
                    .call();
            assertThat(result.isError()).isNotEqualTo(Boolean.TRUE);
            await(real, 1, () -> real.updated("repo://svc/pom.xml"), "apply_upgrade notice");
            assertThat(readText(client, "repo://svc/pom.xml")).contains("<version>2.25.4</version>");

            Files.writeString(workspace.resolve("control/pom.xml"), simplePom("control", "1.0.1"));
            await(real, 1, () -> real.updated(controlUri), "control notice");
            assertThat(real.updated("repo://svc/pom.xml")).isEqualTo(1);
            real.assertNoErrors();
        }
    }

    @Test
    void aliasUriAndListedUriGetTheirOwnNoticesAndInvalidUrisAreNotHonoured() throws Exception {
        Path workspace = workspaceWith("team/orders-app", simplePom("orders-app", "1.0.0"));
        String nameUri = "repo://orders-app/pom.xml";
        try (var server = McpWorkspaceServer.start(workspace)) {
            McpSyncClient client = server.client();
            assertThat(client.resources().list().resources())
                    .extracting(Resource::uri)
                    .contains("repo://team%2Forders-app/pom.xml");
            assertThat(readText(client, nameUri)).contains("orders-app");

            Listener byName = open(client, spec -> spec.resourceUpdates(nameUri));
            Listener byPath = open(client, spec -> spec.resourceUpdates("repo://team%2Forders-app/pom.xml"));
            Listener mixed = open(client, spec -> spec.resourceUpdates(nameUri, "http://bad/pom.xml", "repo://missing/pom.xml"));
            SubscriptionEvent.Subscribed subscribed = awaitSubscribed(mixed);
            assertThat(subscribed.honoured().resourceSubscriptionsOrEmpty()).containsExactly(nameUri);
            awaitSubscribed(byName);
            awaitSubscribed(byPath);

            Files.writeString(workspace.resolve("team/orders-app/pom.xml"), simplePom("orders-app", "1.0.1"));
            await(byName, 1, () -> byName.updated(nameUri), "notice to name alias");
            await(byPath, 1, () -> byPath.updated("repo://team%2Forders-app/pom.xml"), "notice to listed path");
            await(mixed, 1, () -> mixed.updated(nameUri), "notice to mixed filter");
            assertThat(readText(client, nameUri)).contains("<version>1.0.1</version>");
            assertThat(readText(client, "repo://team%2Forders-app/pom.xml")).contains("<version>1.0.1</version>");
            assertThat(byName.received.stream().filter(SubscriptionEvent.ResourceUpdated.class::isInstance)).hasSize(1);
            assertThat(byPath.received.stream().filter(SubscriptionEvent.ResourceUpdated.class::isInstance)).hasSize(1);
        }
    }

    private static Listener open(McpSyncClient client, UnaryOperator<McpSyncClient.ListenSpec> configure) {
        Listener listener = new Listener();
        listener.listening = configure.apply(client.listen()).open(new McpSyncSubscriptionListener() {
            @Override
            public void onEvent(SubscriptionEvent event) {
                listener.received.add(event);
            }

            @Override
            public void onError(Throwable error) {
                listener.errors.add(error);
            }

            @Override
            public void onComplete() {
                listener.completed.set(true);
            }
        });
        return listener;
    }

    private static SubscriptionEvent.Subscribed awaitSubscribed(Listener listener) throws InterruptedException {
        awaitUntil(
                () -> listener.received.stream().anyMatch(SubscriptionEvent.Subscribed.class::isInstance)
                        || !listener.errors.isEmpty(),
                "subscription acknowledgement");
        listener.assertNoErrors();
        return (SubscriptionEvent.Subscribed) listener.received.stream()
                .filter(SubscriptionEvent.Subscribed.class::isInstance)
                .findFirst()
                .orElseThrow();
    }

    private static void await(Listener listener, long expected, LongSupplier current, String description)
            throws InterruptedException {
        awaitUntil(() -> current.getAsLong() >= expected || !listener.errors.isEmpty(), description);
        listener.assertNoErrors();
        assertThat(current.getAsLong()).as(description).isGreaterThanOrEqualTo(expected);
    }

    private static void awaitUntil(BooleanSupplier condition, String description) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(AWAIT_SECONDS);
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            Thread.sleep(25);
        }
        fail("Timed out after " + AWAIT_SECONDS + " s waiting for " + description);
    }

    private static String readText(McpSyncClient client, String uri) {
        ReadResourceResult result = client.resource(uri).read();
        assertThat(result.contents()).hasSize(1);
        return ((TextResourceContents) result.contents().get(0)).text();
    }

    private static String promptText(McpSyncClient client, String name, Map<String, String> arguments) {
        GetPromptResult result = client.prompt(name).arguments(arguments).get();
        PromptMessage message = result.messages().get(0);
        return ((TextContent) message.content()).text();
    }

    private static List<String> toolNames(McpSyncClient client) {
        return client.tools().list().tools().stream().map(Tool::name).toList();
    }

    private static Throwable failure(Runnable call) {
        try {
            call.run();
            return null;
        } catch (Throwable e) {
            return e;
        }
    }

    private Path workspaceWith(String service, String pom) throws IOException {
        Path workspace = tempDir.resolve("workspace-" + System.nanoTime());
        writePom(workspace.resolve(service), pom);
        return workspace;
    }

    private static Path writePom(Path folder, String content) throws IOException {
        Files.createDirectories(folder);
        Path pom = folder.resolve("pom.xml");
        Files.writeString(pom, content);
        return pom;
    }

    private static String simplePom(String artifactId, String version) {
        return """
                <?xml version="1.0" encoding="UTF-8"?>
                <project xmlns="http://maven.apache.org/POM/4.0.0">
                  <modelVersion>4.0.0</modelVersion>
                  <groupId>com.example</groupId>
                  <artifactId>%s</artifactId>
                  <version>%s</version>
                </project>
                """
                .formatted(artifactId, version);
    }

    private static String pomWithModule(String artifactId, String version, String module) {
        return """
                <?xml version="1.0" encoding="UTF-8"?>
                <project xmlns="http://maven.apache.org/POM/4.0.0">
                  <modelVersion>4.0.0</modelVersion>
                  <groupId>com.example</groupId>
                  <artifactId>%s</artifactId>
                  <version>%s</version>
                  <modules>
                    <module>%s</module>
                  </modules>
                </project>
                """
                .formatted(artifactId, version, module);
    }

    private static String pomWithParent(String artifactId, String parentArtifactId, String parentVersion) {
        return """
                <?xml version="1.0" encoding="UTF-8"?>
                <project xmlns="http://maven.apache.org/POM/4.0.0">
                  <modelVersion>4.0.0</modelVersion>
                  <parent>
                    <groupId>com.example</groupId>
                    <artifactId>%s</artifactId>
                    <version>%s</version>
                  </parent>
                  <artifactId>%s</artifactId>
                </project>
                """
                .formatted(parentArtifactId, parentVersion, artifactId);
    }

    private Path dependencyVersionFakeMvn() throws IOException {
        Path bin = Files.createDirectories(tempDir.resolve("bin-" + System.nanoTime()));
        Path mvn = bin.resolve("mvn");
        Files.writeString(
                mvn,
                """
                #!/bin/sh
                out=""
                for arg in "$@"; do
                  case "$arg" in
                    -DoutputFile=*) out="${arg#-DoutputFile=}" ;;
                  esac
                done
                if [ -f module-a/pom.xml ]; then
                  own=$(sed -n 's:.*<version>\\(.*\\)</version>.*:\\1:p' pom.xml | head -1)
                  mod=$(sed -n 's:.*<version>\\(.*\\)</version>.*:\\1:p' module-a/pom.xml | head -1)
                  children="{\\"groupId\\":\\"org.example\\",\\"artifactId\\":\\"own\\",\\"version\\":\\"$own\\",\\"scope\\":\\"compile\\"},{\\"groupId\\":\\"org.example\\",\\"artifactId\\":\\"module-dep\\",\\"version\\":\\"$mod\\",\\"scope\\":\\"compile\\"}"
                elif [ -f ../parent-service/pom.xml ]; then
                  own=$(sed -n 's:.*<version>\\(.*\\)</version>.*:\\1:p' pom.xml | head -1)
                  parent=$(sed -n 's:.*<version>\\(.*\\)</version>.*:\\1:p' ../parent-service/pom.xml | head -1)
                  children="{\\"groupId\\":\\"org.example\\",\\"artifactId\\":\\"own\\",\\"version\\":\\"$own\\",\\"scope\\":\\"compile\\"},{\\"groupId\\":\\"org.example\\",\\"artifactId\\":\\"parent-dep\\",\\"version\\":\\"$parent\\",\\"scope\\":\\"compile\\"}"
                else
                  own=$(sed -n 's:.*<version>\\(.*\\)</version>.*:\\1:p' pom.xml | head -1)
                  children="{\\"groupId\\":\\"org.example\\",\\"artifactId\\":\\"own\\",\\"version\\":\\"$own\\",\\"scope\\":\\"compile\\"}"
                fi
                cat > "$out" <<JSON
                {"groupId":"com.example","artifactId":"svc","version":"1.0.0","children":[$children]}
                JSON
                exit 0
                """);
        assertThat(mvn.toFile().setExecutable(true)).isTrue();
        return bin;
    }

    private Path fakeMvn(String... packages) throws IOException {
        Path bin = Files.createDirectories(tempDir.resolve("bin-" + System.nanoTime()));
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

    private static Map<String, String> withPath(Path bin) {
        return Map.of("PATH", bin + File.pathSeparator + System.getenv("PATH"));
    }

    private static void git(Path directory, String... args) throws Exception {
        List<String> command = new ArrayList<>();
        command.add("git");
        command.add("-C");
        command.add(directory.toString());
        command.addAll(List.of(args));
        Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertThat(process.waitFor(30, TimeUnit.SECONDS)).isTrue();
        assertThat(process.exitValue()).as("git %s: %s", String.join(" ", args), output).isZero();
    }

    private static final class Listener implements AutoCloseable {

        private final List<SubscriptionEvent> received = new CopyOnWriteArrayList<>();
        private final List<Throwable> errors = new CopyOnWriteArrayList<>();
        private final AtomicBoolean completed = new AtomicBoolean();
        private McpSyncClient.Listening listening;

        long updated(String uri) {
            return received.stream()
                    .filter(SubscriptionEvent.ResourceUpdated.class::isInstance)
                    .map(event -> (SubscriptionEvent.ResourceUpdated) event)
                    .filter(event -> event.uri().equals(uri))
                    .count();
        }

        long resourcesListChanged() {
            return received.stream().filter(SubscriptionEvent.ResourcesListChanged.class::isInstance).count();
        }

        long toolsChanged() {
            return received.stream().filter(SubscriptionEvent.ToolsListChanged.class::isInstance).count();
        }

        long promptsChanged() {
            return received.stream().filter(SubscriptionEvent.PromptsListChanged.class::isInstance).count();
        }

        void assertNoErrors() {
            assertThat(errors).isEmpty();
        }

        @Override
        public void close() {
            if (listening != null) {
                listening.close();
            }
        }
    }
}
