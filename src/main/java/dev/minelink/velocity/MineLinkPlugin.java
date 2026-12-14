package dev.minelink.velocity;

import com.google.inject.Inject;
import com.velocitypowered.api.command.CommandManager;
import com.velocitypowered.api.command.CommandMeta;
import com.velocitypowered.api.event.EventManager;
import com.velocitypowered.api.event.Subscribe;
import com.velocitypowered.api.event.connection.DisconnectEvent;
import com.velocitypowered.api.event.connection.PostLoginEvent;
import com.velocitypowered.api.event.proxy.ListenerBoundEvent;
import com.velocitypowered.api.event.proxy.ProxyInitializeEvent;
import com.velocitypowered.api.event.proxy.ProxyReloadEvent;
import com.velocitypowered.api.event.proxy.ProxyShutdownEvent;
import com.velocitypowered.api.network.ListenerType;
import com.velocitypowered.api.plugin.Plugin;
import com.velocitypowered.api.plugin.annotation.DataDirectory;
import com.velocitypowered.api.proxy.Player;
import com.velocitypowered.api.proxy.ProxyServer;
import dev.minelink.velocity.api.MineLinkApi;
import dev.minelink.velocity.api.MineLinkProvider;
import dev.minelink.velocity.api.PlayerUpstreamAuthenticatedEvent;
import dev.minelink.velocity.api.UpstreamSnapshot;
import dev.minelink.velocity.bridge.DirectProxyBridge;
import dev.minelink.velocity.command.MineLinkCommand;
import dev.minelink.velocity.config.DirectBridgeConfig;
import dev.minelink.velocity.config.MineLinkConfig;
import dev.minelink.velocity.relay.HasJoinedRelay;
import dev.minelink.velocity.relay.LocalSessionServer;
import dev.minelink.velocity.relay.UpstreamMetrics;
import dev.minelink.velocity.relay.UpstreamTracker;
import java.io.IOException;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.slf4j.Logger;

@Plugin(
    id = "minelink",
    name = "MineLink",
    version = BuildConstants.VERSION,
    description = "Self-hosted multi-upstream session verifier, PROXY v2 bridge, and auth diagnostics for Velocity (Minehut, MineKeep, Mojang, and custom session servers)",
    authors = {"Daniel Millar"}
)
public final class MineLinkPlugin {

    public static final String SESSION_SERVER_PROPERTY = "mojang.sessionserver";

    public enum Status {
        ACTIVE,
        EXTERNAL_PROPERTY,
        NOT_STARTED
    }

    public record ReloadResult(String error, List<String> warnings) {
        public boolean ok() {
            return error == null;
        }
    }

    private final ProxyServer proxy;
    private final Logger logger;
    private final Path dataDirectory;
    private final AtomicReference<MineLinkConfig> configRef = new AtomicReference<>(MineLinkConfig.defaults());
    private final AtomicBoolean debugEnabled = new AtomicBoolean(false);
    private final AtomicBoolean probeInFlight = new AtomicBoolean(false);
    private final UpstreamTracker upstreamTracker = new UpstreamTracker();
    private final UpstreamMetrics upstreamMetrics = new UpstreamMetrics();
    private final MineLinkApi api = new MineLinkApiImpl();
    private final Object bridgeLock = new Object();

    private volatile HasJoinedRelay relay;
    private volatile LocalSessionServer sessionServer;
    private volatile DirectProxyBridge directBridge;
    private volatile DirectBridgeConfig activeBridgeConfig;
    private volatile InetSocketAddress boundMinecraftAddress;
    private volatile String directBridgeError;
    private volatile Status status = Status.NOT_STARTED;

    @Inject
    public MineLinkPlugin(ProxyServer proxy, Logger logger, @DataDirectory Path dataDirectory) {
        this.proxy = proxy;
        this.logger = logger;
        this.dataDirectory = dataDirectory;
    }

