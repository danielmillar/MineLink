package dev.minelink.velocity.api;

import java.time.Instant;
import java.util.Objects;

/**
 * Immutable snapshot of live authentication attempt metrics for a single upstream.
 */
public record UpstreamSnapshot(
    String upstreamId,
    long matches,
    long misses,
    long errors,
    long sampleCount,
    long averageLatencyMs,
    long p95LatencyMs,
    long lastLatencyMs,
    String lastError,
    Instant lastErrorAt
) {

    public UpstreamSnapshot {
        Objects.requireNonNull(upstreamId, "upstreamId");
    }

    public long totalAttempts() {
        return matches + misses + errors;
    }
}
