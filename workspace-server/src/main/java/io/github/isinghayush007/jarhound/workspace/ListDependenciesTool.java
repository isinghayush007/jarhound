package io.github.isinghayush007.jarhound.workspace;

import io.github.isinghayush007.jarhound.common.diagnostics.DiagnosticContext;
import io.github.isinghayush007.jarhound.workspace.WorkspaceScanner.ScanResult;
import io.github.isinghayush007.jarhound.workspace.WorkspaceScanner.ServiceInfo;
import io.modelcontextprotocol.modern.McpSchema.CallToolResult;
import io.modelcontextprotocol.modern.McpSchema.TextContent;
import io.modelcontextprotocol.modern.McpSchema.Tool;
import io.modelcontextprotocol.modern.McpSchema.ToolAnnotations;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Collectors;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

final class ListDependenciesTool {

    static final String TOOL_NAME = "list_dependencies";

    private static final String DEPENDENCY_PLUGIN =
            "org.apache.maven.plugins:maven-dependency-plugin:3.11.0:tree";
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private static final Map<String, Object> INPUT_SCHEMA = Map.of(
            "type", "object",
            "properties", Map.of(
                    "service", Map.of(
                            "type", "string",
                            "description", "A service name or path from list_services.")),
            "required", List.of("service"),
            "additionalProperties", false);

    private static final Map<String, Object> OUTPUT_SCHEMA = Map.of(
            "type", "object",
            "properties", Map.of(
                    "service", Map.of("type", "string"),
                    "path", Map.of("type", "string"),
                    "dependencies", Map.of(
                            "type", "array",
                            "items", Map.of(
                                    "type", "object",
                                    "properties", Map.of(
                                            "package", Map.of("type", "string"),
                                            "version", Map.of("type", "string"),
                                            "scope", Map.of("type", "string"),
                                            "direct", Map.of("type", "boolean"),
                                            "via", Map.of("type", "string")),
                                    "required", List.of("package", "version", "scope", "direct")))),
            "required", List.of("service", "path", "dependencies"));

    private static final String DESCRIPTION =
            "List the resolved Maven dependencies of one service: direct dependencies declared in the "
                    + "service's own pom.xml and the transitive ones they bring in, with version and scope. "
                    + "`service` is a name or path from `list_services`. Direct dependencies have `direct` "
                    + "true and no `via`; transitive ones have `direct` false and `via` set to the direct "
                    + "dependency that brings them in, which is the pom.xml line to change. Runs Maven in "
                    + "the service folder, so it may download files. Each package is listed once.";

    private ListDependenciesTool() {
    }

    static WorkspaceTool create(WorkspaceScanner scanner, MavenCommand maven) {
        Tool definition = Tool.builder(TOOL_NAME, INPUT_SCHEMA)
                .description(DESCRIPTION)
                .outputSchema(OUTPUT_SCHEMA)
                .annotations(ToolAnnotations.builder()
                        .readOnlyHint(true)
                        .destructiveHint(false)
                        .idempotentHint(true)
                        .openWorldHint(true)
                        .build())
                .build();
        return new WorkspaceTool(
                definition, (arguments, diagnostics) -> call(scanner, maven, arguments, diagnostics));
    }

    /** Finds the requested service, asks Maven for its dependency trees and returns the merged list. */
    private static CallToolResult call(
            WorkspaceScanner scanner,
            MavenCommand maven,
            Map<String, Object> arguments,
            DiagnosticContext diagnostics) {
        String requested = String.valueOf(arguments.get("service"));
        ScanResult scan;
        try {
            scan = scanner.scan();
        } catch (IOException e) {
            return error("Could not read the workspace folder: " + e.getMessage());
        }

        List<ServiceInfo> matches = scan.services().stream()
                .filter(service -> service.name().equals(requested) || service.path().equals(requested))
                .toList();
        if (matches.isEmpty()) {
            return error(unknownService(requested, scan.services()));
        }
        if (matches.size() > 1) {
            return error("Service \"" + requested + "\" matches more than one service: "
                    + matches.stream().map(ServiceInfo::path).collect(Collectors.joining(", ")));
        }
        ServiceInfo service = matches.get(0);

        Path outputFile;
        try {
            outputFile = Files.createTempFile("jarhound-dependencies-", ".json");
        } catch (IOException e) {
            return error("Could not create a temporary file: " + e.getMessage());
        }
        try {
            // appendOutput keeps one tree per module in the same file; a single-module project still
            // has one tree. Without it, a multi-module build would silently overwrite earlier trees.
            List<String> command = List.of(
                    "mvn",
                    "--batch-mode",
                    DEPENDENCY_PLUGIN,
                    "-DoutputType=json",
                    "-DappendOutput=true",
                    "-DoutputFile=" + outputFile);
            String failure = MavenInterceptor.wrap(maven, diagnostics).run(command, scanner.directory(service));
            if (failure != null) {
                return error(failure);
            }
            List<JsonNode> trees;
            try {
                trees = readTrees(outputFile);
            } catch (IOException | JacksonException e) {
                return error("Could not read Maven's dependency tree: " + firstLine(e.getMessage()));
            }
            if (trees.isEmpty()) {
                return error("Maven wrote no dependency tree for " + service.path() + ".");
            }
            return result(service, dependencies(trees));
        } finally {
            try {
                Files.deleteIfExists(outputFile);
            } catch (IOException ignored) {
                // A leftover temp file must not replace the tool's response.
            }
        }
    }

