package dev.minelink.velocity.api;

import com.velocitypowered.api.proxy.Player;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * Fired asynchronously once a player verified through MineLink completes login.
 */
public record PlayerUpstreamAuthenticatedEvent(
    Player player,
    UUID playerId,
    String username,
    String upstream,
    Instant authenticatedAt
) {

    public PlayerUpstreamAuthenticatedEvent {
        Objects.requireNonNull(player, "player");
        Objects.requireNonNull(playerId, "playerId");
        Objects.requireNonNull(username, "username");
        Objects.requireNonNull(upstream, "upstream");
        Objects.requireNonNull(authenticatedAt, "authenticatedAt");
    }
}
