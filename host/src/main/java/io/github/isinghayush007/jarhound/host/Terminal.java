package io.github.isinghayush007.jarhound.host;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Optional;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;
import org.jline.reader.Completer;
import org.jline.reader.EndOfFileException;
import org.jline.reader.LineReader;
import org.jline.reader.LineReaderBuilder;
import org.jline.reader.Parser;
import org.jline.reader.Reference;
import org.jline.reader.UserInterruptException;
import org.jline.terminal.Attributes;
import org.jline.terminal.TerminalBuilder;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Reads questions from the terminal, writes answers to stdout and short status lines to stderr. */
final class Terminal {

    private static final Logger LOG = LoggerFactory.getLogger(Terminal.class);
    private static final String PROMPT = "> ";
    private static final String INTERRUPT_WIDGET = "jarhound-interrupt";
    private static final long DOUBLE_INTERRUPT_NANOS = 1_000_000_000L;

    private final BufferedReader in;
    private final PrintStream out;
    private final PrintStream err;
    private final boolean systemStreams;
    private final ReentrantLock interactionLock = new ReentrantLock();
    private final ReentrantLock inputLock = new ReentrantLock(true);
    private final Condition inputChanged = inputLock.newCondition();
    private final StringBuilder pendingInput = new StringBuilder();
    private final Object printLock = new Object();
    private final AtomicReference<Thread> workingThread = new AtomicReference<>();
    private final AtomicBoolean stopped = new AtomicBoolean();
    private volatile boolean questionOpen;
    private volatile org.jline.terminal.Terminal jline;
    private volatile LineReader lineReader;
    private volatile LineReader answerReader;
    private volatile ExecutorService answerExecutor;
    private volatile Attributes originalAttributes;
    private volatile Thread inputWatcher;
    private volatile boolean closed;
    private long lastEmptyInterruptNanos;

    Terminal(InputStream in, PrintStream out, PrintStream err) {
        this.in = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
        this.out = out;
        this.err = err;
        this.systemStreams = in == System.in && out == System.out && err == System.err;
    }

    Terminal(org.jline.terminal.Terminal jline, Completer completer) {
        this.in = null;
        this.out = null;
        this.err = null;
        this.systemStreams = false;
        startJLine(jline, completer);
    }

    /** Switches to JLine when the host runs in a real terminal; pipes and files keep the plain reader. */
    void enableJLine(Completer completer) {
        if (lineReader != null || !systemStreams || System.console() == null) {
            return;
        }
        org.jline.terminal.Terminal terminal;
        try {
            terminal = TerminalBuilder.builder().system(true).build();
        } catch (IOException | RuntimeException e) {
            // Without a terminal JLine can use, the plain reader still works.
            LOG.warn("Could not start the interactive terminal; using plain input", e);
            return;
        }
        startJLine(terminal, completer);
    }

    private void startJLine(org.jline.terminal.Terminal terminal, Completer completer) {
        LineReaderBuilder builder = LineReaderBuilder.builder()
                .terminal(terminal)
                .option(LineReader.Option.DISABLE_EVENT_EXPANSION, true)
                .option(LineReader.Option.CASE_INSENSITIVE, true)
                .option(LineReader.Option.COMPLETE_MATCHER_TYPO, false)
                .option(LineReader.Option.AUTO_MENU, false);
        if (completer != null) {
            builder.completer(completer);
            if (completer instanceof Parser parser) {
                builder.parser(parser);
            }
        }
        lineReader = builder.build();
        answerReader = LineReaderBuilder.builder()
                .terminal(terminal)
                .option(LineReader.Option.DISABLE_EVENT_EXPANSION, true)
                .build();
        bindInterruptKey(lineReader);
        bindInterruptKey(answerReader);
        answerExecutor = Executors.newSingleThreadExecutor(
                runnable -> Thread.ofPlatform().daemon(true).name("jarhound-question-reader").unstarted(runnable));
        terminal.handle(org.jline.terminal.Terminal.Signal.INT, signal -> {
            Thread worker = workingThread.get();
            if (worker != null) {
                stopped.set(true);
                worker.interrupt();
            }
        });
        this.jline = terminal;
        Attributes original = terminal.getAttributes();
        this.originalAttributes = original;
        Attributes session = new Attributes(original);
        session.setLocalFlag(Attributes.LocalFlag.ISIG, false);
        session.setLocalFlag(Attributes.LocalFlag.ICANON, false);
        session.setLocalFlag(Attributes.LocalFlag.ECHO, false);
        session.setLocalFlag(Attributes.LocalFlag.IEXTEN, false);
        session.setControlChar(Attributes.ControlChar.VMIN, 0);
        session.setControlChar(Attributes.ControlChar.VTIME, 1);
        terminal.setAttributes(session);
        inputWatcher = Thread.ofPlatform()
                .daemon(true)
                .name("jarhound-terminal-input")
                .start(this::watchInput);
    }

