package io.github.isinghayush007.jarhound.host;
import io.modelcontextprotocol.modern.McpSchema.ServerCapabilities;
import io.modelcontextprotocol.modern.client.McpSyncClient;
import io.modelcontextprotocol.modern.client.McpSyncSubscriptionListener;
import io.modelcontextprotocol.modern.client.SubscriptionEvent;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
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
final class ServerStream {
    interface Listener {
        void opened(String server, int uris);
        void broke(String server, String reason);
        void ended(String server, String reason);
        void notice(String server, SubscriptionEvent event);

        void reopened(String server);

        void retryFailed(String server, String reason);
    }
    private static final Logger LOG = LoggerFactory.getLogger(ServerStream.class);
    private final String name;
    private final McpSyncClient client;
    private final boolean toolsListChanged;
    private final boolean promptsListChanged;
    private final boolean resourcesListChanged;
    private final boolean resourcesSubscribe;
    private final ServerConnections connections;
    private final ResultCache cache;
    private final Listener listener;
    private final ReentrantLock stateLock = new ReentrantLock();
    private final Condition wake = stateLock.newCondition();
    private final ReentrantLock openLock = new ReentrantLock();
    private final LinkedHashSet<String> wanted = new LinkedHashSet<>();
    private final Set<String> rejected = new HashSet<>();
    private OpenedStream current;
    private OpenedStream opening;
    private int attempts;
    private boolean broken;
    private volatile boolean closed;
    private Thread thread;
    ServerStream(
            ServerStreams.Target target,
            ServerConnections connections,
            ResultCache cache,
            Listener listener) {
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
        if (hasListFlags() || resourcesSubscribe) {
            thread = Thread.ofVirtual().name("jarhound-listen-" + name).start(this::run);
        }
    }
    void close() {
        List<OpenedStream> toClose = locked(stateLock, () -> {
            if (closed) {
                return List.<OpenedStream>of();
            }
            closed = true;
            List<OpenedStream> streams = new ArrayList<>();
            if (current != null) {
                streams.add(current);
            }
            if (opening != null && opening != current) {
                streams.add(opening);
            }
            current = null;
            opening = null;
            wake.signalAll();
            return streams;
        });
        toClose.forEach(stream -> closeStream(stream, "host closed"));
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
        locked(stateLock, () -> {
            rejected.clear();
            return null;
        });
    }
    void attach(String uri) {
        if (!resourcesSubscribe || uri == null || uri.isBlank()) {
            return;
        }
        boolean skip = locked(stateLock, () -> {
            if (closed || rejected.contains(uri)
                    || (current != null && current.honouredUris.contains(uri))) {
                return true;
            }
            if (wanted.add(uri) && wanted.size() > ServerStreams.MAX_SUBSCRIBED_URIS) {
                Iterator<String> iterator = wanted.iterator();
                iterator.next();
                iterator.remove();
            }
            if (current == null) {
                wake.signalAll();
                return true;
            }
            return false;
        });
        if (skip) {
            return;
        }
        openLock.lock();
        try {
            List<String> uris = locked(stateLock, () -> {
                if (closed || rejected.contains(uri) || current == null || current.honouredUris.contains(uri)) {
                    if (current == null) {
                        wake.signalAll();
                    }
                    return null;
                }
                return List.copyOf(wanted);
            });
            if (uris != null) {
                openAndPromote(uris);
            }
        } finally {
            openLock.unlock();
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
        if (current == null) {
            return true;
        }
        return resourcesSubscribe && wanted.stream().anyMatch(uri -> !current.honouredUris.contains(uri));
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
                while (!closed && !openNeededLocked()) {
                    try {
                        wake.await();
                    } catch (InterruptedException e) {
                        if (closed) {
                            return;
                        }
                    }
                }
                if (closed) {
                    return;
                }
                if (attempts > 0 && current == null) {
                    long remaining = TimeUnit.MILLISECONDS.toNanos(retryDelayMs(attempts - 1));
                    int waiting = attempts;
                    while (!closed && current == null && attempts == waiting && remaining > 0) {
                        try {
                            remaining = wake.awaitNanos(remaining);
                        } catch (InterruptedException e) {
                            if (closed) {
                                return;
                            }
                        }
                    }
                    if (closed) {
                        return;
                    }
                    if (!openNeededLocked()) {
                        continue;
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
        OpenedStream stream = new OpenedStream();
        if (!locked(stateLock, () -> {
            if (closed) {
                return false;
            }
            opening = stream;
            return true;
        })) {
            return;
        }
        boolean promoted = false;
        try {
            McpSyncClient.ListenSpec spec = listenSpec(requestedUris);
            if (spec == null) {
                return;
            }
            stream.listening = spec.open(listener(stream));
            SubscriptionEvent.Subscribed subscribed =
                    stream.subscribed.get(ServerStreams.SUBSCRIBE_WAIT_MS, TimeUnit.MILLISECONDS);
            promoted = promote(stream, subscribed, requestedUris);
        } catch (Exception e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            if (!(e instanceof InterruptedException || e instanceof TimeoutException
                    || e instanceof ExecutionException)) {
                LOG.warn("Could not open the listen stream of server {}", name, e);
            }
            String reason = e instanceof InterruptedException
                    ? "interrupted"
                    : e instanceof TimeoutException
                            ? "subscribe timeout"
                            : e instanceof ExecutionException ? "subscribe failed" : "open failed";
            openFailed(reason);
        } finally {
            locked(stateLock, () -> {
                if (opening == stream) {
                    opening = null;
                }
                return null;
            });
            if (!promoted) {
                closeStream(stream, null);
            }
        }
    }
    private boolean promote(
            OpenedStream stream, SubscriptionEvent.Subscribed subscribed, List<String> requestedUris) {
        boolean[] reopening = {false};
        OpenedStream old = locked(stateLock, () -> {
            if (closed) {
                return null;
            }
            Set<String> honoured = Set.copyOf(subscribed.honoured().resourceSubscriptionsOrEmpty());
            stream.honouredUris = honoured;
            for (String uri : requestedUris) {
                if (!honoured.contains(uri)) {
                    wanted.remove(uri);
                    rejected.add(uri);
                }
            }
            OpenedStream previous = current;
            current = stream;
            if (previous != null) {
                previous.superseded = true;
            }
            if (opening == stream) {
                opening = null;
            }
            reopening[0] = broken;
            broken = false;
            attempts = 0;
            wake.signalAll();
            return previous;
        });
        if (closed) {
            return false;
        }
        if (old != null) {
            closeStream(old, "replaced");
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
            cache.capServerTtl(name, ServerStreams.BROKEN_CAP_MS);
            wake.signalAll();
            return true;
        });
        if (broke) {
            connections.serverResourcesChanged(name);
            listener.retryFailed(name, reason);
        }
    }
    private McpSyncSubscriptionListener listener(OpenedStream stream) {
        return new McpSyncSubscriptionListener() {
            @Override
            public void onEvent(SubscriptionEvent event) {
                if (stream.closedByUs || closed) {
                    return;
                }
                if (event instanceof SubscriptionEvent.Subscribed subscribed) {
                    stream.opened = true;
                    stream.honouredUris =
                            Set.copyOf(subscribed.honoured().resourceSubscriptionsOrEmpty());
                    listener.opened(name, stream.honouredUris.size());
                    stream.subscribed.complete(subscribed);
                } else if (isCurrent(stream)) {
                    listener.notice(name, event);
                }
            }
            @Override
            public void onError(Throwable error) {
                streamEnded(stream, "error");
            }
            @Override
            public void onComplete() {
                streamEnded(stream, "ended");
            }
        };
    }
    private boolean isCurrent(OpenedStream stream) {
        return locked(stateLock, () ->
                !closed && !stream.closedByUs && (current == stream || opening == stream || stream.superseded));
    }
    private void streamEnded(OpenedStream stream, String reason) {
        if (!stream.subscribed.isDone()) {
            stream.subscribed.completeExceptionally(new IllegalStateException("Stream ended before Subscribed"));
        }
        if (stream.closedByUs || stream.superseded) {
            return;
        }
        boolean broke = locked(stateLock, () -> {
            if (closed || current != stream) {
                return false;
            }
            current = null;
            broken = true;
            attempts = 1;
            cache.capServerTtl(name, ServerStreams.BROKEN_CAP_MS);
            wake.signalAll();
            return true;
        });
        if (broke) {
            connections.serverResourcesChanged(name);
            listener.broke(name, reason);
        }
    }
    private void closeStream(OpenedStream stream, String reason) {
        stream.closedByUs = true;
        if (!stream.subscribed.isDone()) {
            stream.subscribed.completeExceptionally(new IllegalStateException("Stream was closed"));
        }
        McpSyncClient.Listening listening = stream.listening;
        if (listening != null) {
            try {
                listening.close();
            } catch (RuntimeException ignored) {
                // Already closed.
            }
        }
        if (reason != null && stream.opened) {
            listener.ended(name, reason);
        }
    }
    private static long retryDelayMs(int attempt) {
        long base = Math.min(ServerStreams.MAX_RETRY_MS, 1000L << Math.min(attempt, 6));
        long jitter = ThreadLocalRandom.current().nextLong(Math.max(1, base / 4) + 1);
        return Math.min(ServerStreams.MAX_RETRY_MS, base + jitter);
    }
    private static <T> T locked(ReentrantLock lock, Supplier<T> body) {
        lock.lock();
        try {
            return body.get();
        } finally {
            lock.unlock();
        }
    }
    private static final class OpenedStream {
        volatile McpSyncClient.Listening listening;
        volatile boolean opened;
        volatile boolean closedByUs;
        volatile boolean superseded;
        volatile Set<String> honouredUris = Set.of();
        final CompletableFuture<SubscriptionEvent.Subscribed> subscribed = new CompletableFuture<>();
    }
}
