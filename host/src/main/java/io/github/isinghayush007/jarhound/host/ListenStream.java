package io.github.isinghayush007.jarhound.host;

import io.modelcontextprotocol.modern.client.McpSyncClient;
import io.modelcontextprotocol.modern.client.McpSyncSubscriptionListener;
import io.modelcontextprotocol.modern.client.SubscriptionEvent;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;

/** One opened subscriptions/listen stream: its events, its acknowledgement and its close. */
final class ListenStream {

    interface Owner {
        boolean isClosed();

        boolean accepts(ListenStream stream);

        void subscribed(ListenStream stream, SubscriptionEvent.Subscribed event);

        void notice(ListenStream stream, SubscriptionEvent event);

        void failed(ListenStream stream, String reason);

        void closed(ListenStream stream, String reason);
    }

    private final Set<String> requestedUris;
    private final Owner owner;
    private final AtomicInteger activeEvents = new AtomicInteger();
    private final AtomicBoolean reported = new AtomicBoolean();
    private final CompletableFuture<SubscriptionEvent.Subscribed> subscribed = new CompletableFuture<>();
    private volatile McpSyncClient.Listening listening;
    private volatile boolean opened;
    private volatile boolean closedByUs;
    private volatile boolean superseded;
    private volatile Set<String> honouredUris = Set.of();
    private Thread retireThread;

    ListenStream(Set<String> requestedUris, Owner owner) {
        this.requestedUris = requestedUris;
        this.owner = owner;
    }

    void open(McpSyncClient.ListenSpec spec) {
        listening = spec.open(listener());
    }

    CompletableFuture<SubscriptionEvent.Subscribed> subscribed() {
        return subscribed;
    }

    Set<String> honouredUris() {
        return honouredUris;
    }

    void markSuperseded() {
        superseded = true;
    }

    boolean isSuperseded() {
        return superseded;
    }

    boolean isClosedByUs() {
        return closedByUs;
    }

    // Keeps a replaced stream open until its listener has drained queued notices, then closes it.
    void retire() {
        Thread thread = Thread.ofVirtual().name("jarhound-listen-retire").unstarted(() -> {
            try {
                awaitDrain();
                if (!isClosedByUs() && !owner.isClosed()) {
                    close("replaced");
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        retireThread = thread;
        thread.start();
    }

    // Waits until the listener has handled no event for a short grace, so notices queued on a
    // replaced stream are applied before it is closed.
    private void awaitDrain() throws InterruptedException {
        long idleSince = 0;
        while (!closedByUs && !owner.isClosed()) {
            if (activeEvents.get() == 0) {
                long now = System.nanoTime();
                if (idleSince == 0) {
                    idleSince = now;
                } else if (now - idleSince >= ServerStreams.RETIRE_GRACE_NS) {
                    return;
                }
            } else {
                idleSince = 0;
            }
            Thread.sleep(10);
        }
    }

    void close(String reason) {
        closedByUs = true;
        if (!subscribed.isDone()) {
            subscribed.completeExceptionally(new IllegalStateException("Stream was closed"));
        }
        Thread thread = retireThread;
        if (thread != null && thread != Thread.currentThread()) {
            thread.interrupt();
        }
        McpSyncClient.Listening current = listening;
        if (current != null) {
            try {
                current.close();
            } catch (RuntimeException ignored) {
                // Already closed.
            }
        }
        if (thread != null && thread != Thread.currentThread()) {
            try {
                thread.join(2000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        if (reason != null && opened && reported.compareAndSet(false, true)) {
            owner.closed(this, reason);
        }
    }

    private McpSyncSubscriptionListener listener() {
        return new McpSyncSubscriptionListener() {
            @Override
            public void onEvent(SubscriptionEvent event) {
                activeEvents.incrementAndGet();
                try {
                    if (closedByUs || owner.isClosed()) {
                        return;
                    }
                    if (event instanceof SubscriptionEvent.Subscribed subscribedEvent) {
                        opened = true;
                        honouredUris = subscribedEvent.honoured().resourceSubscriptionsOrEmpty().stream()
                                .filter(requestedUris::contains)
                                .collect(Collectors.toUnmodifiableSet());
                        owner.subscribed(ListenStream.this, subscribedEvent);
                        subscribed.complete(subscribedEvent);
                    } else if (owner.accepts(ListenStream.this)) {
                        owner.notice(ListenStream.this, event);
                    }
                } finally {
                    activeEvents.decrementAndGet();
                }
            }

            @Override
            public void onError(Throwable error) {
                if (!subscribed.isDone()) {
                    subscribed.completeExceptionally(
                            new IllegalStateException("Stream ended before Subscribed"));
                }
                owner.failed(ListenStream.this, "error");
            }

            @Override
            public void onComplete() {
                if (!subscribed.isDone()) {
                    subscribed.completeExceptionally(
                            new IllegalStateException("Stream ended before Subscribed"));
                }
                owner.failed(ListenStream.this, "ended");
            }
        };
    }
}