    @Subscribe(priority = Short.MAX_VALUE)
    public void onProxyInitialize(ProxyInitializeEvent event) {
        MineLinkConfig config;
        try {
            config = MineLinkConfig.loadOrCreate(dataDirectory, logger::warn);
        } catch (IOException | IllegalArgumentException e) {
            logger.error("Failed to load MineLink config.toml; plugin will not start: {}", errorMessage(e), e);
            return;
        }
        configRef.set(config);
        debugEnabled.set(config.debug());

        if (!proxy.getConfiguration().isOnlineMode()) {
            logger.warn("Velocity online-mode is false; session verification is bypassed until online-mode = true.");
        }

        String existingProperty = System.getProperty(SESSION_SERVER_PROPERTY);
        if (existingProperty != null && !existingProperty.isBlank()) {
            logger.warn(
                "System property -D{}=... is already set ({}). Leaving it untouched; remove -D{} from your startup flags to use MineLink.",
                SESSION_SERVER_PROPERTY,
                existingProperty,
                SESSION_SERVER_PROPERTY
            );
            this.status = Status.EXTERNAL_PROPERTY;
            registerCommand();
            return;
        }

        try {
            HasJoinedRelay newRelay = new HasJoinedRelay(upstreamMetrics, logger);
            this.relay = newRelay;
            LocalSessionServer newServer = new LocalSessionServer(
                configRef::get,
                newRelay,
                logger,
                debugEnabled::get,
                match -> upstreamTracker.recordPending(match.playerId(), match.upstream())
            );
            this.sessionServer = newServer;
            newServer.start();
        } catch (IOException e) {
            logger.error("Failed to bind local loopback session server on 127.0.0.1", e);
            shutdownResources();
            return;
        }

        LocalSessionServer activeServer = this.sessionServer;
        System.setProperty(SESSION_SERVER_PROPERTY, activeServer.sessionServerUrl());
        this.status = Status.ACTIVE;
        MineLinkProvider.register(this.api);
        registerCommand();

        logger.info(
            "MineLink v{} active on 127.0.0.1:{} (order={})",
            BuildConstants.VERSION,
            activeServer.port(),
            String.join(" -> ", config.order())
        );

        if (config.directBridge().enabled()
            && (config.directBridge().hasExplicitTarget() || boundMinecraftAddress != null)) {
            reconcileDirectBridge(config.directBridge());
        }
    }

    @Subscribe
    public void onListenerBound(ListenerBoundEvent event) {
        if (event.getListenerType() != ListenerType.MINECRAFT) {
            return;
        }
        boundMinecraftAddress = event.getAddress();
        if (status == Status.ACTIVE) {
            DirectBridgeConfig bridgeCfg = configRef.get().directBridge();
            if (bridgeCfg.enabled() && !bridgeCfg.hasExplicitTarget()) {
                reconcileDirectBridge(bridgeCfg);
            }
        }
    }

    @Subscribe
    public void onPostLogin(PostLoginEvent event) {
        if (status != Status.ACTIVE) {
            return;
        }
        Player player = event.getPlayer();
        Optional<UpstreamTracker.Attribution> promoted = upstreamTracker.promoteOnLogin(player.getUniqueId());
        if (promoted.isPresent()) {
            UpstreamTracker.Attribution attr = promoted.get();
            EventManager eventManager = proxy.getEventManager();
            if (eventManager != null) {
                eventManager.fireAndForget(new PlayerUpstreamAuthenticatedEvent(
                    player,
                    player.getUniqueId(),
                    player.getUsername(),
                    attr.upstream(),
                    attr.authenticatedAt()
                ));
            }
        }
    }

    @Subscribe
    public void onDisconnect(DisconnectEvent event) {
        UUID playerId = event.getPlayer().getUniqueId();
        if (event.getLoginStatus() == DisconnectEvent.LoginStatus.CONFLICTING_LOGIN) {
            upstreamTracker.removePending(playerId);
        } else {
            upstreamTracker.removeOnDisconnect(playerId);
        }
    }

    @Subscribe
    public void onProxyReload(ProxyReloadEvent event) {
        ReloadResult result = reloadConfig();
        if (result.ok()) {
            if (status == Status.ACTIVE) {
                logger.info("Reloaded MineLink configuration.");
            } else {
                logger.info("Reloaded MineLink configuration (plugin is currently inactive).");
            }
        } else {
            logger.error("Failed to reload MineLink configuration: {}", result.error());
        }
    }

