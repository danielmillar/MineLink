package dev.minelink.velocity.config;

import java.net.InetSocketAddress;
import java.util.Objects;

public record DirectBridgeConfig(
    boolean enabled,
    String bindHost,
    int bindPort,
    String targetHost,
    int targetPort,
    int maxConnections,
    int maxConnectionsPerIp
) {

    public static final String DEFAULT_BIND_HOST = "0.0.0.0";
    public static final int DEFAULT_BIND_PORT = 25566;
    public static final int DEFAULT_MAX_CONNECTIONS = 1024;
    public static final int DEFAULT_MAX_CONNECTIONS_PER_IP = 16;
    public static final int MAX_CONNECTION_LIMIT = 65_535;

    public DirectBridgeConfig {
        Objects.requireNonNull(bindHost, "bindHost");
        if (bindHost.isBlank()) {
            throw new IllegalArgumentException("direct-bridge.bind host must not be blank");
        }
        if (bindPort < 1 || bindPort > 65_535) {
            throw new IllegalArgumentException("direct-bridge.bind port must be between 1 and 65535, got " + bindPort);
        }
        if (targetHost != null) {
            if (targetHost.isBlank()) {
                throw new IllegalArgumentException("direct-bridge.target host must not be blank");
            }
            if (targetPort < 1 || targetPort > 65_535) {
                throw new IllegalArgumentException(
                    "direct-bridge.target port must be between 1 and 65535, got " + targetPort
                );
            }
        } else if (targetPort != 0) {
            throw new IllegalArgumentException("direct-bridge.target port must be 0 when targetHost is null");
        }
        if (maxConnections < 0 || maxConnections > MAX_CONNECTION_LIMIT) {
            throw new IllegalArgumentException(
                "direct-bridge.max-connections must be between 0 and " + MAX_CONNECTION_LIMIT + ", got " + maxConnections
            );
        }
        if (maxConnectionsPerIp < 0 || maxConnectionsPerIp > MAX_CONNECTION_LIMIT) {
            throw new IllegalArgumentException(
                "direct-bridge.max-connections-per-ip must be between 0 and " + MAX_CONNECTION_LIMIT
                    + ", got " + maxConnectionsPerIp
            );
        }
    }

    public DirectBridgeConfig(
        boolean enabled,
        String bindHost,
        int bindPort,
        String targetHost,
        int targetPort
    ) {
        this(
            enabled,
            bindHost,
            bindPort,
            targetHost,
            targetPort,
            DEFAULT_MAX_CONNECTIONS,
            DEFAULT_MAX_CONNECTIONS_PER_IP
        );
    }

    public static DirectBridgeConfig disabled() {
        return new DirectBridgeConfig(
            false,
            DEFAULT_BIND_HOST,
            DEFAULT_BIND_PORT,
            null,
            0,
            DEFAULT_MAX_CONNECTIONS,
            DEFAULT_MAX_CONNECTIONS_PER_IP
        );
    }

    public boolean sameEndpoints(DirectBridgeConfig other) {
        if (other == null) {
            return false;
        }
        return enabled == other.enabled
            && bindPort == other.bindPort
            && targetPort == other.targetPort
            && Objects.equals(bindHost, other.bindHost)
            && Objects.equals(targetHost, other.targetHost);
    }

    public boolean hasExplicitTarget() {
        return targetHost != null;
    }

    public InetSocketAddress bindSocketAddress() {
        return new InetSocketAddress(bindHost, bindPort);
    }

    public InetSocketAddress explicitTargetAddress() {
        if (targetHost == null) {
            return null;
        }
        return new InetSocketAddress(targetHost, targetPort);
    }

    public String bindDisplay() {
        return formatHostPort(bindHost, bindPort);
    }

    public String targetDisplay() {
        return targetHost == null ? "auto" : formatHostPort(targetHost, targetPort);
    }

    public static String formatHostPort(String host, int port) {
        if (host.contains(":") && !host.startsWith("[")) {
            return "[" + host + "]:" + port;
        }
        return host + ":" + port;
    }
}
