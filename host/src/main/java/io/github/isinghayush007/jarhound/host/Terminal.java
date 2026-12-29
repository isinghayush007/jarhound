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
import java.util.concurrent.locks.ReentrantLock;

/** Reads questions from the terminal, writes answers to stdout and short status lines to stderr. */
final class Terminal {

    private final BufferedReader in;
    private final PrintStream out;
    private final PrintStream err;
    private final ReentrantLock interactionLock = new ReentrantLock();
    private final Object printLock = new Object();
    private volatile boolean questionOpen;

    Terminal(InputStream in, PrintStream out, PrintStream err) {
        this.in = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
        this.out = out;
        this.err = err;
    }

    /** Reads the next non-blank line, stopping only at end of input. */
    Optional<String> nextQuestion() {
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

    /** Begins one question to the user; a second question waits until this one ends. */
    void beginQuestion() {
        interactionLock.lock();
        questionOpen = true;
    }

    void endQuestion() {
        questionOpen = false;
        interactionLock.unlock();
    }

    /** Prints one line of a question. Call between {@link #beginQuestion()} and {@link #endQuestion()}. */
    void question(String line) {
        synchronized (printLock) {
            err.println(withoutControl(line));
            err.flush();
        }
    }

    /** Reads one line, including a blank one; empty only at end of input. */
    Optional<String> readLine() {
        try {
            return Optional.ofNullable(in.readLine());
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    void answer(String text) {
        synchronized (printLock) {
            out.println(withoutControl(text));
            out.flush();
        }
    }

    void status(String line) {
        synchronized (printLock) {
            if (questionOpen) {
                return;
            }
            err.println(withoutControl(line));
            err.flush();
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
