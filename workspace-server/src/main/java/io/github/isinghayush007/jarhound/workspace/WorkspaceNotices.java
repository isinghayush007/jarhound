package io.github.isinghayush007.jarhound.workspace;

import io.github.isinghayush007.jarhound.common.diagnostics.DiagnosticContext;
import io.github.isinghayush007.jarhound.common.diagnostics.DiagnosticLogger;
import io.github.isinghayush007.jarhound.workspace.WorkspaceScanner.ScanResult;
import io.github.isinghayush007.jarhound.workspace.WorkspaceScanner.ServiceInfo;
import io.modelcontextprotocol.modern.McpSchema.Resource;
import io.modelcontextprotocol.modern.McpSchema.SubscriptionFilter;
import io.modelcontextprotocol.modern.server.SubscriptionRestriction;
import io.modelcontextprotocol.modern.server.feature.McpChangeFeed;
import io.modelcontextprotocol.modern.server.feature.McpChangePublisher;
import io.modelcontextprotocol.modern.server.feature.ServerChange;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/**
 * Turns watcher batches into the four MCP notices of the workspace server: resource updates for poms,
 * dependency lists and the services list, resource list changes, tool list changes and prompt list changes.
 * Each resource update is sent in every URI form a read accepts, so a client subscribed by path or name
 * gets its own text back.
 */
final class WorkspaceNotices {

    private static final Logger logger = LoggerFactory.getLogger(WorkspaceNotices.class);

    private final WorkspaceScanner scanner;
    private final WorkspaceSettings settings;
    private final PromptFolder promptFolder;
    private final Path workspace;
    private final McpChangeFeed feed = new McpChangeFeed();
    private final DiagnosticLogger diagnosticsLogger = new DiagnosticLogger();
    private final AtomicInteger openStreams = new AtomicInteger();

    private volatile Snapshot current;

    WorkspaceNotices(WorkspaceScanner scanner, WorkspaceSettings settings, PromptFolder promptFolder, Path configFolder) {
        this.scanner = scanner;
        this.settings = settings;
        this.promptFolder = promptFolder;
        this.workspace = scanner.root();
        WorkspaceWatcher watcher = null;
        try {
            watcher = new WorkspaceWatcher(workspace, configFolder, this::onBatch);
        } catch (IOException e) {
            logger.warn("Could not watch the workspace for changes: {}", e.getMessage());
        }
        try {
            this.current = snapshot();
        } catch (IOException e) {
            logger.warn("Could not read the workspace at startup: {}", e.getMessage());
        }
        if (watcher != null) {
            watcher.start();
        }
    }

    /** Keeps only the resource URIs this server accepts, so every acknowledged URI can get its notices. */
    SubscriptionRestriction restriction() {
        return (ctx, requested, honoured) -> {
            List<String> allowed = allowedUris(honoured.resourceSubscriptionsOrEmpty());
            SubscriptionFilter restricted = allowed.isEmpty()
                    ? honoured.with(SubscriptionFilter.RESOURCE_SUBSCRIPTIONS, null)
                    : honoured.with(SubscriptionFilter.RESOURCE_SUBSCRIPTIONS, allowed);
            return Mono.just(restricted);
        };
    }

    private List<String> allowedUris(List<String> requested) {
        if (requested.isEmpty()) {
            return List.of();
        }
        ScanResult scan;
        try {
            scan = scanner.scan();
        } catch (IOException e) {
            return List.of();
        }
        ScanResult current = scan;
        return requested.stream()
                .distinct()
                .filter(uri -> WorkspaceResourceRepository.accepted(uri, current))
                .toList();
    }

    McpChangePublisher publisher() {
        return () -> Flux.defer(() -> {
            long startedMillis = System.currentTimeMillis();
            openStreams.incrementAndGet();
            log("phase", "stream-start");
            return feed.changes().doFinally(signal -> {
                openStreams.decrementAndGet();
                log(
                        "phase", "stream-end",
                        "signal", signal.name(),
                        "duration-ms", System.currentTimeMillis() - startedMillis);
            });
        });
    }

    private void onBatch(long firstEventMillis) {
        try {
            Snapshot next = snapshot();
            Snapshot previous = current;
            current = next;
            if (previous != null) {
                publish(previous, next, firstEventMillis);
            }
        } catch (IOException e) {
            logger.warn("Could not read the workspace after a file change: {}", e.getMessage());
        } catch (RuntimeException e) {
            logger.warn("Could not process workspace file changes", e);
        }
    }

