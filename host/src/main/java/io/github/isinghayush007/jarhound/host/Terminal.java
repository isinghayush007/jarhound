package io.github.isinghayush007.jarhound.host;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.Optional;

/** Reads questions from the terminal, writes answers to stdout and short status lines to stderr. */
final class Terminal {

    private final BufferedReader in;
    private final PrintStream out;
    private final PrintStream err;

    Terminal(InputStream in, PrintStream out, PrintStream err) {
        this.in = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
        this.out = out;
        this.err = err;
    }

    /** Reads the next non-blank line, stopping at "exit" or end of input. */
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
            String trimmed = line.trim();
            if (trimmed.isEmpty()) {
                continue;
            }
            if (trimmed.equals("exit")) {
                return Optional.empty();
            }
            return Optional.of(line);
        }
    }

    void answer(String text) {
        out.println(withoutControl(text));
    }

    void status(String line) {
        err.println(withoutControl(line));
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
}
