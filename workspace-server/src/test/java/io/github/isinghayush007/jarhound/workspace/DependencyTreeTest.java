package io.github.isinghayush007.jarhound.workspace;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class DependencyTreeTest {

    @TempDir
    Path tempDir;

    @Test
    void mergesDirectAndTransitiveDependenciesAcrossModules() throws Exception {
        Path file = writeTrees(
                """
                {"groupId":"com.example","artifactId":"multi","version":"1.0.0","children":[
                  {"groupId":"org.apache.logging.log4j","artifactId":"log4j-core","version":"2.14.1",
                   "scope":"compile","children":[
                     {"groupId":"org.apache.logging.log4j","artifactId":"log4j-api","version":"2.14.1",
                      "scope":"compile"}]}]}
                """,
                """
                {"groupId":"com.example","artifactId":"multi","version":"1.0.0","children":[
                  {"groupId":"commons-collections","artifactId":"commons-collections","version":"3.2.1",
                   "scope":"compile"}]}
                """);

        assertThat(DependencyTree.read(file))
                .containsExactly(
                        dependency("commons-collections:commons-collections", "3.2.1", "compile", true),
                        dependency("org.apache.logging.log4j:log4j-core", "2.14.1", "compile", true),
                        dependencyWithVia(
                                "org.apache.logging.log4j:log4j-api",
                                "2.14.1",
                                "compile",
                                "org.apache.logging.log4j:log4j-core"));
    }

    @Test
    void reportsAPackageVersionOnceWithTheFirstDirectDependencyThatBringsItIn() throws Exception {
        Path file = writeTrees(
                """
                {"groupId":"com.example","artifactId":"shared","version":"1.0.0","children":[
                  {"groupId":"org.apache.logging.log4j","artifactId":"log4j-core","version":"2.14.1",
                   "scope":"compile"},
                  {"groupId":"org.apache.logging.log4j","artifactId":"log4j-slf4j-impl","version":"2.14.1",
                   "scope":"compile","children":[
                     {"groupId":"org.apache.logging.log4j","artifactId":"log4j-api","version":"2.14.1",
                      "scope":"compile"},
                     {"groupId":"org.slf4j","artifactId":"slf4j-api","version":"1.7.25","scope":"compile"}]}]}
                """);

        assertThat(DependencyTree.read(file))
                .containsExactly(
                        dependency("org.apache.logging.log4j:log4j-core", "2.14.1", "compile", true),
                        dependency("org.apache.logging.log4j:log4j-slf4j-impl", "2.14.1", "compile", true),
                        dependencyWithVia(
                                "org.apache.logging.log4j:log4j-api",
                                "2.14.1",
                                "compile",
                                "org.apache.logging.log4j:log4j-slf4j-impl"),
                        dependencyWithVia(
                                "org.slf4j:slf4j-api",
                                "1.7.25",
                                "compile",
                                "org.apache.logging.log4j:log4j-slf4j-impl"));
    }

    @Test
    void namesTheAlphabeticallyFirstDirectDependencyThatBringsInASharedTransitive() throws Exception {
        Path file = writeTrees(
                """
                {"groupId":"com.example","artifactId":"shared","version":"1.0.0","children":[
                  {"groupId":"z.example","artifactId":"zeta","version":"1.0.0","scope":"compile","children":[
                    {"groupId":"x.example","artifactId":"shared","version":"1.0.0","scope":"compile"}]},
                  {"groupId":"a.example","artifactId":"alpha","version":"1.0.0","scope":"compile","children":[
                    {"groupId":"x.example","artifactId":"shared","version":"1.0.0","scope":"compile"}]}]}
                """);

        assertThat(DependencyTree.read(file))
                .containsExactly(
                        dependency("a.example:alpha", "1.0.0", "compile", true),
                        dependency("z.example:zeta", "1.0.0", "compile", true),
                        dependencyWithVia("x.example:shared", "1.0.0", "compile", "a.example:alpha"));
    }

    @Test
    void keepsEveryVersionOfAPackageDeclaredInDifferentModules() throws Exception {
        Path file = writeTrees(
                """
                {"groupId":"com.example","artifactId":"twoversions","version":"1.0.0","children":[
                  {"groupId":"org.apache.logging.log4j","artifactId":"log4j-core","version":"2.17.1",
                   "scope":"compile","children":[
                     {"groupId":"org.apache.logging.log4j","artifactId":"log4j-api","version":"2.17.1",
                      "scope":"compile"}]}]}
                """,
                """
                {"groupId":"com.example","artifactId":"twoversions","version":"1.0.0","children":[
                  {"groupId":"org.apache.logging.log4j","artifactId":"log4j-core","version":"2.14.1",
                   "scope":"compile","children":[
                     {"groupId":"org.apache.logging.log4j","artifactId":"log4j-api","version":"2.14.1",
                      "scope":"compile"}]}]}
                """);

        assertThat(DependencyTree.read(file))
                .containsExactly(
                        dependency("org.apache.logging.log4j:log4j-core", "2.14.1", "compile", true),
                        dependency("org.apache.logging.log4j:log4j-core", "2.17.1", "compile", true),
                        dependencyWithVia(
                                "org.apache.logging.log4j:log4j-api",
                                "2.14.1",
                                "compile",
                                "org.apache.logging.log4j:log4j-core"),
                        dependencyWithVia(
                                "org.apache.logging.log4j:log4j-api",
                                "2.17.1",
                                "compile",
                                "org.apache.logging.log4j:log4j-core"));
    }

    @Test
    void keepsADirectAndATransitiveVersionOfTheSamePackageAcrossModules() throws Exception {
        Path file = writeTrees(
                """
                {"groupId":"com.example","artifactId":"hidden","version":"1.0.0","children":[
                  {"groupId":"org.apache.logging.log4j","artifactId":"log4j-api","version":"2.17.1",
                   "scope":"compile"}]}
                """,
                """
                {"groupId":"com.example","artifactId":"hidden","version":"1.0.0","children":[
                  {"groupId":"org.apache.logging.log4j","artifactId":"log4j-core","version":"2.14.1",
                   "scope":"compile","children":[
                     {"groupId":"org.apache.logging.log4j","artifactId":"log4j-api","version":"2.14.1",
                      "scope":"compile"}]}]}
                """);

        assertThat(DependencyTree.read(file))
                .containsExactly(
                        dependency("org.apache.logging.log4j:log4j-api", "2.17.1", "compile", true),
                        dependency("org.apache.logging.log4j:log4j-core", "2.14.1", "compile", true),
                        dependencyWithVia(
                                "org.apache.logging.log4j:log4j-api",
                                "2.14.1",
                                "compile",
                                "org.apache.logging.log4j:log4j-core"));
    }

    @Test
    void reportsNoTreesWhenTheFileIsMissingOrEmpty() throws Exception {
        assertThatThrownBy(() -> DependencyTree.read(tempDir.resolve("missing.json")))
                .isInstanceOf(DependencyTree.NoTrees.class);
        Path empty = tempDir.resolve("empty.json");
        Files.writeString(empty, "");
        assertThatThrownBy(() -> DependencyTree.read(empty)).isInstanceOf(DependencyTree.NoTrees.class);
    }

    private Path writeTrees(String... trees) throws IOException {
        Path file = tempDir.resolve("dependencies.json");
        Files.writeString(file, String.join("\n", trees));
        return file;
    }

    private static Map<String, Object> dependency(String pkg, String version, String scope, boolean direct) {
        return Map.of("package", pkg, "version", version, "scope", scope, "direct", direct);
    }

    private static Map<String, Object> dependencyWithVia(
            String pkg, String version, String scope, String via) {
        return Map.of("package", pkg, "version", version, "scope", scope, "direct", false, "via", via);
    }
}
