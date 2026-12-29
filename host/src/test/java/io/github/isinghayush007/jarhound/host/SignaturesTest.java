package io.github.isinghayush007.jarhound.host;

import static org.assertj.core.api.Assertions.assertThat;

import io.modelcontextprotocol.modern.McpSchema.Tool;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class SignaturesTest {

    private static Map<String, Object> object(Object... pairs) {
        Map<String, Object> map = new LinkedHashMap<>();
        for (int i = 0; i < pairs.length; i += 2) {
            map.put((String) pairs[i], pairs[i + 1]);
        }
        return map;
    }

    private static Map<String, Object> input(Map<String, Object> properties, String... required) {
        return object("type", "object", "properties", properties, "required", List.of(required));
    }

    private static Map<String, Object> output(Map<String, Object> properties) {
        return object("type", "object", "properties", properties);
    }

    private static Signatures.Function function(
            String server, String name, String description, Map<String, Object> inputSchema,
            Map<String, Object> outputSchema) {
        Tool.Builder builder = Tool.builder(name, inputSchema == null ? object("type", "object") : inputSchema);
        if (description != null) {
            builder.description(description);
        }
        if (outputSchema != null) {
            builder.outputSchema(outputSchema);
        }
        return new Signatures.Function(server, builder.build());
    }

    private static String line(Signatures.Function function) {
        return Signatures.of(List.of(function)).text();
    }

    @Test
    void rendersToolsOfBothServersBelow2500Characters() {
        Map<String, Object> dependency = object(
                "package", object("type", "string"),
                "version", object("type", "string"),
                "scope", object("type", "string"),
                "direct", object("type", "boolean"),
                "via", object("type", "string"));
        Map<String, Object> service = object(
                "name", object("type", "string"),
                "path", object("type", "string"),
                "groupId", object("type", "string"),
                "artifactId", object("type", "string"),
                "version", object("type", "string"));
        List<Signatures.Function> functions = List.of(
                function(
                        "workspace",
                        "list_services",
                        "List the Maven projects (services) under the workspace folder. More detail.",
                        object("type", "object", "additionalProperties", false),
                        output(object(
                                "services", object("type", "array", "items", object("type", "object", "properties", service)),
                                "problems", object(
                                        "type", "array",
                                        "items", object(
                                                "type", "object",
                                                "properties", object(
                                                        "path", object("type", "string"),
                                                        "message", object("type", "string"))))))),
                function(
                        "workspace",
                        "list_dependencies",
                        "List the resolved Maven dependencies of one service: direct dependencies declared in "
                                + "the service's own pom.xml and the transitive ones they bring in, with version "
                                + "and scope. Runs Maven in the service folder, so it may download files.",
                        input(object("service", object("type", "string", "description", "A service name.")), "service"),
                        output(object(
                                "service", object("type", "string"),
                                "path", object("type", "string"),
                                "dependencies", object("type", "array", "items", object("type", "object", "properties", dependency)),
                                "warnings", object("type", "array", "items", object("type", "string"))))),
                function(
                        "advisory",
                        "query_vulnerabilities",
                        "Check a Maven package version for known vulnerabilities in OSV.dev, using deps.dev to "
                                + "confirm the version exists. `package` is Maven coordinates.",
                        input(
                                object(
                                        "package", object("type", "string"),
                                        "version", object("type", "string")),
                                "package", "version"),
                        output(object(
                                "package", object("type", "string"),
                                "status", object("type", "string", "enum", List.of("vulnerable", "none_known", "unknown")),
                                "version", object("type", "string"),
                                "vulnerabilities", object(
                                        "type", "array",
                                        "items", object(
                                                "type", "object",
                                                "properties", object(
                                                        "aliases", object("type", "array", "items", object("type", "string")),
                                                        "fixedIn", object("type", List.of("string", "null")),
                                                        "id", object("type", "string"),
                                                        "severity", object("type", "string"),
                                                        "summary", object("type", "string"))))))),
                function(
                        "advisory",
                        "list_versions",
                        "List the versions of a Maven package, newest first in Maven's version order. More.",
                        input(object("package", object("type", "string")), "package"),
                        output(object(
                                "package", object("type", "string"),
                                "status", object("type", "string", "enum", List.of("found", "unknown")),
                                "latestStable", object("type", List.of("string", "null")),
                                "latestPrerelease", object("type", List.of("string", "null")),
                                "total", object("type", "integer", "format", "int32"),
                                "versions", object(
                                        "type", "array",
                                        "items", object(
                                                "type", "object",
                                                "properties", object(
                                                        "version", object("type", "string"),
                                                        "publishedAt", object("type", "string"),
                                                        "prerelease", object("type", "boolean"))))))),
                function(
                        "advisory",
                        "find_safe_version",
                        "Find a safe upgrade for a Maven package version: the closest stable version above it "
                                + "in the same line of builds with no known vulnerability in OSV.dev, plus the "
                                + "newest such version. Pre-releases are never recommended.",
                        input(
                                object(
                                        "package", object("type", "string"),
                                        "version", object("type", "string")),
                                "package", "version"),
                        output(object(
                                "package", object("type", "string"),
                                "version", object("type", "string"),
                                "status", object("type", "string"),
                                "safeVersion", object("type", List.of("string", "null")),
                                "majorChange", object("type", List.of("boolean", "null")),
                                "newestSafeVersion", object("type", List.of("string", "null")),
                                "reason", object("type", "string")))));

        Signatures.Result result = Signatures.of(functions);

        assertThat(result.text()).hasLineCount(5).hasSizeLessThan(2_500);
        assertThat(result.runnerTools())
                .containsEntry("workspace", List.of("list_services", "list_dependencies"))
                .containsEntry("advisory", List.of("query_vulnerabilities", "list_versions", "find_safe_version"));
        assertThat(result.text())
                .contains("workspace.list_services() -> {\"problems\": [{\"message\": str, \"path\": str}], "
                        + "\"services\": [{\"artifactId\": str, \"groupId\": str, \"name\": str, \"path\": str, "
                        + "\"version\": str}]} - List the Maven projects (services) under the workspace folder.")
                .contains("workspace.list_dependencies(service: str) -> {\"dependencies\": [{\"direct\": bool, "
                        + "\"package\": str, \"scope\": str, \"version\": str, \"via\": str}], \"path\": str, "
                        + "\"service\": str, \"warnings\": [str]}")
                .contains("advisory.query_vulnerabilities(package: str, version: str) -> {\"package\": str, "
                        + "\"status\": str, \"version\": str, \"vulnerabilities\": [{\"aliases\": [str], "
                        + "\"fixedIn\": str | None, \"id\": str, \"severity\": str, \"summary\": str}]} - "
                        + "Check a Maven package version for known vulnerabilities in OSV.dev, using deps.dev "
                        + "to confirm the version exists.")
                .contains("advisory.list_versions(package: str) -> {\"latestPrerelease\": str | None, "
                        + "\"latestStable\": str | None, \"package\": str, \"status\": str, \"total\": int, "
                        + "\"versions\": [{\"prerelease\": bool, \"publishedAt\": str, \"version\": str}]}")
                .contains("advisory.find_safe_version(package: str, version: str) -> {\"majorChange\": bool | "
                        + "None, \"newestSafeVersion\": str | None, \"package\": str, \"reason\": str, "
                        + "\"safeVersion\": str | None, \"status\": str, \"version\": str}");
    }

    @Test
    void rendersDifficultSchemas() {
        assertThat(line(function(
                        "s", "one_of", null,
                        object("type", "object"),
                        object("type", "object", "properties", object(
                                "value", object("oneOf", List.of(
                                        object("type", "string"),
                                        object("type", "integer"))))))))
                .isEqualTo("s.one_of() -> {\"value\": str | int}");

        assertThat(line(function(
                        "s", "any_of", null,
                        input(
                                object("x", object("anyOf", List.of(
                                        object("type", "string"),
                                        object("type", "null")))),
                                "x"),
                        null)))
                .isEqualTo("s.any_of(x: str | None) -> str");

        assertThat(line(function(
                        "s", "recursive", null,
                        object("type", "object"),
                        object(
                                "type", "object",
                                "$defs", object(
                                        "Node", object(
                                                "type", "object",
                                                "properties", object(
                                                        "value", object("type", "string"),
                                                        "children", object(
                                                                "type", "array",
                                                                "items", object("$ref", "#/$defs/Node"))))),
                                "properties", object("root", object("$ref", "#/$defs/Node"))))))
                .isEqualTo("s.recursive() -> {\"root\": {\"children\": [...], \"value\": str}}");

        assertThat(line(function("s", "no_properties", null, object("type", "object"), object("type", "object"))))
                .isEqualTo("s.no_properties() -> {}");

        assertThat(line(function(
                        "s", "enums", null,
                        object("type", "object"),
                        object("type", "object", "properties", object(
                                "status", object("type", "string", "enum", List.of("hot", "cold")),
                                "kind", object("enum", List.of(1, 2)),
                                "flag", object("enum", List.of(true, false)))))))
                .isEqualTo("s.enums() -> {\"flag\": any, \"kind\": any, \"status\": str}");

        assertThat(line(function(
                        "s", "matrix", null,
                        input(object("matrix", object(
                                "type", "array",
                                "items", object("type", "array", "items", object("type", "string")))), "matrix"),
                        null)))
                .isEqualTo("s.matrix(matrix: [[str]]) -> str");

        assertThat(line(function(
                        "s", "top_ref", null,
                        object("type", "object"),
                        object(
                                "$defs", object("Out", object(
                                        "type", "object",
                                        "properties", object("ok", object("type", "boolean")))),
                                "$ref", "#/$defs/Out"))))
                .isEqualTo("s.top_ref() -> {\"ok\": bool}");

        Map<String, Object> refRoot = object(
                "$defs", object("Config", object(
                        "type", "object",
                        "properties", object(
                                "a", object("type", "string"),
                                "b", object("type", "integer")))),
                "type", "object",
                "properties", object(
                        "config", object("$ref", "#/$defs/Config"),
                        "z", object("type", "string")),
                "required", List.of("z"));
        Tool refTool = Tool.builder("optional_ref", refRoot)
                .description("First sentence. Second sentence.")
                .build();
        assertThat(line(new Signatures.Function("s", refTool)))
                .isEqualTo("s.optional_ref(z: str, config: {\"a\": str, \"b\": int} = None) -> str - First sentence.");

        assertThat(line(function(
                        "s", "bad_names", "Has awkward parameters.",
                        input(
                                object(
                                        "list", object("type", "boolean"),
                                        "from", object("type", "string"),
                                        "class", object("type", "integer"),
                                        "list-things", object("type", "array", "items", object("type", "string"))),
                                "from", "list-things"),
                        null)))
                .isEqualTo("s.bad_names(**{\"from\": str}, **{\"list-things\": [str]}, "
                        + "**{\"class\": int = None}, list: bool = None) -> str - Has awkward parameters.");

        assertThat(line(function(
                        "s", "deep", null,
                        object("type", "object"),
                        object("type", "object", "properties", object(
                                "a", object("type", "object", "properties", object(
                                        "b", object("type", "object", "properties", object(
                                                "c", object("type", "string"))))))))))
                .isEqualTo("s.deep() -> {\"a\": {\"b\": {...}}}");
    }

    @Test
    void makesSafeRunnerNamesAndRemembersTheOriginals() {
        List<Signatures.Function> functions = new ArrayList<>();
        functions.add(function("from", "list-things", "First.", object("type", "object"), null));
        functions.add(function("from", "list_things", "Second.", object("type", "object"), null));
        functions.add(function("from", "class", "Third.", object("type", "object"), null));
        functions.add(function("from", "list", "Fourth.", object("type", "object"), null));
        functions.add(function("ToolError", "print", "Fifth.", object("type", "object"), null));
        functions.add(function("123", "_x", "Sixth.", object("type", "object"), null));
        functions.add(function("map", "list", "Seventh.", object("type", "object"), null));

        Signatures.Result result = Signatures.of(functions);

        assertThat(result.runnerTools()).containsOnlyKeys("from_", "ToolError_", "t_123", "map");
        assertThat(result.runnerTools().get("from_"))
                .containsExactly("list_things", "list_things_2", "class_", "list");
        assertThat(result.runnerTools().get("ToolError_")).containsExactly("print");
        assertThat(result.runnerTools().get("t_123")).containsExactly("t__x");
        assertThat(result.runnerTools().get("map")).containsExactly("list");
        assertThat(result.text())
                .contains("from_.list_things() -> str - First.")
                .contains("from_.list_things_2() -> str - Second.")
                .contains("from_.class_() -> str - Third.")
                .contains("from_.list() -> str - Fourth.")
                .contains("ToolError_.print() -> str - Fifth.")
                .contains("t_123.t__x() -> str - Sixth.")
                .contains("map.list() -> str - Seventh.");
        assertThat(result.original("from_", "list_things"))
                .isEqualTo(functions.get(0));
        assertThat(result.original("from_", "list_things_2"))
                .isEqualTo(functions.get(1));
        assertThat(result.original("ToolError_", "print")).isEqualTo(functions.get(4));
        assertThat(result.original("missing", "tool")).isNull();

        Signatures.Result awkward = Signatures.of(List.of(
                function("café", "a\"b", "A.", object("type", "object"), null),
                function("café", "None", "B.", object("type", "object"), null),
                function("café", "self", "C.", object("type", "object"), null)));
        assertThat(awkward.runnerTools()).containsEntry("caf_", List.of("a_b", "None_", "self"));
    }

    @Test
    void serverTextIsOneLineWithoutControlCharactersAndCut() {
        String longSentence = "A".repeat(600) + ". Second sentence.";
        String description = "Line one\nline two\ttabbed\u001b[31mred\u0007\u202e bidi " + longSentence;
        Map<String, Object> weirdInput = object(
                "type", "object",
                "properties", object("bad\u001bname", object("type", "string")),
                "required", List.of("bad\u001bname"));
        Signatures.Result result = Signatures.of(List.of(function(
                "bad\nserver", "bad-tool", description, weirdInput, null)));

        assertThat(result.text()).doesNotContain("\n\n").doesNotContain("\u001b").doesNotContain("\u0007")
                .doesNotContain("\u202e").doesNotContain("Second sentence");
        assertThat(result.text().lines()).hasSize(1);
        assertThat(result.text()).startsWith("bad_server.bad_tool(**{\"bad\\u001Bname\": str}) -> str - Line one line two tabbed");
        assertThat(result.text()).hasSizeLessThanOrEqualTo(1000);
        assertThat(result.text()).contains("...");
        assertThat(result.text()).doesNotContainPattern("[\\x00-\\x1f\\x7f-\\x9f]");
    }

    @Test
    void signatureKeysEscapeControlBidiAndLineSeparators() {
        String nel = "good" + Character.toString(0x0085) + "name";
        String bidi = "bidi" + Character.toString(0x202E) + "name";
        String lineSep = "out" + Character.toString(0x2028) + "key";
        String paraSep = "out" + Character.toString(0x2029) + "key";
        Tool tool = Tool.builder(
                        "t",
                        input(object(nel, object("type", "string"), bidi, object("type", "string")), bidi))
                .outputSchema(output(object(lineSep, object("type", "string"), paraSep, object("type", "string"))))
                .build();

        String text = line(new Signatures.Function("s", tool));

        assertThat(text)
                .doesNotContain(Character.toString(0x0085))
                .doesNotContain(Character.toString(0x202E))
                .doesNotContain(Character.toString(0x2028))
                .doesNotContain(Character.toString(0x2029))
                .containsIgnoringCase("\\u0085")
                .containsIgnoringCase("\\u202e")
                .containsIgnoringCase("\\u2028")
                .containsIgnoringCase("\\u2029");
        assertThat(text.lines()).hasSize(1);
    }

    @Test
    void emptyInputAndMissingDescription() {
        assertThat(line(function("s", "nothing", null, null, null))).isEqualTo("s.nothing() -> str");
    }
}
