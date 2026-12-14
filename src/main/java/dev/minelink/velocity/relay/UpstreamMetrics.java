package dev.minelink.velocity.relay;

import dev.minelink.velocity.api.UpstreamSnapshot;
import java.time.Clock;
import java.time.Instant;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Thread-safe, bounded-memory per-upstream lookup metrics for real hasJoined attempts.
 */
public final class UpstreamMetrics {

    public static final int LATENCY_WINDOW_SIZE = 64;

    private final Clock clock;
    private final ConcurrentHashMap<String, Bucket> buckets = new ConcurrentHashMap<>();

    public UpstreamMetrics() {
        this(Clock.systemUTC());
    }

    public UpstreamMetrics(Clock clock) {
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    public void recordMatch(String upstreamId, long latencyMs) {
        Objects.requireNonNull(upstreamId, "upstreamId");
        bucket(upstreamId).recordMatch(latencyMs);
    }

    public void recordMiss(String upstreamId, long latencyMs) {
        Objects.requireNonNull(upstreamId, "upstreamId");
        bucket(upstreamId).recordMiss(latencyMs);
    }

    public void recordError(String upstreamId, String reason, long latencyMs) {
        Objects.requireNonNull(upstreamId, "upstreamId");
        String safeReason = (reason == null || reason.isBlank()) ? "unknown error" : reason;
        bucket(upstreamId).recordError(safeReason, clock.instant(), latencyMs);
    }

    public UpstreamSnapshot snapshot(String upstreamId) {
        Objects.requireNonNull(upstreamId, "upstreamId");
        Bucket bucket = buckets.get(upstreamId);
        if (bucket == null) {
            return emptySnapshot(upstreamId);
        }
        return bucket.snapshot(upstreamId);
    }

    public Map<String, UpstreamSnapshot> snapshots(List<String> orderedIds) {
        Objects.requireNonNull(orderedIds, "orderedIds");
        Map<String, UpstreamSnapshot> map = new LinkedHashMap<>(orderedIds.size());
        for (String id : orderedIds) {
            map.put(id, snapshot(id));
        }
        return Collections.unmodifiableMap(map);
    }

    public void reset() {
        buckets.clear();
    }

    private Bucket bucket(String upstreamId) {
        return buckets.computeIfAbsent(upstreamId, ignored -> new Bucket());
    }

    private static UpstreamSnapshot emptySnapshot(String upstreamId) {
        return new UpstreamSnapshot(upstreamId, 0L, 0L, 0L, 0L, 0L, 0L, 0L, null, null);
    }

    private static final class Bucket {
        private long matches;
        private long misses;
        private long errors;
        private long sampleCount;
        private final long[] window = new long[LATENCY_WINDOW_SIZE];
        private int writeIndex;
        private int filled;
        private long lastLatencyMs;
        private String lastError;
        private Instant lastErrorAt;

        synchronized void recordMatch(long latencyMs) {
            matches++;
            recordLatencyLocked(latencyMs);
        }

        synchronized void recordMiss(long latencyMs) {
            misses++;
            recordLatencyLocked(latencyMs);
        }

        synchronized void recordError(String reason, Instant at, long latencyMs) {
            errors++;
            lastError = reason;
            lastErrorAt = at;
            recordLatencyLocked(latencyMs);
        }

        synchronized UpstreamSnapshot snapshot(String upstreamId) {
            long avg = 0L;
            long p95 = 0L;
            if (filled > 0) {
                long[] copy = new long[filled];
                long sum = 0L;
                for (int i = 0; i < filled; i++) {
                    long sample = window[i];
                    copy[i] = sample;
                    sum += sample;
                }
                Arrays.sort(copy);
                avg = Math.round((double) sum / filled);
                int p95Index = Math.max(0, Math.min(filled - 1, (int) Math.ceil(0.95 * filled) - 1));
                p95 = copy[p95Index];
            }
            return new UpstreamSnapshot(
                upstreamId,
                matches,
                misses,
                errors,
                sampleCount,
                avg,
                p95,
                lastLatencyMs,
                lastError,
                lastErrorAt
            );
        }

        private void recordLatencyLocked(long latencyMs) {
            long clamped = Math.max(0L, latencyMs);
            window[writeIndex] = clamped;
            writeIndex = (writeIndex + 1) % LATENCY_WINDOW_SIZE;
            if (filled < LATENCY_WINDOW_SIZE) {
                filled++;
            }
            sampleCount++;
            lastLatencyMs = clamped;
        }
    }
}
