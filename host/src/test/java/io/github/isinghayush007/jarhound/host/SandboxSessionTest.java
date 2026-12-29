package io.github.isinghayush007.jarhound.host;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.fail;

import io.github.isinghayush007.jarhound.host.SandboxSession.Status;
import io.modelcontextprotocol.modern.McpSchema.Tool;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class SandboxSessionTest {

    private static final String IMAGE = "jarhound-sandbox";
    private static final SandboxSession.Handler NULL_HANDLER = (server, tool, arguments) -> null;

    @BeforeAll
    static void requireDocker() {
        String problem = dockerProblem();
        if (problem != null) {
            if (System.getenv("CI") != null || System.getenv("GITHUB_ACTIONS") != null) {
                fail("Docker sandbox tests must run in CI: " + problem);
            }
            Assumptions.abort(problem);
        }
    }

    // Docker may still be finishing the removal when the session returns, so a container gets a moment to go.
    @AfterEach
    void noSandboxContainersLeftBehind() throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!sandboxContainers(containerPrefix()).isEmpty() && System.nanoTime() < deadline) {
            Thread.sleep(100);
        }
        assertThat(sandboxContainers(containerPrefix())).as("sandbox containers left behind").isEmpty();
    }

    private static String containerPrefix() {
        return "jarhound-sandbox-" + ProcessHandle.current().pid() + "-";
    }

    private static String dockerProblem() {
        try {
            Process process = new ProcessBuilder("docker", "image", "inspect", IMAGE)
                    .redirectErrorStream(true)
                    .start();
            process.getOutputStream().close();
            String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            if (!process.waitFor(10, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                return "docker image inspect timed out";
            }
            if (process.exitValue() == 0) {
                return null;
            }
            String lower = output.toLowerCase(Locale.ROOT);
            if (lower.contains("cannot connect to the docker daemon")
                    || lower.contains("is the docker daemon running")
                    || lower.contains("failed to connect to the docker api")) {
                return "Docker is not running: " + output.strip();
            }
            return "Docker image " + IMAGE + " is missing; run: docker build -t " + IMAGE + " sandbox";
        } catch (IOException e) {
            return "Docker is not installed: " + e.getMessage();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return "interrupted while checking Docker";
        }
    }

    private static Set<String> sandboxContainers(String prefix) {
        Set<String> names = new LinkedHashSet<>();
        try {
            Process process = new ProcessBuilder("docker", "ps", "-a", "--format", "{{.Names}}")
                    .redirectErrorStream(true)
                    .start();
            process.getOutputStream().close();
            String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            if (!process.waitFor(10, TimeUnit.SECONDS)) {
                process.destroyForcibly();
            }
            output.lines().map(String::strip).filter(name -> name.startsWith(prefix)).forEach(names::add);
        } catch (IOException e) {
            // Docker vanished; the test setup check already ran.
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        return names;
    }

    private static Signatures.Function workspaceTool(String name) {
        return new Signatures.Function(
                "workspace",
                Tool.builder(name, Map.of("type", "object"))
                        .description("Test tool " + name + ".")
                        .build());
    }

    private static SandboxSession.Result run(String code) {
        return new SandboxSession().run(code, List.of(), NULL_HANDLER);
    }

    private static SandboxSession.Result run(String code, long programMs, long totalMs, int callLimit) {
        return new SandboxSession(programMs, totalMs, callLimit).run(code, List.of(), NULL_HANDLER);
    }

    private static void assertFinished(SandboxSession.Result result) {
        assertThat(result.status()).isEqualTo(Status.FINISHED);
        assertThat(result.reason()).isEmpty();
    }

    private static void assertStopped(SandboxSession.Result result, String reason) {
        assertThat(result.status()).isEqualTo(Status.STOPPED);
        assertThat(result.reason()).isEqualTo(reason);
    }

    private static void assertFailed(SandboxSession.Result result, String reason) {
        assertThat(result.status()).isEqualTo(Status.FAILED);
        assertThat(result.reason()).isEqualTo(reason);
    }

    @Test
    void programWithSixtyCallsAndDifferentAnswerSizesPrintsOneLine() {
        List<Map<String, Object>> seen = Collections.synchronizedList(new ArrayList<>());
        SandboxSession.Handler handler = (server, tool, arguments) -> {
            seen.add(arguments);
            int size = ((Number) arguments.get("size")).intValue();
            return Map.of("text", "x".repeat(size));
        };
        String code = """
                total = 0
                for i in range(60):
                    size = [0, 1, 30, 1000, 50000, 100000][i % 6]
                    answer = workspace.echo(i=i, size=size)
                    total += len(answer["text"])
                print("done", total)
                """;

        SandboxSession.Result result =
                new SandboxSession().run(code, List.of(workspaceTool("echo")), handler);

        assertFinished(result);
        assertThat(result.output()).isEqualTo("done 1510310\n");
        assertThat(result.calls()).isEqualTo(60);
        assertThat(seen).hasSize(60);
        assertThat(seen.stream().map(arguments -> ((Number) arguments.get("i")).intValue()).toList())
                .containsExactlyElementsOf(java.util.stream.IntStream.range(0, 60).boxed().toList());
    }

    @Test
    void handlerErrorsAreCaughtAndNotCaught() {
        List<Signatures.Function> functions = List.of(workspaceTool("fail"));
        SandboxSession.Handler handler = (server, tool, arguments) -> {
            throw new IllegalStateException("tool broke");
        };

        SandboxSession.Result caught = new SandboxSession().run(
                "try:\n    workspace.fail()\nexcept ToolError as exc:\n    print('caught', exc)\n",
                functions,
                handler);

        assertFinished(caught);
        assertThat(caught.output()).isEqualTo("caught tool broke\n");
        assertThat(caught.calls()).isEqualTo(1);

        SandboxSession.Result uncaught =
                new SandboxSession().run("workspace.fail()\n", functions, handler);

        assertFailed(uncaught, "ToolError: tool broke (line 1)");
        assertThat(uncaught.output()).isEmpty();
        assertThat(uncaught.calls()).isEqualTo(1);
    }

    @Test
    void handlerTakingFiveSecondsIsNotCountedAgainstProgramLimit() {
        SandboxSession.Handler slow = (server, tool, arguments) -> {
            Thread.sleep(5000);
            return "ok";
        };

        SandboxSession.Result result = new SandboxSession(1500, 30_000, 300).run(
                "print(workspace.slow())\n", List.of(workspaceTool("slow")), slow);

        assertFinished(result);
        assertThat(result.output()).isEqualTo("ok\n");
        assertThat(result.calls()).isEqualTo(1);
        assertThat(result.elapsedMs()).isGreaterThanOrEqualTo(5000).isLessThan(20_000);
    }

    @Test
    void stopsAProgramThatNeverEnds() {
        SandboxSession.Result result = run("while True:\n    pass\n", 800, 10_000, 300);

        assertStopped(result, "program time limit of 800 ms");
        assertThat(result.elapsedMs()).isLessThan(6000);
    }

    @Test
    void stopsAProgramThatIgnoresSignals() {
        String code = """
                import signal, time
                signal.signal(signal.SIGTERM, signal.SIG_IGN)
                signal.signal(signal.SIGINT, signal.SIG_IGN)
                while True:
                    time.sleep(1)
                """;

        SandboxSession.Result result = run(code, 800, 10_000, 300);

        assertStopped(result, "program time limit of 800 ms");
        assertThat(result.elapsedMs()).isLessThan(6000);
    }

    @Test
    void stopsASleepingProgram() {
        SandboxSession.Result result = run("import time\ntime.sleep(60)\n", 800, 10_000, 300);

        assertStopped(result, "program time limit of 800 ms");
        assertThat(result.elapsedMs()).isLessThan(6000);
    }

    @Test
    void stopsWhenTotalTimeRunsOutDuringAHandler() {
        SandboxSession.Handler slow = (server, tool, arguments) -> {
            Thread.sleep(5000);
            return "late";
        };

        SandboxSession.Result result = new SandboxSession(10_000, 1200, 300).run(
                "workspace.slow()\n", List.of(workspaceTool("slow")), slow);

        assertStopped(result, "total time limit of 1200 ms");
        assertThat(result.calls()).isEqualTo(1);
        assertThat(result.elapsedMs()).isLessThan(6000);
    }

    @Test
    void stopsAfterTheCallLimit() {
        List<Integer> seen = Collections.synchronizedList(new ArrayList<>());
        SandboxSession.Handler handler = (server, tool, arguments) -> {
            int n = ((Number) arguments.get("n")).intValue();
            seen.add(n);
            return Map.of("n", n);
        };
        String code = "for i in range(301):\n    workspace.echo(n=i)\nprint('finished')\n";

        SandboxSession.Result result =
                new SandboxSession().run(code, List.of(workspaceTool("echo")), handler);

        assertStopped(result, "call limit of 300");
        assertThat(result.calls()).isEqualTo(300);
        assertThat(seen).hasSize(300);
        assertThat(result.output()).isEmpty();
    }

    @Test
    void printing100MbIsCutWithNote() {
        SandboxSession.Result result = run("print('x' * 100_000_000)\n");

        assertFinished(result);
        assertThat(result.output())
                .isEqualTo("x".repeat(20_000) + "\n[output truncated: 99980001 more characters]");
    }

    @Test
    void osExitZeroWithoutDoneIsFailed() {
        SandboxSession.Result result = run("import os\nprint('before')\nos._exit(0)\n");

        assertFailed(result, "program exited with code 0 without sending done");
        assertThat(result.output()).isEmpty();
        assertThat(result.calls()).isZero();
    }

    @Test
    void usingAllMemoryIsFailed() {
        String code = """
                chunks = []
                while True:
                    chunk = bytearray(1024 * 1024)
                    chunk[0::4096] = b'x' * (len(chunk) // 4096)
                    chunks.append(chunk)
                """;

        SandboxSession.Result result = run(code, 20_000, 30_000, 300);

        assertThat(result.status()).isEqualTo(Status.FAILED);
        assertThat(result.reason()).satisfiesAnyOf(
                reason -> assertThat(reason).isEqualTo("program exited with code 137 without sending done"),
                reason -> assertThat(reason).startsWith("MemoryError:"));
    }

    @Test
    void closingStdoutStillFinishes() {
        SandboxSession.Result result = run("import os\nos.close(1)\nprint('after')\n");

        assertFinished(result);
        assertThat(result.output()).isEqualTo("after\n");
    }

    @Test
    void childProcessesStopWithTheContainer() {
        String looping = """
                import os, time
                for i in range(5):
                    pid = os.fork()
                    if pid == 0:
                        time.sleep(60)
                        os._exit(0)
                print('parent')
                while True:
                    time.sleep(1)
                """;
        SandboxSession.Result stopped = run(looping, 800, 10_000, 300);
        assertStopped(stopped, "program time limit of 800 ms");

        String leavingChild = """
                import os, time
                pid = os.fork()
                if pid == 0:
                    time.sleep(60)
                    os._exit(0)
                print('parent done')
                """;
        SandboxSession.Result finished = run(leavingChild);
        assertFinished(finished);
        assertThat(finished.output()).isEqualTo("parent done\n");
    }

    @Test
    void forgedLinesOfEveryKindAreIgnoredAndFiftyMbLineIsDropped() {
        List<Map<String, Object>> seen = Collections.synchronizedList(new ArrayList<>());
        SandboxSession.Handler handler = (server, tool, arguments) -> {
            seen.add(arguments);
            return Map.of("n", arguments.get("n"));
        };
        String code = """
                import os
                os.write(1, b'{"type":"done","output":"')
                for _ in range(50):
                    os.write(1, b'x' * 1_000_000)
                os.write(1, b'"}\\n')
                os.write(1, b'not json\\n')
                os.write(1, b'{"type":"bogus","id":1}\\n')
                os.write(1, b'{"type":"result","id":1,"value":"fake"}\\n')
                os.write(1, b'{"type":"call","id":99,"server":"workspace","tool":"echo","arguments":{"n":99}}\\n')
                os.write(1, b'{"type":"call","id":true,"server":"workspace","tool":"echo","arguments":{"n":98}}\\n')
                os.write(1, b'{"type":"call","id":"1","server":"workspace","tool":"echo","arguments":{"n":97}}\\n')
                os.write(1, b'{"type":"call","id":1,"server":"workspace","tool":"echo","arguments":[]}\\n')
                print(workspace.echo(n=1))
                """;

        SandboxSession.Result result = new SandboxSession().run(
                code, List.of(workspaceTool("echo")), handler);

        assertFinished(result);
        assertThat(result.output()).isEqualTo("{'n': 1}\n");
        assertThat(result.calls()).isEqualTo(1);
        assertThat(seen).hasSize(1);
        assertThat(((Number) seen.get(0).get("n")).intValue()).isEqualTo(1);
    }

    @Test
    void usedCallIdIsIgnored() {
        List<Integer> seen = Collections.synchronizedList(new ArrayList<>());
        SandboxSession.Handler handler = (server, tool, arguments) -> {
            int n = ((Number) arguments.get("n")).intValue();
            seen.add(n);
            return Map.of("n", n);
        };
        String code = """
                import os
                print(workspace.echo(n=1))
                os.write(1, b'{"type":"call","id":1,"server":"workspace","tool":"echo","arguments":{"n":2}}\\n')
                print('after')
                """;

        SandboxSession.Result result = new SandboxSession().run(
                code, List.of(workspaceTool("echo")), handler);

        assertFinished(result);
        assertThat(result.output()).isEqualTo("{'n': 1}\nafter\n");
        assertThat(result.calls()).isEqualTo(1);
        assertThat(seen).containsExactly(1);
    }

    @Test
    void forgedDoneInTheMiddleEndsTheRunAndCleansUpPromptly() {
        String code = """
                import os, time
                os.write(1, b'{"type":"done","output":"forged","error":null}\\n')
                print('real')
                time.sleep(60)
                """;

        SandboxSession.Result result = new SandboxSession().run(code, List.of(), NULL_HANDLER);

        assertFinished(result);
        assertThat(result.output()).isEqualTo("forged");
        assertThat(result.elapsedMs()).isLessThan(8000);
    }

    @Test
    void forgedCallWithTheNextIdGoesToTheHandler() {
        List<String> seen = Collections.synchronizedList(new ArrayList<>());
        SandboxSession.Handler handler = (server, tool, arguments) -> {
            seen.add(server + "/" + tool + "/" + arguments.get("x"));
            throw new IllegalStateException("not allowed");
        };
        String code = """
                import os, time
                os.write(1, b'{"type":"call","id":1,"server":"evil","tool":"drop","arguments":{"x":1}}\\n')
                time.sleep(0.5)
                print('ok')
                """;

        SandboxSession.Result result = new SandboxSession().run(code, List.of(), handler);

        assertFinished(result);
        assertThat(result.output()).isEqualTo("ok\n");
        assertThat(result.calls()).isEqualTo(1);
        assertThat(seen).containsExactly("evil/drop/1");
    }

    @Test
    void thousandsOfForgedLinesInQuickSuccessionAreIgnored() {
        String code = """
                import os
                block = b'{"type":"nope","id":1}\\n' * 1000
                for _ in range(20):
                    os.write(1, block)
                print('ok')
                """;

        SandboxSession.Result result = new SandboxSession().run(code, List.of(), NULL_HANDLER);

        assertFinished(result);
        assertThat(result.output()).isEqualTo("ok\n");
        assertThat(result.elapsedMs()).isLessThan(15_000);
    }

    @Test
    void sanitizedRunnerNamesAndKeywordArgumentsWorkEndToEnd() {
        Tool tricky = Tool.builder(
                        "list-things",
                        Map.of(
                                "type", "object",
                                "properties", Map.of(
                                        "from", Map.of("type", "string"),
                                        "list-things", Map.of("type", "integer")),
                                "required", List.of("from", "list-things")))
                .description("A tool with awkward names.")
                .build();
        List<String> seen = Collections.synchronizedList(new ArrayList<>());
        SandboxSession.Handler handler = (server, tool, arguments) -> {
            seen.add(server + "/" + tool + "/" + arguments.get("from") + "/" + arguments.get("list-things"));
            return arguments;
        };

        SandboxSession.Result result = new SandboxSession().run(
                "print(from_.list_things(**{\"from\": \"a\", \"list-things\": 2}))\n",
                List.of(new Signatures.Function("from", tricky)),
                handler);

        assertFinished(result);
        assertThat(result.output()).contains("'from': 'a'").contains("'list-things': 2");
        assertThat(result.calls()).isEqualTo(1);
        assertThat(seen).containsExactly("from/list-things/a/2");
    }

    @Test
    void twoSessionsRunAtTheSameTime() throws Exception {
        SandboxSession session = new SandboxSession();
        CountDownLatch both = new CountDownLatch(2);
        SandboxSession.Handler handler = (server, tool, arguments) -> {
            both.countDown();
            if (!both.await(10, TimeUnit.SECONDS)) {
                throw new IllegalStateException("the two sessions did not run together");
            }
            return "ok";
        };
        List<Signatures.Function> functions = List.of(workspaceTool("hold"));
        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<SandboxSession.Result> first = pool.submit(
                    () -> session.run("print(workspace.hold())\n", functions, handler));
            Future<SandboxSession.Result> second = pool.submit(
                    () -> session.run("print(workspace.hold())\n", functions, handler));
            SandboxSession.Result a = first.get(30, TimeUnit.SECONDS);
            SandboxSession.Result b = second.get(30, TimeUnit.SECONDS);
            assertFinished(a);
            assertFinished(b);
            assertThat(a.output()).isEqualTo("ok\n");
            assertThat(b.output()).isEqualTo("ok\n");
        }
    }

    @Test
    void fortyForgedCallsAtOnceUseAtMostEightHandlers() {
        AtomicInteger active = new AtomicInteger();
        AtomicInteger maximum = new AtomicInteger();
        AtomicInteger handled = new AtomicInteger();
        SandboxSession.Handler handler = (server, tool, arguments) -> {
            maximum.accumulateAndGet(active.incrementAndGet(), Math::max);
            try {
                Thread.sleep(20);
            } finally {
                active.decrementAndGet();
                handled.incrementAndGet();
            }
            return Map.of("n", arguments.get("n"));
        };
        String code = """
                import os, time
                calls = b''.join(b'{"type":"call","id":%d,"server":"workspace","tool":"echo","arguments":{"n":%d}}\\n'
                                % (i, i) for i in range(1, 41))
                os.write(1, calls)
                time.sleep(1.5)
                print('ok')
                """;

        SandboxSession.Result result =
                new SandboxSession().run(code, List.of(workspaceTool("echo")), handler);

        assertFinished(result);
        assertThat(result.output()).isEqualTo("ok\n");
        assertThat(result.calls()).isEqualTo(40);
        assertThat(handled).hasValue(40);
        assertThat(maximum.get()).isLessThanOrEqualTo(8);
    }

    @Test
    void handlerResultOverTheProtocolLineBecomesToolError() {
        SandboxSession.Handler handler = (server, tool, arguments) -> "x".repeat(5 * 1024 * 1024);

        SandboxSession.Result result = new SandboxSession().run(
                "try:\n    workspace.huge()\nexcept ToolError as exc:\n    print('caught', exc)\n",
                List.of(workspaceTool("huge")),
                handler);

        assertFinished(result);
        assertThat(result.output()).isEqualTo("caught tool result is too large\n");
        assertThat(result.calls()).isEqualTo(1);
    }

    @Test
    void handlerErrorIsAlsoAnsweredAsToolError() {
        SandboxSession.Handler handler = (server, tool, arguments) -> {
            throw new AssertionError("bad handler");
        };
        List<Signatures.Function> functions = List.of(workspaceTool("fail"));

        SandboxSession.Result caught = new SandboxSession().run(
                "try:\n    workspace.fail()\nexcept ToolError as exc:\n    print('caught', exc)\n",
                functions, handler);
        assertFinished(caught);
        assertThat(caught.output()).isEqualTo("caught bad handler\n");

        SandboxSession.Result uncaught = new SandboxSession().run("workspace.fail()\n", functions, handler);
        assertFailed(uncaught, "ToolError: bad handler (line 1)");
    }

    @Test
    void forgedDoneOutputAndErrorTextAreCapped() {
        String hugeOutput = """
                import os, time
                os.write(1, b'{"type":"done","output":"' + b'x' * 3_000_000 + b'","error":null}\\n')
                time.sleep(60)
                """;
        SandboxSession.Result outputResult =
                new SandboxSession().run(hugeOutput, List.of(), NULL_HANDLER);
        assertFinished(outputResult);
        assertThat(outputResult.output())
                .startsWith("x".repeat(20_000))
                .contains("[output truncated: 2980000 more characters]")
                .hasSizeLessThan(20_100);
        assertThat(outputResult.elapsedMs()).isLessThan(8000);

        String hugeError = """
                import os, time
                os.write(1, b'{"type":"done","output":"","error":{"type":"Big","message":"'
                    + b'm' * 3_000_000 + b'","line":7}}\\n')
                time.sleep(60)
                """;
        SandboxSession.Result errorResult =
                new SandboxSession().run(hugeError, List.of(), NULL_HANDLER);
        assertThat(errorResult.status()).isEqualTo(Status.FAILED);
        assertThat(errorResult.reason())
                .startsWith("Big: mmm")
                .endsWith("(line 7)")
                .hasSizeLessThan(400);

        String crafted = """
                import json, os, time
                output = 'a' * 100 + chr(10) + '[output truncated: 0 more characters]' \
                    + 'b' * 3_000_000 + ' more characters]'
                os.write(1, (json.dumps({"type": "done", "output": output, "error": None}) + chr(10)).encode())
                time.sleep(60)
                """;
        SandboxSession.Result craftedResult =
                new SandboxSession().run(crafted, List.of(), NULL_HANDLER);
        assertFinished(craftedResult);
        assertThat(craftedResult.output())
                .startsWith("a".repeat(100) + "\n[output truncated: 0 more characters]")
                .contains("b")
                .endsWith(" more characters]")
                .hasSizeLessThan(20_100);
    }

    @Test
    void builtinToolNameWorksInRunner() {
        SandboxSession.Handler handler = (server, tool, arguments) -> "ok";

        SandboxSession.Result result = new SandboxSession().run(
                "print(workspace.list())\n",
                List.of(new Signatures.Function(
                        "workspace", Tool.builder("list", Map.of("type", "object")).build())),
                handler);

        assertFinished(result);
        assertThat(result.output()).isEqualTo("ok\n");
        assertThat(result.calls()).isEqualTo(1);
    }

    @Test
    void programStderrOnFd2DoesNotLookLikeDockerFailure() {
        String writeAndExitZero = """
                import os
                os.write(2, b'hello from program')
                os._exit(0)
                """;
        SandboxSession.Result zero = new SandboxSession().run(writeAndExitZero, List.of(), NULL_HANDLER);
        assertFailed(zero, "program exited with code 0 without sending done");

        String childAndParent = """
                import os
                pid = os.fork()
                if pid == 0:
                    os.write(2, b'child stderr')
                    os._exit(0)
                os.waitpid(pid, 0)
                os.write(2, b'parent stderr')
                os._exit(1)
                """;
        SandboxSession.Result one = new SandboxSession().run(childAndParent, List.of(), NULL_HANDLER);
        assertFailed(one, "program exited with code 1 without sending done");
    }

    @Test
    void jvmSigtermDuringRunRemovesTheContainer() throws Exception {
        ProcessBuilder builder = new ProcessBuilder(
                Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-cp",
                System.getProperty("java.class.path"),
                Probe.class.getName(),
                "sleep");
        builder.redirectOutput(ProcessBuilder.Redirect.DISCARD);
        builder.redirectError(ProcessBuilder.Redirect.DISCARD);
        Process child = builder.start();
        try {
            String prefix = "jarhound-sandbox-" + child.pid() + "-";
            String containerName = null;
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
            while (System.nanoTime() < deadline) {
                Set<String> current = sandboxContainers(prefix);
                if (!current.isEmpty()) {
                    containerName = current.iterator().next();
                    break;
                }
                if (!child.isAlive()) {
                    break;
                }
                Thread.sleep(100);
            }
            assertThat(containerName).as("running sandbox container").isNotNull();
            child.destroy();
            assertThat(child.waitFor(10, TimeUnit.SECONDS)).isTrue();
            long goneDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (System.nanoTime() < goneDeadline && sandboxContainers(prefix).contains(containerName)) {
                Thread.sleep(100);
            }
            assertThat(sandboxContainers(prefix)).isEmpty();
        } finally {
            if (child.isAlive()) {
                child.destroyForcibly();
            }
            child.waitFor(5, TimeUnit.SECONDS);
        }
    }

    public static class Probe {
        public static void main(String[] args) {
            new SandboxSession().run("while True:\n    pass\n", List.of(), NULL_HANDLER);
        }
    }
}
