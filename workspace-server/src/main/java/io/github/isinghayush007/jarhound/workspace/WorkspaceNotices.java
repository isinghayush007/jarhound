package io.github.isinghayush007.jarhound.workspace;

import io.github.isinghayush007.jarhound.common.diagnostics.DiagnosticContext;
import io.github.isinghayush007.jarhound.common.diagnostics.DiagnosticLogger;
import io.github.isinghayush007.jarhound.workspace.WorkspaceResourceRepository.Kind;
import io.github.isinghayush007.jarhound.workspace.WorkspaceResourceRepository.Parsed;
import io.github.isinghayush007.jarhound.workspace.WorkspaceScanner.ScanResult;
import io.github.isinghayush007.jarhound.workspace.WorkspaceScanner.ServiceInfo;
import io.modelcontextprotocol.modern.McpException;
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
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.SignalType;

/**
 * Turns watcher batches into the four MCP notices of the workspace server: resource updates for poms,
 * dependency lists and the services list, resource list changes, tool list changes and prompt list changes.
 * It also keeps the subscriptions each listen stream asked for so alias URIs get the same notices.
 */
final class WorkspaceNotices {

    private static final Logger logger = LoggerFactory.getLogger(WorkspaceNotices.class);

    private final WorkspaceScanner scanner;
    private final WorkspaceSettings settings;
    private final PromptFolder promptFolder;
    private final Path workspace;
    private final Path configFolder;
    private final McpChangeFeed feed = new McpChangeFeed();
    private final DiagnosticLogger diagnosticsLogger = new DiagnosticLogger();

    // The SDK calls the restriction and the change publisher separately and gives the publisher no request
    // data. Over stdio every request shares one transport context, so a thread-local passes the filter between
    // the two calls, which run one after the other on the same thread.
    private final ThreadLocal<Pending> pendingStream = new ThreadLocal<>();
    private final Map<String, Integer> activeUris = new ConcurrentHashMap<>();
    private final AtomicInteger resourcesListWatchers = new AtomicInteger();
    private final AtomicInteger toolsListWatchers = new AtomicInteger();
    private final AtomicInteger promptsListWatchers = new AtomicInteger();

    private volatile Snapshot current;

