package io.github.isinghayush007.jarhound.host;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;

class ResultCacheTest {

    private static final ResultCache.Key PROMPTS = new ResultCache.Key("workspace", "prompts/list", "");
    private static final ResultCache.Key RESOURCE =
            new ResultCache.Key("workspace", "resources/read", "repo://orders/pom.xml");

    private static final class FakeClock extends Clock {
        private long millis;

        FakeClock(long startMillis) {
            this.millis = startMillis;
        }

        void advance(long millis) {
            this.millis += millis;
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return Instant.ofEpochMilli(millis);
        }

        @Override
        public long millis() {
            return millis;
        }
    }

    @Test
    void keepsAResultForItsTtlAndReportsItsAge() {
        FakeClock clock = new FakeClock(1000);
        ResultCache cache = new ResultCache(clock);
        AtomicInteger loads = new AtomicInteger();

        ResultCache.Read<String> first = cache.read(PROMPTS, () -> {
            loads.incrementAndGet();
            return new ResultCache.Loaded<>("one", 1000);
        });
        clock.advance(400);
        ResultCache.Read<String> second = cache.read(PROMPTS, () -> {
            loads.incrementAndGet();
            return new ResultCache.Loaded<>("two", 1000);
        });

        assertThat(first.fromCache()).isFalse();
        assertThat(second.fromCache()).isTrue();
        assertThat(second.value()).isEqualTo("one");
        assertThat(second.ageMs()).isEqualTo(400);
        assertThat(loads).hasValue(1);
        assertThat(cache.size()).isEqualTo(1);
    }

    @Test
    void doesNotKeepAResultWithZeroTtl() {
        FakeClock clock = new FakeClock(1000);
        ResultCache cache = new ResultCache(clock);
        AtomicInteger loads = new AtomicInteger();

        for (int i = 0; i < 2; i++) {
            ResultCache.Read<Integer> read = cache.read(PROMPTS, () -> {
                int value = loads.incrementAndGet();
                return new ResultCache.Loaded<>(value, 0);
            });
            assertThat(read.fromCache()).isFalse();
            assertThat(read.value()).isEqualTo(loads.get());
        }
        assertThat(loads).hasValue(2);
        assertThat(cache.size()).isZero();
    }

    @Test
    void expiresAtTheTtlBoundary() {
        FakeClock clock = new FakeClock(1000);
        ResultCache cache = new ResultCache(clock);
        AtomicInteger loads = new AtomicInteger();

        cache.read(PROMPTS, () -> new ResultCache.Loaded<>(loads.incrementAndGet(), 100));
        clock.advance(99);
        assertThat(cache.read(PROMPTS, () -> new ResultCache.Loaded<>(loads.incrementAndGet(), 100))
                        .fromCache())
                .isTrue();
        clock.advance(1);
        ResultCache.Read<Integer> expired = cache.read(
                PROMPTS, () -> new ResultCache.Loaded<>(loads.incrementAndGet(), 100));

        assertThat(expired.fromCache()).isFalse();
        assertThat(expired.value()).isEqualTo(2);
    }

    @Test
    void keysIncludeServerMethodAndParameters() {
        ResultCache cache = new ResultCache(new FakeClock(0));
        ResultCache.Key otherServer = new ResultCache.Key("advisory", "resources/read", RESOURCE.parameters());
        ResultCache.Key otherMethod = new ResultCache.Key("workspace", "resources/list", RESOURCE.parameters());
        ResultCache.Key otherParameters = new ResultCache.Key("workspace", "resources/read", "repo://other");

        cache.read(RESOURCE, () -> new ResultCache.Loaded<>("value", 10_000));
        assertThat(cache.read(otherServer, () -> new ResultCache.Loaded<>("other", 10_000))
                        .fromCache())
                .isFalse();
        assertThat(cache.read(otherMethod, () -> new ResultCache.Loaded<>("other", 10_000))
                        .fromCache())
                .isFalse();
        assertThat(cache.read(otherParameters, () -> new ResultCache.Loaded<>("other", 10_000))
                        .fromCache())
                .isFalse();
        assertThat(cache.read(RESOURCE, () -> new ResultCache.Loaded<>("miss", 10_000))
                        .fromCache())
                .isTrue();
        assertThat(cache.size()).isEqualTo(4);
    }

