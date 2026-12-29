package io.github.isinghayush007.jarhound.common.diagnostics;

import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import java.util.stream.Collectors;

/**
 * Facts about one unit of work: one agent run or one request to a server.
 *
 * <p>Add values while the work runs, record every downstream call, then log one snapshot at the end:
 *
 * <pre>{@code
 * var diagnostics = new DiagnosticContext();
 * try {
 *     diagnostics.add("task", "list-services");
 *     ...
 * } catch (RuntimeException e) {
 *     diagnostics.fail(e);
 *     throw e;
 * } finally {
 *     logger.log(diagnostics);
 * }
 * }</pre>
 */
public final class DiagnosticContext {

    private final Clock clock;
    private final long startMillis;
    private final Map<String, String> values = new ConcurrentHashMap<>();
    private final ConcurrentLinkedQueue<DownstreamCall> calls = new ConcurrentLinkedQueue<>();
    private final AtomicReference<Status> status = new AtomicReference<>(Status.SUCCESS);
    private final AtomicReference<String> error = new AtomicReference<>();
    private final ConcurrentLinkedQueue<long[]> waits = new ConcurrentLinkedQueue<>();

    public DiagnosticContext() {
        this(Clock.systemUTC());
    }

    public DiagnosticContext(Clock clock) {
        this.clock = Objects.requireNonNull(clock, "clock");
        this.startMillis = clock.millis();
    }

    public void add(String key, Object value) {
        if (key != null && value != null) {
            values.put(key, String.valueOf(value));
        }
    }


    public void increment(String key) {
        if (key != null) {
            values.merge(key, "1", (current, one) -> Long.toString(Long.parseLong(current) + 1));
        }
    }

    /** Measures the time the work waits for the user, which is kept out of downstream and overhead time. */
    public <T> T userWait(Supplier<T> work) {
        long[] interval = {clock.millis(), Long.MAX_VALUE};
        waits.add(interval);
        try {
            return work.get();
        } finally {
            interval[1] = clock.millis();
        }
    }

    public DownstreamCall downstreamCall(String name) {
        var call = new DownstreamCall(Objects.requireNonNull(name, "name"), clock);
        calls.add(call);
        return call;
    }

    public <T> T record(String name, Callable<T> work) throws Exception {
        try (var call = downstreamCall(name)) {
            try {
                return work.call();
            } catch (Exception e) {
                call.fail(e);
                throw e;
            }
        }
    }

    // Records the first failure and marks the run failed; later failures keep the first error.
    public void fail(Throwable failure) {
        error.compareAndSet(null, ErrorText.sanitize(failure));
        status.set(Status.FAILURE);
    }

    public void markPartial() {
        status.compareAndSet(Status.SUCCESS, Status.PARTIAL);
    }

    /** Marks work that was stopped on purpose, such as a question interrupted by the user. */
    public void stop() {
        status.set(Status.STOPPED);
    }

    /** A sorted copy of all added values plus the computed ones. Running calls count up to now. */
    public Map<String, String> snapshot() {
        long now = clock.millis();
        Map<String, String> snapshot = new TreeMap<>(values);

        Map<String, List<DownstreamCall>> callsByName =
                calls.stream().collect(Collectors.groupingBy(DownstreamCall::name));
        callsByName.forEach((name, group) -> addDownstream(snapshot, name, group, now));

        long totalLatency = Math.max(0, now - startMillis);
        long downstreamLatency = downstreamLatency(now);
        long userWait = waitLatency(now);
        Status current = status.get();
        if (current == Status.SUCCESS
                && calls.stream().anyMatch(call -> call.error() != null)) {
            current = Status.PARTIAL;
        }
        snapshot.put("status", current.text);
        if (current == Status.FAILURE && error.get() != null) {
            snapshot.put("error", error.get());
        }
        snapshot.put("total-latency-ms", Long.toString(totalLatency));
        snapshot.put("downstream-latency-ms", Long.toString(downstreamLatency));
        snapshot.put("user-wait-ms", Long.toString(userWait));
        snapshot.put(
                "service-overhead-ms", Long.toString(Math.max(0, totalLatency - downstreamLatency - userWait)));
        return snapshot;
    }

    // Writes the call count, failures, total and max latency under one downstream prefix, and
    // the distinct error messages only when there are any.
    private static void addDownstream(
            Map<String, String> snapshot, String name, List<DownstreamCall> group, long now) {
        String prefix = "downstream-" + name + "-";
        long failures = group.stream().filter(call -> call.error() != null).count();
        long total = group.stream().mapToLong(call -> call.durationMillis(now)).sum();
        long max = group.stream().mapToLong(call -> call.durationMillis(now)).max().orElse(0);
        String errors = group.stream()
                .map(DownstreamCall::error)
                .filter(Objects::nonNull)
                .distinct()
                .sorted()
                .collect(Collectors.joining("; "));

        snapshot.put(prefix + "calls", Long.toString(group.size()));
        snapshot.put(prefix + "failures", Long.toString(failures));
        snapshot.put(prefix + "total-ms", Long.toString(total));
        snapshot.put(prefix + "max-ms", Long.toString(max));
        if (!errors.isEmpty()) {
            snapshot.put(prefix + "errors", errors);
        }
    }

    // Wall-clock time covered by downstream calls, counting overlaps once and running calls up to now.
    private long downstreamLatency(long now) {
        return unionMillis(calls.stream()
                .map(call -> new long[] {call.startMillis(), call.endMillis(now)})
                .toList());
    }

    private long waitLatency(long now) {
        return unionMillis(waits.stream()
                .map(wait -> new long[] {wait[0], Math.min(wait[1], now)})
                .toList());
    }

    private static long unionMillis(List<long[]> intervals) {
        List<long[]> sorted = intervals.stream()
                .sorted((a, b) -> Long.compare(a[0], b[0]))
                .toList();
        long total = 0;
        long start = 0;
        long end = 0;
        boolean open = false;
        for (long[] interval : sorted) {
            long nextStart = interval[0];
            long nextEnd = Math.max(nextStart, interval[1]);
            if (!open) {
                start = nextStart;
                end = nextEnd;
                open = true;
            } else if (nextStart <= end) {
                end = Math.max(end, nextEnd);
            } else {
                total += end - start;
                start = nextStart;
                end = nextEnd;
            }
        }
        return open ? total + end - start : 0;
    }

    private enum Status {
        SUCCESS("Success"),
        PARTIAL("Partial Success"),
        FAILURE("Failure"),
        STOPPED("Stopped");

        private final String text;

        Status(String text) {
            this.text = text;
        }
    }
}