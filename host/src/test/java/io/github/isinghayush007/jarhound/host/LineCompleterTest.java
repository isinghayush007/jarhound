package io.github.isinghayush007.jarhound.host;

import static org.assertj.core.api.Assertions.assertThat;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import io.github.isinghayush007.jarhound.common.diagnostics.DiagnosticContext;
import io.github.isinghayush007.jarhound.common.diagnostics.DiagnosticLogger;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.Map;
import org.jline.terminal.TerminalBuilder;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;
import org.slf4j.event.KeyValuePair;

class LineCompleterTest {
    static {
        java.util.logging.Logger.getLogger("org.jline").setLevel(java.util.logging.Level.OFF);
    }


    @TempDir
    static Path tempDir;

    private static ServerConnections workspaceConnections;
    private static LineCompleter completer;
    private static ListAppender<ILoggingEvent> diagnostics;

    @BeforeAll
    static void startWorkspaceServer() throws Exception {
        Path workspace = tempDir.resolve("workspace");
        writePom(workspace.resolve("orders-service"));
        writePom(workspace.resolve("inventory-service"));
        writePom(workspace.resolve("payments-service"));
        workspaceConnections = connect(Map.of("workspace", new HostConfig.Server(
                workspaceServerCommand(workspace), null, List.of("list_services"), List.of(), Map.of(), List.of(), true)));
        completer = new LineCompleter(workspaceConnections, new ServerCatalog(workspaceConnections), new DiagnosticLogger());
        diagnostics = attachDiagnostics();
    }

    @AfterAll
    static void stopWorkspaceServer() {
        if (workspaceConnections != null) {
            workspaceConnections.close();
        }
        detachDiagnostics();
    }

    @BeforeEach
    void resetDiagnostics() {
        diagnostics.list.clear();
    }

    @Test
    void completesPromptNamesAndArgumentsFromTheWorkspaceServer() {
        assertThat(values("/")).contains("/plan_upgrades");
        assertThat(values("/pl")).containsExactly("/plan_upgrades");
        assertThat(values("/workspace:pl")).containsExactly("/workspace:plan_upgrades");
        assertThat(values("/plan_upgrades ord")).containsExactly("orders-service");
        assertThat(values("/plan_upgrades "))
                .containsExactly("inventory-service", "orders-service", "payments-service");
        assertThat(values("/no_such_prompt")).isEmpty();
        assertThat(values("/no_such_prompt ")).isEmpty();
    }

    @Test
    void completesListedResourcesAndTemplateVariables() {
        assertThat(values("@")).contains("@repo://services").contains("@repo://orders-service/pom.xml");
        assertThat(values("@repo://serv")).containsExactly("@repo://services");
        assertThat(values("@repo://ord")).containsExactly("@repo://orders-service/");
        assertThat(values("@repo://orders-service/"))
                .containsExactlyInAnyOrder(
                        "@repo://orders-service/pom.xml", "@repo://orders-service/dependencies");
        assertThat(values("@repo://orders-service/dep"))
                .containsExactly("@repo://orders-service/dependencies");
        assertThat(values("@repo://")).contains("@repo://inventory-service/", "@repo://services");
    }

    @Test
    void seesAPromptAddedThroughPromptsListChanged() throws Exception {
        Path workspace = tempDir.resolve("prompt-workspace");
        writePom(workspace.resolve("orders-service"));
        Path config = tempDir.resolve("prompt-config");
        Files.createDirectories(config.resolve("prompts"));
        ServerConnections connections = connect(Map.of("workspace", new HostConfig.Server(
                workspaceServerCommand(workspace, config),
                null,
                List.of("list_services"),
                List.of(),
                Map.of(),
                List.of(),
                true)));
        try {
            LineCompleter lateCompleter =
                    new LineCompleter(connections, new ServerCatalog(connections), new DiagnosticLogger());
            long openDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (!listenOpened()) {
                assertThat(System.nanoTime()).as("listen stream open").isLessThan(openDeadline);
                Thread.sleep(50);
            }
            assertThat(values(lateCompleter, "/plan")).contains("/plan_upgrades");
            assertThat(values(lateCompleter, "/late_prompt")).isEmpty();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
            Files.writeString(
                    config.resolve("prompts/late_prompt.md"),
                    "# Late prompt\n\nAsk about {{service}}.\n");
            while (values(lateCompleter, "/late_prompt").isEmpty()) {
                assertThat(System.nanoTime()).as("late prompt completion").isLessThan(deadline);
                Thread.sleep(100);
            }
            assertThat(values(lateCompleter, "/late_prompt")).containsExactly("/late_prompt");
        } finally {
            connections.close();
        }
    }

