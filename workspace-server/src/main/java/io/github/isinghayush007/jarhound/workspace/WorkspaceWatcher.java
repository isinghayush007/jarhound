package io.github.isinghayush007.jarhound.workspace;

import java.io.IOException;
import java.nio.file.ClosedWatchServiceException;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardWatchEventKinds;
import java.nio.file.WatchEvent;
import java.nio.file.WatchKey;
import java.nio.file.WatchService;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.stream.Stream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Watches the folders that matter in the workspace (folders with a pom.xml and their parents) and the
 * config folder with its prompts folder. Bursts of events are reported as one batch after 200 ms without
 * another event, and at most 1000 ms after the first one. It knows about files only, not about MCP.
 *
 * <p>On macOS the JDK's WatchService polls every 2 seconds; the public API has no way to shorten that,
 * so a notice can arrive up to about 2 seconds after a file changes.
 */
final class WorkspaceWatcher implements AutoCloseable {

    static final long QUIET_MS = 200;
    static final long MAX_BURST_MS = 1000;
    private static final Logger logger = LoggerFactory.getLogger(WorkspaceWatcher.class);
    private static final WatchEvent.Kind<?>[] KINDS = {
        StandardWatchEventKinds.ENTRY_CREATE,
        StandardWatchEventKinds.ENTRY_MODIFY,
        StandardWatchEventKinds.ENTRY_DELETE
    };

    private final Path workspace;
    private final Path configFolder;
    private final Consumer<Batch> listener;
    private final WatchService watchService;
    private final Map<Path, WatchKey> keys = new HashMap<>();
    private final Thread thread;
    private volatile boolean closed;

    WorkspaceWatcher(Path workspace, Path configFolder, Consumer<Batch> listener) throws IOException {
        this.workspace = workspace.toAbsolutePath().normalize();
        this.configFolder = configFolder == null ? null : configFolder.toAbsolutePath().normalize();
        this.listener = listener;
        this.watchService = FileSystems.getDefault().newWatchService();
        refreshRegistrations();
        this.thread = Thread.ofVirtual().name("workspace-watcher").unstarted(this::run);
    }

    void start() {
        thread.start();
    }

    /** Registers the folders that matter now and any directory created since the last call. */
    private void refreshRegistrations() {
        register(workspace);
        if (configFolder != null) {
            if (Files.isDirectory(configFolder, LinkOption.NOFOLLOW_LINKS)) {
                register(configFolder);
            } else {
                // Watch the parent so a config folder created later is noticed and registered.
                Path parent = configFolder.getParent();
                if (parent != null && parent.getParent() != null) {
                    register(parent);
                }
            }
            register(configFolder.resolve(PromptFolder.DIRECTORY));
        }
        Set<Path> pomDirs = new HashSet<>();
        collectPomDirs(workspace, pomDirs);
        pomDirs.forEach(this::register);
    }

    // Walks the workspace without following symbolic links, collecting every folder with a pom.xml and its
    // parents up to the workspace root, skipping hidden folders, target and node_modules.
    private void collectPomDirs(Path directory, Set<Path> result) {
        if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(directory)) {
            return;
        }
        Path pom = directory.resolve("pom.xml");
        if (Files.isRegularFile(pom, LinkOption.NOFOLLOW_LINKS) && !Files.isSymbolicLink(pom)) {
            Path current = directory;
            while (current != null && current.startsWith(workspace)) {
                result.add(current);
                if (current.equals(workspace)) {
                    break;
                }
                current = current.getParent();
            }
        }
        List<Path> children;
        try (Stream<Path> stream = Files.list(directory)) {
            children = stream.toList();
        } catch (IOException e) {
            return;
        }
        for (Path child : children) {
            String name = child.getFileName() == null ? "" : child.getFileName().toString();
            if (WorkspaceScanner.ignoredDirectory(name)) {
                continue;
            }
            if (Files.isDirectory(child, LinkOption.NOFOLLOW_LINKS) && !Files.isSymbolicLink(child)) {
                collectPomDirs(child, result);
            }
        }
    }

    private void register(Path directory) {
        Path normalized = directory == null ? null : directory.toAbsolutePath().normalize();
        if (normalized == null || keys.containsKey(normalized)) {
            return;
        }
        if (!normalized.equals(workspace) && normalized.getFileName() != null
                && WorkspaceScanner.ignoredDirectory(normalized.getFileName().toString())) {
            return;
        }
        boolean inWorkspace = normalized.startsWith(workspace);
        boolean inConfig = configFolder != null
                && (normalized.startsWith(configFolder) || normalized.equals(configFolder.getParent()));
        if (!inWorkspace && !inConfig) {
            return;
        }
        if (!Files.isDirectory(normalized, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(normalized)) {
            return;
        }
        try {
            keys.put(normalized, normalized.register(watchService, KINDS));
        } catch (IOException e) {
            // The folder vanished between the check and registering it.
        }
    }

    private void run() {
        try {
            MutableBatch pending = null;
            while (!closed) {
                WatchKey key;
                if (pending == null) {
                    key = watchService.take();
                    long now = System.currentTimeMillis();
                    pending = new MutableBatch(now);
                } else {
                    long now = System.currentTimeMillis();
                    long wait = Math.min(
                            QUIET_MS - (now - pending.lastEventMillis),
                            MAX_BURST_MS - (now - pending.firstEventMillis));
                    if (wait <= 0) {
                        flush(pending.toBatch());
                        pending = null;
                        continue;
                    }
                    key = watchService.poll(wait, TimeUnit.MILLISECONDS);
                    if (key == null) {
                        flush(pending.toBatch());
                        pending = null;
                        continue;
                    }
                    pending.lastEventMillis = System.currentTimeMillis();
                }
                processKey(key, pending);
                WatchKey next;
                while ((next = watchService.poll()) != null) {
                    pending.lastEventMillis = System.currentTimeMillis();
                    processKey(next, pending);
                }
            }
        } catch (ClosedWatchServiceException e) {
            // The watcher is closing.
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void processKey(WatchKey key, MutableBatch pending) {
        Path directory = (Path) key.watchable();
        for (WatchEvent<?> event : key.pollEvents()) {
            if (event.kind() == StandardWatchEventKinds.OVERFLOW) {
                pending.overflow = true;
                continue;
            }
            if (!(event.context() instanceof Path name)) {
                continue;
            }
            Path path = directory.resolve(name);
            if (event.kind() == StandardWatchEventKinds.ENTRY_CREATE
                    && !Files.isSymbolicLink(path)
                    && Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) {
                register(path);
            }
        }
        if (!key.reset()) {
            keys.entrySet().removeIf(entry -> entry.getValue() == key);
        }
    }

    private void flush(Batch batch) {
        try {
            refreshRegistrations();
            listener.accept(batch);
        } catch (RuntimeException e) {
            logger.warn("Could not process workspace file changes", e);
        }
    }

    @Override
    public void close() {
        closed = true;
        try {
            watchService.close();
        } catch (IOException ignored) {
            // Already closed.
        }
        thread.interrupt();
    }

    record Batch(boolean overflow, long firstEventMillis, long lastEventMillis) {
    }

    private static final class MutableBatch {

        private final long firstEventMillis;
        private long lastEventMillis;
        private boolean overflow;

        private MutableBatch(long now) {
            this.firstEventMillis = now;
            this.lastEventMillis = now;
        }

        private Batch toBatch() {
            return new Batch(overflow, firstEventMillis, lastEventMillis);
        }
    }
}