    // Handles Ctrl-C as a key while reading a line so JLine never races an OS signal with its input reader.
    private static void bindInterruptKey(LineReader reader) {
        reader.getWidgets().put(INTERRUPT_WIDGET, () -> {
            throw new UserInterruptException(reader.getBuffer().toString());
        });
        reader.getKeyMaps().get(LineReader.MAIN).bind(new Reference(INTERRUPT_WIDGET), "\u0003");
    }

    // The session keeps signals off, so while work runs this watcher turns a typed ^C into an interrupt
    // and keeps any other typed keys for the next prompt.
    private void watchInput() {
        while (true) {
            inputLock.lock();
            try {
                while (!closed && !watchingInput()) {
                    inputChanged.await();
                }
                if (closed) {
                    return;
                }
                int character;
                try {
                    character = jline.reader().read(25L);
                } catch (IOException | RuntimeException e) {
                    if (closed) {
                        return;
                    }
                    inputChanged.await(25, TimeUnit.MILLISECONDS);
                    continue;
                }
                if (closed) {
                    return;
                }
                if (questionOpen) {
                    // A question is being shown or sits between its lines: early keys are never answers.
                    continue;
                }
                if (character == 3) {
                    Thread worker = workingThread.get();
                    if (worker != null) {
                        stopped.set(true);
                        worker.interrupt();
                    } else {
                        pendingInput.appendCodePoint(character);
                    }
                } else if (character >= 0) {
                    pendingInput.appendCodePoint(character);
                } else if (character == -1) {
                    inputChanged.await(25, TimeUnit.MILLISECONDS);
                }
            } catch (InterruptedException e) {
                if (closed) {
                    return;
                }
            } finally {
                inputLock.unlock();
            }
        }
    }

    private boolean watchingInput() {
        return questionOpen || workingThread.get() != null;
    }

    private void signalInputChanged() {
        inputLock.lock();
        try {
            inputChanged.signalAll();
        } finally {
            inputLock.unlock();
        }
    }

    private Optional<String> readAnswerWithEmptyInput() {
        inputLock.lock();
        try {
            pendingInput.setLength(0);
            discardTerminalInput();
            return Optional.of(answerReader.readLine(""));
        } finally {
            inputLock.unlock();
        }
    }

    // Discards keys typed before a question becomes answerable, so they can never answer it.
    private void discardTerminalInput() {
        try {
            while (jline.reader().read(10L) >= 0) {
                // Kept out of the question on purpose.
            }
        } catch (IOException | RuntimeException ignored) {
            // The terminal closed while draining; the question read will report it.
        }
    }

    private <T> T readLineWithInputLock(LineReader reader, Supplier<T> read) {
        inputLock.lock();
        try {
            if (pendingInput.length() > 0) {
                String pending = pendingInput.toString();
                pendingInput.setLength(0);
                reader.runMacro(pending);
            }
            return read.get();
        } finally {
            inputLock.unlock();
        }
    }

