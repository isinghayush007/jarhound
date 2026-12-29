package io.github.isinghayush007.jarhound.workspace;

import io.github.isinghayush007.jarhound.common.diagnostics.DiagnosticContext;
import io.github.isinghayush007.jarhound.workspace.WorkspaceScanner.ServiceInfo;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Runs Maven for one service and merges its dependency trees into the content that both the tool and resource return. */
final class ServiceDependencies {

    private static final String DEPENDENCY_PLUGIN =
            "org.apache.maven.plugins:maven-dependency-plugin:3.11.0:tree";
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final WorkspaceScanner scanner;
    private final MavenCommand maven;

    ServiceDependencies(WorkspaceScanner scanner, MavenCommand maven) {
        this.scanner = scanner;
        this.maven = maven;
    }

    /** Returns service, path, dependencies and warnings for one service, or throws {@link Failed} with a short message. */
    Map<String, Object> list(ServiceInfo service, DiagnosticContext diagnostics) {
        Path outputFile;
        try {
            outputFile = Files.createTempFile("jarhound-dependencies-", ".json");
        } catch (IOException e) {
            throw new Failed("Could not create a temporary file: " + e.getMessage());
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
            MavenResult mavenResult =
                    MavenInterceptor.wrap(maven, diagnostics).run(command, scanner.directory(service));
            if (mavenResult.failed()) {
                throw new Failed(mavenResult.error());
            }
            List<JsonNode> trees;
            try {
                trees = readTrees(outputFile);
            } catch (IOException | JacksonException e) {
                throw new Failed("Could not read Maven's dependency tree: " + firstLine(e.getMessage()));
            }
            if (trees.isEmpty()) {
                throw new Failed("Maven wrote no dependency tree for " + service.path() + ".");
            }
            return content(service, dependencies(trees), mavenResult.warnings());
        } finally {
            try {
                Files.deleteIfExists(outputFile);
            } catch (IOException ignored) {
                // A leftover temp file must not replace the response.
            }
        }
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
     * by package and version. Each package and version pair appears once; a direct entry wins over a
     * transitive one, and a transitive entry names the alphabetically first direct package that
     * brings it in, so the output is stable.
     */
    private static List<Map<String, Object>> dependencies(List<JsonNode> trees) {
        List<JsonNode> directNodes = trees.stream()
                .flatMap(tree -> children(tree).stream())
                .toList();
        Map<Key, Dependency> dependencies = new TreeMap<>(
                Comparator.comparing(Key::pkg).thenComparing(Key::version));
        for (JsonNode node : directNodes) {
            dependencies.putIfAbsent(keyOf(node), Dependency.of(node, true, null));
        }
        directNodes.stream()
                .sorted(Comparator.comparing(ServiceDependencies::packageOf)
                        .thenComparing(ServiceDependencies::versionOf))
                .forEach(direct -> addTransitive(direct, packageOf(direct), dependencies));
        return dependencies.values().stream()
                .sorted(Comparator.comparing(Dependency::direct)
                        .reversed()
                        .thenComparing(Dependency::pkg)
                        .thenComparing(Dependency::version))
                .map(Dependency::toMap)
                .toList();
    }

    /** Adds every dependency under a direct one, keeping the first match and skipping other direct nodes. */
    private static void addTransitive(JsonNode direct, String directPackage, Map<Key, Dependency> dependencies) {
        for (JsonNode child : children(direct)) {
            Key key = keyOf(child);
            Dependency existing = dependencies.get(key);
            if (existing == null) {
                dependencies.put(key, Dependency.of(child, false, directPackage));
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

    private static Key keyOf(JsonNode node) {
        return new Key(packageOf(node), versionOf(node));
    }

    private static String packageOf(JsonNode node) {
        return node.path("groupId").asString("") + ":" + node.path("artifactId").asString("");
    }

    private static String versionOf(JsonNode node) {
        return node.path("version").asString("");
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

    private static Map<String, Object> content(
            ServiceInfo service, List<Map<String, Object>> dependencies, List<String> warnings) {
        Map<String, Object> content = new LinkedHashMap<>();
        content.put("service", service.name());
        content.put("path", service.path());
        content.put("dependencies", dependencies);
        content.put("warnings", warnings);
        return content;
    }

    private record Key(String pkg, String version) {
    }

    private record Dependency(String pkg, String version, String scope, boolean direct, String via) {

        static Dependency of(JsonNode node, boolean direct, String via) {
            return new Dependency(packageOf(node), versionOf(node), scopeOf(node), direct, via);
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

    /** Maven could not list the service's dependencies; the message is safe to show to the caller. */
    static final class Failed extends RuntimeException {

        Failed(String message) {
            super(message);
        }
    }
}
