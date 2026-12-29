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
final class ServerStreams implements ServerStream.Listener {

    static final long SUBSCRIBE_WAIT_MS = 2000;
    static final long BROKEN_CAP_MS = 30_000;
    static final long MAX_RETRY_MS = 60_000;
    static final int MAX_SUBSCRIBED_URIS = 50;
    private static final Logger LOG = LoggerFactory.getLogger(ServerStreams.class);

    record Target(String name, McpSyncClient client, ServerCapabilities capabilities) {
    }

    private record PendingChange(long atMillis, String server, String text) {
    }

    private final ServerConnections connections;
    private final ResultCache cache;
    private final DiagnosticLogger diagnostics = new DiagnosticLogger();
    private final Object lock = new Object();
    private final Map<String, ServerStream> streams = new LinkedHashMap<>();
    private boolean closed;
    private final List<PendingChange> pending = new ArrayList<>();

    ServerStreams(ServerConnections connections, ResultCache cache) {
        this.connections = connections;
        this.cache = cache;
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
        }
    }

    void close() {
        List<ServerStream> toClose;
        synchronized (lock) {
            if (closed) {
                return;
            }
            closed = true;
            toClose = List.copyOf(streams.values());
        }
        toClose.forEach(ServerStream::close);
    }

    void attach(String server, String uri) {
        ServerStream stream;
        synchronized (lock) {
            stream = streams.get(server);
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
            PendingChange first = batch.get(start);
            Set<String> texts = new LinkedHashSet<>();
            while (start < batch.size()
                    && batch.get(start).server.equals(first.server)
                    && batch.get(start).atMillis - first.atMillis < 1000) {
                texts.add(batch.get(start++).text);
            }
            terminal.status(first.server + ": " + String.join("; ", texts));
        }
    }

    private void queueChange(String server, String text) {
        synchronized (pending) {
            pending.add(new PendingChange(System.currentTimeMillis(), server, text));
        }
    }

    private static String countLine(String singular, String plural, List<String> names) {
        return (names.size() == 1 ? "1 " + singular : names.size() + " " + plural) + ": "
                + String.join(", ", names);
    }

    @Override
    public void opened(String server, int uris) {
        logListen(server, "open", "uris", uris);
    }

    @Override
    public void broke(String server, String reason) {
        logListen(server, "break", "reason", reason);
    }

    @Override
    public void ended(String server, String reason) {
        logListen(server, "end", "reason", reason);
    }

    @Override
    public void retryFailed(String server, String reason) {
        logListen(server, "retry-failed", "reason", reason);
    }

    @Override
    public void reopened(String server) {
        try {
            queueToolDelta(server, connections.refreshTools(server, new DiagnosticContext()));
        } catch (RuntimeException e) {
            LOG.warn("Could not read the tools of server {} after its stream reopened", server, e);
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

    @Override
    public void notice(String server, SubscriptionEvent event) {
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
