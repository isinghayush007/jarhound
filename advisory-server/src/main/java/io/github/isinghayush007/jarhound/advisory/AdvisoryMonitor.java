package io.github.isinghayush007.jarhound.advisory;

import io.github.isinghayush007.jarhound.common.diagnostics.DiagnosticContext;
import io.github.isinghayush007.jarhound.common.diagnostics.DiagnosticLogger;
import io.modelcontextprotocol.common.McpTransportContext;
import io.modelcontextprotocol.modern.McpSchema.SubscriptionFilter;
import io.modelcontextprotocol.modern.server.SubscriptionRestriction;
import io.modelcontextprotocol.modern.server.feature.McpChangeFeed;
import io.modelcontextprotocol.modern.server.feature.McpChangePublisher;
import io.modelcontextprotocol.modern.server.feature.ServerChange;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.atomic.AtomicLong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.SignalType;

/**
 * Tracks the vulns URIs clients are listening to, rechecks them on an interval with
 * querybatch, keeps the last changed answer per subscribed URI, and notifies listeners.
 */
@Component
final class AdvisoryMonitor {

    static final String REQUEST_TOKEN_KEY = "jarhound.advisory.requestToken";

    private static final Logger logger = LoggerFactory.getLogger(AdvisoryMonitor.class);
    // Lets a burst of new subscriptions or file saves share one check instead of one each.
    private static final long TRIGGER_DEBOUNCE_MS = 100;

    private final OsvClient osv;
    private final VulnerabilityLookup lookup;
    private final McpChangeFeed feed;
    private final long recheckIntervalMs;
    private final DiagnosticLogger diagnosticsLogger = new DiagnosticLogger();

    private final Object lock = new Object();
    private final Object signal = new Object();
    private final Map<Object, List<String>> pending = new WeakHashMap<>();
    private final Map<Long, Stream> streams = new HashMap<>();
    private final Map<String, Set<Long>> listeners = new HashMap<>();
    private final Map<String, Long> activations = new HashMap<>();
    private final Map<String, List<OsvClient.AdvisoryRef>> fingerprints = new HashMap<>();
    private final Map<String, VulnerabilityLookup.VulnerabilityReport> kept = new HashMap<>();
    private final AtomicLong nextStreamId = new AtomicLong();

    private volatile boolean running = true;
    private volatile boolean dirty = true;
    private volatile long dirtyAt = System.currentTimeMillis();
    private Thread worker;

    AdvisoryMonitor(
            OsvClient osv,
            VulnerabilityLookup lookup,
            RecordedAdvisories recorded,
            McpChangeFeed feed,
            @Value("${jarhound.advisory.recheck-interval:900000}") long recheckIntervalMs) {
        this.osv = osv;
        this.lookup = lookup;
        this.feed = feed;
        this.recheckIntervalMs = recheckIntervalMs;
        recorded.onChange(this::triggerRecheck);
    }

    @PostConstruct
    void start() {
        worker = Thread.ofVirtual().name("advisory-recheck").start(this::run);
    }

    @PreDestroy
    void stop() {
        running = false;
        synchronized (signal) {
            signal.notifyAll();
        }
        if (worker != null) {
            worker.interrupt();
        }
    }

    SubscriptionRestriction subscriptionRestriction() {
        return (ctx, requested, honoured) -> {
            Object token = ctx.transportContext().get(REQUEST_TOKEN_KEY);
            List<String> allowed = honoured.resourceSubscriptionsOrEmpty().stream()
                    .filter(uri -> VulnsUri.find(uri).isPresent())
                    .distinct()
                    .toList();
            if (token != null) {
                synchronized (lock) {
                    pending.put(token, allowed);
                }
            }
            SubscriptionFilter restricted = allowed.isEmpty()
                    ? honoured.with(SubscriptionFilter.RESOURCE_SUBSCRIPTIONS, null)
                    : honoured.with(SubscriptionFilter.RESOURCE_SUBSCRIPTIONS, allowed);
            return Mono.just(restricted);
        };
    }