    WorkspaceNotices(WorkspaceScanner scanner, WorkspaceSettings settings, PromptFolder promptFolder, Path configFolder) {
        this.scanner = scanner;
        this.settings = settings;
        this.promptFolder = promptFolder;
        this.workspace = scanner.root();
        this.configFolder = configFolder;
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

    SubscriptionRestriction restriction() {
        return (ctx, requested, honoured) -> {
            List<String> allowed = allowedUris(honoured.resourceSubscriptionsOrEmpty());
            pendingStream.set(new Pending(
                    allowed,
                    honoured.wantsResourcesListChanged(),
                    honoured.wantsToolsListChanged(),
                    honoured.wantsPromptsListChanged()));
            SubscriptionFilter restricted = allowed.isEmpty()
                    ? honoured.with(SubscriptionFilter.RESOURCE_SUBSCRIPTIONS, null)
                    : honoured.with(SubscriptionFilter.RESOURCE_SUBSCRIPTIONS, allowed);
            return Mono.just(restricted);
        };
    }

    /** Keeps the resource subscriptions this server accepts, listed or accepted by a read, as exact strings. */
    private List<String> allowedUris(List<String> requested) {
        if (requested.isEmpty()) {
            return List.of();
        }
        ScanResult scan = null;
        try {
            scan = scanner.scan();
        } catch (IOException e) {
            // Accept the syntactically valid URIs; reads will report the workspace problem.
        }
        ScanResult currentScan = scan;
        return requested.stream().distinct().filter(uri -> accepted(uri, currentScan)).toList();
    }

    private static boolean accepted(String uri, ScanResult scan) {
        if (WorkspaceResourceRepository.SERVICES_URI.equals(uri)) {
            return true;
        }
        try {
            Parsed parsed = WorkspaceResourceRepository.parse(uri);
            if (scan != null) {
                scan.resolve(parsed.service());
            }
            return true;
        } catch (McpException | ScanResult.UnknownService e) {
            return false;
        }
    }

    McpChangePublisher publisher() {
        return () -> Flux.defer(() -> {
            Pending pending = pendingStream.get();
            pendingStream.remove();
            if (pending == null) {
                pending = Pending.EMPTY;
            }
            StreamInfo stream = new StreamInfo(
                    pending.uris(),
                    pending.resourcesList(),
                    pending.toolsList(),
                    pending.promptsList(),
                    System.currentTimeMillis());
            openStream(stream);
            return feed.changes().doFinally(signal -> closeStream(stream, signal));
        });
    }

    private void openStream(StreamInfo stream) {
        adjustWatchers(stream, 1);
        logStream("stream-start", stream, null);
    }

    private void closeStream(StreamInfo stream, SignalType signal) {
        adjustWatchers(stream, -1);
        logStream("stream-end", stream, signal);
    }

    private void adjustWatchers(StreamInfo stream, int delta) {
        for (String uri : stream.uris()) {
            if (delta > 0) {
                activeUris.merge(uri, 1, Integer::sum);
            } else {
                activeUris.computeIfPresent(uri, (key, count) -> count <= 1 ? null : count - 1);
            }
        }
        if (stream.resourcesList()) {
            resourcesListWatchers.addAndGet(delta);
        }
        if (stream.toolsList()) {
            toolsListWatchers.addAndGet(delta);
        }
        if (stream.promptsList()) {
            promptsListWatchers.addAndGet(delta);
        }
    }

    private void logStream(String phase, StreamInfo stream, SignalType signal) {
        if (signal == null) {
            log("phase", phase, "uris", stream.uris().size());
        } else {
            log(
                    "phase", phase,
                    "uris", stream.uris().size(),
                    "signal", signal.name(),
                    "duration-ms", System.currentTimeMillis() - stream.startedMillis());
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

    private void onBatch(WorkspaceWatcher.Batch batch) {
        try {
            Snapshot next = snapshot();
            Snapshot previous = current;
            current = next;
            if (previous != null) {
                publish(previous, next, batch);
            }
        } catch (IOException e) {
            logger.warn("Could not read the workspace after a file change: {}", e.getMessage());
        } catch (RuntimeException e) {
            logger.warn("Could not process workspace file changes", e);
        }
    }

    // Works out which resources, lists and prompts differ from the last snapshot and sends only the notices
    // that at least one open stream asked for.
    private void publish(Snapshot previous, Snapshot next, WorkspaceWatcher.Batch batch) {
        ScanResult oldScan = previous.scan();
        ScanResult newScan = next.scan();
        boolean resourcesListChanged = !next.resources().equals(previous.resources());
        boolean servicesUpdated = !newScan.equals(oldScan);
        boolean promptsChanged = !next.prompts().equals(previous.prompts());
        boolean toolsChanged = next.editsEnabled() != previous.editsEnabled();

        Set<String> changedPoms = new HashSet<>();
        Set<String> pomPaths = new HashSet<>(previous.pomHashes().keySet());
        pomPaths.addAll(next.pomHashes().keySet());
        for (String path : pomPaths) {
            if (!Objects.equals(previous.pomHashes().get(path), next.pomHashes().get(path))) {
                changedPoms.add(path);
            }
        }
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

        long changeMillis = changeMillis(next, changedPoms, toolsChanged, promptsChanged, batch);
        long delayMs = Math.max(0, System.currentTimeMillis() - changeMillis);

        Set<String> updatedUris = new LinkedHashSet<>();
        if (servicesUpdated && activeUris.containsKey(WorkspaceResourceRepository.SERVICES_URI)) {
            updatedUris.add(WorkspaceResourceRepository.SERVICES_URI);
        }
        for (String uri : activeUris.keySet()) {
            if (WorkspaceResourceRepository.SERVICES_URI.equals(uri)) {
                continue;
            }
            Parsed parsed;
            try {
                parsed = WorkspaceResourceRepository.parse(uri);
            } catch (McpException e) {
                continue;
            }
            ServiceInfo service;
            try {
                service = newScan.resolve(parsed.service());
            } catch (ScanResult.UnknownService e) {
                continue;
            }
            if (parsed.kind() == Kind.POM && changedPomServices.contains(service.path())) {
                updatedUris.add(uri);
            } else if (parsed.kind() == Kind.DEPENDENCIES && changedDependencyServices.contains(service.path())) {
                updatedUris.add(uri);
            }
        }

        if (resourcesListChanged && resourcesListWatchers.get() > 0) {
            notify("resources/list_changed", new ServerChange.ResourcesListChanged(), 0, delayMs);
        }
        if (!updatedUris.isEmpty()) {
            updatedUris.forEach(uri -> feed.broadcast(new ServerChange.ResourceUpdated(uri)));
            log("phase", "notice", "method", "resources/updated", "uris", updatedUris.size(), "delay-ms", delayMs);
        }
        if (toolsChanged && toolsListWatchers.get() > 0) {
            notify("tools/list_changed", new ServerChange.ToolsListChanged(), 0, delayMs);
        }
        if (promptsChanged && promptsListWatchers.get() > 0) {
            notify("prompts/list_changed", new ServerChange.PromptsListChanged(), 0, delayMs);
        }
    }

    // The earliest modification time of the files that changed, or the watch event time when none can be read.
    private long changeMillis(
            Snapshot next,
            Set<String> changedPoms,
            boolean toolsChanged,
            boolean promptsChanged,
            WorkspaceWatcher.Batch batch) {
        long earliest = Long.MAX_VALUE;
        for (String path : changedPoms) {
            Long modified = next.pomModifiedMillis().get(path);
            if (modified != null) {
                earliest = Math.min(earliest, modified);
            }
        }
        if (toolsChanged && configFolder != null) {
            Path file = configFolder.resolve(WorkspaceSettings.FILE_NAME);
            try {
                if (Files.isRegularFile(file)) {
                    earliest = Math.min(earliest, Files.getLastModifiedTime(file).toMillis());
                }
            } catch (IOException e) {
                // Fall back to the watch event time.
            }
        }
        if (promptsChanged) {
            long modified = promptFolder.lastTemplateChangeMillis();
            if (modified >= 0) {
                earliest = Math.min(earliest, modified);
            }
        }
        return earliest == Long.MAX_VALUE ? batch.firstEventMillis() : earliest;
    }

    private void notify(String method, ServerChange change, int uris, long delayMs) {
        feed.broadcast(change);
        log("phase", "notice", "method", method, "uris", uris, "delay-ms", delayMs);
    }

    // Reads the current services, every pom's hash and build relationships, the prompts and the edits switch.
    private Snapshot snapshot() throws IOException {
        promptFolder.refresh();
        ScanResult scan = scanner.scan();
        Map<String, String> hashes = new TreeMap<>();
        Map<String, Long> modified = new HashMap<>();
        Map<String, PomInfo> infos = new HashMap<>();
        collectPoms(workspace, hashes, modified, infos);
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
                Map.copyOf(modified),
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

    // Walks every pom.xml in the workspace, recording its hash, modification time and build relationships.
    private void collectPoms(
            Path directory, Map<String, String> hashes, Map<String, Long> modified, Map<String, PomInfo> infos) {
        if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(directory)) {
            return;
        }
        Path pom = directory.resolve("pom.xml");
        if (Files.isRegularFile(pom, LinkOption.NOFOLLOW_LINKS) && !Files.isSymbolicLink(pom)) {
            String relative = relativePath(pom);
            try {
                hashes.put(relative, sha256(Files.readAllBytes(pom)));
                modified.put(relative, Files.getLastModifiedTime(pom).toMillis());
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
                infos.put(
                        relative,
                        new PomInfo(structure.coordinates(), structure.parent(), modulePoms));
            } catch (PomReader.PomException e) {
                // An invalid pom is still hashed and watched, but it has no build relationships.
            }
        }
        try (Stream<Path> children = Files.list(directory)) {
            children.filter(child -> !WorkspaceScanner.ignoredDirectory(nameOf(child)))
                    .filter(child -> Files.isDirectory(child, LinkOption.NOFOLLOW_LINKS)
                            && !Files.isSymbolicLink(child))
                    .forEach(child -> collectPoms(child, hashes, modified, infos));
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

    private record Pending(List<String> uris, boolean resourcesList, boolean toolsList, boolean promptsList) {

        private static final Pending EMPTY = new Pending(List.of(), false, false, false);
    }

    private record StreamInfo(
            List<String> uris,
            boolean resourcesList,
            boolean toolsList,
            boolean promptsList,
            long startedMillis) {
    }

    private record PomInfo(PomReader.Coordinates coordinates, PomReader.Coordinates parent, List<String> modulePoms) {
    }

    private record Snapshot(
            ScanResult scan,
            List<Resource> resources,
            Map<String, String> pomHashes,
            Map<String, Long> pomModifiedMillis,
            Map<String, Set<String>> closures,
            PromptFolder.Snapshot prompts,
            boolean editsEnabled) {
    }
}
