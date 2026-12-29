package io.github.isinghayush007.jarhound.host;

import io.github.isinghayush007.jarhound.common.diagnostics.DiagnosticContext;
import io.github.isinghayush007.jarhound.common.diagnostics.DiagnosticLogger;
import io.modelcontextprotocol.modern.McpSchema.ServerCapabilities;
import io.modelcontextprotocol.modern.client.McpSyncClient;
import io.modelcontextprotocol.modern.client.SubscriptionEvent;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The listen streams of the connected servers, and the user lines they produce. Each stream
 * turns a notice into a cache change and an offered-tool change through {@link #applyNotice}.
 */
final class ServerStreams {

    static final long SUBSCRIBE_WAIT_MS = 2000;
    static final long BROKEN_CAP_MS = 30_000;
    static final long MAX_RETRY_MS = 60_000;
    static final int MAX_SUBSCRIBED_URIS = 50;
    static final long RETIRE_GRACE_NS = 200_000_000L;
    private static final Logger LOG = LoggerFactory.getLogger(ServerStreams.class);

    record Target(String name, McpSyncClient client, ServerCapabilities capabilities) {
    }

    private record PendingChange(long atMillis, String server, String text) {
    }

    private final ServerConnections connections;
    private final ResultCache cache;
    private final Terminal terminal;
    private final DiagnosticLogger diagnostics = new DiagnosticLogger();
    private final Object lock = new Object();
    private final Map<String, ServerStream> streams = new LinkedHashMap<>();
    private final Set<String> askedUris = new LinkedHashSet<>();
    private volatile boolean closed;
    private final List<PendingChange> pending = new ArrayList<>();
    private Thread flusher;

    ServerStreams(ServerConnections connections, ResultCache cache, Terminal terminal) {
        this.connections = connections;
        this.cache = cache;
        this.terminal = terminal;
    }

    void start(List<Target> targets) {
        synchronized (lock) {
            if (closed) {
                return;
            }
            for (Target target : targets) {
                streams.put(target.name(), new ServerStream(target, connections, cache, this));
            }
            streams.values().forEach(ServerStream::start);
            flusher = Thread.ofPlatform().daemon(true).name("jarhound-notices").start(this::flushLoop);
        }
    }

    void close() {
        List<ServerStream> toClose;
        Thread toStop;
        synchronized (lock) {
            if (closed) {
                return;
            }
            closed = true;
            toClose = List.copyOf(streams.values());
            toStop = flusher;
            flusher = null;
        }
        toClose.forEach(ServerStream::close);
        if (toStop != null && toStop != Thread.currentThread()) {
            toStop.interrupt();
            try {
                toStop.join(2000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    void attach(String server, String uri) {
        ServerStream stream;
        synchronized (lock) {
            stream = streams.get(server);
            askedUris.add(uri);
        }
        if (stream != null) {
            stream.attach(uri);
        }
    }

    /** Prints the notices gathered since the last call, one line per server per second. */
    void flush(Terminal terminal) {
        List<PendingChange> batch;
        synchronized (pending) {
            if (pending.isEmpty()) {
                return;
            }
            batch = List.copyOf(pending);
            pending.clear();
        }
        int start = 0;
        while (start < batch.size()) {
            long windowStart = batch.get(start).atMillis;
            Map<String, Set<String>> byServer = new LinkedHashMap<>();
            while (start < batch.size() && batch.get(start).atMillis - windowStart < 1000) {
                PendingChange change = batch.get(start++);
                byServer.computeIfAbsent(change.server, ignored -> new LinkedHashSet<>()).add(change.text);
            }
            byServer.forEach((server, texts) -> terminal.notice(server + ": " + String.join("; ", texts)));
        }
    }

    // Prints a closed one-second window while the user is typing, so change lines show above the prompt.
    private void flushLoop() {
        while (!closed) {
            try {
                synchronized (pending) {
                    if (!terminal.usesJLine() || terminal.inQuestion()) {
                        pending.wait(200);
                        continue;
                    }
                    if (pending.isEmpty()) {
                        pending.wait(1000);
                        continue;
                    }
                    long wait = pending.get(0).atMillis + 1000 - System.currentTimeMillis();
                    if (wait > 0) {
                        pending.wait(wait);
                        continue;
                    }
                }
                flushReadyWindow();
            } catch (InterruptedException e) {
                return;
            } catch (RuntimeException e) {
                LOG.warn("Could not print change notices", e);
            }
        }
    }

    private void flushReadyWindow() {
        synchronized (pending) {
            if (pending.isEmpty() || !terminal.usesJLine() || terminal.inQuestion()) {
                return;
            }
            long windowStart = pending.get(0).atMillis;
            if (System.currentTimeMillis() - windowStart < 1000) {
                return;
            }
            int end = 0;
            while (end < pending.size() && pending.get(end).atMillis - windowStart < 1000) {
                end++;
            }
            Map<String, List<PendingChange>> byServer = new LinkedHashMap<>();
            for (int index = 0; index < end; index++) {
                PendingChange change = pending.get(index);
                byServer.computeIfAbsent(change.server, ignored -> new ArrayList<>()).add(change);
            }
            List<PendingChange> keep = new ArrayList<>();
            for (Map.Entry<String, List<PendingChange>> entry : byServer.entrySet()) {
                Set<String> texts = new LinkedHashSet<>();
                entry.getValue().forEach(change -> texts.add(change.text));
                if (!terminal.notice(entry.getKey() + ": " + String.join("; ", texts))) {
                    keep.addAll(entry.getValue());
                }
            }
            pending.subList(0, end).clear();
            if (!keep.isEmpty()) {
                pending.addAll(0, keep);
            }
        }
    }

    private void queueChange(String server, String text) {
        synchronized (pending) {
            pending.add(new PendingChange(System.currentTimeMillis(), server, text));
            pending.notifyAll();
        }
    }

    private static String countLine(String singular, String plural, List<String> names) {
        return (names.size() == 1 ? "1 " + singular : names.size() + " " + plural) + ": "
                + String.join(", ", names);
    }

    public void opened(String server, int uris) {
        logListen(server, "open", "uris", uris);
    }

    public void broke(String server, String reason) {
        logListen(server, "break", "reason", reason);
    }

    public void ended(String server, String reason) {
        logListen(server, "end", "reason", reason);
    }

    public void retryFailed(String server, String reason) {
        logListen(server, "retry-failed", "reason", reason);
    }

    public void reopened(String server) {
        DiagnosticContext context = new DiagnosticContext();
        context.add("phase", "listen");
        context.add("server", server);
        context.add("event", "tools-refresh");
        try {
            queueToolDelta(server, connections.refreshTools(server, context));
        } catch (RuntimeException e) {
            context.fail(e);
            LOG.warn("Could not read the tools of server {} after its stream reopened", server, e);
        } finally {
            diagnostics.log(context);
        }
    }

    private void queueToolDelta(String server, ServerConnections.ToolDelta delta) {
        if (!delta.added().isEmpty()) {
            queueChange(server, countLine("new tool", "new tools", delta.added()));
        }
        if (!delta.removed().isEmpty()) {
            queueChange(server, countLine("tool removed", "tools removed", delta.removed()));
        }
    }

    public void notice(String server, SubscriptionEvent event) {
        if (event instanceof SubscriptionEvent.ResourceUpdated updated) {
            synchronized (lock) {
                if (!askedUris.contains(updated.uri())) {
                    return;
                }
            }
        }
        String method = switch (event) {
            case SubscriptionEvent.ResourceUpdated ignored -> "resources/updated";
            case SubscriptionEvent.ResourcesListChanged ignored -> "resources/list_changed";
            case SubscriptionEvent.PromptsListChanged ignored -> "prompts/list_changed";
            case SubscriptionEvent.ToolsListChanged ignored -> "tools/list_changed";
            default -> "notice";
        };
        DiagnosticContext notice = new DiagnosticContext();
        notice.add("phase", "notice");
        notice.add("server", server);
        notice.add("method", method);
        if (event instanceof SubscriptionEvent.ResourceUpdated updated) {
            notice.add("uri", updated.uri());
        }
        try {
            applyNotice(server, event, notice);
        } catch (RuntimeException e) {
            notice.fail(e);
            LOG.warn("Could not apply a {} notice from server {}", method, server, e);
        } finally {
            diagnostics.log(notice);
        }
    }

    // Turns a server notice into a change of the cache and of the offered tools.
    private void applyNotice(String server, SubscriptionEvent event, DiagnosticContext notice) {
        switch (event) {
            case SubscriptionEvent.ResourceUpdated updated -> {
                connections.resourceUpdated(server, updated.uri());
                queueChange(server, displayUri(updated.uri()) + " changed");
            }
            case SubscriptionEvent.ResourcesListChanged ignored -> {
                connections.resourcesListChanged(server);
                clearRejected(server);
                queueChange(server, "resource list changed");
            }
            case SubscriptionEvent.PromptsListChanged ignored -> {
                connections.promptsListChanged(server);
                queueChange(server, "prompt list changed");
            }
            case SubscriptionEvent.ToolsListChanged ignored -> {
                ServerConnections.ToolDelta delta = connections.refreshTools(server, notice);
                queueToolDelta(server, delta);
                if (delta.added().isEmpty() && delta.removed().isEmpty()) {
                    queueChange(server, "tools changed");
                }
            }
            default -> {
            }
        }
    }

    private void clearRejected(String server) {
        ServerStream stream;
        synchronized (lock) {
            stream = streams.get(server);
        }
        if (stream != null) {
            stream.clearRejected();
        }
    }

    private void logListen(String server, String event, Object... pairs) {
        try {
            DiagnosticContext context = new DiagnosticContext();
            context.add("phase", "listen");
            context.add("server", server);
            context.add("event", event);
            for (int i = 0; i + 1 < pairs.length; i += 2) {
                context.add((String) pairs[i], pairs[i + 1]);
            }
            diagnostics.log(context);
        } catch (RuntimeException ignored) {
            // Diagnostics must never stop a stream.
        }
    }

    private static String displayUri(String uri) {
        String shown = uri;
        if (uri.startsWith("repo://")) {
            String rest = uri.substring("repo://".length());
            try {
                shown = URLDecoder.decode(rest.replace("+", "%2B"), StandardCharsets.UTF_8);
            } catch (IllegalArgumentException e) {
                shown = rest;
            }
        }
        return shown.replaceAll("\\p{Cntrl}", " ");
    }
}