    // Works out which resources, lists and prompts differ from the last snapshot and broadcasts them. The
    // SDK sends each change only to streams whose filter covers it.
    private void publish(Snapshot previous, Snapshot next, long firstEventMillis) {
        ScanResult oldScan = previous.scan();
        ScanResult newScan = next.scan();
        boolean resourcesListChanged = !next.resources().equals(previous.resources());
        boolean servicesUpdated = !newScan.equals(oldScan);
        boolean promptsChanged = !next.prompts().equals(previous.prompts());
        boolean toolsChanged = next.editsEnabled() != previous.editsEnabled();

        Set<String> changedPoms = changedPoms(previous.pomHashes(), next.pomHashes());
        Set<String> previousServices = oldScan.services().stream()
                .map(ServiceInfo::path)
                .collect(Collectors.toSet());
        Set<String> changedPomServices = new HashSet<>();
        Set<String> changedDependencyServices = new HashSet<>();
        for (ServiceInfo service : newScan.services()) {
            if (!previousServices.contains(service.path())) {
                continue;
            }
            if (changedPoms.contains(pomPath(service.path()))) {
                changedPomServices.add(service.path());
            }
            Set<String> oldClosure = previous.closures().getOrDefault(service.path(), Set.of());
            Set<String> newClosure = next.closures().getOrDefault(service.path(), Set.of());
            if (oldClosure.stream().anyMatch(changedPoms::contains)
                    || newClosure.stream().anyMatch(changedPoms::contains)) {
                changedDependencyServices.add(service.path());
            }
        }

        Set<String> updatedUris = new LinkedHashSet<>();
        if (servicesUpdated) {
            updatedUris.add(WorkspaceResourceRepository.SERVICES_URI);
        }
        for (ServiceInfo service : newScan.services()) {
            WorkspaceResourceRepository.ServiceUris forms =
                    WorkspaceResourceRepository.noticeUris(service, newScan);
            if (changedPomServices.contains(service.path())) {
                updatedUris.addAll(forms.pom());
            }
            if (changedDependencyServices.contains(service.path())) {
                updatedUris.addAll(forms.dependencies());
            }
        }

        if (resourcesListChanged) {
            feed.broadcast(new ServerChange.ResourcesListChanged());
        }
        updatedUris.forEach(uri -> feed.broadcast(new ServerChange.ResourceUpdated(uri)));
        if (toolsChanged) {
            feed.broadcast(new ServerChange.ToolsListChanged());
        }
        if (promptsChanged) {
            feed.broadcast(new ServerChange.PromptsListChanged());
        }
        if (openStreams.get() > 0) {
            long delayMs = Math.max(0, System.currentTimeMillis() - firstEventMillis);
            if (resourcesListChanged) {
                log("phase", "notice", "method", "resources/list_changed", "uris", 0, "delay-ms", delayMs);
            }
            if (!updatedUris.isEmpty()) {
                log("phase", "notice", "method", "resources/updated", "uris", updatedUris.size(), "delay-ms", delayMs);
            }
            if (toolsChanged) {
                log("phase", "notice", "method", "tools/list_changed", "uris", 0, "delay-ms", delayMs);
            }
            if (promptsChanged) {
                log("phase", "notice", "method", "prompts/list_changed", "uris", 0, "delay-ms", delayMs);
            }
        }
    }

    private static Set<String> changedPoms(Map<String, String> before, Map<String, String> after) {
        Set<String> paths = new HashSet<>(before.keySet());
        paths.addAll(after.keySet());
        return paths.stream()
                .filter(path -> !Objects.equals(before.get(path), after.get(path)))
                .collect(Collectors.toSet());
    }

    // Reads the current services, every pom's hash and build relationships, the prompts and the edits switch.
    private Snapshot snapshot() throws IOException {
        promptFolder.refresh();
        ScanResult scan = scanner.scan();
        Map<String, String> hashes = new TreeMap<>();
        Map<String, PomInfo> infos = new HashMap<>();
        collectPoms(workspace, hashes, infos);
        Map<String, List<String>> byCoordinates = new HashMap<>();
        infos.forEach((path, info) -> byCoordinates
                .computeIfAbsent(coordinateKey(info.coordinates()), key -> new ArrayList<>())
                .add(path));
        Map<String, Set<String>> closures = new HashMap<>();
        for (ServiceInfo service : scan.services()) {
            closures.put(service.path(), closure(service.path(), infos, byCoordinates));
        }
        return new Snapshot(
                scan,
                WorkspaceResourceRepository.resources(scan),
                Map.copyOf(hashes),
                Map.copyOf(closures),
                promptFolder.snapshot(),
                settings.editsEnabled());
    }

