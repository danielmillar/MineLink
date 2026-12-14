package dev.minelink.velocity.bridge;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Proxy;
import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.concurrent.Callable;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

class DirectProxyBridgeTest {

    private static final byte[] PROXY_V2_SIG = {
        0x0D, 0x0A, 0x0D, 0x0A,
        0x00, 0x0D, 0x0A, 0x51,
        0x55, 0x49, 0x54, 0x0A
    };

    @Test
    void prependsProxyV2HeaderAndForwardsLargeBidirectionalPayload() throws Exception {
        InetAddress loopback = InetAddress.getByAddress(new byte[] {127, 0, 0, 1});
        AtomicReference<byte[]> receivedHeader = new AtomicReference<>();

        try (ServerSocket backend = new ServerSocket(0, 16, loopback);
             DirectProxyBridge bridge = new DirectProxyBridge(
                 new InetSocketAddress(loopback, 0),
                 new InetSocketAddress(loopback, backend.getLocalPort()),
                 LoggerFactory.getLogger(DirectProxyBridgeTest.class)
             )) {
            bridge.start();

            Thread backendThread = new Thread(() -> {
                try (Socket s = backend.accept()) {
                    s.setSoTimeout(5_000);
                    DataInputStream in = new DataInputStream(s.getInputStream());
                    byte[] header = new byte[28];
                    in.readFully(header);
                    receivedHeader.set(header);

                    byte[] payload = in.readAllBytes();
                    OutputStream out = s.getOutputStream();
                    out.write(payload);
                    out.flush();
                    s.shutdownOutput();
                } catch (IOException ignored) {
                }
            }, "test-backend");
            backendThread.setDaemon(true);
            backendThread.start();

            byte[] largePayload = new byte[256 * 1024];
            new Random(42).nextBytes(largePayload);

            int clientLocalPort;
            byte[] echoed;
            try (Socket client = new Socket(loopback, bridge.port())) {
                client.setSoTimeout(5_000);
                clientLocalPort = client.getLocalPort();
                OutputStream out = client.getOutputStream();
                out.write(largePayload);
                out.flush();
                client.shutdownOutput();

                echoed = client.getInputStream().readAllBytes();
            }

            backendThread.join(5_000);
            byte[] header = receivedHeader.get();
            assertEquals(28, header.length);
            byte[] sig = new byte[12];
            System.arraycopy(header, 0, sig, 0, 12);
            assertArrayEquals(PROXY_V2_SIG, sig);
            assertEquals(0x21, header[12] & 0xFF);
            assertEquals(0x11, header[13] & 0xFF);
            assertEquals(12, ((header[14] & 0xFF) << 8) | (header[15] & 0xFF));
            assertArrayEquals(new byte[] {127, 0, 0, 1}, new byte[] {header[16], header[17], header[18], header[19]});
            assertArrayEquals(new byte[] {127, 0, 0, 1}, new byte[] {header[20], header[21], header[22], header[23]});
            assertEquals(clientLocalPort, ((header[24] & 0xFF) << 8) | (header[25] & 0xFF));
            assertEquals(bridge.port(), ((header[26] & 0xFF) << 8) | (header[27] & 0xFF));

            assertArrayEquals(largePayload, echoed);
            waitForZeroConnections(bridge);
        }
    }

