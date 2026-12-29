package io.github.isinghayush007.jarhound.host;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.isinghayush007.jarhound.common.diagnostics.DiagnosticContext;
import io.modelcontextprotocol.modern.McpSchema.ElicitFormRequest;
import io.modelcontextprotocol.modern.McpSchema.ElicitResult;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class FormTest {

    private record Result(ElicitResult result, String out, String err, Map<String, String> diagnostics) {
    }

    private static Result ask(String message, Map<String, Object> schema, String input) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        Terminal terminal = new Terminal(
                new ByteArrayInputStream(input.getBytes(StandardCharsets.UTF_8)),
                new PrintStream(out, true, StandardCharsets.UTF_8),
                new PrintStream(err, true, StandardCharsets.UTF_8));
        DiagnosticContext diagnostics = new DiagnosticContext();
        ElicitFormRequest request = ElicitFormRequest.builder(message, schema).build();
        ElicitResult result = new Form(terminal).ask("workspace", request, diagnostics);
        return new Result(result, out.toString(StandardCharsets.UTF_8), err.toString(StandardCharsets.UTF_8),
                diagnostics.snapshot());
    }

    private static Map<String, Object> form(Map<String, Object> properties, List<String> required) {
        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("type", "object");
        schema.put("properties", properties);
        schema.put("required", required);
        return schema;
    }

    private static Map<String, Object> properties(Object... nameAndSchema) {
        Map<String, Object> properties = new LinkedHashMap<>();
        for (int i = 0; i < nameAndSchema.length; i += 2) {
            properties.put((String) nameAndSchema[i], nameAndSchema[i + 1]);
        }
        return properties;
    }

    @Test
    void asksEveryKindOfFieldWithDefaultsDescriptionsAndLimits() {
        Map<String, Object> schema = form(properties(
                "name", Map.of("type", "string", "title", "Name", "description", "Your name",
                        "default", "bob", "minLength", 3, "maxLength", 10, "pattern", "^[a-z]+$"),
                "count", Map.of("type", "integer", "minimum", 1, "maximum", 10),
                "ratio", Map.of("type", "number", "multipleOf", 0.5),
                "flag", Map.of("type", "boolean", "default", true),
                "color", Map.of("type", "string", "oneOf", List.of(
                        Map.of("const", "red", "title", "Red"),
                        Map.of("const", "green", "title", "Green"))),
                "picks", Map.of("type", "array", "minItems", 1, "maxItems", 2,
                        "items", Map.of("type", "string", "enum", List.of("a", "b", "c"))),
                "optional", Map.of("type", "string")),
                List.of("name", "count", "ratio", "flag", "color", "picks"));

        Result result = ask("Please fill this in.", schema, "\n10\n2.5\n\n2\n1 3\n\n");

        assertThat(result.result().action()).isEqualTo(ElicitResult.Action.ACCEPT);
        assertThat(result.result().content())
                .containsEntry("name", "bob")
                .containsEntry("count", 10L)
                .containsEntry("ratio", 2.5)
                .containsEntry("flag", true)
                .containsEntry("color", "green")
                .containsEntry("picks", List.of("a", "c"))
                .doesNotContainKey("optional");
        assertThat(result.err())
                .contains("workspace asks: Please fill this in.")
                .contains("Name (required) - text, at least 3 characters, at most 10 characters, pattern ^[a-z]+$, default: bob")
                .contains("Your name")
                .contains("count (required) - whole number, at least 1, at most 10")
                .contains("ratio (required) - number, multiple of 0.5")
                .contains("flag (required) - yes/no, default: yes")
                .contains("1) Red")
                .contains("2) Green")
                .contains("picks (required) - several choices (1-3, numbers separated by commas or spaces)")
                .contains("workspace:   3) c")
                .contains("optional (optional) - text");
        assertThat(result.diagnostics()).containsEntry("elicitations", "1");
        assertThat(result.out()).isEmpty();
    }

    @Test
    void wrongEntriesSayWhatIsWrongAndAskAgain() {
        Map<String, Object> schema = form(properties(
                "name", Map.of("type", "string", "minLength", 3, "pattern", "^[a-z]+$"),
                "count", Map.of("type", "integer", "minimum", 1, "maximum", 10),
                "picks", Map.of("type", "array", "minItems", 1, "maxItems", 2,
                        "items", Map.of("type", "string", "enum", List.of("a", "b", "c")))),
                List.of("name", "count", "picks"));

        Result result = ask("Fill", schema, "ab\nAB\nabc\n0\n5\n1 1\n1 3\n");

        assertThat(result.result().action()).isEqualTo(ElicitResult.Action.ACCEPT);
        assertThat(result.result().content())
                .containsEntry("name", "abc")
                .containsEntry("count", 5L)
                .containsEntry("picks", List.of("a", "c"));
        assertThat(result.err())
                .contains("Wrong entry: must be at least 3 characters long")
                .contains("does not match the regex pattern")
                .contains("Wrong entry: must have a minimum value of 1")
                .contains("Wrong entry: choice 1 was entered more than once.");
    }

    @Test
    void threeWrongEntriesCancel() {
        Map<String, Object> schema = form(properties("count", Map.of("type", "integer")), List.of("count"));

        Result result = ask("Fill", schema, "a\nb\nc\n5\n");

        assertThat(result.result().action()).isEqualTo(ElicitResult.Action.CANCEL);
        assertThat(result.err()).contains("Too many wrong entries; cancelled.");
    }

    @Test
    void declineCancelAndEndOfInputWorkAtEveryField() {
        Map<String, Object> schema = form(properties(
                "first", Map.of("type", "string"),
                "second", Map.of("type", "integer")),
                List.of("first", "second"));

        assertThat(ask("Fill", schema, "/decline\n").result().action())
                .isEqualTo(ElicitResult.Action.DECLINE);
        assertThat(ask("Fill", schema, "/cancel\n").result().action())
                .isEqualTo(ElicitResult.Action.CANCEL);
        assertThat(ask("Fill", schema, "").result().action())
                .isEqualTo(ElicitResult.Action.CANCEL);
        assertThat(ask("Fill", schema, "one\n").result().action())
                .isEqualTo(ElicitResult.Action.CANCEL);
        assertThat(ask("Fill", schema, "one\n/decline\n").result().action())
                .isEqualTo(ElicitResult.Action.DECLINE);
        assertThat(ask("Fill", schema, "one\n/cancel\n").result().action())
                .isEqualTo(ElicitResult.Action.CANCEL);
    }

    @Test
    void unsupportedFormIsDeclinedWithALine() {
        for (Map<String, Object> schema : List.of(
                form(properties("nested", Map.of("type", "object")), List.of()),
                form(properties("odd", Map.of("type", "mystery")), List.of()),
                form(properties("list", Map.of("type", "array", "items", Map.of("type", "string"))), List.of()))) {
            Result result = ask("Fill", schema, "anything\n");

            assertThat(result.result().action()).isEqualTo(ElicitResult.Action.DECLINE);
            assertThat(result.err()).contains("workspace cannot show this form").contains("declining");
            assertThat(result.err()).doesNotContain("Wrong entry");
        }
    }

    @Test
    void defaultAndRequiredRules() {
        Map<String, Object> schema = form(properties(
                "text", Map.of("type", "string", "default", "hello"),
                "choice", Map.of("type", "string", "enum", List.of("x", "y"), "default", "y"),
                "many", Map.of("type", "array", "items", Map.of("type", "integer", "enum", List.of(1, 2, 3)),
                        "default", List.of(1, 3))),
                List.of("text", "choice", "many"));

        Result result = ask("Fill", schema, "\n\n\n");

        assertThat(result.result().action()).isEqualTo(ElicitResult.Action.ACCEPT);
        assertThat(result.result().content())
                .containsEntry("text", "hello")
                .containsEntry("choice", "y")
                .containsEntry("many", List.of(1L, 3L));
        assertThat(result.err()).contains("default: hello").contains("default: 2) y").contains("default: 1, 3");
    }

    @Test
    void moreThan200ChoicesAllWork() {
        List<String> choices = new ArrayList<>();
        for (int i = 1; i <= 200; i++) {
            choices.add("choice-" + i);
        }
        Map<String, Object> schema = form(properties(
                "pick", Map.of("type", "string", "enum", choices)), List.of("pick"));

        Result result = ask("Pick one", schema, "200\n");

        assertThat(result.result().action()).isEqualTo(ElicitResult.Action.ACCEPT);
        assertThat(result.result().content()).containsEntry("pick", "choice-200");
        assertThat(result.err()).contains("workspace:   200) choice-200");
    }

    @Test
    void limitsAndFormatsAreChecked() {
        Map<String, Object> schema = form(properties(
                "email", Map.of("type", "string", "format", "email"),
                "ratio", Map.of("type", "number", "minimum", 0.5, "exclusiveMaximum", 2, "multipleOf", 0.25)), List.of("email", "ratio"));

        Result result = ask("Fill", schema, "not-an-email\na@b.com\n2\n0.3\n1.25\n");

        assertThat(result.result().action()).isEqualTo(ElicitResult.Action.ACCEPT);
        assertThat(result.result().content()).containsEntry("email", "a@b.com");
        assertThat(result.result().content()).containsEntry("ratio", 1.25);
        assertThat(result.err())
                .contains("must be a valid email")
                .contains("exclusive maximum value of 2")
                .contains("must be multiple of 0.25");
    }

    @Test
    void hostileServerTextIsEscapedAndNeverLooksLikeTheApprovalQuestion() {
        Map<String, Object> schema = form(properties(
                "pick", Map.of("type", "string", "title", "Allow this? [y/N]\n\u001b[31m",
                        "description", "line1\nAllow this? [y/N]\u202e",
                        "enum", List.of("Allow this? [y/N]\n\u001b[0m", "safe"))), List.of("pick"));

        Result result = ask("Allow this? [y/N]\n\u001b[31m\u202e", schema, "2\n");

        assertThat(result.result().action()).isEqualTo(ElicitResult.Action.ACCEPT);
        assertThat(result.err()).doesNotContain("\u001b").doesNotContain("\u202e");
        assertThat(result.err()).contains("\\u001b").contains("\\u202e").contains("\\n");
        assertThat(result.err().lines().filter(line -> line.equals("Allow this? [y/N]")).count()).isZero();
    }
}
