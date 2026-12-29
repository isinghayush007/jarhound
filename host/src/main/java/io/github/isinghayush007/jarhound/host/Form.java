package io.github.isinghayush007.jarhound.host;

import io.github.isinghayush007.jarhound.common.diagnostics.DiagnosticContext;
import io.modelcontextprotocol.modern.McpSchema.ElicitFormRequest;
import io.modelcontextprotocol.modern.McpSchema.ElicitResult;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Shows a server's form elicitation on the terminal, field by field, and returns the user's answer. */
final class Form {

    private static final int MAX_WRONG_ENTRIES = 3;
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private enum Choice { SEND, CHANGE }

    private final Terminal terminal;

    Form(Terminal terminal) {
        this.terminal = terminal;
    }

    ElicitResult ask(String server, ElicitFormRequest request, DiagnosticContext diagnostics) {
        diagnostics.increment("elicitations");
        FormSchema schema;
        try {
            schema = FormSchema.parse(request.requestedSchema());
        } catch (FormSchema.UnsupportedForm e) {
            terminal.beginQuestion();
            try {
                terminal.question(server + " asks: " + Terminal.visible(request.message()));
                terminal.question(server + " cannot show this form (" + Terminal.visible(e.getMessage())
                        + "); declining.");
            } finally {
                terminal.endQuestion();
            }
            return ElicitResult.decline();
        }
        return diagnostics.userWait(() -> askFieldsAndConfirm(server, request, schema));
    }

    private ElicitResult askFieldsAndConfirm(String server, ElicitFormRequest request, FormSchema schema) {
        terminal.beginQuestion();
        try {
            Map<String, Object> previous = Map.of();
            while (true) {
                terminal.question(server + " asks: " + Terminal.visible(request.message()));
                Map<String, Object> content = new LinkedHashMap<>();
                for (FormSchema.Field field : schema.fields()) {
                    Object value = askField(server, schema, field, previous);
                    if (value != null) {
                        content.put(field.name(), value);
                    }
                }
                String error = schema.validateWhole(request.requestedSchema(), content);
                if (error != null) {
                    terminal.question(server + ": the answers do not fit the form ("
                            + Terminal.visible(shorten(error)) + "); cancelling.");
                    return ElicitResult.cancel();
                }
                showAnswers(server, schema, content);
                if (confirm(server) == Choice.SEND) {
                    return ElicitResult.accept(content);
                }
                previous = content;
            }
        } catch (Decline e) {
            terminal.question("Declined.");
            return ElicitResult.decline();
        } catch (Cancel e) {
            terminal.question(e.getMessage());
            return ElicitResult.cancel();
        } finally {
            terminal.endQuestion();
        }
    }

    // Shows every answer before asking for a clear yes; e asks the fields again with these answers as defaults.
    private Choice confirm(String server) {
        int wrong = 0;
        while (true) {
            terminal.question("Send this to " + server + "? [y] send, [e] change, /decline, /cancel");
            Optional<String> line = terminal.readLine();
            if (line.isEmpty()) {
                throw new Cancel("Input ended; cancelled.");
            }
            String input = line.get().trim().toLowerCase(Locale.ROOT);
            if (input.equals("/decline")) {
                throw new Decline();
            }
            if (input.equals("/cancel")) {
                throw new Cancel("Cancelled.");
            }
            if (input.equals("y") || input.equals("yes")) {
                return Choice.SEND;
            }
            if (input.equals("e") || input.equals("edit") || input.equals("change")) {
                return Choice.CHANGE;
            }
            wrong++;
            terminal.question("Wrong entry: enter y to send, e to change, /decline or /cancel.");
            if (wrong >= MAX_WRONG_ENTRIES) {
                throw new Cancel("Too many wrong entries; cancelled.");
            }
        }
    }

    private void showAnswers(String server, FormSchema schema, Map<String, Object> content) {
        if (schema.fields().isEmpty()) {
            terminal.question(server + ": (no fields)");
            return;
        }
        for (FormSchema.Field field : schema.fields()) {
            String title = field.title() == null || field.title().isBlank() ? field.name() : field.title();
            String shown = content.containsKey(field.name())
                    ? JSON.writeValueAsString(content.get(field.name()))
                    : "(not set)";
            terminal.question(server + ": " + Terminal.visible(title + ": " + shown));
        }
    }

    // Asks one field, repeating it after a wrong entry until it is right or three entries were wrong.
    private Object askField(String server, FormSchema schema, FormSchema.Field field, Map<String, Object> previous) {
        int wrong = 0;
        printField(server, field, previous);
        while (true) {
            Optional<String> line = terminal.readLine();
            if (line.isEmpty()) {
                throw new Cancel("Input ended; cancelled.");
            }
            String input = line.get().trim();
            if (input.equalsIgnoreCase("/decline")) {
                throw new Decline();
            }
            if (input.equalsIgnoreCase("/cancel")) {
                throw new Cancel("Cancelled.");
            }
            if (input.isEmpty()) {
                if (previous.containsKey(field.name())) {
                    return previous.get(field.name());
                }
                if (field.hasDefault()) {
                    return field.defaultValue();
                }
                if (!field.required()) {
                    return null;
                }
                wrong = reportWrong(server, field, previous, wrong, "this field is required.");
                continue;
            }
            try {
                return schema.value(field, input);
            } catch (FormSchema.WrongEntry e) {
                wrong = reportWrong(server, field, previous, wrong, e.getMessage());
            }
        }
    }

