package io.github.isinghayush007.jarhound.workspace;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/** Finds the Maven services under a folder and reads their coordinates from each top-most pom.xml. */
final class WorkspaceScanner {

    private static final String POM = "pom.xml";

    private final Path root;

    WorkspaceScanner(Path root) {
        this.root = root.toAbsolutePath().normalize();
    }

    /** Finds every service and problem under the workspace root and returns both sorted by path. */
    ScanResult scan() throws IOException {
        if (!Files.isDirectory(root)) {
            throw new IOException("Workspace folder is not available: " + root);
        }
        var services = new ArrayList<ServiceInfo>();
        var problems = new ArrayList<Problem>();
        walk(root, root.relativize(root), services, problems);
        services.sort(Comparator.comparing(ServiceInfo::path));
        problems.sort(Comparator.comparing(Problem::path));
        return new ScanResult(List.copyOf(services), List.copyOf(problems));
    }

    /** Works out the folder of a service found by a previous scan, relative to the workspace root. */
    Path directory(ServiceInfo service) {
        return root.resolve(service.path()).normalize();
    }

    Path root() {
        return root;
    }

    /** Records a pom.xml in this folder as a service or a problem, or else visits its non-hidden child folders. */
    private void walk(Path directory, Path relative, List<ServiceInfo> services, List<Problem> problems) {
        Path pom = directory.resolve(POM);
        String pomPath = displayPath(relative.resolve(POM));
        if (Files.isSymbolicLink(pom)) {
            problems.add(new Problem(pomPath, "pom.xml is a symbolic link"));
            return;
        }
        if (Files.isRegularFile(pom, LinkOption.NOFOLLOW_LINKS)) {
            readPom(relative, pom, services, problems);
            return;
        }

        List<Path> children;
        try (Stream<Path> stream = Files.list(directory)) {
            children = stream.sorted(Comparator.comparing(path -> path.getFileName().toString())).toList();
        } catch (IOException e) {
            problems.add(new Problem(displayPath(relative), "Could not read directory: " + message(e)));
            return;
        }

        for (Path child : children) {
            String name = child.getFileName().toString();
            if (ignoredDirectory(name) || !Files.isDirectory(child, LinkOption.NOFOLLOW_LINKS)) {
                continue;
            }
            walk(child, relative.resolve(name), services, problems);
        }
    }

    /** Hidden folders, Maven's target folders and node_modules are never searched for projects. */
    static boolean ignoredDirectory(String name) {
        return name.startsWith(".") || "target".equals(name) || "node_modules".equals(name);
    }

    /** Reads a pom.xml into a service or a problem, keeping the reader's message as the problem. */
    private void readPom(Path relative, Path pom, List<ServiceInfo> services, List<Problem> problems) {
        String pomPath = displayPath(relative.resolve(POM));
        try {
            PomReader.Coordinates coordinates = PomReader.read(pom);
            services.add(new ServiceInfo(
                    serviceName(relative),
                    displayPath(relative),
                    coordinates.groupId(),
                    coordinates.artifactId(),
                    coordinates.version()));
        } catch (PomReader.PomException e) {
            problems.add(new Problem(pomPath, e.getMessage()));
        }
    }

    private String serviceName(Path relative) {
        return ".".equals(displayPath(relative)) ? rootName() : relative.getFileName().toString();
    }

    private String rootName() {
        Path fileName = root.getFileName();
        return fileName != null && !fileName.toString().isEmpty() ? fileName.toString() : root.toString();
    }

    private static String displayPath(Path relative) {
        if (relative.toString().isEmpty()) {
            return ".";
        }
        return relative.toString().replace(File.separatorChar, '/');
    }

    private static String message(Throwable failure) {
        String message = failure.getMessage();
        if (message == null || message.isBlank()) {
            return failure.getClass().getSimpleName();
        }
        return message.replaceAll("\\R+", " ").trim();
    }

    record ServiceInfo(String name, String path, String groupId, String artifactId, String version) {
    }

    record Problem(String path, String message) {
    }

    record ScanResult(List<ServiceInfo> services, List<Problem> problems) {

        /** Returns the single service with this name or path, or throws UnknownService saying what is known. */
        ServiceInfo resolve(String requested) {
            List<ServiceInfo> matches = services.stream()
                    .filter(service -> service.name().equals(requested) || service.path().equals(requested))
                    .toList();
            if (matches.isEmpty()) {
                String names = services.stream()
                        .map(ServiceInfo::name)
                        .distinct()
                        .sorted()
                        .collect(Collectors.joining(", "));
                throw new UnknownService("Unknown service \"" + requested + "\". Known services: "
                        + (names.isEmpty() ? "(none)" : names));
            }
            if (matches.size() > 1) {
                throw new UnknownService("Service \"" + requested + "\" matches more than one service: "
                        + matches.stream().map(ServiceInfo::path).collect(Collectors.joining(", ")));
            }
            return matches.get(0);
        }

        /** The requested service does not exist, or its name matches more than one service. */
        static final class UnknownService extends RuntimeException {

            UnknownService(String message) {
                super(message);
            }
        }
    }
}
