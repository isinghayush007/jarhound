package io.github.isinghayush007.jarhound.host;

import java.time.Clock;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * Remembers cacheable server reads for the TTL the server gave them. The key is the server,
 * the method and its parameters; the least recently used entry is dropped past 200 entries.
 * Two reads of the same key at the same time share one load. A notice or other invalidation
 * bumps a counter per key so a load that started before it is used once and not kept.
 *
 * <p>Every result is served to the one user of this process from memory and is never written
 * to disk. That is why a server's {@code cacheScope: private} needs no separate handling here;
 * the scope only matters for a cache that several users share.
 */
final class ResultCache {

    static final int MAX_ENTRIES = 200;

    record Key(String server, String method, String parameters) {
    }

    record Loaded<T>(T value, long ttlMs) {
    }

    record Read<T>(T value, boolean fromCache, long ageMs, boolean invalidated) {
    }

    private static final class Entry {
        final Object value;
        final long readAtMillis;
        final long ttlMs;

        Entry(Object value, long readAtMillis, long ttlMs) {
            this.value = value;
            this.readAtMillis = readAtMillis;
            this.ttlMs = ttlMs;
        }
    }

    private static final class Counter {
        long version;
        int reads;
    }

    private final Clock clock;
    private final ReentrantLock lock = new ReentrantLock();
    private final LinkedHashMap<Key, Entry> entries = new LinkedHashMap<>(16, 0.75f, true);
    private final Map<Key, Counter> counters = new HashMap<>();
    private final Map<Key, CompletableFuture<Read<Object>>> inFlight = new HashMap<>();
    private final Map<String, Long> serverMaxTtlMs = new HashMap<>();

    ResultCache() {
        this(Clock.systemUTC());
    }

    ResultCache(Clock clock) {
        this.clock = clock;
    }

    /**
     * Returns a fresh kept result, or loads one and keeps it when its TTL is positive and no
     * invalidation happened while it loaded. Errors are not kept. Waiters that arrive while
     * the load runs share its answer; a load invalidated meanwhile still answers its own
     * waiters once, but new readers start a fresh load.
     */
    @SuppressWarnings("unchecked")
    <T> Read<T> read(Key key, Supplier<Loaded<T>> loader) {
        CompletableFuture<Read<Object>> waitFor;
        CompletableFuture<Read<Object>> mine = null;
        Counter counter = null;
        long capturedVersion = 0;
        lock.lock();
        try {
            Entry entry = entries.get(key);
            if (entry != null) {
                long now = clock.millis();
                long age = Math.max(0, now - entry.readAtMillis);
                long ttl = Math.min(entry.ttlMs, serverMaxTtlMs.getOrDefault(key.server(), Long.MAX_VALUE));
                if (age < ttl) {
                    return new Read<>((T) entry.value, true, age, false);
                }
                entries.remove(key);
                removeCounterIfUnused(key, counters.get(key));
            }
            waitFor = inFlight.get(key);
            if (waitFor == null) {
                counter = counters.get(key);
                if (counter == null) {
                    counter = new Counter();
                    counters.put(key, counter);
                }
                counter.reads++;
                capturedVersion = counter.version;
                mine = new CompletableFuture<>();
                inFlight.put(key, mine);
            }
        } finally {
            lock.unlock();
        }

        if (waitFor != null) {
            try {
                Read<Object> result = waitFor.join();
                return new Read<>((T) result.value, false, 0, result.invalidated);
            } catch (CompletionException e) {
                throw asRuntime(e.getCause());
            }
        }

        Counter ownCounter = counter;
        long ownVersion = capturedVersion;
        CompletableFuture<Read<Object>> ownFuture = mine;
        try {
            Loaded<T> loaded = loader.get();
            long now = clock.millis();
            lock.lock();
            try {
                boolean invalidated = ownCounter.version != ownVersion;
                if (!invalidated && loaded.ttlMs() > 0) {
                    entries.remove(key);
                    entries.put(key, new Entry(loaded.value(), now, loaded.ttlMs()));
                    evictIfNeeded();
                }
                ownCounter.reads--;
                removeCounterIfUnused(key, ownCounter);
                if (inFlight.get(key) == ownFuture) {
                    inFlight.remove(key);
                }
                Read<Object> completed = new Read<>(loaded.value(), false, 0, invalidated);
                ownFuture.complete(completed);
                return new Read<>(loaded.value(), false, 0, invalidated);
            } finally {
                lock.unlock();
            }
        } catch (RuntimeException | Error e) {
            lock.lock();
            try {
                ownCounter.reads--;
                removeCounterIfUnused(key, ownCounter);
                if (inFlight.get(key) == ownFuture) {
                    inFlight.remove(key);
                }
            } finally {
                lock.unlock();
            }
            ownFuture.completeExceptionally(e);
            throw e;
        }
    }

