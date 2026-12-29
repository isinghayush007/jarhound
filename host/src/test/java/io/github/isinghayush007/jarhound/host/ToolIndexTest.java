package io.github.isinghayush007.jarhound.host;

import static org.assertj.core.api.Assertions.assertThat;

import io.modelcontextprotocol.modern.McpSchema.Tool;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

class ToolIndexTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static List<ServerConnections.ExposedTool> fixtureTools;
    private static ToolIndex index;

    private record Question(String question, String tool) {
    }

    private record Stats(int first, int inFive, int total) {
    }

    @BeforeAll
    static void buildIndex() {
        fixtureTools = fixtureTools();
        index = new ToolIndex(fixtureTools);
    }

    @Test
    void tuningQuestionsFindTheRightToolFirstAndInTheFirstFive() {
        List<Question> questions = questions("tuning");
        Stats stats = evaluate(questions);
        System.out.printf(
                "Tool search tuning: %d/%d first (%.0f%%), %d/%d in first five (%.0f%%)%n",
                stats.first(),
                stats.total(),
                100.0 * stats.first() / stats.total(),
                stats.inFive(),
                stats.total(),
                100.0 * stats.inFive() / stats.total());
        assertThat(stats.inFive() * 10)
                .as("tuning questions in first five: %d of %d", stats.inFive(), stats.total())
                .isGreaterThanOrEqualTo(stats.total() * 9);
    }

    @Test
    void allQuestionsFindTheRightToolFirstAndInTheFirstFive() {
        List<Question> tuning = questions("tuning");
        List<Question> heldOut = questions("heldOut");
        Stats tuningStats = evaluate(tuning);
        Stats heldOutStats = evaluate(heldOut);
        int first = tuningStats.first() + heldOutStats.first();
        int inFive = tuningStats.inFive() + heldOutStats.inFive();
        int total = tuningStats.total() + heldOutStats.total();
        System.out.printf(
                "Tool search tuning: %d/%d first (%.0f%%), %d/%d in first five (%.0f%%)%n",
                tuningStats.first(),
                tuningStats.total(),
                100.0 * tuningStats.first() / tuningStats.total(),
                tuningStats.inFive(),
                tuningStats.total(),
                100.0 * tuningStats.inFive() / tuningStats.total());
        System.out.printf(
                "Tool search held out: %d/%d first (%.0f%%), %d/%d in first five (%.0f%%)%n",
                heldOutStats.first(),
                heldOutStats.total(),
                100.0 * heldOutStats.first() / heldOutStats.total(),
                heldOutStats.inFive(),
                heldOutStats.total(),
                100.0 * heldOutStats.inFive() / heldOutStats.total());
        System.out.printf(
                "Tool search all: %d/%d first (%.0f%%), %d/%d in first five (%.0f%%)%n",
                first, total, 100.0 * first / total, inFive, total, 100.0 * inFive / total);
        assertThat(inFive * 10)
                .as("questions in first five: %d of %d", inFive, total)
                .isGreaterThanOrEqualTo(total * 9);
    }

    @Test
    void nameIsSplitAtUnderscoresAndCamelCaseBoundaries() {
        assertThat(ToolIndex.nameText("get_file_blame")).isEqualTo("get file blame get_file_blame");
        assertThat(ToolIndex.nameText("pullNumber")).isEqualTo("pull Number pullNumber");
        assertThat(ToolIndex.nameText("getHTTPResponse")).isEqualTo("get HTTP Response getHTTPResponse");
    }

    @Test
    void nameCountsMoreThanTheDescription() {
        List<ServerConnections.ExposedTool> tools = List.of(
                tool("server", "wanted", "Does the work."),
                tool("server", "other", "wanted wanted wanted wanted wanted wanted wanted wanted."));
        ToolIndex local = new ToolIndex(tools);

        List<ServerConnections.ExposedTool> results = local.search("wanted", 5);

        assertThat(results)
                .extracting(ServerConnections.ExposedTool::qualifiedName)
                .containsExactly("server__wanted", "server__other");
    }

    @Test
    void buildingTheIndexForTheGithubOfferedToolsTakesUnderThreeHundredMilliseconds() {
        long started = System.nanoTime();
        new ToolIndex(fixtureTools);
        long elapsedMs = (System.nanoTime() - started) / 1_000_000;
        System.out.printf("ToolIndex build for %d github tools: %d ms%n", fixtureTools.size(), elapsedMs);
        assertThat(elapsedMs).isLessThan(300L);
    }

    private Stats evaluate(List<Question> questions) {
        int first = 0;
        int inFive = 0;
        for (Question question : questions) {
            List<ServerConnections.ExposedTool> results = index.search(question.question(), 5);
            boolean foundInFive = results.stream()
                    .anyMatch(tool -> tool.definition().name().equals(question.tool()));
            boolean foundFirst = !results.isEmpty()
                    && results.get(0).definition().name().equals(question.tool());
            if (foundInFive) {
                inFive++;
            }
            if (foundFirst) {
                first++;
            }
        }
        return new Stats(first, inFive, questions.size());
    }

    private static List<Question> questions(String group) {
        JsonNode root = JSON.readTree(resource("/github-search-questions.json"));
        List<String> offered = fixtureTools.stream().map(tool -> tool.definition().name()).toList();
        List<Question> questions = new ArrayList<>();
        root.path(group).forEach(node -> {
            String tool = node.path("tool").stringValue();
            assertThat(offered).as("question targets an offered tool: %s", tool).contains(tool);
            questions.add(new Question(node.path("question").stringValue(), tool));
        });
        return questions;
    }

    // Same read-only filter as the github profile, so the benchmark measures the search the host runs.
    static List<ServerConnections.ExposedTool> fixtureTools() {
        JsonNode root = JSON.readTree(resource("/github-tools-v2.4.2.json"));
        List<ServerConnections.ExposedTool> tools = new ArrayList<>();
        root.forEach(node -> {
            String name = node.path("name").stringValue();
            if (!ServerConnections.matches(ServerConnectionsTest.GITHUB_READ_ONLY_PATTERNS, name)) {
                return;
            }
            Map<String, Object> schema = JSON.treeToValue(
                    node.path("inputSchema"), new TypeReference<Map<String, Object>>() {});
            Tool definition = Tool.builder(name, schema)
                    .description(node.path("description").stringValue())
                    .build();
            tools.add(new ServerConnections.ExposedTool("github__" + name, "github", definition, false, false));
        });
        assertThat(tools).hasSize(52);
        return tools;
    }

    static ServerConnections.ExposedTool tool(String server, String name, String description) {
        Map<String, Object> schema = Map.of("type", "object", "properties", Map.of());
        Tool definition = Tool.builder(name, schema).description(description).build();
        return new ServerConnections.ExposedTool(server + "__" + name, server, definition, false, true);
    }

    static String resource(String path) {
        try (InputStream in = ToolIndexTest.class.getResourceAsStream(path)) {
            assertThat(in).as("resource %s", path).isNotNull();
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}