    McpChangePublisher changePublisher() {
        return () -> Flux.deferContextual(contextView -> {
            McpTransportContext transport = contextView.hasKey(McpTransportContext.KEY)
                    && contextView.get(McpTransportContext.KEY) instanceof McpTransportContext value
                    ? value
                    : McpTransportContext.EMPTY;
            Stream stream = startStream(transport.get(REQUEST_TOKEN_KEY));
            return feed.changes().doFinally(signalType -> endStream(stream, signalType));
        });
    }

    Optional<VulnerabilityLookup.VulnerabilityReport> kept(String uri) {
        synchronized (lock) {
            return Optional.ofNullable(kept.get(uri));
        }
    }

    int activeStreams() {
        synchronized (lock) {
            return streams.size();
        }
    }

    private Stream startStream(Object token) {
        Stream stream;
        List<String> newlyActive = new ArrayList<>();
        synchronized (lock) {
            List<String> tokenUris = token == null ? null : pending.remove(token);
            List<String> uris = tokenUris == null ? List.of() : List.copyOf(tokenUris);
            long id = nextStreamId.incrementAndGet();
            stream = new Stream(id, uris, System.currentTimeMillis());
            streams.put(id, stream);
            for (String uri : uris) {
                Set<Long> ids = listeners.computeIfAbsent(uri, key -> new HashSet<>());
                if (ids.isEmpty()) {
                    newlyActive.add(uri);
                    activations.put(uri, id);
                }
                ids.add(id);
            }
        }
        logStream("stream-start", stream, null);
        if (!newlyActive.isEmpty()) {
            triggerRecheck();
        }
        return stream;
    }

    private void endStream(Stream stream, SignalType signalType) {
        synchronized (lock) {
            if (streams.remove(stream.id()) == null) {
                return;
            }
            for (String uri : stream.uris()) {
                Set<Long> ids = listeners.get(uri);
                if (ids == null) {
                    continue;
                }
                ids.remove(stream.id());
                if (ids.isEmpty()) {
                    listeners.remove(uri);
                    activations.remove(uri);
                    fingerprints.remove(uri);
                    kept.remove(uri);
                }
            }
        }
        logStream("stream-end", stream, signalType);
    }

    private void logStream(String phase, Stream stream, SignalType signalType) {
        try {
            DiagnosticContext diagnostics = new DiagnosticContext();
            diagnostics.add("phase", phase);
            diagnostics.add("stream", phase.endsWith("start") ? "start" : "end");
            diagnostics.add("uris", stream.uris().size());
            if (signalType != null) {
                diagnostics.add("signal", signalType.name());
                diagnostics.add("duration-ms", System.currentTimeMillis() - stream.startedMillis());
            }
            diagnosticsLogger.log(diagnostics);
        } catch (RuntimeException e) {
            logger.warn("Could not log the subscription stream event", e);
        }
    }

    private void triggerRecheck() {
        synchronized (signal) {
            dirty = true;
            dirtyAt = System.currentTimeMillis();
            signal.notifyAll();
        }
    }

    private boolean hasActiveUris() {
        synchronized (lock) {
            return !listeners.isEmpty();
        }
    }

    private void run() {
        long nextDue = 0;
        while (running) {
            synchronized (signal) {
                while (running) {
                    long now = System.currentTimeMillis();
                    if (dirty) {
                        long debounceLeft = dirtyAt + TRIGGER_DEBOUNCE_MS - now;
                        if (debounceLeft <= 0) {
                            break;
                        }
                        waitOnSignal(debounceLeft);
                        continue;
                    }
                    if (hasActiveUris() && now >= nextDue) {
                        break;
                    }
                    waitOnSignal(hasActiveUris() ? nextDue - now : 0);
                }
                if (!running) {
                    return;
                }
                dirty = false;
            }
            try {
                checkOnce();
            } catch (RuntimeException e) {
                logger.warn("Unexpected failure during the advisory recheck", e);
            }
            nextDue = System.currentTimeMillis() + recheckIntervalMs;
        }
    }

