package dev.minelink.velocity.relay;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import dev.minelink.velocity.config.MineLinkConfig;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Supplier;
import org.slf4j.Logger;

public final class LocalSessionServer implements AutoCloseable {

    private static final int MAX_PARAM_LENGTH = 64;
    private static final String HAS_JOINED_SUFFIX = "/session/minecraft/hasJoined";

    private final HttpServer server;
    private final ExecutorService serverExecutor;
    private final HasJoinedRelay relay;
    private final Logger logger;
    private final Supplier<MineLinkConfig> configSupplier;
    private final BooleanSupplier debugSupplier;
    private final Consumer<HasJoinedRelay.Result.Match> onMatch;
    private final String expectedPath;
    private final byte[] expectedPathBytes;
    private final int port;
    private final AtomicBoolean ipParamWarned = new AtomicBoolean(false);

    public LocalSessionServer(
        Supplier<MineLinkConfig> configSupplier,
        HasJoinedRelay relay,
        Logger logger
    ) throws IOException {
        this(configSupplier, relay, logger, () -> configSupplier.get().debug(), match -> {});
    }

    public LocalSessionServer(
        Supplier<MineLinkConfig> configSupplier,
        HasJoinedRelay relay,
        Logger logger,
        BooleanSupplier debugSupplier,
        Consumer<HasJoinedRelay.Result.Match> onMatch
    ) throws IOException {
        this.configSupplier = Objects.requireNonNull(configSupplier, "configSupplier");
        this.relay = Objects.requireNonNull(relay, "relay");
        this.logger = Objects.requireNonNull(logger, "logger");
        this.debugSupplier = Objects.requireNonNull(debugSupplier, "debugSupplier");
        this.onMatch = Objects.requireNonNull(onMatch, "onMatch");

        byte[] tokenBytes = new byte[16];
        new SecureRandom().nextBytes(tokenBytes);
        this.expectedPath = "/" + HexFormat.of().formatHex(tokenBytes) + HAS_JOINED_SUFFIX;
        this.expectedPathBytes = this.expectedPath.getBytes(StandardCharsets.UTF_8);

        InetAddress ipv4Loopback = InetAddress.getByAddress(new byte[] {127, 0, 0, 1});
        this.server = HttpServer.create(new InetSocketAddress(ipv4Loopback, 0), 0);
        this.port = server.getAddress().getPort();

        AtomicInteger idx = new AtomicInteger(1);
        this.serverExecutor = Executors.newFixedThreadPool(
            Math.max(2, Math.min(8, Runtime.getRuntime().availableProcessors())),
            r -> {
                Thread t = new Thread(r, "minelink-loopback-" + idx.getAndIncrement());
                t.setDaemon(true);
                return t;
            }
        );
        this.server.setExecutor(serverExecutor);
        this.server.createContext("/", this::handle);
    }

    public void start() {
        server.start();
    }

    public int port() {
        return port;
    }

    public String sessionServerUrl() {
        return "http://127.0.0.1:" + port + expectedPath;
    }

    public void resetIpParamWarning() {
        ipParamWarned.set(false);
    }

    @Override
    public void close() {
        server.stop(0);
        serverExecutor.shutdownNow();
    }

