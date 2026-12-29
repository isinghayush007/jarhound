package io.github.isinghayush007.jarhound.common.diagnostics;

import java.time.Clock;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * One call to a downstream system. Starts when created and ends on {@link #close()}.
 * The first failure wins; closing or failing more than once has no effect.
 */
public final class DownstreamCall implements AutoCloseable {

    private static final long RUNNING = -1;

    private final String name;
    private final Clock clock;
    private final long startMillis;
    private final AtomicLong endMillis = new AtomicLong(RUNNING);
    private final AtomicReference<String> error = new AtomicReference<>();

    DownstreamCall(String name, Clock clock) {
        this.name = name;
        this.clock = clock;
        this.startMillis = clock.millis();
    }

    String name() {
        return name;
    }

    long startMillis() {
        return startMillis;
    }

    long endMillis(long now) {
        long end = endMillis.get();
        return end == RUNNING ? now : Math.min(end, now);
    }

    String error() {
        return error.get();
    }

    long durationMillis(long now) {
        return Math.max(0, endMillis(now) - startMillis);
    }

    public void fail(String message) {
        error.compareAndSet(null, ErrorText.sanitize(message));
    }

    public void fail(Throwable failure) {
        error.compareAndSet(null, ErrorText.sanitize(failure));
    }

    @Override
    public void close() {
        endMillis.compareAndSet(RUNNING, clock.millis());
    }
}