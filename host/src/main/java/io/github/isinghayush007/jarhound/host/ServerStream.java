package io.github.isinghayush007.jarhound.host;

import io.modelcontextprotocol.modern.McpSchema.ServerCapabilities;
import io.modelcontextprotocol.modern.client.McpSyncClient;
import io.modelcontextprotocol.modern.client.SubscriptionEvent;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * One server's listen stream: opens with the filter its capabilities promise, resubscribes when
 * a resource is attached, and reopens with growing random waits after a break.
 */
final class ServerStream implements ListenStream.Owner {

    private static final Logger LOG = LoggerFactory.getLogger(ServerStream.class);

    private final String name;
    private final McpSyncClient client;
    private final boolean toolsListChanged;
    private final boolean promptsListChanged;
    private final boolean resourcesListChanged;
    private final boolean resourcesSubscribe;
    private final ServerConnections connections;
    private final ResultCache cache;
    private final ServerStreams listener;
    private final ReentrantLock stateLock = new ReentrantLock();
    private final Condition wake = stateLock.newCondition();
    private final ReentrantLock openLock = new ReentrantLock();
    private final LinkedHashSet<String> wanted = new LinkedHashSet<>();
    private final Set<String> rejected = new LinkedHashSet<>();
    private final Set<ListenStream> retired = new LinkedHashSet<>();
    private ListenStream current;
    private ListenStream opening;
    private int attempts;
    private long nextRetryNanos;
    private boolean broken;
    private volatile boolean closed;
    private Thread thread;

    ServerStream(
            ServerStreams.Target target,
            ServerConnections connections,
            ResultCache cache,
            ServerStreams listener) {
        this.name = target.name();
        this.client = target.client();
        this.connections = connections;
        this.cache = cache;
        this.listener = listener;
        ServerCapabilities caps = target.capabilities();
        this.toolsListChanged = caps != null && caps.tools() != null
                && Boolean.TRUE.equals(caps.tools().listChanged());
        this.promptsListChanged = caps != null && caps.prompts() != null
                && Boolean.TRUE.equals(caps.prompts().listChanged());
        this.resourcesListChanged = caps != null && caps.resources() != null
                && Boolean.TRUE.equals(caps.resources().listChanged());
        this.resourcesSubscribe = caps != null && caps.resources() != null
                && Boolean.TRUE.equals(caps.resources().subscribe());
    }

    void start() {
        if (hasListFlags() || resourcesSubscribe)
            thread = Thread.ofVirtual().name("jarhound-listen-" + name).start(this::run);
    }

