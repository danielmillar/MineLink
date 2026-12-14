package dev.minelink.velocity.relay;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Collections;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Thread-safe tracker correlating hasJoined matches with active online players.
 */
public final class UpstreamTracker {

    public static final Duration DEFAULT_PENDING_TTL = Duration.ofSeconds(30);
    public static final int DEFAULT_MAX_PENDING = 4096;

    public record Attribution(String upstream, Instant authenticatedAt) {
        public Attribution {
            Objects.requireNonNull(upstream, "upstream");
            Objects.requireNonNull(authenticatedAt, "authenticatedAt");
        }
    }

    private final Clock clock;
    private final Duration pendingTtl;
    private final int maxPending;
    private final Object pendingLock = new Object();
    private final Map<UUID, Attribution> pending = new LinkedHashMap<>();
    private final ConcurrentHashMap<UUID, Attribution> active = new ConcurrentHashMap<>();

    public UpstreamTracker() {
        this(Clock.systemUTC(), DEFAULT_PENDING_TTL, DEFAULT_MAX_PENDING);
    }

    public UpstreamTracker(Clock clock, Duration pendingTtl, int maxPending) {
        this.clock = Objects.requireNonNull(clock, "clock");
        this.pendingTtl = Objects.requireNonNull(pendingTtl, "pendingTtl");
        if (pendingTtl.isNegative()) {
            throw new IllegalArgumentException("pendingTtl must not be negative");
        }
        if (maxPending < 1) {
            throw new IllegalArgumentException("maxPending must be at least 1");
        }
        this.maxPending = maxPending;
    }

    public void recordPending(UUID playerId, String upstream) {
        Objects.requireNonNull(playerId, "playerId");
        Objects.requireNonNull(upstream, "upstream");
        Instant now = clock.instant();
        synchronized (pendingLock) {
            evictExpiredLocked(now);
            pending.remove(playerId);
            while (pending.size() >= maxPending) {
                Iterator<Map.Entry<UUID, Attribution>> it = pending.entrySet().iterator();
                if (!it.hasNext()) {
                    break;
                }
                it.next();
                it.remove();
            }
            pending.put(playerId, new Attribution(upstream, now));
        }
    }

    public Optional<Attribution> promoteOnLogin(UUID playerId) {
        Objects.requireNonNull(playerId, "playerId");
        Instant now = clock.instant();
        Attribution matched;
        synchronized (pendingLock) {
            evictExpiredLocked(now);
            matched = pending.remove(playerId);
        }
        if (matched != null) {
            active.put(playerId, matched);
            return Optional.of(matched);
        }
        active.remove(playerId);
        return Optional.empty();
    }

    public void removeOnDisconnect(UUID playerId) {
        Objects.requireNonNull(playerId, "playerId");
        active.remove(playerId);
        synchronized (pendingLock) {
            pending.remove(playerId);
        }
    }

    public void removePending(UUID playerId) {
        Objects.requireNonNull(playerId, "playerId");
        synchronized (pendingLock) {
            pending.remove(playerId);
        }
    }

    public Optional<Attribution> attributionOf(UUID playerId) {
        if (playerId == null) {
            return Optional.empty();
        }
        Attribution current = active.get(playerId);
        if (current != null) {
            return Optional.of(current);
        }
        Instant now = clock.instant();
        synchronized (pendingLock) {
            Attribution candidate = pending.get(playerId);
            if (candidate == null) {
                return Optional.empty();
            }
            if (isExpired(candidate, now)) {
                pending.remove(playerId);
                return Optional.empty();
            }
            return Optional.of(candidate);
        }
    }

    public Optional<String> upstreamOf(UUID playerId) {
        return attributionOf(playerId).map(Attribution::upstream);
    }

    public Map<String, Integer> onlineCountsByUpstream(List<String> configuredOrder) {
        Map<String, Integer> rawCounts = new HashMap<>();
        for (Attribution attr : active.values()) {
            rawCounts.merge(attr.upstream(), 1, Integer::sum);
        }
        if (rawCounts.isEmpty()) {
            return Map.of();
        }

        Map<String, Integer> ordered = new LinkedHashMap<>();
        if (configuredOrder != null) {
            for (String id : configuredOrder) {
                Integer count = rawCounts.remove(id);
                if (count != null && count > 0) {
                    ordered.put(id, count);
                }
            }
        }
        if (!rawCounts.isEmpty()) {
            Map<String, Integer> remainder = new TreeMap<>(rawCounts);
            for (Map.Entry<String, Integer> entry : remainder.entrySet()) {
                if (entry.getValue() > 0) {
                    ordered.put(entry.getKey(), entry.getValue());
                }
            }
        }
        return Collections.unmodifiableMap(ordered);
    }

    public int pendingCount() {
        Instant now = clock.instant();
        synchronized (pendingLock) {
            evictExpiredLocked(now);
            return pending.size();
        }
    }

    public int activeCount() {
        return active.size();
    }

    public void clear() {
        active.clear();
        synchronized (pendingLock) {
            pending.clear();
        }
    }

    private void evictExpiredLocked(Instant now) {
        Iterator<Map.Entry<UUID, Attribution>> it = pending.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<UUID, Attribution> entry = it.next();
            if (isExpired(entry.getValue(), now)) {
                it.remove();
            } else {
                break;
            }
        }
    }

    private boolean isExpired(Attribution attr, Instant now) {
        return !now.isBefore(attr.authenticatedAt().plus(pendingTtl));
    }
}