    @Test
    void sendsEarlierPromptArgumentsAsContext() throws Exception {
        try (FakeEnvironment fake = fakeEnvironment()) {
            assertThat(values(fake.completer(), "/multi_prompt al")).containsExactly("al-alpha", "al-beta");
            assertThat(values(fake.completer(), "/multi_prompt \"first value\" s")).containsExactly("s-done");
            FakeHttpMcpServer.CompletionRequest request =
                    fake.server().completionRequests().get(1);
            assertThat(request.type()).isEqualTo("ref/prompt");
            assertThat(request.reference()).isEqualTo("multi_prompt");
            assertThat(request.argument()).isEqualTo("second");
            assertThat(request.value()).isEqualTo("s");
            assertThat(request.context()).containsEntry("first", "first value");
        }
    }

    @Test
    void sendsTemplateContextAndEncodesValuesInTheUri() throws Exception {
        try (FakeEnvironment fake = fakeEnvironment()) {
            assertThat(values(fake.completer(), "@advisory://package/org/2"))
                    .containsExactly("@advisory://package/org/2-v1", "@advisory://package/org/2-v2");
            FakeHttpMcpServer.CompletionRequest version = fake.server().completionRequests().get(0);
            assertThat(version.type()).isEqualTo("ref/resource");
            assertThat(version.reference()).isEqualTo("advisory://package/{group}/{version}");
            assertThat(version.argument()).isEqualTo("version");
            assertThat(version.value()).isEqualTo("2");
            assertThat(version.context()).containsEntry("group", "org");

            fake.server().answerCompletionsWith(List.of("a b/c"));
            assertThat(values(fake.completer(), "@advisory://package/org/"))
                    .containsExactly("@advisory://package/org/a%20b%2Fc");
        }
    }

    @Test
    void quotesArgumentValuesWithSpacesWhenCompletedInJLine() throws Exception {
        try (FakeEnvironment fake = fakeEnvironment()) {
            fake.server().answerCompletionsWith(List.of("two words"));
            ByteArrayOutputStream output = new ByteArrayOutputStream();
            org.jline.terminal.Terminal jline = TerminalBuilder.builder()
                    .streams(input("/multi_prompt tw\t\nexit\n"), output)
                    .type("xterm")
                    .build();
            Terminal terminal = new Terminal(jline, fake.completer());
            try {
                assertThat(terminal.nextQuestion()).contains("/multi_prompt \"two words\" ");
                assertThat(terminal.nextQuestion()).contains("exit");
            } finally {
                terminal.close();
            }
        }
    }

    @Test
    void suggestionsHaveNoControlCharactersAndStayOnOneLine() throws Exception {
        try (FakeEnvironment fake = fakeEnvironment()) {
            fake.server().answerCompletionsWith(List.of("safe", "bad\u001b[31m\nvalue"));
            List<String> candidates = values(fake.completer(), "/multi_prompt ");
            assertThat(candidates).hasSize(2).contains("safe");
            assertThat(candidates).allSatisfy(candidate -> {
                assertThat(candidate.chars().anyMatch(Character::isISOControl)).isFalse();
                assertThat(candidate).doesNotContain("\n");
            });
        }
    }

    @Test
    void promptArgumentValuesWithDoubleQuotesAreNotOffered() throws Exception {
        try (FakeEnvironment fake = fakeEnvironment()) {
            fake.server().answerCompletionsWith(List.of("say \"hi\"", "plain"));
            assertThat(values(fake.completer(), "/multi_prompt ")).containsExactly("plain");
        }
    }

    @Test
    void slowServerGivesNoSuggestionsWithinOneSecondAndLogsOneLine() throws Exception {
        try (FakeEnvironment fake = fakeEnvironment()) {
            values(fake.completer(), "/multi_prompt ");
            diagnostics.list.clear();
            fake.server().delayEveryRequest(3000);
            long start = System.nanoTime();
            List<String> candidates = values(fake.completer(), "/multi_prompt x");
            long elapsedMs = (System.nanoTime() - start) / 1_000_000;
            assertThat(candidates).isEmpty();
            assertThat(elapsedMs).isLessThan(1500);
            assertThat(completionLines()).hasSize(1)
                    .allSatisfy(line -> assertThat(line)
                            .contains("phase=\"completion\"")
                            .contains("status=\"Failure\""));
        }
    }

    @Test
    void serverErrorGivesNoSuggestionsAndLogsOneLine() throws Exception {
        try (FakeEnvironment fake = fakeEnvironment()) {
            values(fake.completer(), "/multi_prompt ");
            diagnostics.list.clear();
            fake.server().answerWith(500, "text/plain", "Server error");
            assertThat(values(fake.completer(), "/multi_prompt x")).isEmpty();
            assertThat(completionLines()).hasSize(1)
                    .allSatisfy(line -> assertThat(line).contains("phase=\"completion\""));
        }
    }

    @Test
    void serverThatIsGoneGivesNoSuggestionsAndLogsOneLine() throws Exception {
        try (FakeEnvironment fake = fakeEnvironment()) {
            values(fake.completer(), "/multi_prompt ");
            diagnostics.list.clear();
            fake.server().stop();
            assertThat(values(fake.completer(), "/multi_prompt x")).isEmpty();
            assertThat(completionLines()).hasSize(1)
                    .allSatisfy(line -> assertThat(line).contains("phase=\"completion\""));
        }
    }