    @Test
    void dropsOneKeyOneMethodOrOneServer() {
        FakeClock clock = new FakeClock(0);
        ResultCache cache = new ResultCache(clock);
        ResultCache.Key otherResource = new ResultCache.Key("workspace", "resources/read", "repo://other");
        ResultCache.Key otherServer = new ResultCache.Key("advisory", "resources/read", RESOURCE.parameters());
        for (ResultCache.Key key : List.of(RESOURCE, otherResource, otherServer)) {
            cache.read(key, () -> new ResultCache.Loaded<>("value", 10_000));
        }

        cache.drop(RESOURCE);
        assertThat(cache.size()).isEqualTo(2);
        assertThat(cache.read(RESOURCE, () -> new ResultCache.Loaded<>("new", 10_000))
                        .value())
                .isEqualTo("new");

        cache.drop("workspace", "resources/read");
        assertThat(cache.size()).isEqualTo(1);
        assertThat(cache.read(otherServer, () -> new ResultCache.Loaded<>("miss", 10_000))
                        .fromCache())
                .isTrue();

        cache.clearServerTtlCap("workspace");
        cache.dropServer("advisory");
        assertThat(cache.size()).isZero();
    }

    @Test
    void evictsTheLeastRecentlyUsedPastTwoHundredEntries() {
        FakeClock clock = new FakeClock(0);
        ResultCache cache = new ResultCache(clock);
        for (int i = 0; i < ResultCache.MAX_ENTRIES; i++) {
            int index = i;
            cache.read(new ResultCache.Key("workspace", "resources/read", "u" + i),
                    () -> new ResultCache.Loaded<>(index, 1_000_000));
        }
        // Touch the first entry so it becomes recently used and the second becomes the oldest.
        assertThat(cache.read(new ResultCache.Key("workspace", "resources/read", "u0"),
                        () -> new ResultCache.Loaded<>(-1, 1_000_000))
                        .fromCache())
                .isTrue();
        cache.read(new ResultCache.Key("workspace", "resources/read", "u-new"),
                () -> new ResultCache.Loaded<>(-1, 1_000_000));

        assertThat(cache.size()).isEqualTo(ResultCache.MAX_ENTRIES);
        assertThat(cache.read(new ResultCache.Key("workspace", "resources/read", "u0"),
                        () -> new ResultCache.Loaded<>(-1, 1_000_000))
                        .fromCache())
                .isTrue();
        assertThat(cache.read(new ResultCache.Key("workspace", "resources/read", "u1"),
                        () -> new ResultCache.Loaded<>(-1, 1_000_000))
                        .fromCache())
                .isFalse();
        assertThat(cache.read(new ResultCache.Key("workspace", "resources/read", "u-new"),
                        () -> new ResultCache.Loaded<>(-1, 1_000_000))
                        .fromCache())
                .isTrue();
    }

