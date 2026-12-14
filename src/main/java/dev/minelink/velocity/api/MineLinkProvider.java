package dev.minelink.velocity.api;

import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Static entry point for obtaining the active {@link MineLinkApi} instance.
 */
public final class MineLinkProvider {

    private static final AtomicReference<MineLinkApi> INSTANCE = new AtomicReference<>();

    private MineLinkProvider() {}

    /**
     * Returns the active {@link MineLinkApi} instance.
     *
     * @throws IllegalStateException if MineLink is not currently active
     */
    public static MineLinkApi get() {
        MineLinkApi current = INSTANCE.get();
        if (current == null) {
            throw new IllegalStateException("MineLink API is not registered");
        }
        return current;
    }

    /**
     * Returns the active {@link MineLinkApi} instance, or empty if MineLink is inactive.
     */
    public static Optional<MineLinkApi> api() {
        return Optional.ofNullable(INSTANCE.get());
    }

    /**
     * Internal lifecycle hook called by MineLink when activating.
     */
    public static void register(MineLinkApi api) {
        INSTANCE.set(Objects.requireNonNull(api, "api"));
    }

    /**
     * Internal lifecycle hook called by MineLink on shutdown.
     */
    public static void unregister(MineLinkApi expected) {
        INSTANCE.compareAndSet(expected, null);
    }
}