    void drop(Key key) {
        lock.lock();
        try {
            invalidateLocked(key::equals);
        } finally {
            lock.unlock();
        }
    }

    void drop(String server, String method) {
        lock.lock();
        try {
            invalidateLocked(key -> key.server().equals(server) && key.method().equals(method));
        } finally {
            lock.unlock();
        }
    }

    void dropServer(String server) {
        lock.lock();
        try {
            invalidateLocked(key -> key.server().equals(server));
        } finally {
            lock.unlock();
        }
    }

    /** Caps the age of every entry of this server, whatever TTL the server gave it. */
    void capServerTtl(String server, long maxAgeMs) {
        lock.lock();
        try {
            serverMaxTtlMs.put(server, maxAgeMs);
        } finally {
            lock.unlock();
        }
    }

    void clearServerTtlCap(String server) {
        lock.lock();
        try {
            Long cap = serverMaxTtlMs.remove(server);
            if (cap == null) {
                return;
            }
            long now = clock.millis();
            Iterator<Map.Entry<Key, Entry>> iterator = entries.entrySet().iterator();
            while (iterator.hasNext()) {
                Map.Entry<Key, Entry> next = iterator.next();
                if (!next.getKey().server().equals(server)) {
                    continue;
                }
                if (now - next.getValue().readAtMillis >= cap) {
                    Key key = next.getKey();
                    iterator.remove();
                    removeCounterIfUnused(key, counters.get(key));
                }
            }
        } finally {
            lock.unlock();
        }
    }

    int size() {
        lock.lock();
        try {
            return entries.size();
        } finally {
            lock.unlock();
        }
    }

    private void invalidateLocked(Predicate<Key> match) {
        entries.keySet().removeIf(match);
        inFlight.keySet().removeIf(match);
        Iterator<Map.Entry<Key, Counter>> iterator = counters.entrySet().iterator();
        while (iterator.hasNext()) {
            Map.Entry<Key, Counter> next = iterator.next();
            if (!match.test(next.getKey())) {
                continue;
            }
            Counter counter = next.getValue();
            counter.version++;
            if (counter.reads == 0 && !entries.containsKey(next.getKey())) {
                iterator.remove();
            }
        }
    }

    private void evictIfNeeded() {
        while (entries.size() > MAX_ENTRIES) {
            Iterator<Map.Entry<Key, Entry>> iterator = entries.entrySet().iterator();
            Key eldest = iterator.next().getKey();
            iterator.remove();
            removeCounterIfUnused(eldest, counters.get(eldest));
        }
    }

    private void removeCounterIfUnused(Key key, Counter counter) {
        if (counter != null && counter.reads == 0 && !entries.containsKey(key)) {
            counters.remove(key, counter);
        }
    }

    private static RuntimeException asRuntime(Throwable failure) {
        if (failure instanceof RuntimeException runtime) {
            return runtime;
        }
        if (failure instanceof Error error) {
            throw error;
        }
        return new IllegalStateException(failure);
    }
}
