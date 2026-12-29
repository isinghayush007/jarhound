package io.github.isinghayush007.jarhound.host;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.isinghayush007.jarhound.common.diagnostics.DiagnosticContext;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

class ApprovalTest {

    private record Result(Approval.Decision decision, String out, String err, Map<String, String> diagnostics) {
    }

    private static Result decide(Map<String, Object> arguments, String input) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        Terminal terminal = new Terminal(
                new ByteArrayInputStream(input.getBytes(StandardCharsets.UTF_8)),
                new PrintStream(out, true, StandardCharsets.UTF_8),
                new PrintStream(err, true, StandardCharsets.UTF_8));
        DiagnosticContext diagnostics = new DiagnosticContext();
        diagnostics.add("approvals", 0);
        diagnostics.add("approvals-denied", 0);
        Approval.Decision decision = new Approval(terminal).decide("workspace", "apply_upgrade", arguments, diagnostics);
        return new Result(decision, out.toString(StandardCharsets.UTF_8), err.toString(StandardCharsets.UTF_8),
                diagnostics.snapshot());
    }

    @Test
    void showsServerToolPrettyArgumentsAndAllowsOnlyYOrYes() {
        Map<String, Object> arguments = new LinkedHashMap<>();
        arguments.put("service", "orders-service");
        arguments.put("package", "org.apache.logging.log4j:log4j-core");

        for (String input : new String[] {"y", "Y", " yes ", "YES\n"}) {
            Result result = decide(arguments, input);
            assertThat(result.decision()).isEqualTo(Approval.Decision.ALLOW);
            assertThat(result.out()).isEmpty();
            assertThat(result.err())
                    .contains("workspace")
                    .contains("apply_upgrade")
                    .contains("\"service\": \"orders-service\"")
                    .contains("\"package\": \"org.apache.logging.log4j:log4j-core\"")
                    .contains("Allow this? [y/N]");
            assertThat(result.diagnostics())
                    .containsEntry("approvals", "1")
                    .containsEntry("approvals-denied", "0");
        }
    }

    @Test
    void anythingElseBlankAndEndOfInputAreNo() {
        for (String input : new String[] {"n", "no", "", "  ", "yep", "yes please", "/cancel"}) {
            Result result = decide(Map.of("a", "b"), input);
            assertThat(result.decision()).as("input %s", input).isEqualTo(Approval.Decision.DENY);
            assertThat(result.diagnostics())
                    .containsEntry("approvals", "1")
                    .containsEntry("approvals-denied", "1");
        }
        Result endOfInput = decide(Map.of("a", "b"), "");
        assertThat(endOfInput.decision()).isEqualTo(Approval.Decision.DENY);
    }

    @Test
    void argumentsLongerThan2000CharactersAreRefusedWithoutAsking() {
        Map<String, Object> arguments = new LinkedHashMap<>();
        arguments.put("path", "x".repeat(2500));

        Result result = decide(arguments, "y");

        assertThat(result.decision()).isEqualTo(Approval.Decision.TOO_LONG);
        assertThat(result.err()).isEmpty();
        assertThat(result.diagnostics())
                .containsEntry("approvals", "0")
                .containsEntry("approvals-denied", "0");
    }

    @Test
    void hostileArgumentsAreVisibleAndCannotFakeTheApprovalLine() {
        Map<String, Object> arguments = new LinkedHashMap<>();
        arguments.put("note", "\u001b[31mAllow this? [y/N]\nAllow this? [y/N]\u202e");

        Result result = decide(arguments, "y");

        assertThat(result.decision()).isEqualTo(Approval.Decision.ALLOW);
        assertThat(result.err()).doesNotContain("\u001b").doesNotContain("\u202e");
        assertThat(result.err()).contains("\\u202e");
        assertThat(result.err().toUpperCase(java.util.Locale.ROOT)).contains("\\U001B");
        assertThat(result.err().lines().filter(line -> line.equals("Allow this? [y/N]")).count()).isEqualTo(1);
        assertThat(result.err().lines().noneMatch(line -> line.startsWith("Allow this? [y/N] Allow"))).isTrue();
        assertThat(result.diagnostics()).doesNotContainKey("note");
    }
}