    private static String unknownService(String requested, List<ServiceInfo> services) {
        String names = services.stream()
                .map(ServiceInfo::name)
                .distinct()
                .sorted()
                .collect(Collectors.joining(", "));
        return "Unknown service \"" + requested + "\". Known services: " + (names.isEmpty() ? "(none)" : names);
    }

    /** Reads every JSON tree from the file, because Maven appends one tree per module. */
    private static List<JsonNode> readTrees(Path file) throws IOException {
        if (!Files.isRegularFile(file)) {
            return List.of();
        }
        List<JsonNode> trees = new ArrayList<>();
        try (var parser = JSON.createParser(Files.readString(file))) {
            var values = JSON.readValues(parser, JsonNode.class);
            while (values.hasNextValue()) {
                trees.add(values.nextValue());
            }
        }
        return trees;
    }

    /**
     * Merges the dependency trees of all modules into one list with direct dependencies first, then
     * by package. Direct entries win over transitive ones, and a transitive entry names the
     * alphabetically first direct package that brings it in, so the output is stable.
     */
    private static List<Map<String, Object>> dependencies(List<JsonNode> trees) {
        List<JsonNode> directNodes = trees.stream()
                .flatMap(tree -> children(tree).stream())
                .toList();
        Map<String, Dependency> dependencies = new TreeMap<>();
        for (JsonNode node : directNodes) {
            dependencies.putIfAbsent(packageOf(node), Dependency.of(node, true, null));
        }
        directNodes.stream()
                .sorted(Comparator.comparing(ListDependenciesTool::packageOf))
                .forEach(direct -> addTransitive(direct, packageOf(direct), dependencies));
        return dependencies.values().stream()
                .sorted(Comparator.comparing(Dependency::direct)
                        .reversed()
                        .thenComparing(Dependency::pkg))
                .map(Dependency::toMap)
                .toList();
    }

    /** Adds every dependency under a direct one, keeping the first match and skipping other direct nodes. */
    private static void addTransitive(JsonNode direct, String directPackage, Map<String, Dependency> dependencies) {
        for (JsonNode child : children(direct)) {
            String pkg = packageOf(child);
            Dependency existing = dependencies.get(pkg);
            if (existing == null) {
                dependencies.put(pkg, Dependency.of(child, false, directPackage));
                addTransitive(child, directPackage, dependencies);
            } else if (!existing.direct()) {
                addTransitive(child, directPackage, dependencies);
            }
        }
    }

    private static List<JsonNode> children(JsonNode node) {
        JsonNode children = node.get("children");
        return children != null && children.isArray() ? children.values().stream().toList() : List.of();
    }

    private static String packageOf(JsonNode node) {
        return node.path("groupId").asString("") + ":" + node.path("artifactId").asString("");
    }

    private static String scopeOf(JsonNode node) {
        return node.path("scope").asString("");
    }

    private static String firstLine(String message) {
        if (message == null || message.isBlank()) {
            return "Unknown error";
        }
        return message.replaceAll("\\R+", " ").strip();
    }

    private static CallToolResult result(ServiceInfo service, List<Map<String, Object>> dependencies) {
        Map<String, Object> content = new LinkedHashMap<>();
        content.put("service", service.name());
        content.put("path", service.path());
        content.put("dependencies", dependencies);
        return CallToolResult.builder().structuredContent(content).build();
    }

    private static CallToolResult error(String message) {
        return CallToolResult.builder()
                .addContent(TextContent.builder(message).build())
                .isError(true)
                .build();
    }

    private record Dependency(String pkg, String version, String scope, boolean direct, String via) {

        static Dependency of(JsonNode node, boolean direct, String via) {
            return new Dependency(
                    packageOf(node), node.path("version").asString(""), scopeOf(node), direct, via);
        }

        Map<String, Object> toMap() {
            Map<String, Object> map = new LinkedHashMap<>();
            map.put("package", pkg);
            map.put("version", version);
            map.put("scope", scope);
            map.put("direct", direct);
            if (via != null) {
                map.put("via", via);
            }
            return map;
        }
    }
}
