package dev.minelink.velocity.bridge;

import dev.minelink.velocity.config.DirectBridgeConfig;
import java.io.IOException;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.StandardSocketOptions;
import java.net.UnknownHostException;
import java.nio.ByteBuffer;
import java.nio.channels.CancelledKeyException;
import java.nio.channels.SelectionKey;
import java.nio.channels.Selector;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.util.Iterator;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;
import org.slf4j.Logger;

public final class DirectProxyBridge implements AutoCloseable {

    private static final int BUFFER_SIZE = 16 * 1024;
    private static final int DISCARD_BUFFER_SIZE = 4 * 1024;
    private static final long DEFAULT_CONNECT_TIMEOUT_MS = 3_000;
    private static final long DEFAULT_DRAIN_TIMEOUT_MS = 5_000;
    private static final long DEFAULT_WRITE_STALL_TIMEOUT_MS = 30_000;
    private static final long MAX_TIMED_SELECT_MS = 250;
    static final long REJECTION_LOG_INTERVAL_NANOS = TimeUnit.SECONDS.toNanos(10);

    private final InetSocketAddress boundAddress;
    private final InetSocketAddress targetAddress;
    private final long connectTimeoutNanos;
    private final long drainTimeoutNanos;
    private final long writeStallTimeoutNanos;
    private final long timedSelectMs;
    private final LongSupplier logClock;
    private final Logger logger;
    private final ServerSocketChannel serverChannel;
    private final Selector selector;
    private final ByteBuffer discardBuffer = ByteBuffer.allocate(DISCARD_BUFFER_SIZE);
    private final Set<Tunnel> tunnels = ConcurrentHashMap.newKeySet();
    private final ConcurrentHashMap<InetAddress, Integer> connectionsPerIp = new ConcurrentHashMap<>();
    private final AtomicLong rejectedConnections = new AtomicLong();
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private final Thread worker;
    private volatile int maxConnections;
    private volatile int maxConnectionsPerIp;
    private boolean loggedGlobalRejection;
    private long lastGlobalRejectionLogNanos;
    private long suppressedGlobalRejections;
    private boolean loggedPerIpRejection;
    private long lastPerIpRejectionLogNanos;
    private long suppressedPerIpRejections;

    public DirectProxyBridge(
        InetSocketAddress bindAddress,
        InetSocketAddress targetAddress,
        Logger logger
    ) throws IOException {
        this(
            bindAddress,
            targetAddress,
            DirectBridgeConfig.DEFAULT_MAX_CONNECTIONS,
            DirectBridgeConfig.DEFAULT_MAX_CONNECTIONS_PER_IP,
            logger
        );
    }

    public DirectProxyBridge(
        InetSocketAddress bindAddress,
        InetSocketAddress targetAddress,
        int maxConnections,
        int maxConnectionsPerIp,
        Logger logger
    ) throws IOException {
        this(
            bindAddress,
            targetAddress,
            DEFAULT_CONNECT_TIMEOUT_MS,
            DEFAULT_DRAIN_TIMEOUT_MS,
            DEFAULT_WRITE_STALL_TIMEOUT_MS,
            maxConnections,
            maxConnectionsPerIp,
            System::nanoTime,
            logger
        );
    }

    DirectProxyBridge(
        InetSocketAddress bindAddress,
        InetSocketAddress targetAddress,
        long connectTimeoutMs,
        long drainTimeoutMs,
        long writeStallTimeoutMs,
        Logger logger
    ) throws IOException {
        this(
            bindAddress,
            targetAddress,
            connectTimeoutMs,
            drainTimeoutMs,
            writeStallTimeoutMs,
            DirectBridgeConfig.DEFAULT_MAX_CONNECTIONS,
            DirectBridgeConfig.DEFAULT_MAX_CONNECTIONS_PER_IP,
            System::nanoTime,
            logger
        );
    }

