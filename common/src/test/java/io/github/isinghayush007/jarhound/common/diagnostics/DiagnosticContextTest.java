package io.github.isinghayush007.jarhound.common.diagnostics;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

import java.io.IOException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;

class DiagnosticContextTest {

    private final MutableClock clock = new MutableClock();
    private final DiagnosticContext context = new DiagnosticContext(clock);

    @Test
    void countsOverlappingCallsOnce() {
        DownstreamCall first = context.downstreamCall("pricing");
        clock.advance(50);
        DownstreamCall second = context.downstreamCall("pricing");
        clock.advance(50);
        first.close();
        clock.advance(50);
        second.close();
        clock.advance(50);

        Map<String, String> snapshot = context.snapshot();

        assertThat(snapshot)
                .containsEntry("downstream-pricing-calls", "2")
                .containsEntry("downstream-pricing-failures", "0")
                .containsEntry("downstream-pricing-total-ms", "200")
                .containsEntry("downstream-pricing-max-ms", "100")
                .containsEntry("total-latency-ms", "200")
                .containsEntry("downstream-latency-ms", "150")
                .containsEntry("service-overhead-ms", "50");
    }

    @Test
    void recordsCallsFromManyThreads() throws Exception {
        List<Callable<Void>> tasks = IntStream.range(0, 2_000)
                .<Callable<Void>>mapToObj(i -> () -> {
                    context.add("key-" + i, i);
                    context.record("worker", () -> null);
                    return null;
                })
                .toList();

        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            executor.invokeAll(tasks);
        }