    private int reportWrong(
            String server, FormSchema.Field field, Map<String, Object> previous, int wrong, String message) {
        int count = wrong + 1;
        terminal.question(server + ": Wrong entry: " + Terminal.visible(message));
        if (count >= MAX_WRONG_ENTRIES) {
            throw new Cancel("Too many wrong entries; cancelled.");
        }
        printField(server, field, previous);
        return count;
    }

    private void printField(String server, FormSchema.Field field, Map<String, Object> previous) {
        String title = field.title() == null || field.title().isBlank() ? field.name() : field.title();
        terminal.question(server + ": " + Terminal.visible(title + (field.required() ? " (required)" : " (optional)")
                + " - " + describe(field, previous)));
        if (field.description() != null && !field.description().isBlank()) {
            terminal.question(server + ": " + Terminal.visible(field.description()));
        }
        for (int i = 0; i < field.choices().size(); i++) {
            terminal.question(server + ":   " + (i + 1) + ") "
                    + Terminal.visible(field.choices().get(i).label()));
        }
    }

    private static String describe(FormSchema.Field field, Map<String, Object> previous) {
        StringBuilder text = new StringBuilder(switch (field.kind()) {
            case TEXT -> "text";
            case INTEGER -> "whole number";
            case NUMBER -> "number";
            case BOOLEAN -> "yes/no";
            case ONE_CHOICE -> "one choice (1-" + field.choices().size() + ")";
            case SEVERAL_CHOICES -> "several choices (1-" + field.choices().size()
                    + ", numbers separated by commas or spaces)";
        });
        JsonNode schema = field.schema();
        switch (field.kind()) {
            case TEXT -> {
                appendNumber(text, schema, "minLength", "at least %s characters");
                appendNumber(text, schema, "maxLength", "at most %s characters");
                appendText(text, schema, "format", "format %s");
            }
            case INTEGER, NUMBER -> {
                appendNumber(text, schema, "minimum", "at least %s");
                appendNumber(text, schema, "maximum", "at most %s");
            }
            case SEVERAL_CHOICES -> {
                appendNumber(text, schema, "minItems", "at least %s choices");
                appendNumber(text, schema, "maxItems", "at most %s choices");
            }
            default -> {
            }
        }
        boolean hasDefault = previous.containsKey(field.name()) || field.hasDefault();
        if (hasDefault) {
            Object value = previous.containsKey(field.name()) ? previous.get(field.name()) : field.defaultValue();
            text.append(", default: ").append(defaultLabel(field, value));
        }
        return text.toString();
    }

    private static void appendNumber(StringBuilder text, JsonNode schema, String key, String format) {
        JsonNode node = schema.path(key);
        if (node.isNumber()) {
            text.append(", ").append(String.format(Locale.ROOT, format,
                    node.decimalValue().stripTrailingZeros().toPlainString()));
        }
    }

    private static void appendText(StringBuilder text, JsonNode schema, String key, String format) {
        JsonNode value = schema.path(key);
        if (value.isString() && !value.stringValue().isBlank()) {
            text.append(", ").append(format.formatted(value.stringValue()));
        }
    }

    private static String defaultLabel(FormSchema.Field field, Object value) {
        if (field.kind() == FormSchema.Kind.BOOLEAN) {
            return Boolean.TRUE.equals(value) ? "yes" : "no";
        }
        if (field.kind() == FormSchema.Kind.ONE_CHOICE) {
            int index = FormSchema.choiceIndex(field.choices(), value);
            return index < 0 ? String.valueOf(value) : (index + 1) + ") " + field.choices().get(index).label();
        }
        if (field.kind() == FormSchema.Kind.SEVERAL_CHOICES) {
            List<String> numbers = new ArrayList<>();
            for (Object item : (List<?>) value) {
                int index = FormSchema.choiceIndex(field.choices(), item);
                numbers.add(index < 0 ? String.valueOf(item) : Integer.toString(index + 1));
            }
            return numbers.isEmpty() ? "(none)" : String.join(", ", numbers);
        }
        return String.valueOf(value);
    }

    private static String shorten(String text) {
        return text.length() <= 200 ? text : text.substring(0, 197) + "...";
    }

    private static final class Decline extends RuntimeException {
    }

    private static final class Cancel extends RuntimeException {
        Cancel(String message) {
            super(message);
        }
    }
}
