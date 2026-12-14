package dev.minelink.velocity.relay;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;
import org.slf4j.Logger;

final class UpstreamHealthTracker {

    private static final class State {
        int consecutiveFailures;
        boolean demoted;
        long demotedUntilNanos;
    }

    private final Logger logger;
    private final LongSupplier nanoClock;
    private final Map<String, State> states = new HashMap<>();

    UpstreamHealthTracker(Logger logger, LongSupplier nanoClock) {
        this.logger = Objects.requireNonNull(logger, "logger");
        this.nanoClock = Objects.requireNonNull(nanoClock, "nanoClock");
    }

    synchronized List<Upstream> orderUpstreams(List<Upstream> configured, int demoteAfterFailures) {
        if (demoteAfterFailures <= 0) {
            states.clear();
            return configured;
        }
        if (states.isEmpty() || configured.size() <= 1) {
            return configured;
        }
        long now = nanoClock.getAsLong();
        List<Upstream> healthy = null;
        List<Upstream> demoted = null;
        for (int i = 0; i < configured.size(); i++) {
            Upstream upstream = configured.get(i);
            if (isActivelyDemotedLocked(upstream.id(), demoteAfterFailures, now)) {
                if (demoted == null) {
                    healthy = new ArrayList<>(configured.size());
                    for (int j = 0; j < i; j++) {
                        healthy.add(configured.get(j));
                    }
                    demoted = new ArrayList<>();
                }
                demoted.add(upstream);
            } else if (healthy != null) {
                healthy.add(upstream);
            }
        }
        if (demoted == null) {
            return configured;
        }
        healthy.addAll(demoted);
        return List.copyOf(healthy);
    }

    synchronized void recordSuccess(String upstreamId, int demoteAfterFailures) {
        if (demoteAfterFailures <= 0) {
            states.clear();
            return;
        }
        State removed = states.remove(upstreamId);
        if (removed != null && removed.demoted) {
            logger.info("Upstream '{}' recovered; restored to configured priority.", upstreamId);
        }
    }

    synchronized void recordFailure(
        String upstreamId,
        String reason,
        int demoteAfterFailures,
        int demoteCooldownMs
    ) {
        if (demoteAfterFailures <= 0) {
            states.clear();
            return;
        }
        long now = nanoClock.getAsLong();
        State state = states.computeIfAbsent(upstreamId, k -> new State());
        boolean wasActivelyDemoted = state.demoted && (now - state.demotedUntilNanos < 0);
        state.consecutiveFailures++;
        if (state.consecutiveFailures >= demoteAfterFailures && !wasActivelyDemoted) {
            state.demoted = true;
            state.demotedUntilNanos = now + TimeUnit.MILLISECONDS.toNanos(Math.max(1L, demoteCooldownMs));
            logger.warn(
                "Demoting upstream '{}' for {}ms after {} consecutive failures (last: {}).",
                upstreamId,
                demoteCooldownMs,
                state.consecutiveFailures,
                reason
            );
        }
    }

    synchronized List<HasJoinedRelay.DemotedUpstream> demotedUpstreams(List<String> order, int demoteAfterFailures) {
        if (demoteAfterFailures <= 0) {
            states.clear();
            return List.of();
        }
        if (states.isEmpty()) {
            return List.of();
        }
        long now = nanoClock.getAsLong();
        List<HasJoinedRelay.DemotedUpstream> result = new ArrayList<>();
        for (String id : order) {
            State state = states.get(id);
            if (state != null && state.demoted && state.consecutiveFailures >= demoteAfterFailures) {
                long remainingNanos = state.demotedUntilNanos - now;
                if (remainingNanos > 0) {
                    long remainingMs = Math.max(1L, TimeUnit.NANOSECONDS.toMillis(remainingNanos));
                    result.add(new HasJoinedRelay.DemotedUpstream(id, remainingMs));
                }
            }
        }
        return List.copyOf(result);
    }

    synchronized void clear() {
        states.clear();
    }

    private boolean isActivelyDemotedLocked(String upstreamId, int demoteAfterFailures, long now) {
        State state = states.get(upstreamId);
        return state != null
            && state.demoted
            && state.consecutiveFailures >= demoteAfterFailures
            && (now - state.demotedUntilNanos < 0);
    }
}
