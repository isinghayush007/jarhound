package io.github.isinghayush007.jarhound.workspace;

import static org.assertj.core.api.Assertions.assertThat;

import io.modelcontextprotocol.json.McpJsonDefaults;
import io.modelcontextprotocol.json.McpJsonMapper;
import io.modelcontextprotocol.modern.McpSchema.CallToolResult;
import io.modelcontextprotocol.modern.McpSchema.TextContent;
import io.modelcontextprotocol.modern.client.McpSyncClient;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ListDependenciesToolTest {

    @TempDir
    Path tempDir;

    @Test
    void listsDirectAndTransitiveDependenciesOfTheOrdersServiceSample() throws Exception {
        Path samples = Path.of(System.getProperty("user.dir"), "..", "samples").toAbsolutePath().normalize();
        Map<String, String> before = snapshot(samples);

        try (var server = McpWorkspaceServer.start(samples)) {
            CallToolResult result = listDependencies(server.client(), "orders-service");
            assertThat(result.isError()).isNotEqualTo(Boolean.TRUE);
            Map<String, Object> content = structuredContent(result);
            assertThat(content).containsOnlyKeys("service", "path", "dependencies", "warnings");
            assertThat(content)
                    .containsEntry("service", "orders-service")
                    .containsEntry("path", "orders-service");
            assertThat(dependencies(content))
                    .containsExactly(
                            dependency("org.apache.logging.log4j:log4j-core", "2.14.1", "compile", true),
                            dependencyWithVia(
                                    "org.apache.logging.log4j:log4j-api",
                                    "2.14.1",
                                    "compile",
                                    "org.apache.logging.log4j:log4j-core"));
            assertThat(warnings(content)).isEmpty();

            List<String> diagnostics = server.awaitDiagnosticLines(1);
            assertThat(diagnostics).hasSize(1);
            assertThat(diagnostics.get(0))
                    .contains("tool=\"list_dependencies\"")
                    .contains("status=\"Success\"")
                    .contains("downstream-maven-calls=\"1\"")
                    .contains("downstream-maven-failures=\"0\"");
            assertStdoutIsOnlyJsonRpc(server);
        }
        assertThat(snapshot(samples)).isEqualTo(before);
    }

    @Test
    void resolvesServicesByNameOrPathAndRejectsUnknownAmbiguousAndParentNames() throws Exception {
        Path workspace = tempDir.resolve("workspace");
        writePom(workspace.resolve("a/orders"), pom("com.example", "orders-a", "1.0.0", ""));
        writePom(workspace.resolve("b/orders"), pom("com.example", "orders-b", "1.0.0", ""));
        writePom(workspace.resolve("other"), pom("com.example", "other", "1.0.0", ""));

        try (var server = McpWorkspaceServer.start(workspace)) {
            McpSyncClient client = server.client();

            CallToolResult missing = listDependencies(client, "missing");
            assertThat(missing.isError()).isTrue();
            assertThat(resultText(missing)).contains("Unknown service").contains("orders").contains("other");

            CallToolResult parent = listDependencies(client, "../");
            assertThat(parent.isError()).isTrue();
            assertThat(resultText(parent)).contains("Unknown service").doesNotContain(workspace.toString());

            CallToolResult duplicate = listDependencies(client, "orders");
            assertThat(duplicate.isError()).isTrue();
            assertThat(resultText(duplicate)).contains("a/orders").contains("b/orders");

            CallToolResult byPath = listDependencies(client, "a/orders");
            assertThat(byPath.isError()).isNotEqualTo(Boolean.TRUE);
            Map<String, Object> content = structuredContent(byPath);
            assertThat(content).containsOnlyKeys("service", "path", "dependencies", "warnings");
            assertThat(content)
                    .containsEntry("service", "orders")
                    .containsEntry("path", "a/orders");
            assertThat(dependencies(content)).isEmpty();
            assertThat(warnings(content)).isEmpty();

            List<String> diagnostics = server.awaitDiagnosticLines(4);
            assertThat(diagnostics).hasSize(4);
            for (int i = 0; i < 3; i++) {
                assertThat(diagnostics.get(i))
                        .contains("tool=\"list_dependencies\"")
                        .contains("status=\"Failure\"")
                        .doesNotContain("downstream-maven-calls");
            }
            assertThat(diagnostics.get(3))
                    .contains("tool=\"list_dependencies\"")
                    .contains("status=\"Success\"")
                    .contains("downstream-maven-calls=\"1\"");
            assertStdoutIsOnlyJsonRpc(server);
        }
    }

    @Test
    void mergesAllModulesOfAMultiModuleProjectAndLeavesTheWorkspaceUnchanged() throws Exception {
        Path workspace = tempDir.resolve("workspace");
        writePom(
                workspace.resolve("multi"),
                """
                <?xml version="1.0" encoding="UTF-8"?>
                <project xmlns="http://maven.apache.org/POM/4.0.0">
                  <modelVersion>4.0.0</modelVersion>
                  <groupId>com.example</groupId>
                  <artifactId>multi</artifactId>
                  <version>1.0.0</version>
                  <packaging>pom</packaging>
                  <modules>
                    <module>child-a</module>
                    <module>child-b</module>
                  </modules>
                </project>
                """);
        writePom(
                workspace.resolve("multi/child-a"),
                """
                <?xml version="1.0" encoding="UTF-8"?>
                <project xmlns="http://maven.apache.org/POM/4.0.0">
                  <modelVersion>4.0.0</modelVersion>
                  <parent>
                    <groupId>com.example</groupId>
                    <artifactId>multi</artifactId>
                    <version>1.0.0</version>
                  </parent>
                  <artifactId>child-a</artifactId>
                  <dependencies>
                    <dependency>
                      <groupId>org.apache.logging.log4j</groupId>
                      <artifactId>log4j-core</artifactId>
                      <version>2.14.1</version>
                    </dependency>
                  </dependencies>
                </project>
                """);
        writePom(
                workspace.resolve("multi/child-b"),
                """
                <?xml version="1.0" encoding="UTF-8"?>
                <project xmlns="http://maven.apache.org/POM/4.0.0">
                  <modelVersion>4.0.0</modelVersion>
                  <parent>
                    <groupId>com.example</groupId>
                    <artifactId>multi</artifactId>
                    <version>1.0.0</version>
                  </parent>
                  <artifactId>child-b</artifactId>
                  <dependencies>
                    <dependency>
                      <groupId>commons-collections</groupId>
                      <artifactId>commons-collections</artifactId>
                      <version>3.2.1</version>
                    </dependency>
                  </dependencies>
                </project>
                """);
        Map<String, String> before = snapshot(workspace);

        try (var server = McpWorkspaceServer.start(workspace)) {
            CallToolResult result = listDependencies(server.client(), "multi");
            assertThat(result.isError()).isNotEqualTo(Boolean.TRUE);
            Map<String, Object> content = structuredContent(result);
            assertThat(content).containsOnlyKeys("service", "path", "dependencies", "warnings");
            assertThat(content).containsEntry("service", "multi").containsEntry("path", "multi");
            assertThat(dependencies(content))
                    .containsExactly(
                            dependency("commons-collections:commons-collections", "3.2.1", "compile", true),
                            dependency("org.apache.logging.log4j:log4j-core", "2.14.1", "compile", true),
                            dependencyWithVia(
                                    "org.apache.logging.log4j:log4j-api",
                                    "2.14.1",
                                    "compile",
                                    "org.apache.logging.log4j:log4j-core"));
            assertThat(warnings(content)).isEmpty();
            assertStdoutIsOnlyJsonRpc(server);
        }
        assertThat(snapshot(workspace)).isEqualTo(before);
    }

    @Test
    void listsDependenciesThatMavenCannotResolve() throws Exception {
        Path workspace = tempDir.resolve("workspace");
        writePom(
                workspace.resolve("missing"),
                pom(
                        "com.example",
                        "missing",
                        "1.0.0",
                        """
                        <dependencies>
                          <dependency>
                            <groupId>com.example</groupId>
                            <artifactId>does-not-exist</artifactId>
                            <version>9.9.9</version>
                          </dependency>
                        </dependencies>
                        """));

        try (var server = McpWorkspaceServer.start(workspace)) {
            CallToolResult result = listDependencies(server.client(), "missing");
            assertThat(result.isError()).isNotEqualTo(Boolean.TRUE);
            Map<String, Object> content = structuredContent(result);
            assertThat(dependencies(content))
                    .containsExactly(dependency("com.example:does-not-exist", "9.9.9", "compile", true));
            assertThat(warnings(content))
                    .containsExactly("The POM for com.example:does-not-exist:jar:9.9.9 is missing, "
                            + "no dependency information available");
            assertStdoutIsOnlyJsonRpc(server);
        }
    }

    @Test
    void reportsAPackageVersionOnceWithTheDirectDependencyThatBringsItIn() throws Exception {
        Path workspace = tempDir.resolve("workspace");
        writePom(
                workspace.resolve("shared"),
                pom(
                        "com.example",
                        "shared",
                        "1.0.0",
                        """
                        <dependencies>
                          <dependency>
                            <groupId>org.apache.logging.log4j</groupId>
                            <artifactId>log4j-slf4j-impl</artifactId>
                            <version>2.14.1</version>
                          </dependency>
                          <dependency>
                            <groupId>org.apache.logging.log4j</groupId>
                            <artifactId>log4j-core</artifactId>
                            <version>2.14.1</version>
                          </dependency>
                        </dependencies>
                        """));

        try (var server = McpWorkspaceServer.start(workspace)) {
            CallToolResult result = listDependencies(server.client(), "shared");
            assertThat(result.isError()).isNotEqualTo(Boolean.TRUE);
            Map<String, Object> content = structuredContent(result);
            assertThat(dependencies(content))
                    .containsExactly(
                            dependency("org.apache.logging.log4j:log4j-core", "2.14.1", "compile", true),
                            dependency("org.apache.logging.log4j:log4j-slf4j-impl", "2.14.1", "compile", true),
                            dependencyWithVia(
                                    "org.apache.logging.log4j:log4j-api",
                                    "2.14.1",
                                    "compile",
                                    "org.apache.logging.log4j:log4j-slf4j-impl"),
                            dependencyWithVia(
                                    "org.slf4j:slf4j-api",
                                    "1.7.25",
                                    "compile",
                                    "org.apache.logging.log4j:log4j-slf4j-impl"));
            assertThat(warnings(content)).isEmpty();
            assertStdoutIsOnlyJsonRpc(server);
        }
    }

    @Test
    void keepsEveryVersionOfAPackageDeclaredInDifferentModules() throws Exception {
        Path workspace = twoModuleWorkspace(
                "twoversions",
                dependencyXml("org.apache.logging.log4j", "log4j-core", "2.17.1"),
                dependencyXml("org.apache.logging.log4j", "log4j-core", "2.14.1"));

        try (var server = McpWorkspaceServer.start(workspace)) {
            CallToolResult result = listDependencies(server.client(), "twoversions");
            assertThat(result.isError()).isNotEqualTo(Boolean.TRUE);
            Map<String, Object> content = structuredContent(result);
            assertThat(content)
                    .containsEntry("service", "twoversions")
                    .containsEntry("path", "twoversions");
            assertThat(dependencies(content))
                    .containsExactly(
                            dependency("org.apache.logging.log4j:log4j-core", "2.14.1", "compile", true),
                            dependency("org.apache.logging.log4j:log4j-core", "2.17.1", "compile", true),
                            dependencyWithVia(
                                    "org.apache.logging.log4j:log4j-api",
                                    "2.14.1",
                                    "compile",
                                    "org.apache.logging.log4j:log4j-core"),
                            dependencyWithVia(
                                    "org.apache.logging.log4j:log4j-api",
                                    "2.17.1",
                                    "compile",
                                    "org.apache.logging.log4j:log4j-core"));
            assertThat(warnings(content)).isEmpty();
            assertStdoutIsOnlyJsonRpc(server);
        }
    }

    @Test
    void keepsADirectAndATransitiveVersionOfTheSamePackageAcrossModules() throws Exception {
        Path workspace = twoModuleWorkspace(
                "hidden",
                dependencyXml("org.apache.logging.log4j", "log4j-api", "2.17.1"),
                dependencyXml("org.apache.logging.log4j", "log4j-core", "2.14.1"));

        try (var server = McpWorkspaceServer.start(workspace)) {
            CallToolResult result = listDependencies(server.client(), "hidden");
            assertThat(result.isError()).isNotEqualTo(Boolean.TRUE);
            Map<String, Object> content = structuredContent(result);
            assertThat(dependencies(content))
                    .containsExactly(
                            dependency("org.apache.logging.log4j:log4j-api", "2.17.1", "compile", true),
                            dependency("org.apache.logging.log4j:log4j-core", "2.14.1", "compile", true),
                            dependencyWithVia(
                                    "org.apache.logging.log4j:log4j-api",
                                    "2.14.1",
                                    "compile",
                                    "org.apache.logging.log4j:log4j-core"));
            assertThat(warnings(content)).isEmpty();
            assertStdoutIsOnlyJsonRpc(server);
        }
    }

    @Test
    void rejectsInvalidArgumentsBeforeCallingTheTool() throws Exception {
        Path workspace = tempDir.resolve("workspace");
        writePom(workspace.resolve("orders"), pom("com.example", "orders", "1.0.0", ""));

        try (var server = McpWorkspaceServer.start(workspace)) {
            McpSyncClient client = server.client();

            assertThat(client.tool("list_dependencies").call().isError()).isTrue();
            assertThat(client.tool("list_dependencies")
                            .arguments(Map.of("service", "orders", "extra", true))
                            .call()
                            .isError())
                    .isTrue();
            assertThat(client.tool("list_dependencies")
                            .arguments(Map.of("service", 42))
                            .call()
                            .isError())
                    .isTrue();

            assertThat(server.diagnosticLines()).isEmpty();
            assertStdoutIsOnlyJsonRpc(server);
        }
    }

    @Test
    void reportsAMavenFailureAsOneShortLine() throws Exception {
        Path workspace = tempDir.resolve("workspace");
        writePom(workspace.resolve("orders"), pom("com.example", "orders", "1.0.0", ""));
        Path bin = fakeMvn(
                """
                #!/bin/sh
                echo "noise line one"
                echo "[ERROR] Something specific broke" >&2
                echo "more noise line" >&2
                exit 1
                """);

        try (var server = McpWorkspaceServer.start(workspace, withPath(bin))) {
            CallToolResult result = listDependencies(server.client(), "orders");
            assertThat(result.isError()).isTrue();
            assertThat(resultText(result))
                    .contains("Something specific broke")
                    .doesNotContain("noise line one")
                    .doesNotContain("more noise line");

            List<String> diagnostics = server.awaitDiagnosticLines(1);
            assertThat(diagnostics).hasSize(1);
            assertThat(diagnostics.get(0))
                    .contains("tool=\"list_dependencies\"")
                    .contains("status=\"Failure\"")
                    .contains("downstream-maven-calls=\"1\"")
                    .contains("downstream-maven-failures=\"1\"")
                    .contains("Something specific broke");
            assertStdoutIsOnlyJsonRpc(server);
        }
    }

    @Test
    void reportsMissingMaven() throws Exception {
        Path workspace = tempDir.resolve("workspace");
        writePom(workspace.resolve("orders"), pom("com.example", "orders", "1.0.0", ""));
        Path emptyBin = Files.createDirectories(tempDir.resolve("empty-bin"));

        try (var server = McpWorkspaceServer.start(workspace, Map.of("PATH", emptyBin.toString()))) {
            CallToolResult result = listDependencies(server.client(), "orders");
            assertThat(result.isError()).isTrue();
            assertThat(resultText(result)).contains("Could not start Maven");

            List<String> diagnostics = server.awaitDiagnosticLines(1);
            assertThat(diagnostics).hasSize(1);
            assertThat(diagnostics.get(0))
                    .contains("tool=\"list_dependencies\"")
                    .contains("status=\"Failure\"")
                    .contains("downstream-maven-calls=\"1\"")
                    .contains("downstream-maven-failures=\"1\"")
                    .contains("Could not start Maven");
            assertStdoutIsOnlyJsonRpc(server);
        }
    }

    @Test
    void stopsHangingMavenAndItsChildrenAfterTheTimeout() throws Exception {
        Path workspace = tempDir.resolve("workspace");
        writePom(workspace.resolve("orders"), pom("com.example", "orders", "1.0.0", ""));
        Path isolatedTmp = Files.createDirectories(tempDir.resolve("isolated-tmp"));
        Path parentPid = tempDir.resolve("parent.pid");
        Path childPid = tempDir.resolve("child.pid");
        Path bin = fakeMvn(
                """
                #!/bin/sh
                echo $$ > '%s'
                sleep 120 &
                echo $! > '%s'
                wait
                """
                        .formatted(parentPid, childPid));

        try (var server = McpWorkspaceServer.start(
                workspace,
                withPath(bin),
                List.of("-Djarhound.maven.timeoutMs=1500", "-Djava.io.tmpdir=" + isolatedTmp))) {
            CallToolResult result = listDependencies(server.client(), "orders");
            assertThat(result.isError()).isTrue();
            assertThat(resultText(result)).contains("did not finish within 1500 ms");

            List<String> diagnostics = server.awaitDiagnosticLines(1);
            assertThat(diagnostics).hasSize(1);
            assertThat(diagnostics.get(0))
                    .contains("tool=\"list_dependencies\"")
                    .contains("status=\"Failure\"")
                    .contains("downstream-maven-calls=\"1\"")
                    .contains("downstream-maven-failures=\"1\"")
                    .contains("did not finish within 1500 ms");

            assertThat(isAlive(Long.parseLong(Files.readString(parentPid).strip()))).isFalse();
            assertThat(isAlive(Long.parseLong(Files.readString(childPid).strip()))).isFalse();
            try (var files = Files.list(isolatedTmp)) {
                assertThat(files.toList()).isEmpty();
            }
            assertStdoutIsOnlyJsonRpc(server);
        }
    }

    @Test
    void drainsLargeMavenOutputWithoutBlockingOrLeakingToStdout() throws Exception {
        Path workspace = tempDir.resolve("workspace");
        writePom(workspace.resolve("big"), pom("com.example", "big", "1.0.0", ""));
        Path isolatedTmp = Files.createDirectories(tempDir.resolve("isolated-tmp"));
        Path bin = fakeMvn(
                """
                #!/bin/sh
                out=""
                for arg in "$@"; do
                  case "$arg" in
                    -DoutputFile=*) out="${arg#-DoutputFile=}" ;;
                  esac
                done
                echo "[WARNING] The POM for com.example:lost:jar:1.0 is invalid" >&2
                yes "noise on stdout padding padding padding padding padding padding" | head -n 20000
                yes "noise on stderr padding padding padding padding padding padding" | head -n 20000 >&2
                cat > "$out" <<'JSON'
                {"groupId":"com.example","artifactId":"big","version":"1.0.0",
                 "children":[{"groupId":"org.example","artifactId":"from-fake","version":"2.0.0","scope":"compile"}]}
                JSON
                exit 0
                """);

        try (var server = McpWorkspaceServer.start(
                workspace, withPath(bin), List.of("-Djava.io.tmpdir=" + isolatedTmp))) {
            CallToolResult result = listDependencies(server.client(), "big");
            assertThat(result.isError()).isNotEqualTo(Boolean.TRUE);
            Map<String, Object> content = structuredContent(result);
            assertThat(content).containsOnlyKeys("service", "path", "dependencies", "warnings");
            assertThat(content).containsEntry("service", "big").containsEntry("path", "big");
            assertThat(dependencies(content))
                    .containsExactly(dependency("org.example:from-fake", "2.0.0", "compile", true));
            assertThat(warnings(content))
                    .containsExactly("The POM for com.example:lost:jar:1.0 is invalid");

            List<String> diagnostics = server.awaitDiagnosticLines(1);
            assertThat(diagnostics).hasSize(1);
            assertThat(diagnostics.get(0))
                    .contains("status=\"Success\"")
                    .contains("downstream-maven-calls=\"1\"");
            assertThat(server.stderrLines()).noneMatch(line -> line.contains("noise on"));
            try (var files = Files.list(isolatedTmp)) {
                assertThat(files.toList()).isEmpty();
            }
            assertStdoutIsOnlyJsonRpc(server);
        }
    }

    private static CallToolResult listDependencies(McpSyncClient client, String service) {
        return client.tool("list_dependencies").arguments(Map.of("service", service)).call();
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
        assertThat(result.structuredContent()).isNotNull();
        return (Map<String, Object>) result.structuredContent();
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> dependencies(Map<String, Object> content) {
        return (List<Map<String, Object>>) content.get("dependencies");
    }

    @SuppressWarnings("unchecked")
    private static List<String> warnings(Map<String, Object> content) {
        return (List<String>) content.get("warnings");
    }

    private static Map<String, Object> dependency(String pkg, String version, String scope, boolean direct) {
        return Map.of("package", pkg, "version", version, "scope", scope, "direct", direct);
    }

    private static Map<String, Object> dependencyWithVia(
            String pkg, String version, String scope, String via) {
        return Map.of("package", pkg, "version", version, "scope", scope, "direct", false, "via", via);
    }

    /** Checks that every line the server wrote to stdout is a JSON-RPC response with no tool output. */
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
            assertThat(line).doesNotContain("tool=").doesNotContain("noise on");
        }
    }

    private static boolean isAlive(long pid) {
        return ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false);
    }

    /** Writes an executable fake {@code mvn} script and returns the folder to put first on PATH. */
    private Path fakeMvn(String script) throws IOException {
        Path bin = Files.createDirectories(tempDir.resolve("fake-bin"));
        Path mvn = bin.resolve("mvn");
        Files.writeString(mvn, script);
        assertThat(mvn.toFile().setExecutable(true)).isTrue();
        return bin;
    }

    /** Returns an environment that keeps the current PATH but puts the given folder first. */
    private static Map<String, String> withPath(Path first) {
        return Map.of("PATH", first + File.pathSeparator + System.getenv("PATH"));
    }

    /** Records every path and file content under a folder, so a test can check it stays unchanged. */
    private static Map<String, String> snapshot(Path folder) throws IOException {
        try (var stream = Files.walk(folder)) {
            Map<String, String> entries = new TreeMap<>();
            for (Path path : stream.toList()) {
                String relative = folder.relativize(path).toString();
                entries.put(relative, Files.isDirectory(path) ? "<dir>" : Files.readString(path));
            }
            return entries;
        }
    }

    private static Path writePom(Path folder, String content) throws IOException {
        Files.createDirectories(folder);
        Path pom = folder.resolve("pom.xml");
        Files.writeString(pom, content);
        return pom;
    }

    /** Writes a parent pom with modules a and b, each with one dependency, and returns the workspace. */
    private Path twoModuleWorkspace(String service, String aDependency, String bDependency) throws IOException {
        Path workspace = tempDir.resolve("workspace");
        Path root = workspace.resolve(service);
        writePom(
                root,
                """
                <?xml version="1.0" encoding="UTF-8"?>
                <project xmlns="http://maven.apache.org/POM/4.0.0">
                  <modelVersion>4.0.0</modelVersion>
                  <groupId>com.example</groupId>
                  <artifactId>%s</artifactId>
                  <version>1.0.0</version>
                  <packaging>pom</packaging>
                  <modules>
                    <module>a</module>
                    <module>b</module>
                  </modules>
                </project>
                """
                        .formatted(service));
        writePom(root.resolve("a"), modulePom(service, "a", aDependency));
        writePom(root.resolve("b"), modulePom(service, "b", bDependency));
        return workspace;
    }

    private static String modulePom(String parentArtifactId, String artifactId, String dependency) {
        return """
                <?xml version="1.0" encoding="UTF-8"?>
                <project xmlns="http://maven.apache.org/POM/4.0.0">
                  <modelVersion>4.0.0</modelVersion>
                  <parent>
                    <groupId>com.example</groupId>
                    <artifactId>%s</artifactId>
                    <version>1.0.0</version>
                  </parent>
                  <artifactId>%s</artifactId>
                  <dependencies>
                    %s
                  </dependencies>
                </project>
                """
                .formatted(parentArtifactId, artifactId, dependency);
    }

    private static String dependencyXml(String groupId, String artifactId, String version) {
        return """
                <dependency>
                  <groupId>%s</groupId>
                  <artifactId>%s</artifactId>
                  <version>%s</version>
                </dependency>
                """
                .formatted(groupId, artifactId, version);
    }

    private static String pom(String groupId, String artifactId, String version, String dependencies) {
        return """
                <?xml version="1.0" encoding="UTF-8"?>
                <project xmlns="http://maven.apache.org/POM/4.0.0">
                  <modelVersion>4.0.0</modelVersion>
                  <groupId>%s</groupId>
                  <artifactId>%s</artifactId>
                  <version>%s</version>
                  %s
                </project>
                """
                .formatted(groupId, artifactId, version, dependencies);
    }
}
