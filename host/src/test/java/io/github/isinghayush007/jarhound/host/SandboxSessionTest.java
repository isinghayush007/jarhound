package io.github.isinghayush007.jarhound.host;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.fail;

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
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class SandboxSessionTest {

    private static final String IMAGE = "jarhound-sandbox";
    private static final SandboxSession.Handler NULL_HANDLER = (server, tool, arguments) -> null;

    private static Set<String> initialContainers;

    @BeforeAll
    static void requireDocker() {
        String problem = dockerProblem();
        if (problem != null) {
            if (System.getenv("CI") != null || System.getenv("GITHUB_ACTIONS") != null) {
                fail("Docker sandbox tests must run in CI: " + problem);
            }
            Assumptions.abort(problem);
        }
        initialContainers = sandboxContainers();
    }

    @AfterEach
    void noSandboxContainersLeftBehind() {
        Set<String> left = sandboxContainers();
        left.removeAll(initialContainers);
        assertThat(left).as("sandbox containers left behind").isEmpty();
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

    private static Set<String> sandboxContainers() {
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
            for (String line : output.lines().toList()) {
                if (line.strip().startsWith("jarhound-sandbox-")) {
                    names.add(line.strip());
                }
            }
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

        assertThat(result.ending()).isEqualTo(new SandboxSession.Finished());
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

        assertThat(caught.ending()).isEqualTo(new SandboxSession.Finished());
        assertThat(caught.output()).isEqualTo("caught tool broke\n");
        assertThat(caught.calls()).isEqualTo(1);

        SandboxSession.Result uncaught =
                new SandboxSession().run("workspace.fail()\n", functions, handler);

        assertThat(uncaught.ending()).isEqualTo(new SandboxSession.Failed("ToolError", "tool broke", 1));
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

        assertThat(result.ending()).isEqualTo(new SandboxSession.Finished());
        assertThat(result.output()).isEqualTo("ok\n");
        assertThat(result.calls()).isEqualTo(1);
        assertThat(result.elapsedMs()).isGreaterThanOrEqualTo(5000).isLessThan(20_000);
    }

    @Test
    void stopsAProgramThatNeverEnds() {
        SandboxSession.Result result = run("while True:\n    pass\n", 800, 10_000, 300);

        assertThat(result.ending()).isEqualTo(new SandboxSession.Stopped("program time limit of 800 ms"));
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

        assertThat(result.ending()).isEqualTo(new SandboxSession.Stopped("program time limit of 800 ms"));
        assertThat(result.elapsedMs()).isLessThan(6000);
    }

    @Test
    void stopsASleepingProgram() {
        SandboxSession.Result result = run("import time\ntime.sleep(60)\n", 800, 10_000, 300);

        assertThat(result.ending()).isEqualTo(new SandboxSession.Stopped("program time limit of 800 ms"));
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

        assertThat(result.ending()).isEqualTo(new SandboxSession.Stopped("total time limit of 1200 ms"));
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

        assertThat(result.ending()).isEqualTo(new SandboxSession.Stopped("call limit of 300"));
        assertThat(result.calls()).isEqualTo(300);
        assertThat(seen).hasSize(300);
        assertThat(result.output()).isEmpty();
    }

    @Test
    void printing100MbIsCutWithNote() {
        SandboxSession.Result result = run("print('x' * 100_000_000)\n");

        assertThat(result.ending()).isEqualTo(new SandboxSession.Finished());
        assertThat(result.output())
                .isEqualTo("x".repeat(20_000) + "\n[output truncated: 99980001 more characters]");
    }

    @Test
    void osExitZeroWithoutDoneIsFailed() {
        SandboxSession.Result result = run("import os\nprint('before')\nos._exit(0)\n");

        assertThat(result.ending()).isEqualTo(new SandboxSession.Failed(
                "ProcessExit", "program exited with code 0 without sending done", null));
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

        assertThat(result.ending()).isInstanceOf(SandboxSession.Failed.class);
        if (result.ending() instanceof SandboxSession.Failed failed && "ProcessExit".equals(failed.type())) {
            assertThat(failed.message()).contains("137");
        } else {
            assertThat(((SandboxSession.Failed) result.ending()).type()).isEqualTo("MemoryError");
        }
    }

    @Test
    void closingStdoutStillFinishes() {
        SandboxSession.Result result = run("import os\nos.close(1)\nprint('after')\n");

        assertThat(result.ending()).isEqualTo(new SandboxSession.Finished());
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
        assertThat(stopped.ending()).isEqualTo(new SandboxSession.Stopped("program time limit of 800 ms"));

        String leavingChild = """
                import os, time
                pid = os.fork()
                if pid == 0:
                    time.sleep(60)
                    os._exit(0)
                print('parent done')
                """;
        SandboxSession.Result finished = run(leavingChild);
        assertThat(finished.ending()).isEqualTo(new SandboxSession.Finished());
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

        assertThat(result.ending()).isEqualTo(new SandboxSession.Finished());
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

        assertThat(result.ending()).isEqualTo(new SandboxSession.Finished());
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

        assertThat(result.ending()).isEqualTo(new SandboxSession.Finished());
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

        assertThat(result.ending()).isEqualTo(new SandboxSession.Finished());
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

        assertThat(result.ending()).isEqualTo(new SandboxSession.Finished());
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

        assertThat(result.ending()).isEqualTo(new SandboxSession.Finished());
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
            assertThat(a.ending()).isEqualTo(new SandboxSession.Finished());
            assertThat(b.ending()).isEqualTo(new SandboxSession.Finished());
            assertThat(a.output()).isEqualTo("ok\n");
            assertThat(b.output()).isEqualTo("ok\n");
        }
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
            String containerName = null;
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
            while (System.nanoTime() < deadline) {
                Set<String> current = sandboxContainers();
                current.removeAll(initialContainers);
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
            while (System.nanoTime() < goneDeadline && sandboxContainers().contains(containerName)) {
                Thread.sleep(100);
            }
            assertThat(sandboxContainers()).doesNotContain(containerName);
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