    DirectProxyBridge(
        InetSocketAddress bindAddress,
        InetSocketAddress targetAddress,
        long connectTimeoutMs,
        long drainTimeoutMs,
        long writeStallTimeoutMs,
        int maxConnections,
        int maxConnectionsPerIp,
        LongSupplier logClock,
        Logger logger
    ) throws IOException {
        Objects.requireNonNull(bindAddress, "bindAddress");
        this.targetAddress = Objects.requireNonNull(targetAddress, "targetAddress");
        if (bindAddress.isUnresolved()) {
            throw new IllegalArgumentException("Unresolved bind address: " + bindAddress.getHostString());
        }
        if (targetAddress.isUnresolved()) {
            throw new IllegalArgumentException("Unresolved target address: " + targetAddress.getHostString());
        }
        validateLimit("maxConnections", maxConnections);
        validateLimit("maxConnectionsPerIp", maxConnectionsPerIp);
        this.maxConnections = maxConnections;
        this.maxConnectionsPerIp = maxConnectionsPerIp;
        this.logClock = Objects.requireNonNull(logClock, "logClock");
        long clampedConnectMs = Math.max(100, connectTimeoutMs);
        long clampedDrainMs = Math.max(100, drainTimeoutMs);
        long clampedWriteStallMs = Math.max(100, writeStallTimeoutMs);
        this.connectTimeoutNanos = TimeUnit.MILLISECONDS.toNanos(clampedConnectMs);
        this.drainTimeoutNanos = TimeUnit.MILLISECONDS.toNanos(clampedDrainMs);
        this.writeStallTimeoutNanos = TimeUnit.MILLISECONDS.toNanos(clampedWriteStallMs);
        long minTimeoutMs = Math.min(clampedConnectMs, Math.min(clampedDrainMs, clampedWriteStallMs));
        this.timedSelectMs = Math.min(MAX_TIMED_SELECT_MS, Math.max(25, minTimeoutMs / 2));
        this.logger = Objects.requireNonNull(logger, "logger");

        ServerSocketChannel server = null;
        Selector sel = null;
        try {
            server = ServerSocketChannel.open();
            server.setOption(StandardSocketOptions.SO_REUSEADDR, true);
            server.bind(bindAddress);
            server.configureBlocking(false);

            sel = Selector.open();
            server.register(sel, SelectionKey.OP_ACCEPT);

            this.serverChannel = server;
            this.selector = sel;
            this.boundAddress = (InetSocketAddress) server.getLocalAddress();
        } catch (IOException | RuntimeException e) {
            closeQuietly(sel);
            closeQuietly(server);
            throw e;
        }

        this.worker = new Thread(this::eventLoop, "minelink-direct-bridge");
        this.worker.setDaemon(true);
    }

    public void start() {
        if (!closed.get()) {
            worker.start();
        }
    }

    public InetSocketAddress boundAddress() {
        return boundAddress;
    }

    public InetSocketAddress targetAddress() {
        return targetAddress;
    }

    public int port() {
        return boundAddress.getPort();
    }

    public int activeConnections() {
        return tunnels.size();
    }

    public long rejectedConnections() {
        return rejectedConnections.get();
    }

    public int maxConnections() {
        return maxConnections;
    }

    public int maxConnectionsPerIp() {
        return maxConnectionsPerIp;
    }

    public void updateLimits(int maxConnections, int maxConnectionsPerIp) {
        validateLimit("maxConnections", maxConnections);
        validateLimit("maxConnectionsPerIp", maxConnectionsPerIp);
        this.maxConnections = maxConnections;
        this.maxConnectionsPerIp = maxConnectionsPerIp;
    }

    int activeConnectionsForIp(InetAddress address) {
        return connectionsPerIp.getOrDefault(normalizeAddress(address), 0);
    }

    int trackedIpCount() {
        return connectionsPerIp.size();
    }

    static InetAddress normalizeAddress(InetAddress address) {
        Objects.requireNonNull(address, "address");
        byte[] ipv4 = ProxyProtocolV2.toIpv4OrNull(address);
        if (ipv4 != null) {
            if (address instanceof Inet4Address) {
                return address;
            }
            try {
                return InetAddress.getByAddress(ipv4);
            } catch (UnknownHostException e) {
                throw new AssertionError(e);
            }
        }
        return address;
    }