    /** Reads the next non-blank line, stopping only at end of input. */
    Optional<String> nextQuestion() {
        if (lineReader != null) {
            return nextQuestionJLine();
        }
        while (true) {
            String line;
            try {
                line = in.readLine();
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
            if (line == null) {
                return Optional.empty();
            }
            if (line.trim().isEmpty()) {
                continue;
            }
            return Optional.of(line);
        }
    }

    // Ctrl-C clears the typed line; two empty Ctrl-C within a second or Ctrl-D end the session.
    private Optional<String> nextQuestionJLine() {
        while (true) {
            String line;
            try {
                line = readLineWithInputLock(lineReader, () -> lineReader.readLine(PROMPT));
            } catch (UserInterruptException e) {
                Thread.interrupted();
                String partial = e.getPartialLine();
                if (partial != null && !partial.isEmpty()) {
                    lastEmptyInterruptNanos = 0;
                    continue;
                }
                long now = System.nanoTime();
                if (lastEmptyInterruptNanos != 0 && now - lastEmptyInterruptNanos <= DOUBLE_INTERRUPT_NANOS) {
                    lastEmptyInterruptNanos = 0;
                    return Optional.empty();
                }
                lastEmptyInterruptNanos = now;
                continue;
            } catch (EndOfFileException e) {
                return Optional.empty();
            }
            lastEmptyInterruptNanos = 0;
            if (line.trim().isEmpty()) {
                continue;
            }
            return Optional.of(line);
        }
    }

    /** Marks the work of one question so Ctrl-C interrupts it instead of ending the host. */
    void beginWork() {
        Thread.interrupted();
        stopped.set(false);
        workingThread.set(Thread.currentThread());
        signalInputChanged();
    }

    void endWork() {
        workingThread.set(null);
        Thread.interrupted();
        signalInputChanged();
    }

    boolean wasStopped() {
        return stopped.get();
    }

    boolean usesJLine() {
        return lineReader != null;
    }

    boolean inQuestion() {
        return questionOpen;
    }

    /** Begins one question to the user; a second question waits until this one ends. */
    void beginQuestion() {
        interactionLock.lock();
        questionOpen = true;
        inputLock.lock();
        try {
            pendingInput.setLength(0);
            inputChanged.signalAll();
        } finally {
            inputLock.unlock();
        }
    }

    void endQuestion() {
        questionOpen = false;
        signalInputChanged();
        interactionLock.unlock();
    }

    /** Prints one line of a question. Call between {@link #beginQuestion()} and {@link #endQuestion()}. */
    void question(String line) {
        synchronized (printLock) {
            if (jline != null) {
                jline.writer().println(withoutControl(line));
                jline.writer().flush();
            } else {
                err.println(withoutControl(line));
                err.flush();
            }
        }
    }

    /** Reads one line, including a blank one; empty only at end of input. */
    Optional<String> readLine() {
        if (answerReader == null) {
            try {
                return Optional.ofNullable(in.readLine());
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }
        return readAnswerLine();
    }

    // Answer questions on a platform thread so JLine's synchronized reads never pin a virtual thread.
    // Ctrl-C there cancels the question, which is a no for an approval and /cancel for a form.
    private Optional<String> readAnswerLine() {
        Future<Optional<String>> future = answerExecutor.submit(() -> {
            try {
                return readAnswerWithEmptyInput();
            } catch (UserInterruptException e) {
                Thread.interrupted();
                return Optional.of("/cancel");
            } catch (EndOfFileException e) {
                return Optional.empty();
            } finally {
                try {
                    answerReader.getHistory().purge();
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            }
        });
        try {
            return future.get();
        } catch (InterruptedException e) {
            future.cancel(true);
            Thread.currentThread().interrupt();
            throw new UncheckedIOException(new IOException("Interrupted while reading an answer", e));
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof RuntimeException runtime) {
                throw runtime;
            }
            if (cause instanceof Error error) {
                throw error;
            }
            throw new IllegalStateException(cause);
        }
    }

    void answer(String text) {
        synchronized (printLock) {
            if (jline != null) {
                jline.writer().println(withoutControl(text));
                jline.writer().flush();
            } else {
                out.println(withoutControl(text));
                out.flush();
            }
        }
    }

    void status(String line) {
        notice(line);
    }

    /** Prints a line above the one being typed; question lines and open questions stay in its way. */
    boolean notice(String line) {
        synchronized (printLock) {
            if (questionOpen) {
                return false;
            }
            if (lineReader != null) {
                lineReader.printAbove(withoutControl(line));
            } else {
                err.println(withoutControl(line));
                err.flush();
            }
            return true;
        }
    }

    void close() {
        closed = true;
        Thread watcher = inputWatcher;
        inputWatcher = null;
        if (watcher != null) {
            watcher.interrupt();
        }
        ExecutorService executor = answerExecutor;
        answerExecutor = null;
        if (executor != null) {
            executor.shutdownNow();
        }
        try {
            if (inputLock.tryLock(500, TimeUnit.MILLISECONDS)) {
                try {
                    pendingInput.setLength(0);
                    inputChanged.signalAll();
                } finally {
                    inputLock.unlock();
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        synchronized (printLock) {
            org.jline.terminal.Terminal terminal = jline;
            Attributes original = originalAttributes;
            jline = null;
            lineReader = null;
            answerReader = null;
            if (terminal != null) {
                if (original != null) {
                    try {
                        terminal.setAttributes(original);
                    } catch (RuntimeException ignored) {
                        // The terminal is already gone.
                    }
                }
                try {
                    terminal.close();
                } catch (IOException ignored) {
                    // The terminal is already gone.
                }
            }
        }
        if (watcher != null) {
            try {
                watcher.join(200);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    /** Removes terminal control codes but keeps line breaks and tabs. */
    static String withoutControl(String text) {
        if (text == null) {
            return "";
        }
        StringBuilder cleaned = new StringBuilder(text.length());
        for (int i = 0; i < text.length(); i++) {
            char character = text.charAt(i);
            if (character == '\n' || character == '\t') {
                cleaned.append(character);
            } else if (!Character.isISOControl(character)) {
                cleaned.append(character);
            }
        }
        return cleaned.toString();
    }

    /** Escapes control, invisible formatting and bidi characters so text shows only itself, on one line. */
    static String visible(String text) {
        if (text == null) {
            return "";
        }
        StringBuilder visible = new StringBuilder(text.length());
        text.codePoints().forEach(cp -> {
            if (!isMisleading(cp)) {
                visible.appendCodePoint(cp);
            } else if (cp == '\n') {
                visible.append("\\n");
            } else if (cp == '\r') {
                visible.append("\\r");
            } else if (cp == '\t') {
                visible.append("\\t");
            } else if (cp <= 0xFFFF) {
                visible.append(String.format(Locale.ROOT, "\\u%04x", cp));
            } else {
                char[] pair = Character.toChars(cp);
                visible.append(String.format(Locale.ROOT, "\\u%04x\\u%04x", (int) pair[0], (int) pair[1]));
            }
        });
        return visible.toString();
    }

    // Control, format (bidi marks, zero-width), separators, combining marks and odd spaces could mislead.
    private static boolean isMisleading(int cp) {
        int type = Character.getType(cp);
        return type == Character.CONTROL
                || type == Character.FORMAT
                || type == Character.LINE_SEPARATOR
                || type == Character.PARAGRAPH_SEPARATOR
                || type == Character.SURROGATE
                || type == Character.PRIVATE_USE
                || type == Character.UNASSIGNED
                || type == Character.NON_SPACING_MARK
                || type == Character.ENCLOSING_MARK
                || type == Character.COMBINING_SPACING_MARK
                || (Character.isWhitespace(cp) && cp != ' ');
    }
}
