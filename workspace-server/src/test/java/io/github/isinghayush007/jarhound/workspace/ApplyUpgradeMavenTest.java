package io.github.isinghayush007.jarhound.workspace;

import static org.assertj.core.api.Assertions.assertThat;

import io.modelcontextprotocol.modern.McpSchema.CallToolResult;
import io.modelcontextprotocol.modern.client.McpSyncClient;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ApplyUpgradeMavenTest {

    @TempDir
    Path tempDir;

    @Test
    void realMavenResolvesTheNewVersionDirectByPropertyAndTransitive() throws Exception {
        Path workspace = tempDir.resolve("workspace");
        Path samples = Path.of(System.getProperty("user.dir"), "..", "samples").toAbsolutePath().normalize();
        copyDirectory(samples.resolve("payments-service"), workspace.resolve("payments-service"));
        copyDirectory(samples.resolve("orders-service"), workspace.resolve("orders-service"));
        Path propertyService = Files.createDirectories(workspace.resolve("property-service"));
        Files.writeString(propertyService.resolve("pom.xml"), """
                <?xml version="1.0" encoding="UTF-8"?>
                <project xmlns="http://maven.apache.org/POM/4.0.0">
                  <modelVersion>4.0.0</modelVersion>
                  <groupId>com.example.jarhound</groupId>
                  <artifactId>property-service</artifactId>
                  <version>1.0.0</version>
                  <properties>
                    <commons.version>3.2.1</commons.version>
                  </properties>
                  <dependencies>
                    <dependency>
                      <groupId>commons-collections</groupId>
                      <artifactId>commons-collections</artifactId>
                      <version>${commons.version}</version>
                    </dependency>
                  </dependencies>
                </project>
                """);
        Path config = Files.createDirectories(tempDir.resolve("config"));
        Files.writeString(config.resolve("workspace.properties"), "edits=on\n");

        try (var server = McpWorkspaceServer.start(workspace, config)) {
            McpSyncClient client = server.client();

            CallToolResult direct = client.tool("apply_upgrade").arguments(Map.of(
                    "service", "payments-service",
                    "package", "commons-collections:commons-collections",
                    "version", "3.2.2")).call();
            assertThat(structuredContent(direct))
                    .containsEntry("status", "applied")
                    .containsEntry("changedIn", "dependency");
            assertThat(dependencyVersion(client, "payments-service", "commons-collections:commons-collections"))
                    .isEqualTo("3.2.2");

            CallToolResult byProperty = client.tool("apply_upgrade").arguments(Map.of(
                    "service", "property-service",
                    "package", "commons-collections:commons-collections",
                    "version", "3.2.2")).call();
            assertThat(structuredContent(byProperty))
                    .containsEntry("status", "applied")
                    .containsEntry("changedIn", "property");
            assertThat(Files.readString(propertyService.resolve("pom.xml")))
                    .contains("<commons.version>3.2.2</commons.version>");
            assertThat(dependencyVersion(client, "property-service", "commons-collections:commons-collections"))
                    .isEqualTo("3.2.2");

            CallToolResult transitive = client.tool("apply_upgrade").arguments(Map.of(
                    "service", "orders-service",
                    "package", "org.apache.logging.log4j:log4j-api",
                    "version", "2.15.0")).call();
            assertThat(structuredContent(transitive))
                    .containsEntry("status", "applied")
                    .containsEntry("changedIn", "dependencyManagement");
            assertThat(Files.readString(workspace.resolve("orders-service/pom.xml")))
                    .contains("<dependencyManagement>")
                    .contains("<artifactId>log4j-api</artifactId>")
                    .contains("<version>2.15.0</version>");
            List<Map<String, Object>> dependencies = dependencies(client, "orders-service");
            assertThat(dependencies)
                    .anySatisfy(dependency -> {
                        assertThat(dependency)
                                .containsEntry("package", "org.apache.logging.log4j:log4j-api")
                                .containsEntry("version", "2.15.0");
                    });
            assertThat(dependencies)
                    .anySatisfy(dependency -> {
                        assertThat(dependency)
                                .containsEntry("package", "org.apache.logging.log4j:log4j-core")
                                .containsEntry("version", "2.14.1");
                    });
        }
    }

    private static String dependencyVersion(McpSyncClient client, String service, String pkg) {
        return dependencies(client, service).stream()
                .filter(dependency -> pkg.equals(dependency.get("package")))
                .map(dependency -> dependency.get("version").toString())
                .findFirst()
                .orElseThrow();
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> dependencies(McpSyncClient client, String service) {
        CallToolResult result = client.tool("list_dependencies")
                .arguments(Map.of("service", service))
                .call();
        assertThat(result.isError()).isNotEqualTo(Boolean.TRUE);
        return (List<Map<String, Object>>) structuredContent(result).get("dependencies");
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> structuredContent(CallToolResult result) {
        assertThat(result.isError()).as("error: %s", result.content()).isNotEqualTo(Boolean.TRUE);
        return (Map<String, Object>) result.structuredContent();
    }

    private static void copyDirectory(Path source, Path target) throws IOException {
        try (var paths = Files.walk(source)) {
            for (Path path : paths.toList()) {
                Path destination = target.resolve(source.relativize(path).toString());
                if (Files.isDirectory(path)) {
                    Files.createDirectories(destination);
                } else {
                    Files.copy(path, destination);
                }
            }
        }
    }
}