    private static void validateLimit(String name, int value) {
        if (value < 0 || value > DirectBridgeConfig.MAX_CONNECTION_LIMIT) {
            throw new IllegalArgumentException(
                name + " must be between 0 and " + DirectBridgeConfig.MAX_CONNECTION_LIMIT + ", got " + value
            );
        }
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        selector.wakeup();
        if (worker.isAlive() && Thread.currentThread() != worker) {
            try {
                worker.join(2_000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        cleanupAll();
    }

    private void eventLoop() {
        try {
            while (!closed.get()) {
                boolean hasTimedWork = hasTimedTunnels();
                if (hasTimedWork) {
                    selector.select(timedSelectMs);
                } else {
                    selector.select();
                }

                if (closed.get()) {
                    break;
                }

                Iterator<SelectionKey> it = selector.selectedKeys().iterator();
                while (it.hasNext()) {
                    SelectionKey key = it.next();
                    it.remove();
                    if (!key.isValid()) {
                        continue;
                    }
                    try {
                        if (key.isAcceptable()) {
                            acceptClient();
                        } else {
                            Tunnel tunnel = (Tunnel) key.attachment();
                            if (tunnel != null) {
                                tunnel.handle(key);
                            }
                        }
                    } catch (CancelledKeyException ignored) {
                    } catch (Exception e) {
                        Object att = key.attachment();
                        if (att instanceof Tunnel tunnel) {
                            tunnel.close();
                        } else {
                            logger.warn("Direct bridge error: {}", e.getMessage());
                        }
                    }
                }

                if (hasTimedWork) {
                    expireDeadlines();
                }
            }
        } catch (IOException e) {
            if (!closed.get()) {
                logger.error("Direct bridge event loop stopped unexpectedly", e);
            }
        } finally {
            cleanupAll();
        }
    }

    private void acceptClient() {
        while (!closed.get()) {
            SocketChannel client;
            try {
                client = serverChannel.accept();
            } catch (IOException e) {
                if (!closed.get()) {
                    logger.warn("Direct bridge accept failed: {}", e.getMessage());
                }
                return;
            }
            if (client == null) {
                return;
            }
            openTunnel(client);
        }
    }

    private void openTunnel(SocketChannel client) {
        SocketChannel backend = null;
        InetAddress remoteIp = null;
        boolean counted = false;
        Tunnel tunnel = null;
        try {
            InetSocketAddress remote = (InetSocketAddress) client.getRemoteAddress();
            InetSocketAddress local = (InetSocketAddress) client.getLocalAddress();
            if (remote == null || remote.getAddress() == null || local == null || local.getAddress() == null) {
                closeQuietly(client);
                return;
            }
            remoteIp = normalizeAddress(remote.getAddress());

            int globalLimit = maxConnections;
            if (globalLimit > 0 && tunnels.size() >= globalLimit) {
                rejectedConnections.incrementAndGet();
                logRejection(true, remoteIp, globalLimit);
                closeQuietly(client);
                return;
            }

            int perIpLimit = maxConnectionsPerIp;
            if (!tryAcquireIpSlot(remoteIp, perIpLimit)) {
                rejectedConnections.incrementAndGet();
                logRejection(false, remoteIp, perIpLimit);
                closeQuietly(client);
                return;
            }
            counted = true;

            client.configureBlocking(false);
            client.setOption(StandardSocketOptions.TCP_NODELAY, true);

            byte[] proxyHeader = ProxyProtocolV2.encode(remote, local);

            backend = SocketChannel.open();
            backend.configureBlocking(false);
            backend.setOption(StandardSocketOptions.TCP_NODELAY, true);

            boolean connected = backend.connect(targetAddress);
            tunnel = new Tunnel(
                client,
                backend,
                remoteIp,
                proxyHeader,
                !connected,
                System.nanoTime() + connectTimeoutNanos
            );
            tunnels.add(tunnel);
            tunnel.register();
        } catch (IOException | RuntimeException e) {
            logger.debug("Direct bridge failed to open tunnel to {}: {}", targetAddress, e.getMessage());
            if (tunnel != null) {
                tunnel.close();
            } else {
                if (counted) {
                    releaseIpSlot(remoteIp);
                }
                closeQuietly(client);
                closeQuietly(backend);
            }
        }
    }

    private boolean tryAcquireIpSlot(InetAddress ip, int limit) {
        boolean[] acquired = {false};
        connectionsPerIp.compute(ip, (k, current) -> {
            int count = current == null ? 0 : current;
            if (limit > 0 && count >= limit) {
                return current;
            }
            acquired[0] = true;
            return count + 1;
        });
        return acquired[0];
    }

    private void releaseIpSlot(InetAddress ip) {
        connectionsPerIp.computeIfPresent(ip, (k, current) -> current <= 1 ? null : current - 1);
    }

    private void logRejection(boolean global, InetAddress remoteIp, int limit) {
        long now = logClock.getAsLong();
        if (global) {
            if (loggedGlobalRejection && now - lastGlobalRejectionLogNanos < REJECTION_LOG_INTERVAL_NANOS) {
                suppressedGlobalRejections++;
                return;
            }
            long suppressed = suppressedGlobalRejections;
            suppressedGlobalRejections = 0;
            loggedGlobalRejection = true;
            lastGlobalRejectionLogNanos = now;
            if (suppressed > 0) {
                logger.warn(
                    "Direct bridge rejected connection from {} (global limit {} reached; {} additional rejected since last log).",
                    remoteIp.getHostAddress(),
                    limit,
                    suppressed
                );
            } else {
                logger.warn(
                    "Direct bridge rejected connection from {} (global limit {} reached).",
                    remoteIp.getHostAddress(),
                    limit
                );
            }
        } else {
            if (loggedPerIpRejection && now - lastPerIpRejectionLogNanos < REJECTION_LOG_INTERVAL_NANOS) {
                suppressedPerIpRejections++;
                return;
            }
            long suppressed = suppressedPerIpRejections;
            suppressedPerIpRejections = 0;
            loggedPerIpRejection = true;
            lastPerIpRejectionLogNanos = now;
            if (suppressed > 0) {
                logger.warn(
                    "Direct bridge rejected connection from {} (per-IP limit {} reached; {} additional rejected since last log).",
                    remoteIp.getHostAddress(),
                    limit,
                    suppressed
                );
            } else {
                logger.warn(
                    "Direct bridge rejected connection from {} (per-IP limit {} reached).",
                    remoteIp.getHostAddress(),
                    limit
                );
            }
        }
    }

    private boolean hasTimedTunnels() {
        for (Tunnel tunnel : tunnels) {
            if (tunnel.connecting || tunnel.backendEof || tunnel.clientWriteStalled) {
                return true;
            }
        }
        return false;
    }

    private void expireDeadlines() {
        long now = System.nanoTime();
        for (Tunnel tunnel : tunnels) {
            if (tunnel.connecting && now - tunnel.connectDeadlineNanos >= 0) {
                tunnel.close();
            } else if (tunnel.backendEof && now - tunnel.drainDeadlineNanos >= 0) {
                tunnel.close();
            } else if (tunnel.clientWriteStalled && now - tunnel.clientWriteDeadlineNanos >= 0) {
                tunnel.close();
            }
        }
    }

    private void cleanupAll() {
        for (Tunnel tunnel : tunnels) {
            tunnel.close();
        }
        closeQuietly(serverChannel);
        closeQuietly(selector);
    }

    private static void closeQuietly(AutoCloseable closeable) {
        if (closeable != null) {
            try {
                closeable.close();
            } catch (Exception ignored) {
            }
        }
    }

    private final class Tunnel {
        final SocketChannel client;
        final SocketChannel backend;
        final InetAddress remoteIp;
        final ByteBuffer toBackend;
        final ByteBuffer toClient;
        final long connectDeadlineNanos;
        final AtomicBoolean tunnelClosed = new AtomicBoolean(false);
        SelectionKey clientKey;
        SelectionKey backendKey;
        boolean connecting;
        boolean clientEof;
        boolean backendEof;
        boolean clientOutputShutdown;
        boolean backendOutputShutdown;
        boolean clientWriteStalled;
        long drainDeadlineNanos;
        long clientWriteDeadlineNanos;

        Tunnel(
            SocketChannel client,
            SocketChannel backend,
            InetAddress remoteIp,
            byte[] proxyHeader,
            boolean connecting,
            long connectDeadlineNanos
        ) {
            this.client = client;
            this.backend = backend;
            this.remoteIp = remoteIp;
            this.connecting = connecting;
            this.connectDeadlineNanos = connectDeadlineNanos;

            this.toBackend = ByteBuffer.allocate(BUFFER_SIZE);
            this.toBackend.put(proxyHeader);
            this.toBackend.flip();

            this.toClient = ByteBuffer.allocate(BUFFER_SIZE);
            this.toClient.flip();
        }

        void register() throws IOException {
            if (connecting) {
                this.clientKey = client.register(selector, 0, this);
                this.backendKey = backend.register(selector, SelectionKey.OP_CONNECT, this);
            } else {
                this.clientKey = client.register(selector, SelectionKey.OP_READ, this);
                this.backendKey = backend.register(selector, SelectionKey.OP_READ | SelectionKey.OP_WRITE, this);
            }
        }

        void handle(SelectionKey key) {
            if (tunnelClosed.get()) {
                return;
            }
            try {
                if (key == backendKey && key.isConnectable()) {
                    if (!backend.finishConnect()) {
                        return;
                    }
                    connecting = false;
                    flush(backend, toBackend);
                    updateInterests();
                    return;
                }

                if (key == clientKey) {
                    if (key.isReadable()) {
                        if (backendEof) {
                            if (discardFrom(client)) {
                                clientEof = true;
                            }
                        } else {
                            if (readInto(client, toBackend)) {
                                clientEof = true;
                            }
                            if (!connecting) {
                                flush(backend, toBackend);
                            }
                        }
                    }
                    if (!tunnelClosed.get() && key.isValid() && key.isWritable()) {
                        flushToClient();
                    }
                } else if (key == backendKey) {
                    if (key.isReadable()) {
                        if (readInto(backend, toClient)) {
                            onBackendEof();
                        }
                        flushToClient();
                    }
                    if (!tunnelClosed.get() && key.isValid() && key.isWritable() && !backendEof) {
                        flush(backend, toBackend);
                    }
                }

                if (!tunnelClosed.get()) {
                    updateInterests();
                }
            } catch (IOException e) {
                close();
            }
        }

        private void onBackendEof() {
            if (backendEof) {
                return;
            }
            backendEof = true;
            drainDeadlineNanos = System.nanoTime() + drainTimeoutNanos;
            closeBackend();
        }

        private void closeBackend() {
            if (backendKey != null) {
                backendKey.cancel();
                backendKey = null;
            }
            closeQuietly(backend);
        }

        private boolean discardFrom(SocketChannel src) throws IOException {
            discardBuffer.clear();
            return src.read(discardBuffer) < 0;
        }

        private void flushToClient() throws IOException {
            int written = flush(client, toClient);
            if (toClient.hasRemaining()) {
                if (written > 0 || !clientWriteStalled) {
                    clientWriteStalled = true;
                    clientWriteDeadlineNanos = System.nanoTime() + writeStallTimeoutNanos;
                }
            } else {
                clientWriteStalled = false;
            }
        }

        private boolean readInto(SocketChannel src, ByteBuffer buf) throws IOException {
            buf.compact();
            int read;
            try {
                read = src.read(buf);
            } finally {
                buf.flip();
            }
            return read < 0;
        }

        private int flush(SocketChannel dst, ByteBuffer buf) throws IOException {
            int total = 0;
            while (buf.hasRemaining()) {
                int written = dst.write(buf);
                if (written <= 0) {
                    break;
                }
                total += written;
            }
            return total;
        }

        private void updateInterests() throws IOException {
            if (tunnelClosed.get() || connecting) {
                return;
            }

            if (backendEof) {
                if (!toClient.hasRemaining() && !clientOutputShutdown) {
                    client.shutdownOutput();
                    clientOutputShutdown = true;
                }
                if (clientOutputShutdown && clientEof) {
                    close();
                    return;
                }
                int clientOps = 0;
                if (!clientEof) {
                    // Drain/discard in-flight client bytes until FIN so close() does not emit TCP RST
                    // ahead of a disconnect packet; bounded by drainDeadlineNanos.
                    clientOps |= SelectionKey.OP_READ;
                }
                if (toClient.hasRemaining()) {
                    clientOps |= SelectionKey.OP_WRITE;
                }
                if (clientKey != null && clientKey.isValid()) {
                    clientKey.interestOps(clientOps);
                }
                return;
            }

            if (clientEof && !toBackend.hasRemaining() && !backendOutputShutdown) {
                backend.shutdownOutput();
                backendOutputShutdown = true;
            }

            int clientOps = 0;
            if (!clientEof && toBackend.remaining() < toBackend.capacity()) {
                clientOps |= SelectionKey.OP_READ;
            }
            if (toClient.hasRemaining()) {
                clientOps |= SelectionKey.OP_WRITE;
            }

            int backendOps = 0;
            if (toClient.remaining() < toClient.capacity()) {
                backendOps |= SelectionKey.OP_READ;
            }
            if (toBackend.hasRemaining()) {
                backendOps |= SelectionKey.OP_WRITE;
            }

            if (clientKey != null && clientKey.isValid()) {
                clientKey.interestOps(clientOps);
            }
            if (backendKey != null && backendKey.isValid()) {
                backendKey.interestOps(backendOps);
            }
        }

        void close() {
            if (!tunnelClosed.compareAndSet(false, true)) {
                return;
            }
            tunnels.remove(this);
            releaseIpSlot(remoteIp);
            if (clientKey != null) {
                clientKey.cancel();
            }
            if (backendKey != null) {
                backendKey.cancel();
            }
            closeQuietly(client);
            closeQuietly(backend);
        }
    }
}
