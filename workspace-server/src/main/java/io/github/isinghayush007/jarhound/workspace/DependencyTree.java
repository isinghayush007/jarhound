package io.github.isinghayush007.jarhound.workspace;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Reads the dependency trees Maven wrote and merges them into one list. */
final class DependencyTree {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private DependencyTree() {
    }

    /** Reads every JSON tree from the file and returns the merged dependency list, or throws NoTrees when there are none. */
    static List<Map<String, Object>> read(Path file) throws IOException {
        List<JsonNode> trees = readTrees(file);
        if (trees.isEmpty()) {
            throw new NoTrees();
        }
        return dependencies(trees);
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
                .sorted(Comparator.comparing(DependencyTree::packageOf)
                        .thenComparing(DependencyTree::versionOf))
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

    /** Maven wrote no dependency tree to the file. */
    static final class NoTrees extends RuntimeException {
    }
}
