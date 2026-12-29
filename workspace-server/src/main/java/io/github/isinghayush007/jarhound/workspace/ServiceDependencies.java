package io.github.isinghayush007.jarhound.workspace;

import io.github.isinghayush007.jarhound.workspace.MavenCommand.MavenResult;
import io.github.isinghayush007.jarhound.common.diagnostics.DiagnosticContext;
import io.github.isinghayush007.jarhound.workspace.WorkspaceScanner.ServiceInfo;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import tools.jackson.core.JacksonException;

/** Runs Maven for one service and merges its dependency trees into the content that both the tool and resource return. */
final class ServiceDependencies {

    private static final String DEPENDENCY_PLUGIN =
            "org.apache.maven.plugins:maven-dependency-plugin:3.11.0:tree";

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
            List<Map<String, Object>> dependencies;
            try {
                dependencies = DependencyTree.read(outputFile);
            } catch (DependencyTree.NoTrees e) {
                throw new Failed("Maven wrote no dependency tree for " + service.path() + ".");
            } catch (IOException | JacksonException e) {
                throw new Failed("Could not read Maven's dependency tree: " + firstLine(e.getMessage()));
            }
            return content(service, dependencies, mavenResult.warnings());
        } finally {
            try {
                Files.deleteIfExists(outputFile);
            } catch (IOException ignored) {
                // A leftover temp file must not replace the response.
            }
        }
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

    /** Maven could not list the service's dependencies; the message is safe to show to the caller. */
    static final class Failed extends RuntimeException {

        Failed(String message) {
            super(message);
        }
    }
}
