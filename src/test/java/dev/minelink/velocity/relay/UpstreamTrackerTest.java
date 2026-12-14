package dev.minelink.velocity.relay;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

class UpstreamTrackerTest {

    private static final class MutableClock extends Clock {
        private final AtomicReference<Instant> current;

        MutableClock(Instant initial) {
            this.current = new AtomicReference<>(initial);
        }

        void advance(Duration delta) {
            current.updateAndGet(t -> t.plus(delta));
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
            return current.get();
        }
    }

    @Test
    void tracksPendingPromotionActiveCountsAndDisconnectLifecycle() {
        Instant t0 = Instant.parse("2026-01-01T12:00:00Z");
        MutableClock clock = new MutableClock(t0);
        UpstreamTracker tracker = new UpstreamTracker(clock, Duration.ofSeconds(30), 64);

        UUID u1 = UUID.randomUUID();
        UUID u2 = UUID.randomUUID();
        UUID u3 = UUID.randomUUID();

        tracker.recordPending(u1, "minehut");
        assertEquals(Optional.of("minehut"), tracker.upstreamOf(u1));
        assertEquals(1, tracker.pendingCount());
        assertEquals(0, tracker.activeCount());
        assertTrue(tracker.onlineCountsByUpstream(List.of("minehut", "minekeep")).isEmpty());

        clock.advance(Duration.ofSeconds(2));
        Optional<UpstreamTracker.Attribution> promoted = tracker.promoteOnLogin(u1);
        assertTrue(promoted.isPresent());
        assertEquals("minehut", promoted.get().upstream());
        assertEquals(t0, promoted.get().authenticatedAt());
        assertEquals(0, tracker.pendingCount());
        assertEquals(1, tracker.activeCount());

        tracker.recordPending(u2, "minekeep");
        tracker.promoteOnLogin(u2);
        tracker.recordPending(u3, "minehut");
        tracker.promoteOnLogin(u3);

        Map<String, Integer> counts = tracker.onlineCountsByUpstream(List.of("minekeep", "minehut"));
        assertEquals(List.of("minekeep", "minehut"), List.copyOf(counts.keySet()));
        assertEquals(1, counts.get("minekeep"));
        assertEquals(2, counts.get("minehut"));

        // Active upstreams removed from config order still appear after configured upstreams.
        Map<String, Integer> reordered = tracker.onlineCountsByUpstream(List.of("mojang"));
        assertEquals(List.of("minehut", "minekeep"), List.copyOf(reordered.keySet()));

        // Conflicting login disconnect clears pending only, preserving existing active session.
        tracker.recordPending(u1, "minekeep");
        assertEquals(Optional.of("minehut"), tracker.upstreamOf(u1));
        tracker.removePending(u1);
        assertEquals(0, tracker.pendingCount());
        assertEquals(Optional.of("minehut"), tracker.upstreamOf(u1));

        // Normal disconnect clears active tracking.
        tracker.removeOnDisconnect(u1);
        assertTrue(tracker.upstreamOf(u1).isEmpty());
        assertEquals(2, tracker.activeCount());

        // Login without pending match (e.g., offline-mode rejoin) clears stale active attribution.
        assertTrue(tracker.promoteOnLogin(u2).isEmpty());
        assertTrue(tracker.upstreamOf(u2).isEmpty());

        tracker.clear();
        assertEquals(0, tracker.activeCount());
        assertEquals(0, tracker.pendingCount());
    }

    @Test
    void expiresPendingEntriesAfterTtlAndBoundsCapacity() {
        Instant t0 = Instant.parse("2026-01-01T12:00:00Z");
        MutableClock clock = new MutableClock(t0);
        UpstreamTracker tracker = new UpstreamTracker(clock, Duration.ofSeconds(30), 3);

        UUID u1 = UUID.randomUUID();
        UUID u2 = UUID.randomUUID();
        UUID u3 = UUID.randomUUID();
        UUID u4 = UUID.randomUUID();

        tracker.recordPending(u1, "minehut");
        clock.advance(Duration.ofSeconds(10));
        tracker.recordPending(u2, "minekeep");
        clock.advance(Duration.ofSeconds(10));
        tracker.recordPending(u3, "minehut");
        assertEquals(3, tracker.pendingCount());

        // Recording a 4th pending entry evicts oldest (u1).
        tracker.recordPending(u4, "mojang");
        assertEquals(3, tracker.pendingCount());
        assertTrue(tracker.upstreamOf(u1).isEmpty());
        assertEquals(Optional.of("minekeep"), tracker.upstreamOf(u2));
        assertEquals(Optional.of("minehut"), tracker.upstreamOf(u3));
        assertEquals(Optional.of("mojang"), tracker.upstreamOf(u4));

        // Advance 20s -> u2 (inserted at t0+10s, expires at t0+40s) is now expired; u3 & u4 remain valid.
        clock.advance(Duration.ofSeconds(20));
        assertTrue(tracker.upstreamOf(u2).isEmpty());
        assertTrue(tracker.promoteOnLogin(u2).isEmpty());
        assertEquals(Optional.of("minehut"), tracker.upstreamOf(u3));
        assertEquals(2, tracker.pendingCount());

        // Advance 10s -> u3 and u4 expire.
        clock.advance(Duration.ofSeconds(10));
        assertEquals(0, tracker.pendingCount());
        assertTrue(tracker.upstreamOf(u3).isEmpty());
        assertTrue(tracker.upstreamOf(u4).isEmpty());
    }

    @Test
    void handlesConcurrentPendingPromotionAndDisconnects() throws Exception {
        UpstreamTracker tracker = new UpstreamTracker();
        ExecutorService pool = Executors.newFixedThreadPool(8);
        try {
            CountDownLatch start = new CountDownLatch(1);
            List<Future<?>> futures = new ArrayList<>();
            for (int t = 0; t < 8; t++) {
                final String upstream = (t % 2 == 0) ? "minehut" : "minekeep";
                futures.add(pool.submit(() -> {
                    try {
                        start.await(5, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    for (int i = 0; i < 200; i++) {
                        UUID id = UUID.randomUUID();
                        tracker.recordPending(id, upstream);
                        tracker.upstreamOf(id);
                        tracker.promoteOnLogin(id);
                        tracker.onlineCountsByUpstream(List.of("minehut", "minekeep"));
                        tracker.removeOnDisconnect(id);
                    }
                }));
            }
            start.countDown();
            for (Future<?> f : futures) {
                f.get(10, TimeUnit.SECONDS);
            }
            assertEquals(0, tracker.activeCount());
            assertEquals(0, tracker.pendingCount());
        } finally {
            pool.shutdownNow();
        }
    }
}
