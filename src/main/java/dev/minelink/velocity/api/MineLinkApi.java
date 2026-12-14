package dev.minelink.velocity.api;

import com.velocitypowered.api.proxy.Player;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Public read-only API for querying MineLink player attribution and live upstream metrics.
 */
public interface MineLinkApi {

    /**
     * Returns the upstream ID that authenticated the given player, if tracked.
     * Also resolves pending attributions during login before {@code PostLoginEvent}.
     */
    Optional<String> upstreamOf(UUID playerId);

    /**
     * Returns the upstream ID that authenticated the given player, if tracked.
     */
    default Optional<String> upstreamOf(Player player) {
        return player == null ? Optional.empty() : upstreamOf(player.getUniqueId());
    }

    /**
     * Returns an immutable snapshot of live online player counts keyed by upstream ID,
     * ordered by configured upstream order (omitting upstreams with zero tracked online players).
     */
    Map<String, Integer> onlineCountsByUpstream();

    /**
     * Returns an immutable snapshot of live per-upstream lookup metrics keyed by upstream ID,
     * ordered by configured upstream order.
     */
    Map<String, UpstreamSnapshot> upstreamStats();
}
