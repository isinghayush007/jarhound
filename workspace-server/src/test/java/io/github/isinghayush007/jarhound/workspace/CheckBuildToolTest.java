package io.github.isinghayush007.jarhound.workspace;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.modelcontextprotocol.modern.McpException;
import io.modelcontextprotocol.modern.McpSchema.CallToolResult;
import io.modelcontextprotocol.modern.McpSchema.ProgressParams;
import io.modelcontextprotocol.modern.McpSchema.TextContent;
import io.modelcontextprotocol.modern.McpSchema.Tool;
import io.modelcontextprotocol.modern.client.McpSyncClient;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class CheckBuildToolTest {

    @TempDir
    Path tempDir;

    @Test
    void realMavenReportsAllOutcomesOnSmallProjects() throws Exception {
        Path workspace = tempDir.resolve("workspace");
        writePom(workspace.resolve("clean"), pom("com.example", "clean", "1.0.0", ""));
        writePom(
                workspace.resolve("compile-error"),
                pom("com.example", "compile-error", "1.0.0", ""));
        Files.createDirectories(workspace.resolve("compile-error/src/main/java/com/example"));
        Files.writeString(
                workspace.resolve("compile-error/src/main/java/com/example/App.java"),
                "package com.example;\npublic class App { int x = missing; }\n");

        writePom(
                workspace.resolve("test-fail"),
                pom(
                        "com.example",
                        "test-fail",
                        "1.0.0",
                        """
                        <dependencies>
                          <dependency>
                            <groupId>org.junit.jupiter</groupId>
                            <artifactId>junit-jupiter</artifactId>
                            <version>6.1.3</version>
                            <scope>test</scope>
                          </dependency>
                        </dependencies>
                        """));
        Files.createDirectories(workspace.resolve("test-fail/src/main/java/com/example"));
        Files.writeString(
                workspace.resolve("test-fail/src/main/java/com/example/App.java"),
                "package com.example;\npublic class App { public static int add(int a, int b) { return a + b; } }\n");
        Files.createDirectories(workspace.resolve("test-fail/src/test/java/com/example"));
        Files.writeString(
                workspace.resolve("test-fail/src/test/java/com/example/AppTest.java"),
                """
                package com.example;
                import org.junit.jupiter.api.Test;
                import static org.junit.jupiter.api.Assertions.assertEquals;
                class AppTest { @Test void adds() { assertEquals(3, App.add(1, 1)); } }
                """);

        writePom(
                workspace.resolve("missing-dep"),
                pom(
                        "com.example",
                        "missing-dep",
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

        writeMultiModule(workspace.resolve("multi"));

        try (var server = McpWorkspaceServer.start(workspace, enabledConfig(0))) {
            McpSyncClient client = server.client();

            Map<String, Object> clean = content(checkBuild(client, "clean"));
            assertThat(clean).containsOnlyKeys("service", "status", "durationMs", "failedStep", "errors", "warnings");
            assertThat(clean)
                    .containsEntry("service", "clean")
                    .containsEntry("status", "passed")
                    .containsEntry("failedStep", null)
                    .containsEntry("errors", List.of())
                    .containsEntry("warnings", List.of());
            assertThat(((Number) clean.get("durationMs")).longValue()).isGreaterThanOrEqualTo(0);

            Map<String, Object> compile = content(checkBuild(client, "compile-error"));
            assertThat(compile)
                    .containsEntry("service", "compile-error")
                    .containsEntry("status", "failed")
                    .containsEntry("failedStep", "compiler:compile");
            assertThat(errors(compile)).isNotEmpty().hasSizeLessThanOrEqualTo(20);
            assertThat(errors(compile).stream().mapToInt(String::length).sum()).isLessThanOrEqualTo(4_000);
            assertThat(errors(compile))
                    .anyMatch(line -> line.contains("compile-error/src/main/java/com/example/App.java"))
                    .anyMatch(line -> line.contains("cannot find symbol"))
                    .anyMatch(line -> line.contains("symbol:"))
                    .noneMatch(line -> line.contains(workspace.toString()));

            Map<String, Object> test = content(checkBuild(client, "test-fail"));
            assertThat(test)
                    .containsEntry("service", "test-fail")
                    .containsEntry("status", "failed")
                    .containsEntry("failedStep", "surefire:test");
            assertThat(errors(test))
                    .anyMatch(line -> line.contains("com.example.AppTest")
                            && line.contains("adds")
                            && line.contains("expected: <3> but was: <2>"))
                    .noneMatch(line -> line.startsWith("at "))
                    .noneMatch(line -> line.contains("cwiki.apache.org"));

            Map<String, Object> missing = content(checkBuild(client, "missing-dep"));
            assertThat(missing)
                    .containsEntry("service", "missing-dep")
                    .containsEntry("status", "failed")
                    .containsEntry("failedStep", null);
            assertThat(errors(missing))
                    .anyMatch(line -> line.contains("Failed to execute goal"))
                    .anyMatch(line -> line.contains("does-not-exist"));
            assertThat(warnings(missing))
                    .contains("The POM for com.example:does-not-exist:jar:9.9.9 is missing, "
                            + "no dependency information available");

            Map<String, Object> multi = content(checkBuild(client, "multi"));
            assertThat(multi)
                    .containsEntry("service", "multi")
                    .containsEntry("status", "failed")
                    .containsEntry("failedStep", "compiler:compile");
            assertThat(errors(multi))
                    .anyMatch(line -> line.contains("multi/b/src/main/java/com/example/B.java"))
                    .noneMatch(line -> line.contains(workspace.toString()));

            List<String> diagnostics = server.awaitDiagnosticLines(5);
            assertThat(diagnostics).hasSize(5);
            assertThat(diagnostics.get(0))
                    .contains("tool=\"check_build\"")
                    .contains("outcome=\"passed\"")
                    .contains("status=\"Success\"")
                    .contains("downstream-maven-calls=\"1\"")
                    .contains("downstream-maven-failures=\"0\"");
            assertThat(diagnostics.get(1))
                    .contains("tool=\"check_build\"")
                    .contains("outcome=\"failed\"")
                    .contains("downstream-maven-calls=\"1\"")
                    .contains("downstream-maven-failures=\"1\"");
            assertStdoutIsOnlyJsonRpc(server);
        }
    }

    @Test
    void editsOffHidesTheToolAndStartFailuresAreToolErrors() throws Exception {
        Path workspace = tempDir.resolve("workspace");
        writePom(workspace.resolve("svc"), pom("com.example", "svc", "1.0.0", ""));
        Path bin = fakeMvn(
                """
                #!/bin/sh
                exit 0
                """);
        Path offConfig = Files.createDirectories(tempDir.resolve("off-config"));
        Files.writeString(offConfig.resolve("workspace.properties"), "edits=off\n");

        try (var server = McpWorkspaceServer.start(workspace, offConfig, withPath(bin), List.of())) {
            McpSyncClient client = server.client();
            assertThat(toolNames(client)).containsExactly("list_services", "list_dependencies");
            Tool definition = Tool.builder("check_build", checkBuildInputSchema()).build();
            assertThatThrownBy(() -> client.tool(definition).arguments(Map.of("service", "svc")).call())
                    .isInstanceOf(McpException.class)
                    .hasMessageContaining("Unknown tool: check_build");
        }

        try (var server = McpWorkspaceServer.start(workspace, enabledConfig(0), withPath(bin), List.of())) {
            McpSyncClient client = server.client();
            List<Tool> tools = client.tools().list().tools();
            assertThat(tools).extracting(Tool::name)
                    .containsExactly("list_services", "list_dependencies", "apply_upgrade", "check_build");
            Tool checkBuild = tools.stream()
                    .filter(tool -> tool.name().equals("check_build"))
                    .findFirst()
                    .orElseThrow();
            assertThat(checkBuild.description())
                    .contains("runs the project's own code")
                    .contains("edits=on");
            assertThat(checkBuild.inputSchema()).containsEntry("required", List.of("service"));
            assertThat(checkBuild.outputSchema()).containsEntry("type", "object");
            assertThat(checkBuild.annotations().readOnlyHint()).isFalse();
            assertThat(checkBuild.annotations().destructiveHint()).isFalse();
            assertThat(checkBuild.annotations().openWorldHint()).isTrue();

            CallToolResult unknown = checkBuild(client, "missing");
            assertThat(unknown.isError()).isTrue();
            assertThat(resultText(unknown)).contains("Unknown service");
            List<String> diagnostics = server.awaitDiagnosticLines(1);
            assertThat(diagnostics).hasSize(1);
            assertThat(diagnostics.get(0))
                    .contains("status=\"Failure\"")
                    .doesNotContain("downstream-maven-calls");
        }

        Path emptyBin = Files.createDirectories(tempDir.resolve("empty-bin"));
        try (var server = McpWorkspaceServer.start(
                workspace, enabledConfig(0), Map.of("PATH", emptyBin.toString()), List.of())) {
            CallToolResult noMaven = checkBuild(server.client(), "svc");
            assertThat(noMaven.isError()).isTrue();
            assertThat(resultText(noMaven)).contains("Could not start Maven");

            List<String> diagnostics = server.awaitDiagnosticLines(1);
            assertThat(diagnostics).hasSize(1);
            assertThat(diagnostics.get(0))
                    .contains("tool=\"check_build\"")
                    .contains("status=\"Failure\"")
                    .contains("downstream-maven-calls=\"1\"")
                    .contains("downstream-maven-failures=\"1\"")
                    .contains("Could not start Maven");
        }
    }

    @Test
    void progressArrivesWhileTheBuildRunsOnlyGrowsAndStopsWithTheResult() throws Exception {
        Path workspace = tempDir.resolve("workspace");
        writePom(workspace.resolve("orders-service"), pom("com.example", "orders-service", "1.0.0", ""));
        Path marker = tempDir.resolve("compiled");
        Path bin = fakeMvn(
                """
                #!/bin/sh
                echo "[INFO] --- resources:3.3.1:resources (default-resources) @ orders-service ---"
                echo "[INFO] --- compiler:3.13.0:compile (default-compile) @ orders-service ---"
                touch '%s'
                sleep 0.8
                echo "[INFO] --- surefire:3.2.5:test (default-test) @ orders-service ---"
                sleep 0.8
                exit 0
                """
                        .formatted(marker));
        List<ProgressParams> received = Collections.synchronizedList(new ArrayList<>());
        List<Long> times = Collections.synchronizedList(new ArrayList<>());

        try (var server = McpWorkspaceServer.start(
                workspace, enabledConfig(0), withPath(bin), List.of(), params -> {
                    times.add(System.nanoTime());
                    received.add(params);
                })) {
            CompletableFuture<CallToolResult> future = new CompletableFuture<>();
            Thread call = Thread.ofVirtual().start(() -> {
                try {
                    future.complete(checkBuild(server.client(), "orders-service"));
                } catch (Throwable e) {
                    future.completeExceptionally(e);
                }
            });
            awaitFile(marker, 5_000);

            awaitCondition(() -> !received.isEmpty(), 1_000);
            assertThat(future).isNotDone();
            assertThat(received).isNotEmpty();
            call.join();
            CallToolResult result = future.get(5, TimeUnit.SECONDS);
            long resultAt = System.nanoTime();
            assertThat(structuredContent(result)).containsEntry("status", "passed");
            assertThat(times).allMatch(time -> time <= resultAt);
            assertThat(received).isNotEmpty();
            assertThat(received).allSatisfy(params -> assertThat(params.total()).isNull());
            assertThat(received).allMatch(params -> params.message().startsWith("orders-service: "));
            List<Double> progress = received.stream().map(ProgressParams::progress).toList();
            assertThat(progress).isSorted();
            assertThat(progress).doesNotHaveDuplicates();
            assertThat(received.getLast().message()).isEqualTo("orders-service: surefire:test");

            int count = received.size();
            Thread.sleep(150);
            assertThat(received).hasSize(count);
            assertThat(server.stdoutLines()).anyMatch(line -> line.contains("notifications/progress"));
            assertStdoutIsOnlyJsonRpc(server);
        }
    }

    @Test
    void progressIsAtMostTwiceASecondAndNeverLosesTheLastGoal() throws Exception {
        Path workspace = tempDir.resolve("workspace");
        writePom(workspace.resolve("orders-service"), pom("com.example", "orders-service", "1.0.0", ""));
        Path bin = fakeMvn(
                """
                #!/bin/sh
                for i in 1 2 3 4 5; do
                  echo "[INFO] --- compiler:3.13.0:step$i (default) @ orders-service ---"
                  sleep 0.25
                done
                exit 0
                """);
        List<ProgressParams> received = Collections.synchronizedList(new ArrayList<>());
        List<Long> times = Collections.synchronizedList(new ArrayList<>());

        try (var server = McpWorkspaceServer.start(
                workspace, enabledConfig(0), withPath(bin), List.of(), params -> {
                    times.add(System.nanoTime());
                    received.add(params);
                })) {
            CallToolResult result = checkBuild(server.client(), "orders-service");
            assertThat(structuredContent(result)).containsEntry("status", "passed");
            assertThat(received.size()).isGreaterThanOrEqualTo(2);
            for (int i = 1; i < times.size(); i++) {
                assertThat(TimeUnit.NANOSECONDS.toMillis(times.get(i) - times.get(i - 1)))
                        .isGreaterThanOrEqualTo(450);
            }
            List<Double> progress = received.stream().map(ProgressParams::progress).toList();
            assertThat(progress).isSorted();
            assertThat(progress).doesNotHaveDuplicates();
            assertThat(received.getLast().message()).isEqualTo("orders-service: compiler:step5");
            assertThat(received).allSatisfy(params -> assertThat(params.total()).isNull());
        }
    }

    @Test
    void progressIsNotSentWithoutAToken() throws Exception {
        Path workspace = tempDir.resolve("workspace");
        writePom(workspace.resolve("orders-service"), pom("com.example", "orders-service", "1.0.0", ""));
        Path bin = fakeMvn(
                """
                #!/bin/sh
                echo "[INFO] --- compiler:3.13.0:compile (default-compile) @ orders-service ---"
                echo "[INFO] --- surefire:3.2.5:test (default-test) @ orders-service ---"
                exit 0
                """);

        try (var server = McpWorkspaceServer.start(workspace, enabledConfig(0), withPath(bin), List.of())) {
            CallToolResult result = checkBuild(server.client(), "orders-service");
            assertThat(structuredContent(result)).containsEntry("status", "passed");
            assertThat(server.stdoutLines()).noneMatch(line -> line.contains("notifications/progress"));

            List<String> diagnostics = server.awaitDiagnosticLines(1);
            assertThat(diagnostics).hasSize(1);
            assertThat(diagnostics.get(0))
                    .contains("tool=\"check_build\"")
                    .contains("outcome=\"passed\"")
                    .contains("downstream-maven-calls=\"1\"");
        }
    }

    @Test
    void onlyOneBuildRunsPerServiceWhileTwoServicesBuildTogether() throws Exception {
        Path workspace = tempDir.resolve("workspace");
        writePom(workspace.resolve("orders-service"), pom("com.example", "orders-service", "1.0.0", ""));
        writePom(workspace.resolve("payments-service"), pom("com.example", "payments-service", "1.0.0", ""));
        Path gate = Files.createDirectories(tempDir.resolve("gate"));
        Path bin = fakeMvn(
                """
                #!/bin/sh
                name="$(basename "$PWD")"
                touch "$GATE_DIR/$name.ready"
                while [ ! -f "$GATE_DIR/$name.go" ]; do sleep 0.05; done
                exit 0
                """);
        Map<String, String> environment = new LinkedHashMap<>(withPath(bin));
        environment.put("GATE_DIR", gate.toString());

        try (var server = McpWorkspaceServer.start(workspace, enabledConfig(0), environment, List.of())) {
            McpSyncClient client = server.client();
            CompletableFuture<CallToolResult> first = new CompletableFuture<>();
            Thread firstCall = Thread.ofVirtual().start(() -> {
                try {
                    first.complete(checkBuild(client, "orders-service"));
                } catch (Throwable e) {
                    first.completeExceptionally(e);
                }
            });
            awaitFile(gate.resolve("orders-service.ready"), 5_000);

            CallToolResult second = checkBuild(client, "orders-service");
            assertThat(second.isError()).isTrue();
            assertThat(resultText(second)).contains("already running");

            Files.writeString(gate.resolve("orders-service.go"), "go");
            firstCall.join();
            assertThat(structuredContent(first.get(5, TimeUnit.SECONDS))).containsEntry("status", "passed");
            Files.delete(gate.resolve("orders-service.ready"));
            Files.delete(gate.resolve("orders-service.go"));

            CompletableFuture<CallToolResult> orders = new CompletableFuture<>();
            CompletableFuture<CallToolResult> payments = new CompletableFuture<>();
            Thread ordersCall = Thread.ofVirtual().start(() -> {
                try {
                    orders.complete(checkBuild(client, "orders-service"));
                } catch (Throwable e) {
                    orders.completeExceptionally(e);
                }
            });
            Thread paymentsCall = Thread.ofVirtual().start(() -> {
                try {
                    payments.complete(checkBuild(client, "payments-service"));
                } catch (Throwable e) {
                    payments.completeExceptionally(e);
                }
            });
            awaitFile(gate.resolve("orders-service.ready"), 5_000);
            awaitFile(gate.resolve("payments-service.ready"), 5_000);
            assertThat(orders).isNotDone();
            assertThat(payments).isNotDone();
            Files.writeString(gate.resolve("orders-service.go"), "go");
            Files.writeString(gate.resolve("payments-service.go"), "go");
            ordersCall.join();
            paymentsCall.join();
            assertThat(structuredContent(orders.get(5, TimeUnit.SECONDS))).containsEntry("status", "passed");
            assertThat(structuredContent(payments.get(5, TimeUnit.SECONDS))).containsEntry("status", "passed");
        }
    }

    @Test
    void stopsMavenAndItsChildrenAfterTheBuildTimeout() throws Exception {
        Path workspace = tempDir.resolve("workspace");
        writePom(workspace.resolve("orders-service"), pom("com.example", "orders-service", "1.0.0", ""));
        Path parentPid = tempDir.resolve("parent.pid");
        Path childPid = tempDir.resolve("child.pid");
        Path bin = fakeMvn(
                """
                #!/bin/sh
                echo $$ > '%s'
                sleep 120 &
                echo $! > '%s'
                echo "[INFO] --- compiler:3.13.0:compile (default-compile) @ orders-service ---"
                wait
                """
                        .formatted(parentPid, childPid));

        try (var server = McpWorkspaceServer.start(workspace, enabledConfig(3_000), withPath(bin), List.of())) {
            CompletableFuture<CallToolResult> future = new CompletableFuture<>();
            Thread call = Thread.ofVirtual().start(() -> {
                try {
                    future.complete(checkBuild(server.client(), "orders-service"));
                } catch (Throwable e) {
                    future.completeExceptionally(e);
                }
            });
            awaitFile(parentPid, 5_000);
            awaitFile(childPid, 5_000);
            call.join();
            CallToolResult result = future.get(5, TimeUnit.SECONDS);
            long parent = Long.parseLong(Files.readString(parentPid).strip());
            long child = Long.parseLong(Files.readString(childPid).strip());
            Map<String, Object> content = structuredContent(result);
            assertThat(content)
                    .containsEntry("service", "orders-service")
                    .containsEntry("status", "timed_out")
                    .containsEntry("failedStep", "compiler:compile");
            assertThat(((Number) content.get("durationMs")).longValue()).isGreaterThanOrEqualTo(2_000);
            assertThat(errors(content)).isEmpty();

            awaitDead(parent, 5_000);
            awaitDead(child, 5_000);

            List<String> diagnostics = server.awaitDiagnosticLines(1);
            assertThat(diagnostics).hasSize(1);
            assertThat(diagnostics.get(0))
                    .contains("tool=\"check_build\"")
                    .contains("outcome=\"timed_out\"")
                    .contains("downstream-maven-calls=\"1\"")
                    .contains("downstream-maven-failures=\"1\"")
                    .contains("did not finish within 3000 ms");
            assertStdoutIsOnlyJsonRpc(server);
        }
    }

    @Test
    void stoppingTheServerDuringABuildLeavesNoMavenProcess() throws Exception {
        Path workspace = tempDir.resolve("workspace");
        writePom(workspace.resolve("orders-service"), pom("com.example", "orders-service", "1.0.0", ""));
        Path parentPid = tempDir.resolve("parent.pid");
        Path childPid = tempDir.resolve("child.pid");
        Path bin = fakeMvn(
                """
                #!/bin/sh
                echo $$ > '%s'
                sleep 120 &
                echo $! > '%s'
                echo "[INFO] --- compiler:3.13.0:compile (default-compile) @ orders-service ---"
                wait
                """
                        .formatted(parentPid, childPid));

        McpWorkspaceServer server =
                McpWorkspaceServer.start(workspace, enabledConfig(60_000), withPath(bin), List.of());
        boolean closed = false;
        try {
            Thread call = Thread.ofVirtual().start(() -> {
                try {
                    checkBuild(server.client(), "orders-service");
                } catch (Throwable ignored) {
                    // The server is stopped while the call is in flight.
                }
            });
            awaitFile(parentPid, 5_000);
            awaitFile(childPid, 5_000);
            long parent = Long.parseLong(Files.readString(parentPid).strip());
            long child = Long.parseLong(Files.readString(childPid).strip());

            server.close();
            closed = true;
            call.join(5_000);

            awaitDead(parent, 10_000);
            awaitDead(child, 10_000);
        } finally {
            if (!closed) {
                server.close();
            }
        }
    }

    @Test
    void handlesSilentSignalControlCharactersAndHugeOutput() throws Exception {
        Path workspace = tempDir.resolve("workspace");
        writePom(workspace.resolve("silent"), pom("com.example", "silent", "1.0.0", ""));
        writePom(workspace.resolve("signal"), pom("com.example", "signal", "1.0.0", ""));
        writePom(workspace.resolve("control"), pom("com.example", "control", "1.0.0", ""));
        writePom(workspace.resolve("big"), pom("com.example", "big", "1.0.0", ""));
        writePom(workspace.resolve("badopt"), pom("com.example", "badopt", "1.0.0", ""));
        writePom(workspace.resolve("nooutput"), pom("com.example", "nooutput", "1.0.0", ""));
        Path bin = fakeMvn(
                """
                #!/bin/sh
                name="$(basename "$PWD")"
                case "$name" in
                  silent) exit 0 ;;
                  signal)
                    echo "[INFO] --- compiler:3.13.0:compile (default-compile) @ signal ---"
                    kill -KILL $$
                    ;;
                  control)
                    printf '[INFO] --- compiler:3.13.0:compile (default-compile) @ control ---\\n[ERROR] bad \\001\\002 char\\n'
                    exit 1
                    ;;
                  big)
                    echo "[INFO] --- compiler:3.13.0:compile (default-compile) @ big ---"
                    awk 'BEGIN { s=""; for (j=0;j<300;j++) s=s "x"; for (i=0;i<200000;i++) print "[ERROR] " s " line " i }'
                    exit 1
                    ;;
                  badopt)
                    echo "Unrecognized VM option 'NoSuchOption'"
                    echo "Error: Could not create the Java Virtual Machine."
                    echo "Error: A fatal exception has occurred. Program will exit."
                    exit 1
                    ;;
                  nooutput) exit 1 ;;
                esac
                """);

        try (var server = McpWorkspaceServer.start(workspace, enabledConfig(0), withPath(bin), List.of())) {
            McpSyncClient client = server.client();

            Map<String, Object> silent = content(checkBuild(client, "silent"));
            assertThat(silent)
                    .containsEntry("service", "silent")
                    .containsEntry("status", "passed")
                    .containsEntry("failedStep", null)
                    .containsEntry("errors", List.of())
                    .containsEntry("warnings", List.of());

            Map<String, Object> signal = content(checkBuild(client, "signal"));
            assertThat(signal)
                    .containsEntry("service", "signal")
                    .containsEntry("status", "failed")
                    .containsEntry("failedStep", "compiler:compile");
            assertThat(errors(signal)).singleElement().asString().startsWith("Maven exited with code ");

            Map<String, Object> control = content(checkBuild(client, "control"));
            assertThat(control)
                    .containsEntry("service", "control")
                    .containsEntry("status", "failed")
                    .containsEntry("failedStep", "compiler:compile");
            assertThat(errors(control)).isNotEmpty().anyMatch(line -> line.contains("bad") && line.contains("char"));
            assertThat(errors(control))
                    .noneMatch(line -> line.chars().anyMatch(c -> c < 0x20 || c == 0x7F));

            Map<String, Object> big = content(checkBuild(client, "big"));
            assertThat(big)
                    .containsEntry("service", "big")
                    .containsEntry("status", "failed")
                    .containsEntry("failedStep", "compiler:compile");
            assertThat(errors(big)).isNotEmpty().hasSizeLessThanOrEqualTo(20);
            assertThat(errors(big).stream().mapToInt(String::length).sum()).isLessThanOrEqualTo(4_000);

            Map<String, Object> badopt = content(checkBuild(client, "badopt"));
            assertThat(badopt)
                    .containsEntry("service", "badopt")
                    .containsEntry("status", "failed")
                    .containsEntry("failedStep", null);
            assertThat(errors(badopt)).containsExactly(
                    "Unrecognized VM option 'NoSuchOption'",
                    "Error: Could not create the Java Virtual Machine.",
                    "Error: A fatal exception has occurred. Program will exit.");

            Map<String, Object> nooutput = content(checkBuild(client, "nooutput"));
            assertThat(nooutput)
                    .containsEntry("service", "nooutput")
                    .containsEntry("status", "failed")
                    .containsEntry("failedStep", null);
            assertThat(errors(nooutput)).containsExactly("Maven exited with code 1.");

            assertThat(server.stderrLines()).noneMatch(line -> line.contains("xxxx"));
            assertThat(server.stdoutLines()).allMatch(line -> line.startsWith("{") && line.endsWith("}"));
            List<String> diagnostics = server.awaitDiagnosticLines(6);
            assertThat(diagnostics).hasSize(6);
            assertThat(diagnostics.get(0)).contains("outcome=\"passed\"");
            assertThat(diagnostics.get(1)).contains("outcome=\"failed\"");
            assertThat(diagnostics.get(2)).contains("outcome=\"failed\"");
            assertThat(diagnostics.get(3)).contains("outcome=\"failed\"");
            assertThat(diagnostics.get(4)).contains("outcome=\"failed\"");
            assertThat(diagnostics.get(5)).contains("outcome=\"failed\"");
        }
    }


    @Test
    void cancellingABuildStopsMavenAndItsChildren() throws Exception {
        Path workspace = tempDir.resolve("workspace");
        writePom(workspace.resolve("orders-service"), pom("com.example", "orders-service", "1.0.0", ""));
        Path parentPid = tempDir.resolve("parent.pid");
        Path childPid = tempDir.resolve("child.pid");
        Path bin = fakeMvn(
                """
                #!/bin/sh
                echo $$ > '%s'
                sleep 120 &
                echo $! > '%s'
                echo "[INFO] --- compiler:3.13.0:compile (default-compile) @ orders-service ---"
                wait
                """
                        .formatted(parentPid, childPid));

        try (var server = McpWorkspaceServer.start(
                workspace, enabledConfig(60_000), withPath(bin), List.of(), params -> {
                })) {
            CompletableFuture<Throwable> failed = new CompletableFuture<>();
            Thread call = Thread.ofVirtual().start(() -> {
                try {
                    checkBuild(server.client(), "orders-service");
                    failed.complete(null);
                } catch (Throwable e) {
                    failed.complete(e);
                }
            });
            awaitFile(parentPid, 5_000);
            awaitFile(childPid, 5_000);
            long parent = Long.parseLong(Files.readString(parentPid).strip());
            long child = Long.parseLong(Files.readString(childPid).strip());

            call.interrupt();
            call.join(5_000);
            assertThat(failed.get(5, TimeUnit.SECONDS)).isNotNull();

            awaitDead(parent, 5_000);
            awaitDead(child, 5_000);
            List<String> diagnostics = server.awaitDiagnosticLines(1);
            assertThat(diagnostics).hasSize(1);
            assertThat(diagnostics.get(0))
                    .contains("tool=\"check_build\"")
                    .contains("downstream-maven-calls=\"1\"")
                    .contains("downstream-maven-failures=\"1\"")
                    .contains("Maven was interrupted.");
        }
    }

    private static Map<String, Object> checkBuildInputSchema() {
        return Map.of(
                "type", "object",
                "properties", Map.of("service", Map.of("type", "string")),
                "required", List.of("service"),
                "additionalProperties", false);
    }

    private static void writeMultiModule(Path folder) throws IOException {
        Files.createDirectories(folder);
        Files.writeString(
                folder.resolve("pom.xml"),
                """
                <?xml version="1.0" encoding="UTF-8"?>
                <project xmlns="http://maven.apache.org/POM/4.0.0">
                  <modelVersion>4.0.0</modelVersion>
                  <groupId>com.example</groupId>
                  <artifactId>multi</artifactId>
                  <version>1.0.0</version>
                  <packaging>pom</packaging>
                  <modules>
                    <module>a</module>
                    <module>b</module>
                  </modules>
                  <properties><maven.compiler.release>21</maven.compiler.release></properties>
                </project>
                """);
        writePom(
                folder.resolve("a"),
                """
                <?xml version="1.0" encoding="UTF-8"?>
                <project xmlns="http://maven.apache.org/POM/4.0.0">
                  <modelVersion>4.0.0</modelVersion>
                  <parent>
                    <groupId>com.example</groupId>
                    <artifactId>multi</artifactId>
                    <version>1.0.0</version>
                  </parent>
                  <artifactId>a</artifactId>
                </project>
                """);
        writePom(
                folder.resolve("b"),
                """
                <?xml version="1.0" encoding="UTF-8"?>
                <project xmlns="http://maven.apache.org/POM/4.0.0">
                  <modelVersion>4.0.0</modelVersion>
                  <parent>
                    <groupId>com.example</groupId>
                    <artifactId>multi</artifactId>
                    <version>1.0.0</version>
                  </parent>
                  <artifactId>b</artifactId>
                </project>
                """);
        Files.createDirectories(folder.resolve("a/src/main/java/com/example"));
        Files.writeString(folder.resolve("a/src/main/java/com/example/A.java"), "package com.example; public class A {}\n");
        Files.createDirectories(folder.resolve("b/src/main/java/com/example"));
        Files.writeString(
                folder.resolve("b/src/main/java/com/example/B.java"),
                "package com.example; public class B { int x = missing; }\n");
    }

    private Path enabledConfig(long buildTimeoutMs) throws IOException {
        Path config = Files.createDirectories(tempDir.resolve("config-" + System.nanoTime()));
        StringBuilder properties = new StringBuilder("# test config\nedits=on\n");
        if (buildTimeoutMs > 0) {
            properties.append("build-timeout=").append(buildTimeoutMs).append('\n');
        }
        Files.writeString(config.resolve("workspace.properties"), properties.toString());
        return config;
    }

    private static CallToolResult checkBuild(McpSyncClient client, String service) {
        return client.tool("check_build").arguments(Map.of("service", service)).call();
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
        assertThat(result.isError()).as("error result for: %s", resultText(result)).isNotEqualTo(Boolean.TRUE);
        assertThat(result.structuredContent()).isNotNull();
        return (Map<String, Object>) result.structuredContent();
    }

    private static Map<String, Object> content(CallToolResult result) {
        return structuredContent(result);
    }

    @SuppressWarnings("unchecked")
    private static List<String> errors(Map<String, Object> content) {
        return (List<String>) content.get("errors");
    }

    @SuppressWarnings("unchecked")
    private static List<String> warnings(Map<String, Object> content) {
        return (List<String>) content.get("warnings");
    }

    private static void assertStdoutIsOnlyJsonRpc(McpWorkspaceServer server) {
        assertThat(server.stdoutLines()).isNotEmpty();
        for (String line : server.stdoutLines()) {
            assertThat(line).as("stdout line").startsWith("{").endsWith("}");
        }
    }

    private static void awaitCondition(java.util.function.BooleanSupplier condition, long timeoutMs)
            throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            Thread.sleep(20);
        }
        assertThat(condition.getAsBoolean()).as("condition met within %d ms", timeoutMs).isTrue();
    }

    private static void awaitFile(Path file, long timeoutMs) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        while (System.nanoTime() < deadline) {
            if (Files.exists(file)) {
                return;
            }
            Thread.sleep(20);
        }
        assertThat(file).as("file %s appeared", file).exists();
    }

    private static void awaitDead(long pid, long timeoutMs) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        while (System.nanoTime() < deadline) {
            if (!ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false)) {
                return;
            }
            Thread.sleep(20);
        }
        assertThat(ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false))
                .as("process %d ended", pid)
                .isFalse();
    }

    private Path fakeMvn(String script) throws IOException {
        Path bin = Files.createDirectories(tempDir.resolve("fake-bin-" + System.nanoTime()));
        Path mvn = bin.resolve("mvn");
        Files.writeString(mvn, script);
        assertThat(mvn.toFile().setExecutable(true)).isTrue();
        return bin;
    }

    private static Map<String, String> withPath(Path first) {
        return Map.of("PATH", first + File.pathSeparator + System.getenv("PATH"));
    }

    private static Path writePom(Path folder, String content) throws IOException {
        Files.createDirectories(folder);
        Path pom = folder.resolve("pom.xml");
        Files.writeString(pom, content);
        return pom;
    }

    private static String pom(String groupId, String artifactId, String version, String body) {
        return """
                <?xml version="1.0" encoding="UTF-8"?>
                <project xmlns="http://maven.apache.org/POM/4.0.0">
                  <modelVersion>4.0.0</modelVersion>
                  <groupId>%s</groupId>
                  <artifactId>%s</artifactId>
                  <version>%s</version>
                  <properties><maven.compiler.release>21</maven.compiler.release></properties>
                  %s
                </project>
                """
                .formatted(groupId, artifactId, version, body);
    }
}
