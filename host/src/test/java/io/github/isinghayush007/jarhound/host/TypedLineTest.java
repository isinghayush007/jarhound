package io.github.isinghayush007.jarhound.host;

import static org.assertj.core.api.Assertions.assertThat;

import io.modelcontextprotocol.modern.McpSchema.Prompt;
import io.modelcontextprotocol.modern.McpSchema.PromptArgument;
import java.util.List;
import org.junit.jupiter.api.Test;

class TypedLineTest {

    private static PromptArgument required(String name) {
        return PromptArgument.builder(name).required(true).build();
    }

    private static PromptArgument optional(String name) {
        return PromptArgument.builder(name).required(false).build();
    }

    @Test
    void recognizesExitHelpAndBareSlashAndAt() {
        assertThat(TypedLine.parse("exit")).isEqualTo(new TypedLine.Exit());
        assertThat(TypedLine.parse("  /exit  ")).isEqualTo(new TypedLine.Exit());
        assertThat(TypedLine.parse("/help")).isEqualTo(new TypedLine.Help());
        assertThat(TypedLine.parse("/")).isEqualTo(new TypedLine.PromptCommand(null, "", ""));
        assertThat(TypedLine.parse("@")).isEqualTo(new TypedLine.Question("@", List.of()));
    }

    @Test
    void splitsPromptCommandServerPrefixAndArgumentText() {
        assertThat(TypedLine.parse("/plan_upgrades orders-service"))
                .isEqualTo(new TypedLine.PromptCommand(null, "plan_upgrades", "orders-service"));
        assertThat(TypedLine.parse("  /workspace:plan_upgrades orders-service "))
                .isEqualTo(new TypedLine.PromptCommand("workspace", "plan_upgrades", "orders-service"));
        assertThat(TypedLine.parse("/no_args")).isEqualTo(new TypedLine.PromptCommand(null, "no_args", ""));
    }

    @Test
    void mapsArgumentsInOrderWithQuotesAndRestOfLine() {
        List<PromptArgument> two = List.of(required("first"), required("second"));
        assertThat(TypedLine.parseArguments("one two three", two).values())
                .containsEntry("first", "one")
                .containsEntry("second", "two three");
        assertThat(TypedLine.parseArguments("\"hello world\" second rest", two).values())
                .containsEntry("first", "hello world")
                .containsEntry("second", "second rest");
        assertThat(TypedLine.parseArguments("\"a b\" \"c d\"", two).values())
                .containsEntry("first", "a b")
                .containsEntry("second", "c d");
        assertThat(TypedLine.parseArguments("  one   \"two three\"  ", List.of(required("only"))).values())
                .containsEntry("only", "one   \"two three\"");
        assertThat(TypedLine.parseArguments(" orders-service ", List.of(required("service"))).values())
                .containsEntry("service", "orders-service");
    }

    @Test
    void omitsOptionalArgumentsAndReportsMissingOrTooMany() {
        List<PromptArgument> optionalSecond = List.of(required("first"), optional("second"));
        assertThat(TypedLine.parseArguments("only", optionalSecond).values())
                .containsOnlyKeys("first");
        assertThat(TypedLine.parseArguments("only more words", optionalSecond).values())
                .containsEntry("first", "only")
                .containsEntry("second", "more words");

        TypedLine.ArgumentParse missing = TypedLine.parseArguments("one", List.of(required("first"), required("second")));
        assertThat(missing.ok()).isFalse();
        assertThat(missing.error()).isEqualTo("missing required argument second");

        TypedLine.ArgumentParse empty = TypedLine.parseArguments("", List.of(required("first")));
        assertThat(empty.ok()).isFalse();
        assertThat(empty.error()).isEqualTo("missing required argument first");

        TypedLine.ArgumentParse tooManyQuoted = TypedLine.parseArguments("\"a\" \"b\" \"c\"", List.of(required("first"), required("second")));
        assertThat(tooManyQuoted.ok()).isFalse();
        assertThat(tooManyQuoted.error()).isEqualTo("too many arguments");

        TypedLine.ArgumentParse tooManyForZero = TypedLine.parseArguments("extra", List.of());
        assertThat(tooManyForZero.ok()).isFalse();
        assertThat(tooManyForZero.error()).isEqualTo("too many arguments");

        assertThat(TypedLine.parseArguments("", List.of()).ok()).isTrue();

        TypedLine.ArgumentParse unclosed = TypedLine.parseArguments("\"unclosed", List.of(required("first")));
        assertThat(unclosed.ok()).isFalse();
        assertThat(unclosed.error()).isEqualTo("unclosed quote");

        TypedLine.ArgumentParse stuck = TypedLine.parseArguments("\"a\"b c", List.of(required("first"), required("second")));
        assertThat(stuck.ok()).isFalse();
        assertThat(stuck.error()).isEqualTo("unexpected text after the closing quote");
    }

    @Test
    void findsAtResourceReferencesAndLeavesWordsText() {
        TypedLine.Question question = (TypedLine.Question) TypedLine.parse(
                "Is @repo://orders-service/pom.xml up to date?");
        assertThat(question.text()).isEqualTo("Is @repo://orders-service/pom.xml up to date?");
        assertThat(question.resources())
                .containsExactly(new TypedLine.ResourceRef(null, "repo://orders-service/pom.xml"));

        TypedLine.Question punctuation = (TypedLine.Question) TypedLine.parse(
                "Check (@repo://orders-service/pom.xml), @repo://other/dependencies!");
        assertThat(punctuation.resources())
                .containsExactly(
                        new TypedLine.ResourceRef(null, "repo://orders-service/pom.xml"),
                        new TypedLine.ResourceRef(null, "repo://other/dependencies"));

        TypedLine.Question textWords = (TypedLine.Question) TypedLine.parse(
                "Mail me@example.org about @Override and me@example.org)");
        assertThat(textWords.resources()).isEmpty();
        assertThat(textWords.text()).isEqualTo("Mail me@example.org about @Override and me@example.org)");

        TypedLine.Question several = (TypedLine.Question) TypedLine.parse(
                "Compare @repo://a/pom.xml, @workspace:repo://b/pom.xml and @repo://a/pom.xml");
        assertThat(several.resources())
                .containsExactly(
                        new TypedLine.ResourceRef(null, "repo://a/pom.xml"),
                        new TypedLine.ResourceRef("workspace", "repo://b/pom.xml"),
                        new TypedLine.ResourceRef(null, "repo://a/pom.xml"));

        TypedLine.Question scheme = (TypedLine.Question) TypedLine.parse("Read @urn:isbn:123.");
        assertThat(scheme.resources())
                .containsExactly(new TypedLine.ResourceRef("urn", "isbn:123"));

        TypedLine.Question bare = (TypedLine.Question) TypedLine.parse("just @ here");
        assertThat(bare.resources()).isEmpty();
    }

    @Test
    void buildsUsageWithRequiredAndOptionalArguments() {
        Prompt two = Prompt.builder("two")
                .arguments(List.of(required("first"), optional("second")))
                .build();
        assertThat(TypedLine.usage(two, "/two")).isEqualTo("/two <first> [second]");
        Prompt zero = Prompt.builder("zero").build();
        assertThat(TypedLine.usage(zero, "/workspace:zero")).isEqualTo("/workspace:zero");
    }
}
