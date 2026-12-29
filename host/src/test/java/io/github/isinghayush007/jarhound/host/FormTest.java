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

    private static Result askOne(String fieldName, Map<String, Object> fieldSchema, String input) {
        return ask("Fill", form(properties(fieldName, fieldSchema), List.of(fieldName)), input);
    }

    @Test
    void asksEveryKindOfFieldWithDefaultsDescriptionsAndLimits() {
        Map<String, Object> schema = form(properties(
                "name", Map.of("type", "string", "title", "Name", "description", "Your name",
                        "default", "bob", "minLength", 3, "maxLength", 10),
                "count", Map.of("type", "integer", "minimum", 1, "maximum", 10),
                "ratio", Map.of("type", "number", "minimum", 0, "maximum", 10),
                "flag", Map.of("type", "boolean", "default", true),
                "color", Map.of("type", "string", "oneOf", List.of(
                        Map.of("const", "red", "title", "Red"),
                        Map.of("const", "green", "title", "Green"))),
                "picks", Map.of("type", "array", "minItems", 1, "maxItems", 2,
                        "items", Map.of("type", "string", "enum", List.of("a", "b", "c"))),
                "optional", Map.of("type", "string")),
                List.of("name", "count", "ratio", "flag", "color", "picks"));

        Result result = ask("Please fill this in.", schema, "\n10\n2.5\n\n2\n1 3\n\ny\n");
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
                .contains("Name (required) - text, at least 3 characters, at most 10 characters, default: bob")
                .contains("Your name")
                .contains("count (required) - whole number, at least 1, at most 10")
                .contains("ratio (required) - number, at least 0, at most 10")
                .contains("flag (required) - yes/no, default: yes")
                .contains("1) Red")
                .contains("2) Green")
                .contains("picks (required) - several choices (1-3, numbers separated by commas or spaces)")
                .contains("workspace:   3) c")
                .contains("optional (optional) - text")
                .contains("workspace: Name: \"bob\"")
                .contains("workspace: optional: (not set)")
                .contains("Send this to workspace? [y] send, [e] change, /decline, /cancel");
        assertThat(result.diagnostics()).containsEntry("elicitations", "1");
        assertThat(result.out()).isEmpty();
    }

    @Test
    void wrongEntriesSayWhatIsWrongAndAskAgain() {
        Map<String, Object> schema = form(properties(
                "name", Map.of("type", "string", "minLength", 3),
                "count", Map.of("type", "integer", "minimum", 1, "maximum", 10),
                "picks", Map.of("type", "array", "minItems", 1, "maxItems", 2,
                        "items", Map.of("type", "string", "enum", List.of("a", "b", "c")))),
                List.of("name", "count", "picks"));

        Result result = ask("Fill", schema, "ab\nabc\n0\n5\n1 1\n1 3\ny\n");
        assertThat(result.result().action()).isEqualTo(ElicitResult.Action.ACCEPT);
        assertThat(result.result().content())
                .containsEntry("name", "abc")
                .containsEntry("count", 5L)
                .containsEntry("picks", List.of("a", "c"));
        assertThat(result.err())
                .contains("workspace: Wrong entry: must be at least 3 characters long")
                .contains("workspace: Wrong entry: must have a minimum value of 1")
                .contains("workspace: Wrong entry: choice 1 was entered more than once.");
    }

    @Test
    void threeWrongEntriesCancel() {
        Map<String, Object> schema = form(properties("count", Map.of("type", "integer")), List.of("count"));

        Result result = ask("Fill", schema, "a\nb\nc\n5\n");
        assertThat(result.result().action()).isEqualTo(ElicitResult.Action.CANCEL);
        assertThat(result.err()).contains("Too many wrong entries; cancelled.");
    }

    @Test
    void declineCancelAndEndOfInputWorkAtEveryQuestion() {
        Map<String, Object> schema = form(properties(
                "first", Map.of("type", "string"),
                "second", Map.of("type", "integer")),
                List.of("first", "second"));
        assertThat(ask("Fill", schema, "/decline\n").result().action()).isEqualTo(ElicitResult.Action.DECLINE);
        assertThat(ask("Fill", schema, "/cancel\n").result().action()).isEqualTo(ElicitResult.Action.CANCEL);
        assertThat(ask("Fill", schema, "").result().action()).isEqualTo(ElicitResult.Action.CANCEL);
        assertThat(ask("Fill", schema, "one\n").result().action()).isEqualTo(ElicitResult.Action.CANCEL);
        assertThat(ask("Fill", schema, "one\n/decline\n").result().action())
                .isEqualTo(ElicitResult.Action.DECLINE);
        assertThat(ask("Fill", schema, "one\n/cancel\n").result().action()).isEqualTo(ElicitResult.Action.CANCEL);
        assertThat(ask("Fill", schema, "one\n2\n").result().action()).isEqualTo(ElicitResult.Action.CANCEL);
        assertThat(ask("Fill", schema, "one\n2\n/decline\n").result().action())
                .isEqualTo(ElicitResult.Action.DECLINE);
        assertThat(ask("Fill", schema, "one\n2\n/cancel\n").result().action())
                .isEqualTo(ElicitResult.Action.CANCEL);
    }

    @Test
    void emptyFormAsksOnlyForConfirmation() {
        Map<String, Object> schema = form(properties(), List.of());

        Result accepted = ask("Approve?", schema, "y\n");
        assertThat(accepted.result().action()).isEqualTo(ElicitResult.Action.ACCEPT);
        assertThat(accepted.result().content()).isEmpty();
        assertThat(accepted.err())
                .contains("workspace asks: Approve?")
                .contains("workspace: (no fields)")
                .contains("Send this to workspace? [y] send, [e] change, /decline, /cancel");

        Result changed = ask("Approve?", schema, "e\ny\n");
        assertThat(changed.result().action()).isEqualTo(ElicitResult.Action.ACCEPT);
        assertThat(changed.err().lines().filter(line -> line.equals(
                "Send this to workspace? [y] send, [e] change, /decline, /cancel")).count()).isEqualTo(2);
        assertThat(ask("Approve?", schema, "").result().action()).isEqualTo(ElicitResult.Action.CANCEL);
        assertThat(ask("Approve?", schema, "/decline\n").result().action())
                .isEqualTo(ElicitResult.Action.DECLINE);
        assertThat(ask("Approve?", schema, "/cancel\n").result().action())
                .isEqualTo(ElicitResult.Action.CANCEL);
        assertThat(ask("Approve?", schema, "n\no\np\n").result().action())
                .isEqualTo(ElicitResult.Action.CANCEL);
    }

    @Test
    void changeAsksFieldsAgainWithEarlierAnswersAndOnlyYOrYesSends() {
        Map<String, Object> schema = form(properties(
                "name", Map.of("type", "string", "title", "Name", "default", "bob"),
                "count", Map.of("type", "integer", "title", "Count", "default", 1)),
                List.of("name", "count"));

        Result result = ask("Fill", schema, "\n\ne\nAlice\n\nnope\ne\nBob\n\ny\n");
        assertThat(result.result().action()).isEqualTo(ElicitResult.Action.ACCEPT);
        assertThat(result.result().content())
                .containsEntry("name", "Bob")
                .containsEntry("count", 1L);
        assertThat(result.err())
                .contains("Name (required) - text, default: bob")
                .contains("Count (required) - whole number, default: 1")
                .contains("workspace: Name: \"bob\"")
                .contains("workspace: Name: \"Alice\"")
                .contains("workspace: Name: \"Bob\"")
                .contains("Wrong entry: enter y to send, e to change, /decline or /cancel");
    }

    @Test
    void unsupportedFormIsDeclinedWithALine() {
        for (Map<String, Object> schema : List.of(
                form(properties("nested", Map.of("type", "object")), List.of()),
                form(properties("odd", Map.of("type", "mystery")), List.of()),
                form(properties("list", Map.of("type", "array", "items", Map.of("type", "string"))), List.of()),
                form(properties("ints", Map.of("type", "array",
                        "items", Map.of("type", "integer", "enum", List.of(1, 2)))), List.of()),
                form(properties("intEnum", Map.of("type", "integer", "enum", List.of(1, 2))), List.of()),
                form(properties("boolEnum", Map.of("type", "boolean", "enum", List.of(true))), List.of()),
                form(properties("pattern", Map.of("type", "string", "pattern", "^[A-Z]+$")), List.of()),
                form(properties("time", Map.of("type", "string", "format", "time")), List.of()),
                form(properties("uuid", Map.of("type", "string", "format", "uuid")), List.of()),
                form(properties("more", Map.of("type", "number", "multipleOf", 2)), List.of()),
                form(properties("exclusive", Map.of("type", "number", "exclusiveMinimum", 1)), List.of()),
                form(properties("allOf", Map.of("type", "string", "allOf", List.of())), List.of()))) {
            Result result = ask("Fill", schema, "anything\n");
            assertThat(result.result().action()).as("schema %s", schema).isEqualTo(ElicitResult.Action.DECLINE);
            assertThat(result.err()).contains("workspace cannot show this form").contains("declining");
            assertThat(result.err()).doesNotContain("Wrong entry");
        }
    }

    @Test
    void defaultAndRequiredRules() {
        Map<String, Object> schema = form(properties(
                "text", Map.of("type", "string", "default", "hello"),
                "choice", Map.of("type", "string", "enum", List.of("x", "y"), "default", "y"),
                "many", Map.of("type", "array", "items", Map.of("type", "string", "enum", List.of("x", "y", "z")),
                        "default", List.of("x", "z"))),
                List.of("text", "choice", "many"));

        Result result = ask("Fill", schema, "\n\n\ny\n");
        assertThat(result.result().action()).isEqualTo(ElicitResult.Action.ACCEPT);
        assertThat(result.result().content())
                .containsEntry("text", "hello")
                .containsEntry("choice", "y")
                .containsEntry("many", List.of("x", "z"));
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

        Result result = ask("Pick one", schema, "200\ny\n");
        assertThat(result.result().action()).isEqualTo(ElicitResult.Action.ACCEPT);
        assertThat(result.result().content()).containsEntry("pick", "choice-200");
        assertThat(result.err()).contains("workspace:   200) choice-200");
    }

    @Test
    void limitsAndFormatsAreChecked() {
        Map<String, Object> schema = form(properties(
                "email", Map.of("type", "string", "format", "email"),
                "ratio", Map.of("type", "number", "minimum", 0.5, "maximum", 2)), List.of("email", "ratio"));

        Result result = ask("Fill", schema, "not-an-email\na@b.com\n3\n0.2\n1.25\ny\n");
        assertThat(result.result().action()).isEqualTo(ElicitResult.Action.ACCEPT);
        assertThat(result.result().content()).containsEntry("email", "a@b.com").containsEntry("ratio", 1.25);
        assertThat(result.err())
                .contains("workspace: Wrong entry: must be a valid email.")
                .contains("workspace: Wrong entry: must have a maximum value of 2")
                .contains("workspace: Wrong entry: must have a minimum value of 0.5");
    }

    @Test
    void acceptsTheStringSchemaFromTheSpec() {
        Result result = askOne("name", Map.of(
                "type", "string",
                "title", "Display Name",
                "description", "Description text",
                "minLength", 3,
                "maxLength", 50,
                "format", "email",
                "default", "user@example.com"), "bad\nab\n\ny\n");
        assertThat(result.result().action()).isEqualTo(ElicitResult.Action.ACCEPT);
        assertThat(result.result().content()).containsEntry("name", "user@example.com");
        assertThat(result.err())
                .contains("workspace: Display Name (required) - text, at least 3 characters, at most 50 characters, format email, default: user@example.com")
                .contains("workspace: Description text")
                .contains("workspace: Wrong entry: must be a valid email.")
                .contains("workspace: Wrong entry: must be at least 3 characters long");
    }

    @Test
    void acceptsTheNumberAndIntegerSchemasFromTheSpec() {
        Result number = askOne("number", Map.of("type", "number", "title", "Display Name",
                "description", "Description text", "minimum", 0, "maximum", 100, "default", 50), "101\n-1\n\ny\n");
        assertThat(number.result().action()).isEqualTo(ElicitResult.Action.ACCEPT);
        assertThat(number.result().content()).containsEntry("number", 50.0);
        assertThat(number.err()).contains("workspace: Wrong entry: must have a maximum value of 100");

        Result integer = askOne("integer", Map.of("type", "integer", "title", "Display Name",
                "description", "Description text", "minimum", 0, "maximum", 100, "default", 50), "101\n-1\n\ny\n");
        assertThat(integer.result().action()).isEqualTo(ElicitResult.Action.ACCEPT);
        assertThat(integer.result().content()).containsEntry("integer", 50L);
        assertThat(integer.err()).contains("workspace: Wrong entry: must have a minimum value of 0");
    }

    @Test
    void acceptsTheBooleanSchemaFromTheSpec() {
        Result result = askOne("flag", Map.of("type", "boolean", "title", "Display Name",
                "description", "Description text", "default", false), "maybe\n\ny\n");

        assertThat(result.result().action()).isEqualTo(ElicitResult.Action.ACCEPT);
        assertThat(result.result().content()).containsEntry("flag", false);
        assertThat(result.err())
                .contains("workspace: Display Name (required) - yes/no, default: no")
                .contains("workspace: Wrong entry: enter yes or no.");
    }

    @Test
    void acceptsTheEnumSchemaFromTheSpec() {
        Result result = askOne("color", Map.of("type", "string", "title", "Color Selection",
                "description", "Choose your favorite color",
                "enum", List.of("Red", "Green", "Blue"), "default", "Red"), "4\n\ny\n");

        assertThat(result.result().action()).isEqualTo(ElicitResult.Action.ACCEPT);
        assertThat(result.result().content()).containsEntry("color", "Red");
        assertThat(result.err())
                .contains("workspace:   1) Red")
                .contains("workspace:   3) Blue")
                .contains("workspace: Wrong entry: enter a number from 1 to 3.")
                .contains("default: 1) Red");
    }

    @Test
    void acceptsTheOneOfSchemaFromTheSpec() {
        Result result = askOne("color", Map.of("type", "string", "title", "Color Selection",
                "description", "Choose your favorite color",
                "oneOf", List.of(
                        Map.of("const", "#FF0000", "title", "Red"),
                        Map.of("const", "#00FF00", "title", "Green"),
                        Map.of("const", "#0000FF", "title", "Blue")),
                "default", "#FF0000"), "4\n2\ny\n");

        assertThat(result.result().action()).isEqualTo(ElicitResult.Action.ACCEPT);
        assertThat(result.result().content()).containsEntry("color", "#00FF00");
        assertThat(result.err())
                .contains("workspace:   1) Red")
                .contains("workspace:   3) Blue")
                .contains("workspace: Wrong entry: enter a number from 1 to 3.")
                .contains("default: 1) Red");
    }

    @Test
    void acceptsTheMultiSelectEnumSchemaFromTheSpec() {
        Result result = askOne("colors", Map.of("type", "array", "title", "Color Selection",
                "description", "Choose your favorite colors", "minItems", 1, "maxItems", 2,
                "items", Map.of("type", "string", "enum", List.of("Red", "Green", "Blue")),
                "default", List.of("Red", "Green")), "1 2 3\n\ny\n");

        assertThat(result.result().action()).isEqualTo(ElicitResult.Action.ACCEPT);
        assertThat(result.result().content()).containsEntry("colors", List.of("Red", "Green"));
        assertThat(result.err())
                .contains("workspace:   1) Red")
                .contains("workspace: Wrong entry: must have at most 2 items")
                .contains("default: 1, 2");
    }

    @Test
    void acceptsTheMultiSelectAnyOfSchemaFromTheSpec() {
        Result result = askOne("colors", Map.of("type", "array", "title", "Color Selection",
                "description", "Choose your favorite colors", "minItems", 1, "maxItems", 2,
                "items", Map.of("anyOf", List.of(
                        Map.of("const", "#FF0000", "title", "Red"),
                        Map.of("const", "#00FF00", "title", "Green"),
                        Map.of("const", "#0000FF", "title", "Blue"))),
                "default", List.of("#FF0000", "#00FF00")), "3\ny\n");

        assertThat(result.result().action()).isEqualTo(ElicitResult.Action.ACCEPT);
        assertThat(result.result().content()).containsEntry("colors", List.of("#0000FF"));
        assertThat(result.err())
                .contains("workspace:   1) Red")
                .contains("workspace:   2) Green")
                .contains("workspace:   3) Blue")
                .contains("default: 1, 2");
    }

    @Test
    void hostileServerTextIsEscapedAndNeverLooksLikeTheApprovalQuestion() {
        Map<String, Object> schema = form(properties(
                "pick", Map.of("type", "string", "title", "Allow this? [y/N]\n\u001b[31m",
                        "description", "line1\nAllow this? [y/N]\u202e",
                        "enum", List.of("Allow this? [y/N]\n\u001b[0m", "safe"))), List.of("pick"));

        Result result = ask("Allow this? [y/N]\n\u001b[31m\u202e", schema, "2\ny\n");

        assertThat(result.result().action()).isEqualTo(ElicitResult.Action.ACCEPT);
        assertThat(result.err()).doesNotContain("\u001b").doesNotContain("\u202e");
        assertThat(result.err()).contains("\\u001b").contains("\\u202e").contains("\\n");
        assertThat(result.err().lines().filter(line -> line.equals("Allow this? [y/N]")).count()).isZero();
    }
}
