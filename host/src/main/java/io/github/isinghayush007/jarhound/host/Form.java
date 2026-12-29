package io.github.isinghayush007.jarhound.host;

import io.github.isinghayush007.jarhound.common.diagnostics.DiagnosticContext;
import io.modelcontextprotocol.modern.McpSchema.ElicitFormRequest;
import io.modelcontextprotocol.modern.McpSchema.ElicitResult;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import tools.jackson.databind.JsonNode;

/** Shows a server's form elicitation on the terminal, field by field, and returns the user's answer. */
final class Form {

    private static final int MAX_WRONG_ENTRIES = 3;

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
        return diagnostics.userWait(() -> askFields(server, request, schema));
    }

    private ElicitResult askFields(String server, ElicitFormRequest request, FormSchema schema) {
        terminal.beginQuestion();
        try {
            terminal.question(server + " asks: " + Terminal.visible(request.message()));
            Map<String, Object> content = new LinkedHashMap<>();
            for (FormSchema.Field field : schema.fields()) {
                Object value = askField(server, schema, field);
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
            return ElicitResult.accept(content);
        } catch (Decline e) {
            terminal.question("Declined.");
            return ElicitResult.decline();
        } catch (Cancel e) {
            terminal.question(e.getMessage() == null ? "Cancelled." : e.getMessage());
            return ElicitResult.cancel();
        } finally {
            terminal.endQuestion();
        }
    }

    // Asks one field, repeating it after a wrong entry until it is right or three entries were wrong.

    private Object askField(String server, FormSchema schema, FormSchema.Field field) {
        int wrong = 0;
        printField(server, field);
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
                if (field.hasDefault()) {
                    return field.defaultValue();
                }
                if (!field.required()) {
                    return null;
                }
                wrong = reportWrong(server, field, wrong, "this field is required.");
                continue;
            }
            try {
                return schema.value(field, input);
            } catch (FormSchema.WrongEntry e) {
                wrong = reportWrong(server, field, wrong, e.getMessage());
            }
        }
    }

    private int reportWrong(String server, FormSchema.Field field, int wrong, String message) {
        int count = wrong + 1;
        terminal.question("Wrong entry: " + Terminal.visible(message));
        if (count >= MAX_WRONG_ENTRIES) {
            throw new Cancel("Too many wrong entries; cancelled.");
        }
        printField(server, field);
        return count;
    }

    private static String describe(FormSchema.Field field) {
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
                appendText(text, schema, "pattern", "pattern %s");
                appendText(text, schema, "format", "format %s");
            }
            case INTEGER, NUMBER -> {
                appendNumber(text, schema, "minimum", "at least %s");
                appendNumber(text, schema, "maximum", "at most %s");
                appendNumber(text, schema, "exclusiveMinimum", "more than %s");
                appendNumber(text, schema, "exclusiveMaximum", "less than %s");
                appendNumber(text, schema, "multipleOf", "multiple of %s");
            }
            case SEVERAL_CHOICES -> {
                appendNumber(text, schema, "minItems", "at least %s choices");
                appendNumber(text, schema, "maxItems", "at most %s choices");
            }
            default -> {}
        }
        if (field.hasDefault()) text.append(", default: ").append(defaultLabel(field));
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

    private static String defaultLabel(FormSchema.Field field) {
        if (field.kind() == FormSchema.Kind.BOOLEAN) return Boolean.TRUE.equals(field.defaultValue()) ? "yes" : "no";
        if (field.kind() == FormSchema.Kind.ONE_CHOICE) {
            int index = FormSchema.choiceIndex(field.choices(), field.defaultValue());
            return index < 0 ? String.valueOf(field.defaultValue())
                    : (index + 1) + ") " + field.choices().get(index).label();
        }
        if (field.kind() == FormSchema.Kind.SEVERAL_CHOICES) {
            List<String> numbers = new ArrayList<>();
            for (Object item : (List<?>) field.defaultValue()) {
                int index = FormSchema.choiceIndex(field.choices(), item);
                numbers.add(index < 0 ? String.valueOf(item) : Integer.toString(index + 1));
            }
            return numbers.isEmpty() ? "(none)" : String.join(", ", numbers);
        }
        return String.valueOf(field.defaultValue());
    }

    private void printField(String server, FormSchema.Field field) {
        String title = field.title() == null || field.title().isBlank() ? field.name() : field.title();
        terminal.question(server + ": " + Terminal.visible(title + (field.required() ? " (required)" : " (optional)")
                + " - " + describe(field)));
        if (field.description() != null && !field.description().isBlank()) {
            terminal.question(server + ": " + Terminal.visible(field.description()));
        }
        for (int i = 0; i < field.choices().size(); i++) {
            terminal.question(server + ":   " + (i + 1) + ") "
                    + Terminal.visible(field.choices().get(i).label()));
        }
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