    private void handle(HttpExchange exchange) {
        try {
            String rawPath = exchange.getRequestURI().getRawPath();
            if (rawPath == null || !MessageDigest.isEqual(
                rawPath.getBytes(StandardCharsets.UTF_8),
                expectedPathBytes
            )) {
                sendEmpty(exchange, 404);
                return;
            }

            if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
                exchange.getResponseHeaders().set("Allow", "GET");
                sendEmpty(exchange, 405);
                return;
            }

            String rawQuery = exchange.getRequestURI().getRawQuery();
            String username = extractValidatedUsername(rawQuery);
            if (username == null) {
                sendEmpty(exchange, 400);
                return;
            }

            String safeUsername = sanitizeForLog(username);
            long startNanos = System.nanoTime();
            MineLinkConfig config = configSupplier.get();
            warnIfUnstrippedIpParam(rawQuery, config);
            relay.fanOut(config.orderedUpstreams(), rawQuery, config)
                .whenCompleteAsync((result, throwable) -> {
                    long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
                    boolean debug = debugSupplier.getAsBoolean();
                    try {
                        if (throwable != null) {
                            logger.warn("Session verification failed: {}", throwable.getMessage());
                            if (debug) {
                                logger.info(
                                    "[debug] hasJoined username={} failed ({}, {}ms)",
                                    safeUsername,
                                    throwable.getMessage(),
                                    elapsedMs
                                );
                            }
                            sendEmpty(exchange, 503);
                        } else if (result instanceof HasJoinedRelay.Result.Match match) {
                            // Record attribution before writing the 200 response so it is guaranteed
                            // visible by the time Velocity fires LoginEvent / PostLoginEvent.
                            onMatch.accept(match);
                            if (debug) {
                                logger.info(
                                    "[debug] hasJoined username={} verified via {} ({}ms)",
                                    safeUsername,
                                    match.upstream(),
                                    elapsedMs
                                );
                            }
                            byte[] body = match.body();
                            exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
                            exchange.getResponseHeaders().set("Cache-Control", "no-store");
                            exchange.getResponseHeaders().set("X-MineLink-Upstream", match.upstream());
                            exchange.sendResponseHeaders(200, body.length);
                            try (OutputStream out = exchange.getResponseBody()) {
                                out.write(body);
                            }
                        } else if (result instanceof HasJoinedRelay.Result.NoMatch) {
                            if (debug) {
                                logger.info(
                                    "[debug] hasJoined username={} no match (204, {}ms)",
                                    safeUsername,
                                    elapsedMs
                                );
                            }
                            sendEmpty(exchange, 204);
                        } else if (result instanceof HasJoinedRelay.Result.Error err) {
                            // Velocity treats 204 as "online mode only" and non-200/204 as "authentication servers are down".
                            logger.warn("Session verification failed ({})", err.summary());
                            if (debug) {
                                logger.info(
                                    "[debug] hasJoined username={} failed ({}, {}ms)",
                                    safeUsername,
                                    err.summary(),
                                    elapsedMs
                                );
                            }
                            sendEmpty(exchange, 503);
                        }
                    } catch (Exception e) {
                        logger.error("Failed writing hasJoined response to Velocity", e);
                        try {
                            exchange.close();
                        } catch (Exception ignored) {
                        }
                    }
                }, serverExecutor);
        } catch (Exception e) {
            logger.error("Failed handling local session request", e);
            try {
                sendEmpty(exchange, 503);
            } catch (IOException ignored) {
                exchange.close();
            }
        }
    }

    private void warnIfUnstrippedIpParam(String rawQuery, MineLinkConfig config) {
        if (ipParamWarned.get() || !HasJoinedRelay.hasIpParam(rawQuery)) {
            return;
        }
        List<String> affected = new ArrayList<>(2);
        for (String id : config.order()) {
            if (("minehut".equals(id) || "minekeep".equals(id))
                && !config.stripIpUpstreams().contains(id)) {
                affected.add(id);
            }
        }
        if (!affected.isEmpty() && ipParamWarned.compareAndSet(false, true)) {
            logger.warn(
                "Velocity is sending &ip= (prevent-client-proxy-connections = true) to {}, which can cause valid players to fail authentication with 204. Either set prevent-client-proxy-connections = false in velocity.toml or add strip-ip-upstreams = [\"minehut\", \"minekeep\"] in plugins/minelink/config.toml.",
                String.join(", ", affected)
            );
        }
    }

    private static void sendEmpty(HttpExchange exchange, int status) throws IOException {
        exchange.getResponseHeaders().set("Cache-Control", "no-store");
        exchange.sendResponseHeaders(status, -1);
        exchange.close();
    }

    private static String extractValidatedUsername(String rawQuery) {
        if (rawQuery == null || rawQuery.isEmpty()) {
            return null;
        }
        String username = null;
        String serverId = null;
        for (String pair : rawQuery.split("&")) {
            if (pair.isEmpty()) {
                continue;
            }
            int eq = pair.indexOf('=');
            String rawKey = eq >= 0 ? pair.substring(0, eq) : pair;
            String rawVal = eq >= 0 ? pair.substring(eq + 1) : "";
            String key;
            String val;
            try {
                key = URLDecoder.decode(rawKey, StandardCharsets.UTF_8);
                val = URLDecoder.decode(rawVal, StandardCharsets.UTF_8);
            } catch (IllegalArgumentException e) {
                return null;
            }
            if ("username".equals(key) && username == null) {
                username = val;
            } else if ("serverId".equals(key) && serverId == null) {
                serverId = val;
            }
        }
        boolean valid = username != null && !username.isEmpty() && username.length() <= MAX_PARAM_LENGTH
            && serverId != null && !serverId.isEmpty() && serverId.length() <= MAX_PARAM_LENGTH;
        return valid ? username : null;
    }

    private static String sanitizeForLog(String value) {
        StringBuilder sb = new StringBuilder(value.length());
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            sb.append((c < 0x20 || c == 0x7F) ? '?' : c);
        }
        return sb.toString();
    }
}