    @Subscribe
    public void onProxyShutdown(ProxyShutdownEvent event) {
        shutdownResources();
    }

    public ReloadResult reloadConfig() {
        List<String> warnings = new ArrayList<>();
        try {
            MineLinkConfig reloaded = MineLinkConfig.loadOrCreate(dataDirectory, warning -> {
                warnings.add(warning);
                logger.warn(warning);
            });
            configRef.set(reloaded);
            debugEnabled.set(reloaded.debug());
            LocalSessionServer server = this.sessionServer;
            if (server != null) {
                server.resetIpParamWarning();
            }
            HasJoinedRelay currentRelay = this.relay;
            if (currentRelay != null && reloaded.demoteAfterFailures() == 0) {
                currentRelay.clearDemotions();
            }
            if (status == Status.ACTIVE) {
                String bridgeErr = reconcileDirectBridge(reloaded.directBridge());
                if (bridgeErr != null) {
                    warnings.add("Direct bridge failed to start: " + bridgeErr);
                }
            }
            return new ReloadResult(null, List.copyOf(warnings));
        } catch (IOException | IllegalArgumentException e) {
            return new ReloadResult(errorMessage(e), List.copyOf(warnings));
        }
    }

    public MineLinkConfig currentConfig() {
        return configRef.get();
    }

    public Status status() {
        return status;
    }

    public int loopbackPort() {
        LocalSessionServer server = this.sessionServer;
        return server != null ? server.port() : -1;
    }

    public boolean isOnlineMode() {
        return proxy.getConfiguration().isOnlineMode();
    }

    public boolean isDirectBridgeActive() {
        return directBridge != null;
    }

    public InetSocketAddress directBridgeBoundAddress() {
        DirectProxyBridge bridge = this.directBridge;
        return bridge != null ? bridge.boundAddress() : null;
    }

    public InetSocketAddress directBridgeTargetAddress() {
        DirectProxyBridge bridge = this.directBridge;
        return bridge != null ? bridge.targetAddress() : null;
    }

    public int directBridgeActiveConnections() {
        DirectProxyBridge bridge = this.directBridge;
        return bridge != null ? bridge.activeConnections() : 0;
    }

    public long directBridgeRejectedConnections() {
        DirectProxyBridge bridge = this.directBridge;
        return bridge != null ? bridge.rejectedConnections() : 0L;
    }

    public int directBridgeMaxConnections() {
        DirectProxyBridge bridge = this.directBridge;
        return bridge != null ? bridge.maxConnections() : configRef.get().directBridge().maxConnections();
    }

    public int directBridgeMaxConnectionsPerIp() {
        DirectProxyBridge bridge = this.directBridge;
        return bridge != null ? bridge.maxConnectionsPerIp() : configRef.get().directBridge().maxConnectionsPerIp();
    }

    public List<HasJoinedRelay.DemotedUpstream> demotedUpstreams() {
        HasJoinedRelay currentRelay = this.relay;
        if (currentRelay == null) {
            return List.of();
        }
        return currentRelay.demotedUpstreams(configRef.get());
    }

    public String directBridgeError() {
        return directBridgeError;
    }

    public MineLinkApi api() {
        return api;
    }

    public Optional<UpstreamTracker.Attribution> attributionOf(UUID playerId) {
        return upstreamTracker.attributionOf(playerId);
    }

    public Map<String, Integer> onlineCountsByUpstream() {
        return upstreamTracker.onlineCountsByUpstream(configRef.get().order());
    }

    public Map<String, UpstreamSnapshot> upstreamStats() {
        return upstreamMetrics.snapshots(configRef.get().order());
    }

    public boolean isDebugEnabled() {
        return debugEnabled.get();
    }

    public void setDebugEnabled(boolean enabled) {
        debugEnabled.set(enabled);
    }

    public boolean toggleDebug() {
        while (true) {
            boolean current = debugEnabled.get();
            boolean next = !current;
            if (debugEnabled.compareAndSet(current, next)) {
                return next;
            }
        }
    }