    private static List<String> values(String line) {
        return values(completer, line);
    }

    private static List<String> values(LineCompleter completer, String line) {
        return completer.candidates(line, line.length()).stream().map(LineCompleter.Chosen::value).toList();
    }

    private static boolean listenOpened() {
        return diagnostics.list.stream()
                .filter(event -> "diagnostics".equals(event.getFormattedMessage()))
                .map(ILoggingEvent::getKeyValuePairs)
                .filter(pairs -> pairs != null)
                .anyMatch(pairs -> pairs.stream().map(pair -> pair.key + "=" + pair.value)
                        .toList()
                        .containsAll(List.of("phase=listen", "event=open")));
    }

    private static List<String> completionLines() {
        return diagnostics.list.stream()
                .filter(event -> "diagnostics".equals(event.getFormattedMessage()))
                .map(LineCompleterTest::format)
                .toList();
    }

    private static String format(ILoggingEvent event) {
        StringBuilder line = new StringBuilder(event.getFormattedMessage());
        List<KeyValuePair> pairs = event.getKeyValuePairs();
        if (pairs != null) {
            pairs.forEach(pair -> line.append(' ').append(pair.key).append("=\"").append(pair.value).append('"'));
        }
        return line.toString();
    }

    private static ListAppender<ILoggingEvent> attachDiagnostics() {
        Logger logger = (Logger) LoggerFactory.getLogger(DiagnosticLogger.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        return appender;
    }

    private static void detachDiagnostics() {
        if (diagnostics != null) {
            Logger logger = (Logger) LoggerFactory.getLogger(DiagnosticLogger.class);
            logger.detachAppender(diagnostics);
            diagnostics.stop();
        }
    }

    private static FakeEnvironment fakeEnvironment() {
        FakeHttpMcpServer server = new FakeHttpMcpServer(List.of(), "Completion server.", true, true);
        ServerConnections connections = connect(Map.of("advisory", new HostConfig.Server(
                null, server.url(), List.of(), List.of(), Map.of(), List.of(), true)));
        LineCompleter fakeCompleter =
                new LineCompleter(connections, new ServerCatalog(connections), new DiagnosticLogger());
        return new FakeEnvironment(server, connections, fakeCompleter);
    }

    private static ServerConnections connect(Map<String, HostConfig.Server> servers) {
        HostConfig config = new HostConfig(
                new HostConfig.Llm("http://localhost:1/v1", "", "test-model", 1000),
                servers,
                5000,
                20,
                200000,
                "off",
                "off",
                128000,
                true,
                true);
        ServerConnections connections = new ServerConnections();
        Terminal terminal = new Terminal(
                new ByteArrayInputStream(new byte[0]),
                new PrintStream(OutputStream.nullOutputStream(), true, StandardCharsets.UTF_8),
                new PrintStream(OutputStream.nullOutputStream(), true, StandardCharsets.UTF_8));
        connections.connect(config, terminal, new DiagnosticContext());
        assertThat(connections.isClosed()).isFalse();
        return connections;
    }

    private static InputStream input(String text) {
        return new ByteArrayInputStream(text.getBytes(StandardCharsets.UTF_8));
    }

    private static void writePom(Path service) throws IOException {
        Files.createDirectories(service);
        Files.writeString(
                service.resolve("pom.xml"),
                """
                <project xmlns="http://maven.apache.org/POM/4.0.0">
                  <modelVersion>4.0.0</modelVersion>
                  <groupId>com.example</groupId>
                  <artifactId>%s</artifactId>
                  <version>1.0.0</version>
                </project>
                """
                        .formatted(service.getFileName()));
    }

    private static Path workspaceServerModule() {
        return Path.of(System.getProperty("user.dir"), "..", "workspace-server").toAbsolutePath().normalize();
    }

    private static List<String> workspaceServerCommand(Path workspace, Path config) {
        List<String> command = new ArrayList<>(List.of(
                Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-Dlogback.configurationFile="
                        + workspaceServerModule().resolve("src/main/resources/logback.xml"),
                "-Dlogback.statusListenerClass=ch.qos.logback.core.status.NopStatusListener",
                "-cp",
                System.getProperty("java.class.path")
                        + File.pathSeparator
                        + workspaceServerModule().resolve("target/classes"),
                "io.github.isinghayush007.jarhound.workspace.WorkspaceServer",
                workspace.toString()));
        if (config != null) {
            command.add(config.toString());
        }
        return command;
    }

    private static List<String> workspaceServerCommand(Path workspace) {
        return workspaceServerCommand(workspace, null);
    }

    private record FakeEnvironment(FakeHttpMcpServer server, ServerConnections connections, LineCompleter completer)
            implements AutoCloseable {
        @Override
        public void close() {
            connections.close();
            server.close();
        }
    }
}
