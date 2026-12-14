package dev.minelink.velocity.relay;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import dev.minelink.velocity.api.UpstreamSnapshot;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.ArrayList;
import org.junit.jupiter.api.Test;

class UpstreamMetricsTest {

    @Test
    void tracksCountsLatenciesLastErrorAndOrderedSnapshots() {
        Instant fixed = Instant.parse("2026-06-01T10:15:30Z");
        UpstreamMetrics metrics = new UpstreamMetrics(Clock.fixed(fixed, ZoneOffset.UTC));

        UpstreamSnapshot empty = metrics.snapshot("minehut");
        assertEquals(0L, empty.totalAttempts());
        assertEquals(0L, empty.sampleCount());
        assertNull(empty.lastError());
        assertNull(empty.lastErrorAt());

        metrics.recordMatch("minehut", 20);
        metrics.recordMatch("minehut", 40);
        metrics.recordMiss("minehut", 60);
        metrics.recordError("minehut", "status 502", 80);

        UpstreamSnapshot mh = metrics.snapshot("minehut");
        assertEquals(2L, mh.matches());
        assertEquals(1L, mh.misses());
        assertEquals(1L, mh.errors());
        assertEquals(4L, mh.totalAttempts());
        assertEquals(4L, mh.sampleCount());
        assertEquals(50L, mh.averageLatencyMs());
        assertEquals(80L, mh.p95LatencyMs());
        assertEquals(80L, mh.lastLatencyMs());
        assertEquals("status 502", mh.lastError());
        assertEquals(fixed, mh.lastErrorAt());

        Map<String, UpstreamSnapshot> ordered = metrics.snapshots(List.of("minekeep", "minehut"));
        assertEquals(List.of("minekeep", "minehut"), List.copyOf(ordered.keySet()));
        assertEquals(0L, ordered.get("minekeep").totalAttempts());
        assertEquals(4L, ordered.get("minehut").totalAttempts());
        assertThrows(UnsupportedOperationException.class, () -> ordered.put("x", empty));

        metrics.reset();
        assertEquals(0L, metrics.snapshot("minehut").totalAttempts());
    }

    @Test
    void computesRollingWindowAvgAndP95AndClampsNegativeLatencies() {
        UpstreamMetrics metrics = new UpstreamMetrics();

        // Fill window with 64 high samples (1000ms), then overwrite all 64 with 1..64ms.
        for (int i = 0; i < UpstreamMetrics.LATENCY_WINDOW_SIZE; i++) {
            metrics.recordMiss("minehut", 1000);
        }
        for (int i = 1; i <= UpstreamMetrics.LATENCY_WINDOW_SIZE; i++) {
            metrics.recordMatch("minehut", i);
        }

        UpstreamSnapshot snap = metrics.snapshot("minehut");
        assertEquals(64L, snap.matches());
        assertEquals(64L, snap.misses());
        assertEquals(128L, snap.sampleCount());
        // Average of 1..64 = 32.5 -> rounds to 33
        assertEquals(33L, snap.averageLatencyMs());
        // ceil(0.95 * 64) = ceil(60.8) = 61 -> 61ms
        assertEquals(61L, snap.p95LatencyMs());
        assertEquals(64L, snap.lastLatencyMs());

        metrics.recordError("clamped", "", -50);
        UpstreamSnapshot clamped = metrics.snapshot("clamped");
        assertEquals(0L, clamped.lastLatencyMs());
        assertEquals("unknown error", clamped.lastError());
    }

    @Test
    void handlesConcurrentUpdatesSafely() throws Exception {
        UpstreamMetrics metrics = new UpstreamMetrics();
        ExecutorService pool = Executors.newFixedThreadPool(8);
        try {
            CountDownLatch start = new CountDownLatch(1);
            List<Future<?>> futures = new ArrayList<>();
            for (int t = 0; t < 8; t++) {
                futures.add(pool.submit(() -> {
                    try {
                        start.await(5, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    for (int i = 0; i < 250; i++) {
                        metrics.recordMatch("minehut", i);
                        metrics.recordMiss("minehut", i + 1);
                        metrics.recordError("minehut", "timeout", i + 2);
                        metrics.snapshot("minehut");
                    }
                }));
            }
            start.countDown();
            for (Future<?> f : futures) {
                f.get(10, TimeUnit.SECONDS);
            }
            UpstreamSnapshot snap = metrics.snapshot("minehut");
            assertEquals(2000L, snap.matches());
            assertEquals(2000L, snap.misses());
            assertEquals(2000L, snap.errors());
            assertEquals(6000L, snap.sampleCount());
        } finally {
            pool.shutdownNow();
        }
    }
}