    public Optional<Player> findOnlinePlayer(String username) {
        Optional<Player> found = proxy.getPlayer(username);
        return found != null ? found : Optional.empty();
    }

    public List<String> onlinePlayerNames() {
        Collection<Player> players = proxy.getAllPlayers();
        if (players == null || players.isEmpty()) {
            return List.of();
        }
        List<String> names = new ArrayList<>(players.size());
        for (Player player : players) {
            if (player != null && player.getUsername() != null) {
                names.add(player.getUsername());
            }
        }
        return List.copyOf(names);
    }

    /**
     * Starts an asynchronous diagnostic probe against all configured upstreams in {@code order}.
     * Returns empty if another probe is already in flight.
     */
    public Optional<CompletableFuture<List<HasJoinedRelay.ProbeResult>>> startDiagnosticProbe() {
        if (!probeInFlight.compareAndSet(false, true)) {
            return Optional.empty();
        }
        try {
            MineLinkConfig config = configRef.get();
            HasJoinedRelay activeRelay = this.relay;
            if (activeRelay != null) {
                CompletableFuture<List<HasJoinedRelay.ProbeResult>> future =
                    activeRelay.probeAll(config.orderedUpstreams(), config.upstreamTimeoutMs())
                        .whenComplete((ignored, ex) -> probeInFlight.set(false));
                return Optional.of(future);
            }
            HasJoinedRelay tempRelay = new HasJoinedRelay();
            CompletableFuture<List<HasJoinedRelay.ProbeResult>> future =
                tempRelay.probeAll(config.orderedUpstreams(), config.upstreamTimeoutMs())
                    .whenComplete((ignored, ex) -> {
                        probeInFlight.set(false);
                        CompletableFuture.runAsync(tempRelay::close);
                    });
            return Optional.of(future);
        } catch (RuntimeException e) {
            probeInFlight.set(false);
            throw e;
        }
    }

    private final class MineLinkApiImpl implements MineLinkApi {
        @Override
        public Optional<String> upstreamOf(UUID playerId) {
            return upstreamTracker.upstreamOf(playerId);
        }

        @Override
        public Map<String, Integer> onlineCountsByUpstream() {
            return MineLinkPlugin.this.onlineCountsByUpstream();
        }

        @Override
        public Map<String, UpstreamSnapshot> upstreamStats() {
            return MineLinkPlugin.this.upstreamStats();
        }
    }

    private String reconcileDirectBridge(DirectBridgeConfig nextConfig) {
        synchronized (bridgeLock) {
            if (status != Status.ACTIVE) {
                return null;
            }
            if (!nextConfig.enabled()) {
                directBridgeError = null;
                if (directBridge != null) {
                    directBridge.close();
                    directBridge = null;
                    activeBridgeConfig = null;
                    logger.info("Stopped direct PROXY v2 bridge.");
                }
                return null;
            }

            InetSocketAddress bind;
            InetSocketAddress target;
            try {
                bind = resolveBridgeBind(nextConfig);
                target = resolveBridgeTarget(nextConfig);
            } catch (IOException | IllegalStateException e) {
                String msg = errorMessage(e);
                directBridgeError = msg;
                logger.error("Failed to resolve direct bridge address: {}", msg);
                return msg;
            }

            if (directBridge != null
                && nextConfig.sameEndpoints(activeBridgeConfig)
                && target.equals(directBridge.targetAddress())) {
                if (nextConfig.maxConnections() != activeBridgeConfig.maxConnections()
                    || nextConfig.maxConnectionsPerIp() != activeBridgeConfig.maxConnectionsPerIp()) {
                    directBridge.updateLimits(nextConfig.maxConnections(), nextConfig.maxConnectionsPerIp());
                    activeBridgeConfig = nextConfig;
                    logger.info(
                        "Updated direct PROXY v2 bridge limits (max-connections={}, max-connections-per-ip={})",
                        formatLimit(nextConfig.maxConnections()),
                        formatLimit(nextConfig.maxConnectionsPerIp())
                    );
                }
                directBridgeError = null;
                return null;
            }

            if (directBridge != null) {
                directBridge.close();
                directBridge = null;
                activeBridgeConfig = null;
            }

            try {
                DirectProxyBridge started = new DirectProxyBridge(
                    bind,
                    target,
                    nextConfig.maxConnections(),
                    nextConfig.maxConnectionsPerIp(),
                    logger
                );
                started.start();
                directBridge = started;
                activeBridgeConfig = nextConfig;
                directBridgeError = null;
                logger.info(
                    "Direct PROXY v2 bridge listening on {} -> {}",
                    formatSocketAddress(started.boundAddress()),
                    formatSocketAddress(target)
                );
                return null;
            } catch (IOException | RuntimeException e) {
                String msg = errorMessage(e);
                directBridgeError = msg;
                logger.error(
                    "Failed to start direct PROXY v2 bridge on {}: {}",
                    nextConfig.bindDisplay(),
                    msg,
                    e
                );
                return msg;
            }
        }
    }