    @Test
    void handlesConcurrentClientsIndependently() throws Exception {
        InetAddress loopback = InetAddress.getByAddress(new byte[] {127, 0, 0, 1});
        ExecutorService pool = Executors.newCachedThreadPool();

        try (ServerSocket backend = new ServerSocket(0, 32, loopback);
             DirectProxyBridge bridge = new DirectProxyBridge(
                 new InetSocketAddress(loopback, 0),
                 new InetSocketAddress(loopback, backend.getLocalPort()),
                 LoggerFactory.getLogger(DirectProxyBridgeTest.class)
             )) {
            bridge.start();

            Thread acceptLoop = new Thread(() -> {
                while (!backend.isClosed()) {
                    try {
                        Socket s = backend.accept();
                        pool.submit(() -> {
                            try (s) {
                                s.setSoTimeout(5_000);
                                DataInputStream in = new DataInputStream(s.getInputStream());
                                byte[] header = new byte[28];
                                in.readFully(header);
                                int srcPort = ((header[24] & 0xFF) << 8) | (header[25] & 0xFF);
                                byte[] msg = in.readAllBytes();
                                String reply = srcPort + ":" + new String(msg, StandardCharsets.UTF_8);
                                OutputStream out = s.getOutputStream();
                                out.write(reply.getBytes(StandardCharsets.UTF_8));
                                out.flush();
                                s.shutdownOutput();
                            } catch (IOException ignored) {
                            }
                        });
                    } catch (IOException ignored) {
                        break;
                    }
                }
            }, "test-backend-accept");
            acceptLoop.setDaemon(true);
            acceptLoop.start();

            List<Callable<Void>> tasks = new ArrayList<>();
            for (int i = 0; i < 12; i++) {
                final int id = i;
                tasks.add(() -> {
                    try (Socket client = new Socket(loopback, bridge.port())) {
                        client.setSoTimeout(5_000);
                        int port = client.getLocalPort();
                        String payload = "client-" + id;
                        client.getOutputStream().write(payload.getBytes(StandardCharsets.UTF_8));
                        client.getOutputStream().flush();
                        client.shutdownOutput();
                        String reply = new String(client.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
                        assertEquals(port + ":" + payload, reply);
                    }
                    return null;
                });
            }

            List<Future<Void>> futures = pool.invokeAll(tasks);
            for (Future<Void> f : futures) {
                f.get(5, TimeUnit.SECONDS);
            }

            waitForZeroConnections(bridge);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void closesClientCleanlyWhenBackendRefusesConnection() throws Exception {
        InetAddress loopback = InetAddress.getByAddress(new byte[] {127, 0, 0, 1});
        int unusedPort;
        try (ServerSocket tmp = new ServerSocket(0, 1, loopback)) {
            unusedPort = tmp.getLocalPort();
        }

        try (DirectProxyBridge bridge = new DirectProxyBridge(
            new InetSocketAddress(loopback, 0),
            new InetSocketAddress(loopback, unusedPort),
            LoggerFactory.getLogger(DirectProxyBridgeTest.class)
        )) {
            bridge.start();

            try (Socket client = new Socket(loopback, bridge.port())) {
                client.setSoTimeout(3_000);
                InputStream in = client.getInputStream();
                assertEquals(-1, in.read());
            }

            waitForZeroConnections(bridge);
        }
    }

    @Test
    void closesTunnelWhenBackendClosesWithoutClientFin() throws Exception {
        InetAddress loopback = InetAddress.getByAddress(new byte[] {127, 0, 0, 1});
        byte[] kickPayload = "kicked".getBytes(StandardCharsets.UTF_8);

        try (ServerSocket backend = new ServerSocket(0, 8, loopback);
             DirectProxyBridge bridge = new DirectProxyBridge(
                 new InetSocketAddress(loopback, 0),
                 new InetSocketAddress(loopback, backend.getLocalPort()),
                 3_000,
                 150,
                 3_000,
                 LoggerFactory.getLogger(DirectProxyBridgeTest.class)
             )) {
            bridge.start();

            Thread backendThread = new Thread(() -> {
                try (Socket s = backend.accept()) {
                    s.setSoTimeout(3_000);
                    DataInputStream in = new DataInputStream(s.getInputStream());
                    in.readFully(new byte[28]);
                    s.getOutputStream().write(kickPayload);
                    s.getOutputStream().flush();
                } catch (IOException ignored) {
                }
            }, "test-backend-kick");
            backendThread.setDaemon(true);
            backendThread.start();

            try (Socket silentClient = new Socket(loopback, bridge.port())) {
                silentClient.setSoTimeout(3_000);
                // Client deliberately never sends FIN or closes its write half.
                byte[] received = silentClient.getInputStream().readAllBytes();
                assertArrayEquals(kickPayload, received);
                waitForZeroConnections(bridge);
            }
            backendThread.join(3_000);
        }
    }

    @Test
    void deliversKickCleanlyWhileClientIsStillSending() throws Exception {
        InetAddress loopback = InetAddress.getByAddress(new byte[] {127, 0, 0, 1});
        byte[] kickPayload = "You have been kicked from the server.".getBytes(StandardCharsets.UTF_8);

        try (ServerSocket backend = new ServerSocket(0, 8, loopback);
             DirectProxyBridge bridge = new DirectProxyBridge(
                 new InetSocketAddress(loopback, 0),
                 new InetSocketAddress(loopback, backend.getLocalPort()),
                 LoggerFactory.getLogger(DirectProxyBridgeTest.class)
             )) {
            bridge.start();

            Thread backendThread = new Thread(() -> {
                try (Socket s = backend.accept()) {
                    s.setSoTimeout(3_000);
                    DataInputStream in = new DataInputStream(s.getInputStream());
                    in.readFully(new byte[28]);
                    // Wait for the first client packet, then kick without reading further packets.
                    assertEquals('A', in.read());
                    s.getOutputStream().write(kickPayload);
                    s.getOutputStream().flush();
                } catch (IOException ignored) {
                }
            }, "test-backend-kick-active-client");
            backendThread.setDaemon(true);
            backendThread.start();

            try (Socket client = new Socket(loopback, bridge.port())) {
                client.setSoTimeout(3_000);
                OutputStream out = client.getOutputStream();
                byte[] burst = new byte[1024];
                java.util.Arrays.fill(burst, (byte) 'A');
                // Keep bytes in flight while backend sends kick and closes.
                out.write(burst);
                out.flush();
                byte[] received = client.getInputStream().readAllBytes();
                assertArrayEquals(kickPayload, received);
            }
            backendThread.join(3_000);
            waitForZeroConnections(bridge);
        }
    }

    @Test
    void expiresTunnelWhenClientStopsReading() throws Exception {
        InetAddress loopback = InetAddress.getByAddress(new byte[] {127, 0, 0, 1});
        byte[] chunk = new byte[64 * 1024];
        new Random(7).nextBytes(chunk);
        AtomicBoolean backendHitWriteError = new AtomicBoolean(false);
        CountDownLatch tunnelEstablished = new CountDownLatch(1);

        try (ServerSocket backend = new ServerSocket(0, 8, loopback);
             DirectProxyBridge bridge = new DirectProxyBridge(
                 new InetSocketAddress(loopback, 0),
                 new InetSocketAddress(loopback, backend.getLocalPort()),
                 3_000,
                 150,
                 200,
                 LoggerFactory.getLogger(DirectProxyBridgeTest.class)
             )) {
            bridge.start();

            Thread backendThread = new Thread(() -> {
                try (Socket s = backend.accept()) {
                    s.setSoTimeout(3_000);
                    DataInputStream in = new DataInputStream(s.getInputStream());
                    in.readFully(new byte[28]);
                    tunnelEstablished.countDown();
                    OutputStream out = s.getOutputStream();
                    while (true) {
                        out.write(chunk);
                    }
                } catch (IOException expected) {
                    backendHitWriteError.set(true);
                }
            }, "test-backend-flood");
            backendThread.setDaemon(true);
            backendThread.start();

            long t0;
            try (Socket stalledClient = new Socket()) {
                stalledClient.setReceiveBufferSize(4096);
                stalledClient.connect(new InetSocketAddress(loopback, bridge.port()), 3_000);
                assertTrue(tunnelEstablished.await(3, TimeUnit.SECONDS), "Tunnel did not establish");
                t0 = System.nanoTime();
                // Client deliberately never reads or closes.
                waitForZeroConnections(bridge);
            }
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0);
            backendThread.join(3_000);
            assertTrue(backendHitWriteError.get(), "Expected stalled client backpressure to close backend");
            assertTrue(elapsedMs >= 150, "Expected write-stall timeout to expire rather than drain, elapsedMs=" + elapsedMs);
        }
    }

    @Test
    void rejectsUnresolvedBindOrTargetAddresses() throws Exception {
        InetSocketAddress resolved = new InetSocketAddress(InetAddress.getByAddress(new byte[] {127, 0, 0, 1}), 0);
        InetSocketAddress unresolved = InetSocketAddress.createUnresolved("nonexistent.invalid", 25577);
        assertThrows(
            IllegalArgumentException.class,
            () -> new DirectProxyBridge(unresolved, resolved, LoggerFactory.getLogger(DirectProxyBridgeTest.class))
        );
        assertThrows(
            IllegalArgumentException.class,
            () -> new DirectProxyBridge(resolved, unresolved, LoggerFactory.getLogger(DirectProxyBridgeTest.class))
        );
    }

    @Test
    void enforcesGlobalConnectionCapAndReleasesOnDisconnect() throws Exception {
        InetAddress loopback = InetAddress.getByAddress(new byte[] {127, 0, 0, 1});
        try (ServerSocket backend = new ServerSocket(0, 16, loopback);
             DirectProxyBridge bridge = new DirectProxyBridge(
                 new InetSocketAddress(loopback, 0),
                 new InetSocketAddress(loopback, backend.getLocalPort()),
                 2,
                 0,
                 LoggerFactory.getLogger(DirectProxyBridgeTest.class)
             )) {
            bridge.start();
            backend.setSoTimeout(3_000);

            try (OpenTunnel t2 = OpenTunnel.connect(loopback, bridge.port(), backend)) {
                assertTrue(t2.isOpen());
                try (OpenTunnel t1 = OpenTunnel.connect(loopback, bridge.port(), backend)) {
                    assertTrue(t1.isOpen());
                    assertEquals(2, bridge.activeConnections());
                    assertEquals(0L, bridge.rejectedConnections());

                    // 3rd client hits global cap and is closed immediately before touching backend.
                    try (Socket c3 = new Socket(loopback, bridge.port())) {
                        c3.setSoTimeout(3_000);
                        assertEquals(-1, c3.getInputStream().read());
                    }
                    waitForRejectedCount(bridge, 1L);
                    assertEquals(2, bridge.activeConnections());
                }

                // Closing t1 frees a slot for a new connection.
                waitForActiveConnections(bridge, 1);

                try (OpenTunnel t4 = OpenTunnel.connect(loopback, bridge.port(), backend)) {
                    assertTrue(t4.isOpen());
                    assertEquals(2, bridge.activeConnections());
                    assertEquals(1L, bridge.rejectedConnections());
                }
            }
            waitForZeroConnections(bridge);
            assertEquals(0, bridge.trackedIpCount());
        }
    }

    @Test
    void enforcesPerIpCapAcrossDistinctIpsAndReleasesOnDisconnect() throws Exception {
        InetAddress loopback1 = InetAddress.getByAddress(new byte[] {127, 0, 0, 1});
        InetAddress loopback2 = InetAddress.getByAddress(new byte[] {127, 0, 0, 2});
        InetAddress anyIpv4 = InetAddress.getByAddress(new byte[] {0, 0, 0, 0});

        try (ServerSocket backend = new ServerSocket(0, 16, loopback1);
             DirectProxyBridge bridge = new DirectProxyBridge(
                 new InetSocketAddress(anyIpv4, 0),
                 new InetSocketAddress(loopback1, backend.getLocalPort()),
                 10,
                 2,
                 LoggerFactory.getLogger(DirectProxyBridgeTest.class)
             )) {
            bridge.start();
            backend.setSoTimeout(3_000);

            try (OpenTunnel t1 = OpenTunnel.connectFrom(loopback1, bridge.port(), loopback1, backend);
                 OpenTunnel t2 = OpenTunnel.connectFrom(loopback1, bridge.port(), loopback1, backend)) {
                assertTrue(t1.isOpen() && t2.isOpen());
                assertEquals(2, bridge.activeConnections());
                assertEquals(2, bridge.activeConnectionsForIp(loopback1));

                // 3rd connection from 127.0.0.1 is rejected.
                try (Socket c3 = new Socket(loopback1, bridge.port(), loopback1, 0)) {
                    c3.setSoTimeout(3_000);
                    assertEquals(-1, c3.getInputStream().read());
                }
                waitForRejectedCount(bridge, 1L);

                // Connection from 127.0.0.2 has its own bucket and succeeds.
                try (OpenTunnel otherIp = OpenTunnel.connectFrom(loopback1, bridge.port(), loopback2, backend)) {
                    assertTrue(otherIp.isOpen());
                    assertEquals(3, bridge.activeConnections());
                    assertEquals(2, bridge.activeConnectionsForIp(loopback1));
                    assertEquals(1, bridge.activeConnectionsForIp(loopback2));
                }
            }
            waitForZeroConnections(bridge);
            assertEquals(0, bridge.activeConnectionsForIp(loopback1));
            assertEquals(0, bridge.activeConnectionsForIp(loopback2));
            assertEquals(0, bridge.trackedIpCount());
        }
    }

    @Test
    void normalizesIpv4MappedIpv6AddressesToIpv4() throws Exception {
        byte[] mappedBytes = {
            0, 0, 0, 0, 0, 0, 0, 0, 0, 0, (byte) 0xFF, (byte) 0xFF,
            (byte) 203, 0, 113, 5
        };
        Inet6Address mappedV6 = Inet6Address.getByAddress(null, mappedBytes, -1);
        InetAddress plainV4 = InetAddress.getByName("203.0.113.5");
        InetAddress normalized = DirectProxyBridge.normalizeAddress(mappedV6);

        assertInstanceOf(Inet4Address.class, normalized);
        assertEquals(plainV4, normalized);
        assertEquals(plainV4.hashCode(), normalized.hashCode());
        assertEquals(plainV4, DirectProxyBridge.normalizeAddress(plainV4));

        InetAddress pureV6 = InetAddress.getByName("2001:db8::1");
        assertEquals(pureV6, DirectProxyBridge.normalizeAddress(pureV6));
    }

    @Test
    void doesNotLeakPerIpSlotOnBackendConnectFailure() throws Exception {
        InetAddress loopback = InetAddress.getByAddress(new byte[] {127, 0, 0, 1});
        int unusedPort;
        try (ServerSocket tmp = new ServerSocket(0, 1, loopback)) {
            unusedPort = tmp.getLocalPort();
        }

        try (DirectProxyBridge bridge = new DirectProxyBridge(
            new InetSocketAddress(loopback, 0),
            new InetSocketAddress(loopback, unusedPort),
            2,
            1,
            LoggerFactory.getLogger(DirectProxyBridgeTest.class)
        )) {
            bridge.start();

            for (int i = 0; i < 3; i++) {
                try (Socket client = new Socket(loopback, bridge.port())) {
                    client.setSoTimeout(3_000);
                    assertEquals(-1, client.getInputStream().read());
                }
                waitForZeroConnections(bridge);
                assertEquals(0, bridge.activeConnectionsForIp(loopback));
                assertEquals(0, bridge.trackedIpCount());
            }
            assertEquals(0L, bridge.rejectedConnections());
        }
    }

    @Test
    void rateLimitsRejectionLogsAndSupportsLiveLimitUpdates() throws Exception {
        InetAddress loopback = InetAddress.getByAddress(new byte[] {127, 0, 0, 1});
        AtomicLong fakeClock = new AtomicLong(1_000_000_000L);
        List<String> warnLogs = new CopyOnWriteArrayList<>();

        try (ServerSocket backend = new ServerSocket(0, 16, loopback);
             DirectProxyBridge bridge = new DirectProxyBridge(
                 new InetSocketAddress(loopback, 0),
                 new InetSocketAddress(loopback, backend.getLocalPort()),
                 3_000,
                 5_000,
                 30_000,
                 1,
                 0,
                 fakeClock::get,
                 capturingWarnLogger(warnLogs)
             )) {
            bridge.start();
            backend.setSoTimeout(3_000);

            assertThrows(IllegalArgumentException.class, () -> bridge.updateLimits(-1, 0));
            assertThrows(IllegalArgumentException.class, () -> bridge.updateLimits(0, 65536));

            try (OpenTunnel t1 = OpenTunnel.connect(loopback, bridge.port(), backend)) {
                assertTrue(t1.isOpen());
                // 3 rejections at t=0 -> only 1 warning logged.
                for (int i = 1; i <= 3; i++) {
                    try (Socket rejected = new Socket(loopback, bridge.port())) {
                        rejected.setSoTimeout(3_000);
                        assertEquals(-1, rejected.getInputStream().read());
                    }
                    waitForRejectedCount(bridge, i);
                }
                assertEquals(1, warnLogs.size());

                // 5s later -> still suppressed.
                fakeClock.addAndGet(TimeUnit.SECONDS.toNanos(5));
                try (Socket rejected = new Socket(loopback, bridge.port())) {
                    rejected.setSoTimeout(3_000);
                    assertEquals(-1, rejected.getInputStream().read());
                }
                waitForRejectedCount(bridge, 4);
                assertEquals(1, warnLogs.size());

                // 10s total -> logs again with suppressed count (3 additional).
                fakeClock.addAndGet(TimeUnit.SECONDS.toNanos(5));
                try (Socket rejected = new Socket(loopback, bridge.port())) {
                    rejected.setSoTimeout(3_000);
                    assertEquals(-1, rejected.getInputStream().read());
                }
                waitForRejectedCount(bridge, 5);
                assertEquals(2, warnLogs.size());
                assertTrue(warnLogs.get(1).contains("3 additional rejected"), warnLogs.get(1));

                // Live limit update raises cap without dropping t1.
                bridge.updateLimits(2, 2);
                assertEquals(2, bridge.maxConnections());
                assertEquals(2, bridge.maxConnectionsPerIp());
                try (OpenTunnel t2 = OpenTunnel.connect(loopback, bridge.port(), backend)) {
                    assertTrue(t2.isOpen());
                    assertEquals(2, bridge.activeConnections());
                }
            }
            waitForZeroConnections(bridge);
        }
    }

    private record OpenTunnel(Socket client, Socket backend) implements AutoCloseable {
        static OpenTunnel connect(InetAddress host, int port, ServerSocket backendServer) throws IOException {
            Socket c = new Socket(host, port);
            return accept(c, backendServer);
        }

        static OpenTunnel connectFrom(
            InetAddress host,
            int port,
            InetAddress localBind,
            ServerSocket backendServer
        ) throws IOException {
            Socket c = new Socket(host, port, localBind, 0);
            return accept(c, backendServer);
        }

        private static OpenTunnel accept(Socket client, ServerSocket backendServer) throws IOException {
            try {
                Socket b = backendServer.accept();
                b.setSoTimeout(3_000);
                new DataInputStream(b.getInputStream()).readFully(new byte[28]);
                return new OpenTunnel(client, b);
            } catch (IOException | RuntimeException e) {
                client.close();
                throw e;
            }
        }

        boolean isOpen() {
            return client.isConnected() && !client.isClosed() && backend.isConnected() && !backend.isClosed();
        }

        @Override
        public void close() throws IOException {
            try {
                client.close();
            } finally {
                backend.close();
            }
        }
    }

    private static void waitForActiveConnections(DirectProxyBridge bridge, int expected) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        while (bridge.activeConnections() != expected && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        assertEquals(expected, bridge.activeConnections());
    }

    private static void waitForRejectedCount(DirectProxyBridge bridge, long expected) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        while (bridge.rejectedConnections() < expected && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        assertEquals(expected, bridge.rejectedConnections());
    }

    private static Logger capturingWarnLogger(List<String> warnings) {
        return (Logger) Proxy.newProxyInstance(
            Logger.class.getClassLoader(),
            new Class<?>[] {Logger.class},
            (proxy, method, args) -> {
                if ("warn".equals(method.getName()) && args != null && args.length >= 1) {
                    String template = String.valueOf(args[0]);
                    Object[] params = args.length == 2 && args[1] instanceof Object[] arr
                        ? arr
                        : (args.length > 1 ? Arrays.copyOfRange(args, 1, args.length) : new Object[0]);
                    StringBuilder sb = new StringBuilder(template);
                    for (Object p : params) {
                        int idx = sb.indexOf("{}");
                        if (idx < 0) {
                            break;
                        }
                        sb.replace(idx, idx + 2, String.valueOf(p));
                    }
                    warnings.add(sb.toString());
                    return null;
                }
                Class<?> rt = method.getReturnType();
                if (rt == boolean.class) {
                    return true;
                }
                if (rt == String.class) {
                    return "test";
                }
                return null;
            }
        );
    }

    private static void waitForZeroConnections(DirectProxyBridge bridge) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        while (bridge.activeConnections() > 0 && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        assertEquals(0, bridge.activeConnections());
    }
}