    void close() {
        List<ListenStream> streams = locked(stateLock, () -> {
            if (closed) {
                return List.<ListenStream>of();
            }
            closed = true;
            List<ListenStream> open = new ArrayList<>();
            if (current != null) {
                open.add(current);
            }
            if (opening != null && opening != current) {
                open.add(opening);
            }
            open.addAll(retired);
            current = null;
            opening = null;
            retired.clear();
            wake.signalAll();
            return open;
        });
        new LinkedHashSet<>(streams).forEach(stream -> stream.close("host closed"));
        if (thread != null && thread != Thread.currentThread()) {
            thread.interrupt();
            try {
                thread.join(2000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    void clearRejected() {
        locked(stateLock, () -> { rejected.clear(); return null; });
    }

    void attach(String uri) {
        if (!resourcesSubscribe || uri == null || uri.isBlank()) {
            return;
        }
        boolean skip = locked(stateLock, () -> {
            if (closed || rejected.contains(uri)
                    || (current != null && current.honouredUris().contains(uri))) {
                return true;
            }
            if (wanted.add(uri) && wanted.size() > ServerStreams.MAX_SUBSCRIBED_URIS) {
                wanted.remove(wanted.iterator().next());
            }
            wake.signalAll();
            return current == null && broken;
        });
        if (skip) return;
        if (locked(stateLock, () -> current == null)) {
            awaitInitial(uri);
            return;
        }
        openLock.lock();
        try {
            List<String> uris = locked(stateLock, () ->
                    closed || rejected.contains(uri) || current == null || current.honouredUris().contains(uri)
                            ? null
                            : List.copyOf(wanted));
            if (uris != null) {
                openAndPromote(uris);
            }
        } finally {
            openLock.unlock();
        }
    }

    // Waits for the initial or subscribe-only stream to acknowledge the URI before the read.
    private void awaitInitial(String uri) {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(ServerStreams.SUBSCRIBE_WAIT_MS);
        stateLock.lock();
        try {
            while (!closed && !broken && !rejected.contains(uri)
                    && !(current != null && current.honouredUris().contains(uri))) {
                long remaining = deadline - System.nanoTime();
                if (remaining <= 0) {
                    return;
                }
                try {
                    wake.awaitNanos(remaining);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        } finally {
            stateLock.unlock();
        }
    }

    private boolean hasListFlags() {
        return toolsListChanged || promptsListChanged || resourcesListChanged;
    }

    private boolean shouldOpenLocked() {
        return !closed && (hasListFlags() || (resourcesSubscribe && !wanted.isEmpty()));
    }

    private boolean openNeededLocked() {
        if (!shouldOpenLocked()) {
            return false;
        }
        return current == null
                || (resourcesSubscribe && wanted.stream().anyMatch(uri -> !current.honouredUris().contains(uri)));
    }

    private McpSyncClient.ListenSpec listenSpec(List<String> uris) {
        boolean includeUris = resourcesSubscribe && !uris.isEmpty();
        if (!hasListFlags() && !includeUris) {
            return null;
        }
        McpSyncClient.ListenSpec spec = client.listen();
        if (toolsListChanged) {
            spec = spec.toolsChanged();
        }
        if (promptsListChanged) {
            spec = spec.promptsChanged();
        }
        if (resourcesListChanged) {
            spec = spec.resourcesChanged();
        }
        return includeUris ? spec.resourceUpdates(uris.toArray(String[]::new)) : spec;
    }

    private void run() {
        while (true) {
            stateLock.lock();
            try {
                while (true) {
                    if (closed) {
                        return;
                    }
                    if (!openNeededLocked()) {
                        try {
                            wake.await();
                        } catch (InterruptedException e) {
                            if (closed) {
                                return;
                            }
                        }
                        continue;
                    }
                    if (current != null || !broken || System.nanoTime() >= nextRetryNanos) {
                        break;
                    }
                    try {
                        wake.awaitNanos(nextRetryNanos - System.nanoTime());
                    } catch (InterruptedException e) {
                        if (closed) {
                            return;
                        }
                    }
                }
            } finally {
                stateLock.unlock();
            }
            openLock.lock();
            try {
                List<String> uris = locked(stateLock, () -> openNeededLocked() ? List.copyOf(wanted) : null);
                if (uris != null) {
                    openAndPromote(uris);
                }
            } finally {
                openLock.unlock();
            }
        }
    }

    // Opens a stream with the wanted filter, waits for Subscribed, and swaps it in for the current
    // one. Attaching a uri rejects it when the server leaves it out.
    private void openAndPromote(List<String> requestedUris) {
        ListenStream stream = new ListenStream(Set.copyOf(requestedUris), this);
        if (!locked(stateLock, () -> {
            if (closed) {
                return false;
            }
            opening = stream;
            return true;
        })) return;
        boolean promoted = false;
        try {
            McpSyncClient.ListenSpec spec = listenSpec(requestedUris);
            if (spec == null) {
                return;
            }
            stream.open(spec);
            stream.subscribed().get(ServerStreams.SUBSCRIBE_WAIT_MS, TimeUnit.MILLISECONDS);
            promoted = promote(stream, requestedUris);
        } catch (Exception e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            String reason = e instanceof InterruptedException
                    ? "interrupted"
                    : e instanceof TimeoutException
                            ? "subscribe timeout"
                            : e instanceof ExecutionException ? "subscribe failed" : null;
            if (reason == null) {
                LOG.warn("Could not open the listen stream of server {}", name, e);
                reason = "open failed";
            }
            openFailed(reason);
        } finally {
            locked(stateLock, () -> {
                if (opening == stream) opening = null;
                return null;
            });
            if (!promoted) stream.close(null);
        }
    }

    private boolean promote(ListenStream stream, List<String> requestedUris) {
        boolean[] reopening = {false};
        locked(stateLock, () -> {
            if (closed) {
                return null;
            }
            for (String uri : requestedUris) {
                if (!stream.honouredUris().contains(uri)) {
                    wanted.remove(uri);
                    rejected.add(uri);
                }
            }
            ListenStream previous = current;
            current = stream;
            if (previous != null) {
                previous.markSuperseded();
                retired.add(previous);
                previous.retire();
            }
            if (opening == stream) {
                opening = null;
            }
            reopening[0] = broken;
            broken = false;
            attempts = 0;
            nextRetryNanos = 0;
            wake.signalAll();
            return null;
        });
        if (closed) {
            return false;
        }
        if (reopening[0]) {
            cache.dropServer(name);
            cache.clearServerTtlCap(name);
            connections.serverResourcesChanged(name);
            listener.reopened(name);
        }
        return true;
    }

    private void openFailed(String reason) {
        boolean broke = locked(stateLock, () -> {
            if (closed || current != null) {
                return false;
            }
            broken = true;
            attempts = Math.max(1, attempts + 1);
            nextRetryNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(retryDelayMs(attempts - 1));
            cache.capServerTtl(name, ServerStreams.BROKEN_CAP_MS);
            wake.signalAll();
            return true;
        });
        if (broke) {
            connections.serverResourcesChanged(name);
            listener.retryFailed(name, reason);
        }
    }

    @Override public boolean isClosed() { return closed; }

    @Override
    public boolean accepts(ListenStream stream) {
        return locked(stateLock, () -> !closed && !stream.isClosedByUs()
                && (current == stream || opening == stream || stream.isSuperseded()));
    }

    @Override public void subscribed(ListenStream stream, SubscriptionEvent.Subscribed event) {
        listener.opened(name, stream.honouredUris().size());
    }

    @Override public void notice(ListenStream stream, SubscriptionEvent event) { listener.notice(name, event); }

    @Override
    public void failed(ListenStream stream, String reason) {
        if (stream.isClosedByUs() || stream.isSuperseded()) {
            return;
        }
        boolean broke = locked(stateLock, () -> {
            if (closed || current != stream) {
                return false;
            }
            current = null;
            broken = true;
            attempts = 1;
            nextRetryNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(retryDelayMs(0));
            cache.capServerTtl(name, ServerStreams.BROKEN_CAP_MS);
            wake.signalAll();
            return true;
        });
        if (broke) {
            connections.serverResourcesChanged(name);
            listener.broke(name, reason);
        }
    }

    @Override public void closed(ListenStream stream, String reason) {
        locked(stateLock, () -> retired.remove(stream));
        listener.ended(name, reason);
    }

    private static long retryDelayMs(int attempt) {
        long base = Math.min(ServerStreams.MAX_RETRY_MS, 1000L << Math.min(attempt, 6));
        return Math.min(ServerStreams.MAX_RETRY_MS,
                base + ThreadLocalRandom.current().nextLong(Math.max(1, base / 4) + 1));
    }

    private static <T> T locked(ReentrantLock lock, Supplier<T> body) {
        lock.lock();
        try { return body.get(); } finally { lock.unlock(); }
    }
}