    @Test
    void twoConcurrentReadsOfTheSameKeyMakeOneLoad() throws Exception {
        ResultCache cache = new ResultCache(new FakeClock(0));
        AtomicInteger loads = new AtomicInteger();
        CountDownLatch loaderStarted = new CountDownLatch(1);
        CountDownLatch releaseLoader = new CountDownLatch(1);
        ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
        try {
            Future<ResultCache.Read<String>> first = executor.submit(() -> cache.read(RESOURCE, () -> {
                loads.incrementAndGet();
                loaderStarted.countDown();
                await(releaseLoader);
                return new ResultCache.Loaded<>("shared", 10_000);
            }));
            assertThat(loaderStarted.await(2, TimeUnit.SECONDS)).isTrue();
            Future<ResultCache.Read<String>> second = executor.submit(() -> cache.read(
                    RESOURCE, () -> {
                        loads.incrementAndGet();
                        return new ResultCache.Loaded<>("second", 10_000);
                    }));
            Thread.sleep(100);
            assertThat(loads).hasValue(1);
            releaseLoader.countDown();

            assertThat(first.get(2, TimeUnit.SECONDS).value()).isEqualTo("shared");
            assertThat(second.get(2, TimeUnit.SECONDS).value()).isEqualTo("shared");
            assertThat(loads).hasValue(1);
            assertThat(cache.read(RESOURCE, () -> new ResultCache.Loaded<>("third", 10_000))
                            .fromCache())
                    .isTrue();
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void doesNotKeepAnError() {
        ResultCache cache = new ResultCache(new FakeClock(0));
        AtomicInteger loads = new AtomicInteger();

        assertThatThrownBy(() -> cache.read(PROMPTS, () -> {
                    loads.incrementAndGet();
                    throw new IllegalStateException("boom");
                }))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("boom");
        assertThat(cache.read(PROMPTS, () -> new ResultCache.Loaded<>(loads.incrementAndGet(), 1000))
                        .fromCache())
                .isFalse();
        assertThat(loads).hasValue(2);
    }

    @Test
    void aNoticeDuringAReadUsesTheOldAnswerOnceAndStartsAFreshReadForLaterCallers() throws Exception {
        ResultCache cache = new ResultCache(new FakeClock(0));
        CountDownLatch oldLoading = new CountDownLatch(1);
        CountDownLatch releaseOld = new CountDownLatch(1);
        ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
        try {
            Future<ResultCache.Read<String>> oldRead = executor.submit(() -> cache.read(RESOURCE, () -> {
                oldLoading.countDown();
                await(releaseOld);
                return new ResultCache.Loaded<>("old", 10_000);
            }));
            assertThat(oldLoading.await(2, TimeUnit.SECONDS)).isTrue();

            cache.drop(RESOURCE);

            ResultCache.Read<String> newRead =
                    cache.read(RESOURCE, () -> new ResultCache.Loaded<>("new", 10_000));
            assertThat(newRead.value()).isEqualTo("new");
            assertThat(newRead.fromCache()).isFalse();

            releaseOld.countDown();
            ResultCache.Read<String> old = oldRead.get(2, TimeUnit.SECONDS);
            assertThat(old.value()).isEqualTo("old");
            assertThat(old.invalidated()).isTrue();

            ResultCache.Read<String> after = cache.read(RESOURCE, () -> new ResultCache.Loaded<>("third", 10_000));
            assertThat(after.value()).isEqualTo("new");
            assertThat(after.fromCache()).isTrue();
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void aBrokenServerCapShortensEveryTtlAndClearingDoesNotReviveOldEntries() {
        FakeClock clock = new FakeClock(0);
        ResultCache cache = new ResultCache(clock);
        AtomicInteger loads = new AtomicInteger();
        for (String method : List.of("prompts/list", "resources/list", "resources/templates/list")) {
            cache.read(new ResultCache.Key("workspace", method, ""),
                    () -> new ResultCache.Loaded<>("value", 600_000));
        }
        cache.read(RESOURCE, () -> new ResultCache.Loaded<>("value", 600_000));
        loads.set(0);

        cache.capServerTtl("workspace", 30_000);
        clock.advance(29_999);
        assertThat(cache.read(RESOURCE, () -> new ResultCache.Loaded<>("miss", 600_000))
                        .fromCache())
                .isTrue();
        clock.advance(1);
        assertThat(cache.read(RESOURCE, () -> new ResultCache.Loaded<>("fresh", 600_000))
                        .fromCache())
                .isFalse();
        ResultCache.Key other = new ResultCache.Key("workspace", "prompts/list", "");
        clock.advance(30_000);
        cache.clearServerTtlCap("workspace");
        assertThat(cache.read(other, () -> new ResultCache.Loaded<>("fresh", 600_000))
                        .fromCache())
                .isFalse();
        assertThat(cache.read(RESOURCE, () -> new ResultCache.Loaded<>("fresh", 600_000))
                        .fromCache())
                .isFalse();
    }

    @Test
    void oneThousandThreadsReadWriteAndDropWithoutLosingInvariants() throws Exception {
        ResultCache cache = new ResultCache(new FakeClock(0));
        int threads = 1000;
        AtomicInteger loads = new AtomicInteger();
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
        try {
            List<Future<?>> futures = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                int id = i;
                futures.add(executor.submit(() -> {
                    await(start);
                    for (int j = 0; j < 100; j++) {
                        ResultCache.Key key = new ResultCache.Key(
                                "server" + (id % 3), "method" + (j % 5), "p" + ((id + j) % 50));
                        ResultCache.Read<Integer> read = cache.read(
                                key, () -> new ResultCache.Loaded<>(loads.incrementAndGet(), 5000));
                        assertThat(read.value()).isNotNull();
                        if ((id + j) % 37 == 0) {
                            cache.drop(key);
                        }
                        if ((id + j) % 101 == 0) {
                            cache.dropServer("server" + (id % 3));
                        }
                        if ((id + j) % 211 == 0) {
                            cache.capServerTtl("server" + (id % 3), 30_000);
                            cache.clearServerTtlCap("server" + (id % 3));
                        }
                    }
                }));
            }
            start.countDown();
            for (Future<?> future : futures) {
                future.get(30, TimeUnit.SECONDS);
            }
        } finally {
            executor.shutdownNow();
        }
        assertThat(cache.size()).isLessThanOrEqualTo(ResultCache.MAX_ENTRIES);
        assertThat(cache.size()).isGreaterThanOrEqualTo(0);
    }

    @Test
    void concurrentLoadsOfManyKeysAllFinish() throws Exception {
        ResultCache cache = new ResultCache(new FakeClock(0));
        ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
        try {
            List<Future<Integer>> futures = IntStream.range(0, 1000)
                    .mapToObj(i -> executor.submit(() -> cache.read(
                                    new ResultCache.Key("s", "m", "p" + (i % 20)),
                                    () -> new ResultCache.Loaded<>(1, 10_000))
                            .value()))
                    .toList();
            for (Future<Integer> future : futures) {
                assertThat(future.get(10, TimeUnit.SECONDS)).isEqualTo(1);
            }
        } finally {
            executor.shutdownNow();
        }
        assertThat(cache.size()).isEqualTo(20);
    }

    private static void await(CountDownLatch latch) {
        try {
            latch.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }
}