    private void waitOnSignal(long millis) {
        try {
            if (millis > 0) {
                signal.wait(millis);
            } else {
                signal.wait();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            running = false;
        }
    }

    // Queries every subscribed URI in querybatch batches, reloads changed versions through
    // the normal lookup, stores the new answer before notifying, and logs one diagnostics line.
    private void checkOnce() {
        List<ActiveUri> active;
        synchronized (lock) {
            active = listeners.keySet().stream()
                    .map(uri -> new ActiveUri(
                            uri, VulnsUri.find(uri).orElse(null), activations.getOrDefault(uri, -1L)))
                    .filter(entry -> entry.coordinates() != null)
                    .sorted(Comparator.comparing(ActiveUri::uri))
                    .toList();
        }
        if (active.isEmpty()) {
            return;
        }
        DiagnosticContext diagnostics = new DiagnosticContext();
        diagnostics.add("phase", "recheck");
        diagnostics.add("uris", active.size());
        int changed = 0;

        for (int offset = 0; offset < active.size(); offset += OsvClient.MAX_BATCH_QUERIES) {
            List<ActiveUri> batch = active.subList(
                    offset, Math.min(active.size(), offset + OsvClient.MAX_BATCH_QUERIES));
            List<OsvClient.PackageQuery> queries = batch.stream()
                    .map(entry -> new OsvClient.PackageQuery(
                            entry.coordinates().packageName(), entry.coordinates().version()))
                    .toList();
            List<List<OsvClient.AdvisoryRef>> results;
            try {
                results = osv.queryBatchFingerprints(queries, diagnostics);
            } catch (RuntimeException e) {
                diagnostics.fail(e);
                logger.warn("Advisory recheck failed: {}", e.getMessage());
                continue;
            }
            for (int index = 0; index < batch.size(); index++) {
                ActiveUri entry = batch.get(index);
                List<OsvClient.AdvisoryRef> current = results.get(index);
                List<OsvClient.AdvisoryRef> previous;
                synchronized (lock) {
                    if (!isCurrent(entry)) {
                        continue;
                    }
                    previous = fingerprints.get(entry.uri());
                    if (previous == null) {
                        fingerprints.put(entry.uri(), current);
                        continue;
                    }
                    if (previous.equals(current)) {
                        continue;
                    }
                }
                try {
                    VulnerabilityLookup.VulnerabilityReport report = lookup.query(
                            entry.coordinates().packageName(), entry.coordinates().version(), diagnostics);
                    boolean notify;
                    synchronized (lock) {
                        if (!isCurrent(entry)) {
                            continue;
                        }
                        VulnerabilityLookup.VulnerabilityReport old = kept.get(entry.uri());
                        kept.put(entry.uri(), report);
                        fingerprints.put(entry.uri(), current);
                        notify = old == null || !old.equals(report);
                    }
                    changed++;
                    if (notify) {
                        feed.broadcast(new ServerChange.ResourceUpdated(entry.uri()));
                    }
                } catch (RuntimeException e) {
                    diagnostics.fail(e);
                    logger.warn("Advisory recheck could not reload {}: {}", entry.uri(), e.getMessage());
                }
            }
        }

        diagnostics.add("changed", changed);
        diagnosticsLogger.log(diagnostics);
    }

    private boolean isCurrent(ActiveUri entry) {
        return listeners.containsKey(entry.uri())
                && activations.getOrDefault(entry.uri(), -1L) == entry.activation();
    }

    private record ActiveUri(String uri, VulnsUri.Coordinates coordinates, long activation) {
    }

    private record Stream(long id, List<String> uris, long startedMillis) {
    }
}