    private static InetSocketAddress resolveBridgeBind(DirectBridgeConfig cfg) {
        InetSocketAddress bind = cfg.bindSocketAddress();
        if (bind.isUnresolved()) {
            throw new IllegalStateException(
                "Could not resolve direct-bridge.bind host: " + cfg.bindHost()
            );
        }
        return bind;
    }

    private InetSocketAddress resolveBridgeTarget(DirectBridgeConfig cfg) throws IOException {
        if (cfg.hasExplicitTarget()) {
            InetSocketAddress explicit = cfg.explicitTargetAddress();
            if (explicit.isUnresolved()) {
                throw new IllegalStateException(
                    "Could not resolve direct-bridge.target host: " + cfg.targetHost()
                );
            }
            return explicit;
        }
        InetSocketAddress bound = boundMinecraftAddress != null ? boundMinecraftAddress : proxy.getBoundAddress();
        if (bound == null || bound.getPort() <= 0) {
            throw new IllegalStateException(
                "Velocity bound address is unavailable; set direct-bridge.target in config.toml"
            );
        }
        if (bound.isUnresolved()) {
            throw new IllegalStateException(
                "Velocity bound address is unresolved: " + bound.getHostString()
            );
        }
        InetAddress addr = bound.getAddress();
        if (addr != null && addr.isAnyLocalAddress()) {
            InetAddress loopback = addr instanceof Inet6Address
                ? InetAddress.getByName("::1")
                : InetAddress.getByAddress(new byte[] {127, 0, 0, 1});
            return new InetSocketAddress(loopback, bound.getPort());
        }
        return bound;
    }

    private static String formatLimit(int limit) {
        return limit == 0 ? "unlimited" : Integer.toString(limit);
    }

    private static String formatSocketAddress(InetSocketAddress address) {
        InetAddress addr = address.getAddress();
        String host = addr != null ? addr.getHostAddress() : address.getHostString();
        return DirectBridgeConfig.formatHostPort(host, address.getPort());
    }

    private void registerCommand() {
        CommandManager commands = proxy.getCommandManager();
        CommandMeta meta = commands.metaBuilder("minelink")
            .plugin(this)
            .build();
        commands.register(meta, new MineLinkCommand(this));
    }

    private void shutdownResources() {
        status = Status.NOT_STARTED;
        MineLinkProvider.unregister(this.api);
        upstreamTracker.clear();
        upstreamMetrics.reset();
        synchronized (bridgeLock) {
            DirectProxyBridge bridge = this.directBridge;
            this.directBridge = null;
            this.activeBridgeConfig = null;
            this.boundMinecraftAddress = null;
            this.directBridgeError = null;
            if (bridge != null) {
                bridge.close();
            }
        }
        LocalSessionServer server = this.sessionServer;
        this.sessionServer = null;
        if (server != null) {
            server.close();
        }
        HasJoinedRelay currentRelay = this.relay;
        this.relay = null;
        if (currentRelay != null) {
            currentRelay.close();
        }
    }

    private static String errorMessage(Throwable e) {
        String msg = e.getMessage();
        return (msg == null || msg.isBlank()) ? e.getClass().getSimpleName() : msg;
    }
}