        assertThat(context.snapshot())
                .containsEntry("downstream-worker-calls", "2000")
                .containsEntry("downstream-worker-failures", "0")
                .containsEntry("key-1999", "1999")
                .containsEntry("status", "Success");
    }

    @Test
    void firstErrorWins() {
        DownstreamCall call = context.downstreamCall("search");
        call.fail("transport failure");
        call.fail("parse failure");
        call.close();
        call.close();

        assertThat(context.snapshot())
                .containsEntry("downstream-search-failures", "1")
                .containsEntry("downstream-search-errors", "transport failure");
    }

    @Test
    void runningCallCountsUpToNow() {
        context.downstreamCall("cache");
        clock.advance(120);

        assertThat(context.snapshot())
                .containsEntry("downstream-cache-total-ms", "120")
                .containsEntry("downstream-cache-max-ms", "120")
                .containsEntry("total-latency-ms", "120")
                .containsEntry("downstream-latency-ms", "120")
                .containsEntry("service-overhead-ms", "0");
    }

    @Test
    void failureUsesRootCauseAndStripsSecretsAndQueryStrings() {
        var failure = new RuntimeException("outer", new IllegalStateException(
                "GET https://api.example.com/v1/things?api_key=sekret&x=1\n"
                        + "Authorization: Bearer abc.def-123 api_key = \"topsecret\""));

        context.fail(failure);

        assertThat(context.snapshot())
                .containsEntry("status", "Failure")
                .containsEntry("error",
                        "GET https://api.example.com/v1/things Authorization: Bearer [redacted] "
                                + "api_key = \"[redacted]\"");
    }

    @Test
    void redactsApiKeysInJsonAndHeaderForms() {
        context.fail(new RuntimeException(
                "{\"apiKey\":\"sk-live-SECRET123\"} "
                        + "{\"api_key\": \"sk-live-SECRET456\"} api_key=plainSECRET"));

        assertThat(context.snapshot().get("error"))
                .isEqualTo("{\"apiKey\":\"[redacted]\"} "
                        + "{\"api_key\": \"[redacted]\"} api_key=[redacted]")
                .doesNotContain("SECRET");
    }

    @Test
    void redactsCutOffJsonApiKey() {
        context.fail(new RuntimeException("{\"apiKey\":\"sk-live-SECRET123"));

        assertThat(context.snapshot().get("error"))
                .isEqualTo("{\"apiKey\":\"[redacted]")
                .doesNotContain("SECRET123");
    }

    @Test
    void stripsQueryStringsFromRelativeRequestTargets() {
        context.fail(new RuntimeException("GET /v1/things?token=SECRET123 failed"));
        assertThat(context.snapshot().get("error"))
                .isEqualTo("GET /v1/things failed")
                .doesNotContain("SECRET123");

        var second = new DiagnosticContext(clock);
        second.fail(new RuntimeException("login?token=SECRET123"));
        assertThat(second.snapshot().get("error")).isEqualTo("login");
    }

    @Test
    void sanitizesLongBodiesWithoutSpacesQuickly() {
        String body = "{\"file\":\"a/b.c\",\"v\":\"1.2.3\"},".repeat(200);

        assertTimeoutPreemptively(Duration.ofSeconds(2), () -> {
            context.fail(new RuntimeException(body));
            assertThat(context.snapshot().get("error")).hasSize(200);
        });
    }

    @Test
    void snapshotDoesNotCountTimeAfterItsInstant() {
        DownstreamCall call = context.downstreamCall("cache");
        clock.advance(150);
        call.close();
        clock.set(100);

        assertThat(context.snapshot())
                .containsEntry("total-latency-ms", "100")
                .containsEntry("downstream-latency-ms", "100")
                .containsEntry("downstream-cache-total-ms", "100")
                .containsEntry("downstream-cache-max-ms", "100");
    }

    @Test
    void errorIsOneLineOfAtMost200Characters() {
        context.fail(new RuntimeException("line one\nline two\r\n" + "x".repeat(300)));

        String error = context.snapshot().get("error");

        assertThat(error)
                .hasSize(200)
                .startsWith("line one line two ")
                .doesNotContain("\n")
                .doesNotContain("\r");
    }

    @Test
    void recordRethrowsTheOriginalException() {
        var failure = new IOException("boom");

        assertThatThrownBy(() -> context.record("lookup", () -> {
            throw failure;
        })).isSameAs(failure);

        assertThat(context.snapshot())
                .containsEntry("downstream-lookup-calls", "1")
                .containsEntry("downstream-lookup-failures", "1")
                .containsEntry("downstream-lookup-errors", "boom");
    }

    @Test
    void failureWinsOverPartial() {
        context.markPartial();
        assertThat(context.snapshot()).containsEntry("status", "Partial Success");

        context.fail(new IllegalStateException("boom"));
        context.markPartial();

        assertThat(context.snapshot()).containsEntry("status", "Failure");
    }

    @Test
    void stoppedWorkHasStoppedStatusEvenWithAStoppedDownstreamCall() {
        DownstreamCall call = context.downstreamCall("llm");
        call.fail("java.lang.InterruptedException");
        call.close();

        context.stop();

        assertThat(context.snapshot())
                .containsEntry("status", "Stopped")
                .containsEntry("downstream-llm-failures", "1")
                .doesNotContainKey("error");
    }

    @Test
    void failedDownstreamCallMakesSuccessPartial() {
        DownstreamCall call = context.downstreamCall("search");
        call.fail("boom");
        call.close();

        assertThat(context.snapshot())
                .containsEntry("status", "Partial Success")
                .containsEntry("downstream-search-failures", "1")
                .doesNotContainKey("error");
    }

    @Test
    void failedDownstreamCallKeepsFailure() {
        context.fail(new IllegalStateException("question failed"));
        DownstreamCall call = context.downstreamCall("search");
        call.fail("boom");
        call.close();

        assertThat(context.snapshot())
                .containsEntry("status", "Failure")
                .containsEntry("error", "question failed");
    }

    @Test
    void addIgnoresNullValues() {
        context.add("present", "yes");
        context.add("absent", null);

        assertThat(context.snapshot())
                .containsEntry("present", "yes")
                .doesNotContainKey("absent");
    }

    @Test
    void userWaitIsNeitherDownstreamNorServiceOverhead() {
        DownstreamCall call = context.downstreamCall("search");
        clock.advance(50);
        call.close();

        String result = context.userWait(() -> {
            clock.advance(200);
            return "done";
        });
        clock.advance(20);

        assertThat(result).isEqualTo("done");
        assertThat(context.snapshot())
                .containsEntry("total-latency-ms", "270")
                .containsEntry("downstream-latency-ms", "50")
                .containsEntry("user-wait-ms", "200")
                .containsEntry("service-overhead-ms", "20");
    }

    @Test
    void overlappingUserWaitsCountOnce() {
        context.userWait(() -> {
            clock.advance(50);
            context.userWait(() -> {
                clock.advance(100);
                return null;
            });
            clock.advance(50);
            return null;
        });

        assertThat(context.snapshot())
                .containsEntry("total-latency-ms", "200")
                .containsEntry("user-wait-ms", "200")
                .containsEntry("service-overhead-ms", "0");
    }

    @Test
    void incrementCountsValuesStartingFromMissingKey() {
        context.increment("approvals");
        context.increment("approvals");

        assertThat(context.snapshot()).containsEntry("approvals", "2");
    }

    private static final class MutableClock extends Clock {
        private long millis;

        void advance(long amount) {
            millis += amount;
        }

        void set(long value) {
            millis = value;
        }

        @Override
        public long millis() {
            return millis;
        }

        @Override
        public Instant instant() {
            return Instant.ofEpochMilli(millis);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }
    }
}