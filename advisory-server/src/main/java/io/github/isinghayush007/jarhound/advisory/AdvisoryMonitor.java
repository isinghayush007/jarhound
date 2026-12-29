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
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.WeakHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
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
    private static final long TRIGGER_DELAY_MS = 100;

    private final OsvClient osv;
    private final VulnerabilityLookup lookup;
    private final McpChangeFeed feed;
    private final long recheckIntervalMs;
    private final DiagnosticLogger diagnosticsLogger = new DiagnosticLogger();
    private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(
            Thread.ofVirtual().name("advisory-recheck").factory());
    private final AtomicBoolean checkQueued = new AtomicBoolean();

    private final Object lock = new Object();
    // The SDK calls the restriction and the change publisher separately and gives neither
    // the other's request data, so this per-request token connects the two.
    private final Map<Object, List<String>> pending = new WeakHashMap<>();
    private final Map<String, Watched> watched = new HashMap<>();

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
        recorded.onChange(this::triggerCheck);
    }

    @PostConstruct
    void start() {
        scheduler.scheduleWithFixedDelay(
                this::check, recheckIntervalMs, recheckIntervalMs, TimeUnit.MILLISECONDS);
    }

    @PreDestroy
    void stop() {
        scheduler.shutdownNow();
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
            Watched entry = watched.get(uri);
            return entry == null ? Optional.empty() : Optional.ofNullable(entry.kept);
        }
    }

    private void triggerCheck() {
        if (checkQueued.compareAndSet(false, true)) {
            scheduler.schedule(this::queuedCheck, TRIGGER_DELAY_MS, TimeUnit.MILLISECONDS);
        }
    }

    private void queuedCheck() {
        checkQueued.set(false);
        check();
    }

    private void check() {
        try {
            checkSubscribed();
        } catch (Throwable failure) {
            logger.warn("Unexpected failure during the advisory recheck", failure);
        }
    }

    private Stream startStream(Object token) {
        Stream stream;
        boolean newlyActive = false;
        synchronized (lock) {
            List<String> tokenUris = token == null ? null : pending.remove(token);
            List<String> uris = tokenUris == null ? List.of() : List.copyOf(tokenUris);
            stream = new Stream(uris, System.currentTimeMillis());
            for (String uri : uris) {
                VulnsUri.Coordinates coordinates = VulnsUri.find(uri).orElse(null);
                if (coordinates == null) {
                    continue;
                }
                Watched entry = watched.get(uri);
                if (entry == null) {
                    entry = new Watched(coordinates);
                    watched.put(uri, entry);
                    newlyActive = true;
                }
                entry.listeners++;
            }
        }
        logStream("stream-start", stream, null);
        if (newlyActive) {
            triggerCheck();
        }
        return stream;
    }

    private void endStream(Stream stream, SignalType signalType) {
        synchronized (lock) {
            for (String uri : stream.uris()) {
                Watched entry = watched.get(uri);
                if (entry == null) {
                    continue;
                }
                entry.listeners--;
                if (entry.listeners == 0) {
                    watched.remove(uri);
                }
            }
        }
        logStream("stream-end", stream, signalType);
    }

    private void logStream(String phase, Stream stream, SignalType signalType) {
        try {
            DiagnosticContext diagnostics = new DiagnosticContext();
            diagnostics.add("phase", phase);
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

    private void checkSubscribed() {
        List<Watch> active;
        synchronized (lock) {
            active = watched.entrySet().stream()
                    .map(entry -> new Watch(entry.getKey(), entry.getValue()))
                    .sorted(Comparator.comparing(Watch::uri))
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
            List<Watch> batch = active.subList(
                    offset, Math.min(active.size(), offset + OsvClient.MAX_BATCH_QUERIES));
            List<List<OsvClient.AdvisoryRef>> results = askBatch(batch, diagnostics);
            if (results == null) {
                continue;
            }
            for (int index = 0; index < batch.size(); index++) {
                if (updateUri(batch.get(index), results.get(index), diagnostics)) {
                    changed++;
                }
            }
        }
        diagnostics.add("changed", changed);
        diagnosticsLogger.log(diagnostics);
    }

    private List<List<OsvClient.AdvisoryRef>> askBatch(List<Watch> batch, DiagnosticContext diagnostics) {
        try {
            List<OsvClient.PackageQuery> queries = batch.stream()
                    .map(watch -> new OsvClient.PackageQuery(
                            watch.entry().coordinates.packageName(),
                            watch.entry().coordinates.version()))
                    .toList();
            return osv.queryBatchFingerprints(queries, diagnostics);
        } catch (RuntimeException e) {
            diagnostics.fail(e);
            logger.warn("Advisory recheck failed: {}", e.getMessage());
            return null;
        }
    }

    private boolean updateUri(Watch watch, List<OsvClient.AdvisoryRef> current, DiagnosticContext diagnostics) {
        synchronized (lock) {
            if (watched.get(watch.uri()) != watch.entry()) {
                return false;
            }
            if (watch.entry().fingerprint == null) {
                watch.entry().fingerprint = current;
                return false;
            }
            if (watch.entry().fingerprint.equals(current)) {
                return false;
            }
        }
        VulnerabilityLookup.VulnerabilityReport report;
        try {
            report = lookup.query(
                    watch.entry().coordinates.packageName(),
                    watch.entry().coordinates.version(),
                    diagnostics);
        } catch (RuntimeException e) {
            diagnostics.fail(e);
            logger.warn("Advisory recheck could not reload {}: {}", watch.uri(), e.getMessage());
            return false;
        }
        boolean notify;
        synchronized (lock) {
            if (watched.get(watch.uri()) != watch.entry()) {
                return false;
            }
            VulnerabilityLookup.VulnerabilityReport old = watch.entry().kept;
            watch.entry().kept = report;
            watch.entry().fingerprint = current;
            notify = old == null || !old.equals(report);
        }
        if (notify) {
            feed.broadcast(new ServerChange.ResourceUpdated(watch.uri()));
        }
        return true;
    }

    private static final class Watched {

        private final VulnsUri.Coordinates coordinates;
        private int listeners;
        private List<OsvClient.AdvisoryRef> fingerprint;
        private VulnerabilityLookup.VulnerabilityReport kept;

        private Watched(VulnsUri.Coordinates coordinates) {
            this.coordinates = coordinates;
        }
    }

    private record Stream(List<String> uris, long startedMillis) {
    }

    private record Watch(String uri, Watched entry) {
    }
}