    // Every pom that can affect a service's dependency list: its own pom, its modules recursively and their
    // parents, and the parents of any of those inside the workspace.
    private static Set<String> closure(
            String servicePath, Map<String, PomInfo> infos, Map<String, List<String>> byCoordinates) {
        Set<String> closure = new HashSet<>();
        Deque<String> queue = new ArrayDeque<>();
        queue.add(pomPath(servicePath));
        while (!queue.isEmpty()) {
            String path = queue.poll();
            if (!closure.add(path)) {
                continue;
            }
            PomInfo info = infos.get(path);
            if (info == null) {
                continue;
            }
            queue.addAll(info.modulePoms());
            if (info.parent() != null) {
                List<String> parents = byCoordinates.get(coordinateKey(info.parent()));
                if (parents != null) {
                    queue.addAll(parents);
                }
            }
        }
        return Set.copyOf(closure);
    }

    // Walks every pom.xml in the workspace, recording its content hash and its coordinates, parent and modules.
    private void collectPoms(Path directory, Map<String, String> hashes, Map<String, PomInfo> infos) {
        if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(directory)) {
            return;
        }
        Path pom = directory.resolve("pom.xml");
        if (Files.isRegularFile(pom, LinkOption.NOFOLLOW_LINKS) && !Files.isSymbolicLink(pom)) {
            String relative = relativePath(pom);
            try {
                hashes.put(relative, sha256(Files.readAllBytes(pom)));
            } catch (IOException e) {
                // The file vanished or cannot be read; the next batch sees its state.
            }
            try {
                PomReader.Structure structure = PomReader.readStructure(pom);
                List<String> modulePoms = structure.modules().stream()
                        .map(module -> modulePom(directory, module))
                        .filter(Objects::nonNull)
                        .distinct()
                        .toList();
                infos.put(relative, new PomInfo(structure.coordinates(), structure.parent(), modulePoms));
            } catch (PomReader.PomException e) {
                // An invalid pom is still hashed and watched, but it has no build relationships.
            }
        }
        try (Stream<Path> children = Files.list(directory)) {
            children.filter(child -> !WorkspaceScanner.ignoredDirectory(nameOf(child)))
                    .filter(child -> Files.isDirectory(child, LinkOption.NOFOLLOW_LINKS)
                            && !Files.isSymbolicLink(child))
                    .forEach(child -> collectPoms(child, hashes, infos));
        } catch (IOException e) {
            // The folder vanished or cannot be read; the next batch sees its state.
        }
    }

    private static String nameOf(Path path) {
        return path.getFileName() == null ? "" : path.getFileName().toString();
    }

    private String modulePom(Path directory, String module) {
        try {
            Path modulePom = directory.resolve(module).normalize().resolve("pom.xml").normalize();
            return modulePom.startsWith(workspace) ? relativePath(modulePom) : null;
        } catch (RuntimeException e) {
            return null;
        }
    }

    private String relativePath(Path path) {
        return workspace.relativize(path).toString().replace(workspace.getFileSystem().getSeparator(), "/");
    }

    private static String pomPath(String servicePath) {
        return ".".equals(servicePath) ? "pom.xml" : servicePath + "/pom.xml";
    }

    private static String coordinateKey(PomReader.Coordinates coordinates) {
        return coordinates.groupId() + ":" + coordinates.artifactId() + ":" + coordinates.version();
    }

    private static String sha256(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is not available", e);
        }
    }

    // Logs one diagnostics line from key/value pairs; a logging failure must never stop the watcher.
    private void log(Object... pairs) {
        try {
            DiagnosticContext diagnostics = new DiagnosticContext();
            for (int i = 0; i < pairs.length; i += 2) {
                diagnostics.add((String) pairs[i], pairs[i + 1]);
            }
            diagnosticsLogger.log(diagnostics);
        } catch (RuntimeException e) {
            logger.warn("Could not log diagnostics", e);
        }
    }

    private record PomInfo(PomReader.Coordinates coordinates, PomReader.Coordinates parent, List<String> modulePoms) {
    }

    private record Snapshot(
            ScanResult scan,
            List<Resource> resources,
            Map<String, String> pomHashes,
            Map<String, Set<String>> closures,
            PromptFolder.Snapshot prompts,
            boolean editsEnabled) {
    }
}
