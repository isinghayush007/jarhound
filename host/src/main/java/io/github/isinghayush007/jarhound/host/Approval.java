package io.github.isinghayush007.jarhound.host;

import io.github.isinghayush007.jarhound.common.diagnostics.DiagnosticContext;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import tools.jackson.core.PrettyPrinter;
import tools.jackson.core.util.DefaultPrettyPrinter;
import tools.jackson.core.util.Separators;
import tools.jackson.databind.json.JsonMapper;

/** Asks the user whether a tool call the host wants to run may go to the server. */
final class Approval {

    enum Decision {
        ALLOW,
        DENY,
        TOO_LONG
    }

    static final int MAX_ARGUMENT_CHARS = 2000;

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final PrettyPrinter PRETTY = new DefaultPrettyPrinter()
            .withSeparators(Separators.createDefaultInstance()
                    .withObjectNameValueSpacing(Separators.Spacing.AFTER));

    private final Terminal terminal;

    Approval(Terminal terminal) {
        this.terminal = terminal;
    }

    /**
     * Shows the call and asks for a yes. End of input and anything but y or yes are a no.
     * Arguments longer than 2,000 characters are refused without asking the user.
     */
    Decision decide(String server, String tool, Map<String, Object> arguments, DiagnosticContext diagnostics) {
        String json = JSON.writerWithDefaultPrettyPrinter()
                .with(PRETTY)
                .writeValueAsString(arguments == null ? Map.of() : arguments);
        if (json.codePointCount(0, json.length()) > MAX_ARGUMENT_CHARS) {
            return Decision.TOO_LONG;
        }
        diagnostics.increment("approvals");
        boolean allowed = diagnostics.userWait(() -> ask(server, tool, json));
        if (!allowed) {
            diagnostics.increment("approvals-denied");
        }
        return allowed ? Decision.ALLOW : Decision.DENY;
    }

    private boolean ask(String server, String tool, String json) {
        terminal.beginQuestion();
        try {
            terminal.question(server + " wants to run " + tool + " with arguments:");
            for (String line : json.split("\n", -1)) {
                terminal.question(Terminal.visible(line));
            }
            terminal.question("Allow this? [y/N]");
            Optional<String> line = terminal.readLine();
            if (line.isEmpty()) {
                return false;
            }
            String answer = line.get().trim().toLowerCase(Locale.ROOT);
            return answer.equals("y") || answer.equals("yes");
        } finally {
            terminal.endQuestion();
        }
    }
}
