package io.github.isinghayush007.jarhound.host;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.isinghayush007.jarhound.common.diagnostics.DiagnosticContext;
import io.modelcontextprotocol.modern.McpSchema.ElicitFormRequest;
import io.modelcontextprotocol.modern.McpSchema.ElicitResult;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.jline.terminal.TerminalBuilder;
import org.junit.jupiter.api.Test;

class TerminalTest {
    static {
        java.util.logging.Logger.getLogger("org.jline").setLevel(java.util.logging.Level.OFF);
    }


    @Test
    void plainPipeReaderKeepsItsBytesWithoutJLine() throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        Terminal terminal = new Terminal(
                input("question?\n\n"),
                new PrintStream(out, true, StandardCharsets.UTF_8),
                new PrintStream(err, true, StandardCharsets.UTF_8));

        assertThat(terminal.nextQuestion()).contains("question?");
        assertThat(terminal.nextQuestion()).isEmpty();
        terminal.answer("answer");
        terminal.status("status");
        terminal.notice("notice");

        assertThat(out.toString(StandardCharsets.UTF_8)).isEqualTo("answer\n");
        assertThat(err.toString(StandardCharsets.UTF_8)).isEqualTo("status\nnotice\n");
    }

    @Test
    void scriptedDumbTerminalReadsOneLineAndWritesThroughJLine() throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        org.jline.terminal.Terminal jline = TerminalBuilder.builder()
                .streams(input("hello\n"), out)
                .type("dumb")
                .build();
        Terminal terminal = new Terminal(jline, null);
        try {
            assertThat(terminal.nextQuestion()).contains("hello");
            terminal.answer("the answer");
            terminal.status("short status");
            assertThat(terminal.nextQuestion()).isEmpty();
        } finally {
            terminal.close();
        }
        assertThat(out.toString(StandardCharsets.UTF_8)).contains("the answer").contains("short status");
    }

    @Test
    void historyRecallsSessionLinesAndCtrlDEndsInput() throws Exception {
        Terminal terminal = new Terminal(scripted("first question\n\u001b[A\n\u0004"), null);
        try {
            assertThat(terminal.nextQuestion()).contains("first question");
            assertThat(terminal.nextQuestion()).contains("first question");
            assertThat(terminal.nextQuestion()).isEmpty();
        } finally {
            terminal.close();
        }
    }

    @Test
    void questionReaderKeepsNoHistoryAndCtrlDIsEndOfInput() throws Exception {
        PipedOutputStream input = new PipedOutputStream();
        PipedInputStream jlineInput = new PipedInputStream(input, 4096);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        org.jline.terminal.Terminal jline = TerminalBuilder.builder()
                .streams(jlineInput, out)
                .type("ansi")
                .build();
        Terminal terminal = new Terminal(jline, null);
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            terminal.beginQuestion();
            Future<Optional<String>> first = executor.submit(terminal::readLine);
            Thread.sleep(250);
            input.write("secret\r".getBytes(StandardCharsets.UTF_8));
            input.flush();
            assertThat(first.get(3, TimeUnit.SECONDS)).contains("secret");

            Future<Optional<String>> second = executor.submit(terminal::readLine);
            Thread.sleep(250);
            input.write("\u001b[A\r".getBytes(StandardCharsets.UTF_8));
            input.flush();
            assertThat(second.get(3, TimeUnit.SECONDS)).contains("");
            terminal.endQuestion();

            terminal.beginQuestion();
            Future<Optional<String>> third = executor.submit(terminal::readLine);
            Thread.sleep(250);
            input.write("\u0004".getBytes(StandardCharsets.UTF_8));
            input.flush();
            assertThat(third.get(3, TimeUnit.SECONDS)).isEmpty();
            terminal.endQuestion();
        } finally {
            terminal.close();
            executor.shutdownNow();
        }
    }

    @Test
    void ctrlCClearsTheTypedLineAndTwiceAtEmptyEndsTheSession() throws Exception {
        PipedOutputStream input = new PipedOutputStream();
        PipedInputStream jlineInput = new PipedInputStream(input, 4096);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        org.jline.terminal.Terminal jline = TerminalBuilder.builder()
                .streams(jlineInput, out)
                .type("ansi")
                .build();
        Terminal terminal = new Terminal(jline, null);
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            Future<Optional<String>> next = executor.submit(terminal::nextQuestion);
            input.write("hello".getBytes(StandardCharsets.UTF_8));
            input.flush();
            Thread.sleep(150);
            jline.raise(org.jline.terminal.Terminal.Signal.INT);
            Thread.sleep(150);
            input.write("world\n".getBytes(StandardCharsets.UTF_8));
            input.flush();
            assertThat(next.get(3, TimeUnit.SECONDS)).contains("world");

            Future<Optional<String>> empty = executor.submit(terminal::nextQuestion);
            Thread.sleep(150);
            jline.raise(org.jline.terminal.Terminal.Signal.INT);
            Thread.sleep(150);
            jline.raise(org.jline.terminal.Terminal.Signal.INT);
            assertThat(empty.get(3, TimeUnit.SECONDS)).isEmpty();
        } finally {
            terminal.close();
            executor.shutdownNow();
        }
    }

    @Test
    void noticePrintsAboveTheTypedLineAndStaysOutOfAQuestion() throws Exception {
        PipedOutputStream input = new PipedOutputStream();
        PipedInputStream jlineInput = new PipedInputStream(input, 4096);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        org.jline.terminal.Terminal jline = TerminalBuilder.builder()
                .streams(jlineInput, out)
                .type("ansi")
                .build();
        Terminal terminal = new Terminal(jline, null);
        ExecutorService executor = Executors.newSingleThreadExecutor();
        String output;
        try {
            Future<Optional<String>> next = executor.submit(terminal::nextQuestion);
            input.write("par".getBytes(StandardCharsets.UTF_8));
            input.flush();
            Thread.sleep(150);
            terminal.notice("server notice");
            input.write("tial\n".getBytes(StandardCharsets.UTF_8));
            input.flush();
            assertThat(next.get(3, TimeUnit.SECONDS)).contains("partial");

            terminal.beginQuestion();
            terminal.question("question line");
            terminal.status("hidden status");
            terminal.notice("hidden notice");
            terminal.endQuestion();
        } finally {
            terminal.close();
            executor.shutdownNow();
        }
        output = out.toString(StandardCharsets.UTF_8);
        assertThat(output)
                .contains("server notice")
                .contains("question line")
                .doesNotContain("hidden status")
                .doesNotContain("hidden notice");
    }

    @Test
    void ctrlCDuringApprovalIsNoAndDuringFormIsCancel() throws Exception {
        PipedOutputStream approvalInput = new PipedOutputStream();
        ByteArrayOutputStream approvalOut = new ByteArrayOutputStream();
        org.jline.terminal.Terminal approvalTerminal = TerminalBuilder.builder()
                .streams(new PipedInputStream(approvalInput, 4096), approvalOut)
                .type("ansi")
                .build();
        Terminal terminal = new Terminal(approvalTerminal, null);
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            DiagnosticContext diagnostics = new DiagnosticContext();
            Future<Approval.Decision> decision = executor.submit(() ->
                    new Approval(terminal).decide("workspace", "apply_upgrade", Map.of("a", "b"), diagnostics));
            Thread.sleep(300);
            approvalTerminal.raise(org.jline.terminal.Terminal.Signal.INT);
            assertThat(decision.get(3, TimeUnit.SECONDS)).isEqualTo(Approval.Decision.DENY);
            assertThat(approvalOut.toString(StandardCharsets.UTF_8)).contains("Allow this? [y/N]");

            PipedOutputStream formInput = new PipedOutputStream();
            ByteArrayOutputStream formOut = new ByteArrayOutputStream();
            org.jline.terminal.Terminal formTerminal = TerminalBuilder.builder()
                    .streams(new PipedInputStream(formInput, 4096), formOut)
                    .type("ansi")
                    .build();
            Terminal formQuestions = new Terminal(formTerminal, null);
            try {
                ElicitFormRequest request = ElicitFormRequest.builder(
                                "Fill",
                                Map.of(
                                        "type", "object",
                                        "properties", Map.of("name", Map.of("type", "string")),
                                        "required", List.of("name")))
                        .build();
                Future<ElicitResult> answer =
                        executor.submit(() -> new Form(formQuestions).ask("workspace", request, new DiagnosticContext()));
                Thread.sleep(300);
                formTerminal.raise(org.jline.terminal.Terminal.Signal.INT);
                assertThat(answer.get(3, TimeUnit.SECONDS).action()).isEqualTo(ElicitResult.Action.CANCEL);
                assertThat(formOut.toString(StandardCharsets.UTF_8)).contains("workspace asks: Fill");
            } finally {
                formQuestions.close();
            }
        } finally {
            terminal.close();
            executor.shutdownNow();
        }
    }

    @Test
    void keysTypedWhileWorkingAreKeptForTheNextPrompt() throws Exception {
        PipedOutputStream input = new PipedOutputStream();
        PipedInputStream jlineInput = new PipedInputStream(input, 4096);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        org.jline.terminal.Terminal jline = TerminalBuilder.builder()
                .streams(jlineInput, out)
                .type("ansi")
                .build();
        Terminal terminal = new Terminal(jline, null);
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            AtomicBoolean interrupted = new AtomicBoolean();
            Future<Object> work = executor.submit(() -> {
                terminal.beginWork();
                try {
                    Thread.sleep(5000);
                } catch (InterruptedException e) {
                    interrupted.set(true);
                } finally {
                    terminal.endWork();
                }
                return null;
            });
            Thread.sleep(150);
            input.write("ab\u0003".getBytes(StandardCharsets.UTF_8));
            input.flush();
            work.get(3, TimeUnit.SECONDS);
            assertThat(interrupted.get()).isTrue();
            assertThat(terminal.wasStopped()).isTrue();

            Future<Optional<String>> next = executor.submit(terminal::nextQuestion);
            input.write("c\n".getBytes(StandardCharsets.UTF_8));
            input.flush();
            assertThat(next.get(3, TimeUnit.SECONDS)).contains("abc");
        } finally {
            terminal.close();
            executor.shutdownNow();
        }
    }

    @Test
    void keysTypedWhileWorkingNeverAnswerAnApproval() throws Exception {
        PipedOutputStream input = new PipedOutputStream();
        PipedInputStream jlineInput = new PipedInputStream(input, 4096);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        org.jline.terminal.Terminal jline = TerminalBuilder.builder()
                .streams(jlineInput, out)
                .type("ansi")
                .build();
        Terminal terminal = new Terminal(jline, null);
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            terminal.beginWork();
            input.write("y\r".getBytes(StandardCharsets.UTF_8));
            input.flush();
            Thread.sleep(150);
            DiagnosticContext diagnostics = new DiagnosticContext();
            Future<Approval.Decision> decision = executor.submit(() ->
                    new Approval(terminal).decide("workspace", "apply_upgrade", Map.of("a", "b"), diagnostics));
            Thread.sleep(300);
            assertThat(decision.isDone()).isFalse();
            input.write("n\r".getBytes(StandardCharsets.UTF_8));
            input.flush();
            assertThat(decision.get(3, TimeUnit.SECONDS)).isEqualTo(Approval.Decision.DENY);
            assertThat(diagnostics.snapshot()).containsEntry("approvals-denied", "1");
            terminal.endWork();
        } finally {
            terminal.close();
            executor.shutdownNow();
        }
    }

    @Test
    void keysAlreadyWaitingInTheTerminalNeverAnswerAnApproval() throws Exception {
        PipedOutputStream input = new PipedOutputStream();
        PipedInputStream jlineInput = new PipedInputStream(input, 4096);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        org.jline.terminal.Terminal jline = TerminalBuilder.builder()
                .streams(jlineInput, out)
                .type("ansi")
                .build();
        Terminal terminal = new Terminal(jline, null);
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            input.write("y\r".getBytes(StandardCharsets.UTF_8));
            input.flush();
            DiagnosticContext diagnostics = new DiagnosticContext();
            Future<Approval.Decision> decision = executor.submit(() ->
                    new Approval(terminal).decide("workspace", "apply_upgrade", Map.of("a", "b"), diagnostics));
            Thread.sleep(250);
            assertThat(decision.isDone()).isFalse();
            input.write("n\r".getBytes(StandardCharsets.UTF_8));
            input.flush();
            assertThat(decision.get(3, TimeUnit.SECONDS)).isEqualTo(Approval.Decision.DENY);
            assertThat(diagnostics.snapshot()).containsEntry("approvals-denied", "1");
        } finally {
            terminal.close();
            executor.shutdownNow();
        }
    }

    @Test
    void ctrlCWhileWorkingInterruptsTheWorkAndNextQuestionStillWorks() throws Exception {
        PipedOutputStream input = new PipedOutputStream();
        PipedInputStream jlineInput = new PipedInputStream(input, 4096);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        org.jline.terminal.Terminal jline = TerminalBuilder.builder()
                .streams(jlineInput, out)
                .type("ansi")
                .build();
        Terminal terminal = new Terminal(jline, null);
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            AtomicBoolean interrupted = new AtomicBoolean();
            Future<Object> work = executor.submit(() -> {
                terminal.beginWork();
                try {
                    Thread.sleep(5000);
                } catch (InterruptedException e) {
                    interrupted.set(true);
                } finally {
                    terminal.endWork();
                }
                return null;
            });
            Thread.sleep(150);
            jline.raise(org.jline.terminal.Terminal.Signal.INT);
            work.get(3, TimeUnit.SECONDS);
            assertThat(interrupted.get()).isTrue();
            assertThat(terminal.wasStopped()).isTrue();

            Future<Optional<String>> next = executor.submit(terminal::nextQuestion);
            input.write("next question\n".getBytes(StandardCharsets.UTF_8));
            input.flush();
            assertThat(next.get(3, TimeUnit.SECONDS)).contains("next question");
        } finally {
            terminal.close();
            executor.shutdownNow();
        }
    }

    private static org.jline.terminal.Terminal scripted(String input) throws IOException {
        return TerminalBuilder.builder()
                .streams(input(input), new ByteArrayOutputStream())
                .type("ansi")
                .build();
    }

    private static InputStream input(String text) {
        return new ByteArrayInputStream(text.getBytes(StandardCharsets.UTF_8));
    }
}
