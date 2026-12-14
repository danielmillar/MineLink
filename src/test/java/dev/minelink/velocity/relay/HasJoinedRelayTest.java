package dev.minelink.velocity.relay;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import dev.minelink.velocity.BuildConstants;
import dev.minelink.velocity.api.UpstreamSnapshot;
import dev.minelink.velocity.config.DirectBridgeConfig;
import dev.minelink.velocity.config.MineLinkConfig;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Proxy;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;

class HasJoinedRelayTest {

    @FunctionalInterface
    interface MockHandler {
        void handle(HttpExchange exchange) throws IOException;
    }

    private HttpServer mockUpstreamServer;
    private ExecutorService mockExecutor;
    private HasJoinedRelay relay;
    private String baseUrl;
    private Map<String, MockHandler> handlers;
    private Map<String, List<String>> hits;
    private List<String> arrivalOrder;
    private byte[] profileBytes;

    @BeforeEach
    void setUp() throws IOException {
        try (InputStream in = getClass().getResourceAsStream("/notch-profile-signed.json")) {
            String notch = new String(in.readAllBytes(), StandardCharsets.UTF_8).trim();
            String withExtra = notch.substring(0, notch.length() - 1) + ",\n  \"futureField\" : {\"x\": 1}\n}";
            this.profileBytes = withExtra.getBytes(StandardCharsets.UTF_8);
        }

        handlers = new ConcurrentHashMap<>();
        hits = new ConcurrentHashMap<>();
        arrivalOrder = new CopyOnWriteArrayList<>();

        mockExecutor = Executors.newCachedThreadPool(r -> {
            Thread t = new Thread(r, "mock-upstream");
            t.setDaemon(true);
            return t;
        });
        mockUpstreamServer = HttpServer.create(
            new InetSocketAddress(InetAddress.getByAddress(new byte[] {127, 0, 0, 1}), 0),
            0
        );
        mockUpstreamServer.setExecutor(mockExecutor);
        mockUpstreamServer.createContext("/", exchange -> {
            String path = exchange.getRequestURI().getRawPath();
            String[] parts = path.split("/");
            String id = parts.length > 1 ? parts[1] : "";
            arrivalOrder.add(id);
            hits.computeIfAbsent(id, k -> new CopyOnWriteArrayList<>())
                .add(exchange.getRequestURI().getRawQuery());
            MockHandler h = handlers.get(id);
            if (h != null) {
                h.handle(exchange);
            } else {
                exchange.sendResponseHeaders(204, -1);
                exchange.close();
            }
        });
        mockUpstreamServer.start();
        baseUrl = "http://127.0.0.1:" + mockUpstreamServer.getAddress().getPort();
        relay = new HasJoinedRelay();
    }

    @AfterEach
    void tearDown() {
        relay.close();
        mockUpstreamServer.stop(0);
        mockExecutor.shutdownNow();
    }

    private Upstream upstream(String id) {
        return new Upstream(id, baseUrl + "/" + id + "/session/minecraft/hasJoined");
    }

    private MineLinkConfig config(int timeoutMs, int staggerMs, int deadlineMs) {
        return new MineLinkConfig(
            Map.of("minehut", upstream("minehut"), "minekeep", upstream("minekeep")),
            List.of("minehut", "minekeep"),
            timeoutMs,
            staggerMs,
            deadlineMs
        );
    }

    private static void sendBytes(HttpExchange ex, int status, byte[] body) throws IOException {
        ex.getResponseHeaders().set("Content-Type", "application/json");
        ex.sendResponseHeaders(status, body.length);
        try (OutputStream out = ex.getResponseBody()) {
            out.write(body);
        }
    }

    private static void sleepQuietly(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
    }

    @Test
    void returnsFirstMatchByteForByteWithExpectedUserAgentWithoutQueryingSecond() throws Exception {
        byte[] bomBytes = new byte[profileBytes.length + 3];
        bomBytes[0] = (byte) 0xEF;
        bomBytes[1] = (byte) 0xBB;
        bomBytes[2] = (byte) 0xBF;
        System.arraycopy(profileBytes, 0, bomBytes, 3, profileBytes.length);

        AtomicReference<String> seenUa = new AtomicReference<>();
        handlers.put("minehut", ex -> {
            seenUa.set(ex.getRequestHeaders().getFirst("User-Agent"));
            sendBytes(ex, 200, bomBytes);
        });

        HasJoinedRelay.Result result = relay.fanOut(
            List.of(upstream("minehut"), upstream("minekeep")),
            "username=Notch&serverId=-5f1c0a1b2c",
            config(1000, 500, 2000)
        ).get(5, TimeUnit.SECONDS);

        HasJoinedRelay.Result.Match match = assertInstanceOf(HasJoinedRelay.Result.Match.class, result);
        assertEquals("minehut", match.upstream());
        assertEquals(UUID.fromString("069a79f4-44e9-4726-a5be-fca90e38aaf5"), match.playerId());
        assertEquals("Notch", match.username());
        assertEquals("minelink/" + BuildConstants.VERSION, seenUa.get());
        assertArrayEquals(bomBytes, match.body());
        assertEquals(1, hits.get("minehut").size());
        assertEquals(null, hits.get("minekeep"));
        assertEquals(1L, relay.metrics().snapshot("minehut").matches());
        assertEquals(0L, relay.metrics().snapshot("minekeep").totalAttempts());
    }

    @Test
    void fallsThroughToSecondUpstreamOn204AndMalformed200() throws Exception {
        handlers.put("minehut", ex -> sendBytes(ex, 200, "<html>challenge</html>".getBytes(StandardCharsets.UTF_8)));
        handlers.put("minekeep", ex -> sendBytes(ex, 200, profileBytes));

        HasJoinedRelay.Result result = relay.fanOut(
            List.of(upstream("minehut"), upstream("minekeep")),
            "username=Notch&serverId=abc",
            config(1000, 500, 2000)
        ).get(5, TimeUnit.SECONDS);

        HasJoinedRelay.Result.Match match = assertInstanceOf(HasJoinedRelay.Result.Match.class, result);
        assertEquals("minekeep", match.upstream());
        assertArrayEquals(profileBytes, match.body());
    }

    @Test
    void returnsNoMatchOnlyWhenAllUpstreamsReturn204AndErrorOnMixedFailure() throws Exception {
        HasJoinedRelay.Result noMatch = relay.fanOut(
            List.of(upstream("minehut"), upstream("minekeep")),
            "username=Notch&serverId=abc",
            config(1000, 500, 2000)
        ).get(5, TimeUnit.SECONDS);

        assertInstanceOf(HasJoinedRelay.Result.NoMatch.class, noMatch);
        assertEquals(1, hits.get("minehut").size());
        assertEquals(1, hits.get("minekeep").size());

        handlers.put("minehut", ex -> {
            byte[] hugeError = new byte[256 * 1024];
            Arrays.fill(hugeError, (byte) 'x');
            ex.sendResponseHeaders(502, hugeError.length);
            try (OutputStream out = ex.getResponseBody()) {
                out.write(hugeError);
            }
        });
        HasJoinedRelay.Result mixed = relay.fanOut(
            List.of(upstream("minehut"), upstream("minekeep")),
            "username=Notch&serverId=abc",
            config(1000, 500, 2000)
        ).get(5, TimeUnit.SECONDS);

        HasJoinedRelay.Result.Error err = assertInstanceOf(HasJoinedRelay.Result.Error.class, mixed);
        assertTrue(err.summary().contains("status 502"));
    }

    @Test
    void rejectsOversized200BodiesBothWithContentLengthAndChunked() throws Exception {
        byte[] huge = new byte[HasJoinedRelay.MAX_PROFILE_BYTES + 1024];
        Arrays.fill(huge, (byte) 'a');

        handlers.put("minehut", ex -> sendBytes(ex, 200, huge));
        HasJoinedRelay.Result knownLen = relay.fanOut(
            List.of(upstream("minehut")),
            "username=Notch&serverId=abc",
            config(1000, 500, 2000)
        ).get(5, TimeUnit.SECONDS);
        HasJoinedRelay.Result.Error err1 = assertInstanceOf(HasJoinedRelay.Result.Error.class, knownLen);
        assertTrue(err1.summary().contains("exceeds"));

        handlers.put("minehut", ex -> {
            ex.getResponseHeaders().set("Content-Type", "application/json");
            ex.sendResponseHeaders(200, 0);
            try (OutputStream out = ex.getResponseBody()) {
                out.write(huge);
            } catch (IOException ignored) {
            }
        });
        HasJoinedRelay.Result chunked = relay.fanOut(
            List.of(upstream("minehut")),
            "username=Notch&serverId=abc",
            config(1000, 500, 2000)
        ).get(5, TimeUnit.SECONDS);
        HasJoinedRelay.Result.Error err2 = assertInstanceOf(HasJoinedRelay.Result.Error.class, chunked);
        assertTrue(err2.summary().contains("exceeds"));
    }

    @Test
    void perUpstreamTimeoutEnforcesFullBodyCompletionBeforeDeadline() throws Exception {
        handlers.put("minehut", ex -> {
            ex.getResponseHeaders().set("Content-Type", "application/json");
            ex.sendResponseHeaders(200, 0);
            try (OutputStream out = ex.getResponseBody()) {
                out.write("{\"id\":\"069a".getBytes(StandardCharsets.UTF_8));
                out.flush();
                sleepQuietly(1500);
            } catch (IOException ignored) {
            }
        });

        long t0 = System.currentTimeMillis();
        HasJoinedRelay.Result result = relay.fanOut(
            List.of(upstream("minehut")),
            "username=Notch&serverId=abc",
            config(200, 1000, 3000)
        ).get(5, TimeUnit.SECONDS);
        long elapsed = System.currentTimeMillis() - t0;

        HasJoinedRelay.Result.Error err = assertInstanceOf(HasJoinedRelay.Result.Error.class, result);
        assertTrue(err.summary().contains("minehut: timeout"), err.summary());
        assertTrue(elapsed < 1000, "Expected per-upstream timeout before deadline, elapsed=" + elapsed);
    }

    @Test
    void handlesConnectionRefusedCleanly() throws Exception {
        int unusedPort;
        try (ServerSocket s = new ServerSocket(0, 1, InetAddress.getByAddress(new byte[] {127, 0, 0, 1}))) {
            unusedPort = s.getLocalPort();
        }
        Upstream dead = new Upstream("dead", "http://127.0.0.1:" + unusedPort + "/hasJoined");

        HasJoinedRelay.Result result = relay.fanOut(
            List.of(dead),
            "username=Notch&serverId=abc",
            config(1000, 250, 2000)
        ).get(5, TimeUnit.SECONDS);

        assertInstanceOf(HasJoinedRelay.Result.Error.class, result);
    }

    @Test
    void rejectsUpstreamRedirectAsError() throws Exception {
        handlers.put("minehut", ex -> {
            ex.getResponseHeaders().set("Location", baseUrl + "/minekeep/session/minecraft/hasJoined");
            ex.sendResponseHeaders(302, -1);
            ex.close();
        });

        HasJoinedRelay.Result result = relay.fanOut(
            List.of(upstream("minehut")),
            "username=Notch&serverId=abc",
            config(1000, 500, 2000)
        ).get(5, TimeUnit.SECONDS);

        HasJoinedRelay.Result.Error err = assertInstanceOf(HasJoinedRelay.Result.Error.class, result);
        assertTrue(err.summary().contains("status 302"));
    }

    @Test
    void slowFirstUpstreamStartsSecondAfterStagger() throws Exception {
        handlers.put("minehut", ex -> {
            sleepQuietly(1500);
            ex.sendResponseHeaders(204, -1);
            ex.close();
        });
        handlers.put("minekeep", ex -> sendBytes(ex, 200, profileBytes));

        long t0 = System.currentTimeMillis();
        HasJoinedRelay.Result result = relay.fanOut(
            List.of(upstream("minehut"), upstream("minekeep")),
            "username=Notch&serverId=abc",
            config(2000, 80, 3000)
        ).get(5, TimeUnit.SECONDS);
        long elapsed = System.currentTimeMillis() - t0;

        HasJoinedRelay.Result.Match match = assertInstanceOf(HasJoinedRelay.Result.Match.class, result);
        assertEquals("minekeep", match.upstream());
        assertTrue(elapsed >= 60 && elapsed < 1000, "elapsed=" + elapsed);
    }

    @Test
    void non200WithOpenBodyFailsImmediatelyAtHeadersAndFallsBack() throws Exception {
        handlers.put("minehut", ex -> {
            ex.sendResponseHeaders(502, 0);
            try (OutputStream out = ex.getResponseBody()) {
                out.write("bad gateway".getBytes(StandardCharsets.UTF_8));
                out.flush();
                sleepQuietly(1500);
            } catch (IOException ignored) {
            }
        });
        handlers.put("minekeep", ex -> sendBytes(ex, 200, profileBytes));

        long t0 = System.currentTimeMillis();
        HasJoinedRelay.Result result = relay.fanOut(
            List.of(upstream("minehut"), upstream("minekeep")),
            "username=Notch&serverId=abc",
            config(2000, 1500, 3000)
        ).get(5, TimeUnit.SECONDS);
        long elapsed = System.currentTimeMillis() - t0;

        HasJoinedRelay.Result.Match match = assertInstanceOf(HasJoinedRelay.Result.Match.class, result);
        assertEquals("minekeep", match.upstream());
        assertTrue(elapsed < 800, "Expected immediate fallback on 502 headers, elapsed=" + elapsed);
    }

    @Test
    void slowFirstUpstreamIsNotCancelledByStaggerAndLateMatchStillWins() throws Exception {
        CountDownLatch secondArrived = new CountDownLatch(1);
        handlers.put("minehut", ex -> {
            try {
                secondArrived.await(2, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            sendBytes(ex, 200, profileBytes);
        });
        handlers.put("minekeep", ex -> {
            secondArrived.countDown();
            ex.sendResponseHeaders(204, -1);
            ex.close();
        });

        HasJoinedRelay.Result result = relay.fanOut(
            List.of(upstream("minehut"), upstream("minekeep")),
            "username=Notch&serverId=abc",
            config(2000, 50, 3000)
        ).get(5, TimeUnit.SECONDS);

        HasJoinedRelay.Result.Match match = assertInstanceOf(HasJoinedRelay.Result.Match.class, result);
        assertEquals("minehut", match.upstream());
        assertEquals(0, secondArrived.getCount());
        assertEquals(1, hits.get("minekeep").size());
    }

    @Test
    void staggerZeroQueriesAllUpstreamsInParallel() throws Exception {
        CountDownLatch bothArrived = new CountDownLatch(2);
        AtomicInteger reachedTogether = new AtomicInteger(0);
        MockHandler barrierHandler = ex -> {
            bothArrived.countDown();
            try {
                if (bothArrived.await(2, TimeUnit.SECONDS)) {
                    reachedTogether.incrementAndGet();
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            ex.sendResponseHeaders(204, -1);
            ex.close();
        };
        handlers.put("minehut", barrierHandler);
        handlers.put("minekeep", barrierHandler);

        HasJoinedRelay.Result result = relay.fanOut(
            List.of(upstream("minehut"), upstream("minekeep")),
            "username=Notch&serverId=abc",
            config(2000, 0, 3000)
        ).get(5, TimeUnit.SECONDS);

        assertEquals(2, reachedTogether.get(), "Expected both upstreams to reach the barrier concurrently");
        assertInstanceOf(HasJoinedRelay.Result.NoMatch.class, result);
    }

    @Test
    void hardDeadlineBoundsHangingUpstreams() throws Exception {
        handlers.put("minehut", ex -> {
            sleepQuietly(2000);
            ex.sendResponseHeaders(204, -1);
            ex.close();
        });

        long t0 = System.currentTimeMillis();
        HasJoinedRelay.Result result = relay.fanOut(
            List.of(upstream("minehut"), upstream("minekeep")),
            "username=Notch&serverId=abc",
            config(5000, 5000, 180)
        ).get(5, TimeUnit.SECONDS);
        long elapsed = System.currentTimeMillis() - t0;

        HasJoinedRelay.Result.Error err = assertInstanceOf(HasJoinedRelay.Result.Error.class, result);
        assertTrue(elapsed >= 150 && elapsed < 1000, "elapsed=" + elapsed);
        assertEquals(null, hits.get("minekeep"));
        assertTrue(err.summary().contains("deadline"));
        assertTrue(err.summary().contains("not reached"));
        assertEquals(1L, relay.metrics().snapshot("minehut").errors());
        assertEquals("deadline", relay.metrics().snapshot("minehut").lastError());
        assertEquals(0L, relay.metrics().snapshot("minekeep").totalAttempts());
    }

    @Test
    void recordsMetricsAcrossMatchesMissesErrorsWithoutPenalizingCancelledStaggeredLoser() throws Exception {
        // Staggered win: minehut is slow, minekeep matches first -> minehut cancelled must NOT count as an error.
        handlers.put("minehut", ex -> {
            sleepQuietly(1500);
            ex.sendResponseHeaders(204, -1);
            ex.close();
        });
        handlers.put("minekeep", ex -> sendBytes(ex, 200, profileBytes));

        HasJoinedRelay.Result staggeredWin = relay.fanOut(
            List.of(upstream("minehut"), upstream("minekeep")),
            "username=Notch&serverId=s1",
            config(2000, 60, 3000)
        ).get(5, TimeUnit.SECONDS);
        assertInstanceOf(HasJoinedRelay.Result.Match.class, staggeredWin);

        // Next: minehut returns 204 miss, minekeep returns 502 error.
        handlers.put("minehut", ex -> {
            ex.sendResponseHeaders(204, -1);
            ex.close();
        });
        handlers.put("minekeep", ex -> {
            ex.sendResponseHeaders(502, -1);
            ex.close();
        });
        HasJoinedRelay.Result missThenErr = relay.fanOut(
            List.of(upstream("minehut"), upstream("minekeep")),
            "username=Notch&serverId=s2",
            config(1000, 250, 2000)
        ).get(5, TimeUnit.SECONDS);
        assertInstanceOf(HasJoinedRelay.Result.Error.class, missThenErr);

        UpstreamSnapshot mh = relay.metrics().snapshot("minehut");
        UpstreamSnapshot mk = relay.metrics().snapshot("minekeep");
        assertEquals(0L, mh.matches());
        assertEquals(1L, mh.misses());
        assertEquals(0L, mh.errors());

        assertEquals(1L, mk.matches());
        assertEquals(0L, mk.misses());
        assertEquals(1L, mk.errors());
        assertEquals("status 502", mk.lastError());
        assertTrue(mk.sampleCount() == 2L);
    }

    @Test
    void probeAllReportsStatusesInOrderAndDoesNotPolluteMetrics() throws Exception {
        handlers.put("ok204", ex -> {
            ex.sendResponseHeaders(204, -1);
            ex.close();
        });
        handlers.put("warn200", ex -> sendBytes(ex, 200, profileBytes));
        handlers.put("err502", ex -> {
            ex.sendResponseHeaders(502, -1);
            ex.close();
        });
        handlers.put("slow", ex -> {
            sleepQuietly(1500);
            ex.sendResponseHeaders(204, -1);
            ex.close();
        });

        List<Upstream> list = List.of(upstream("ok204"), upstream("warn200"), upstream("err502"), upstream("slow"));
        List<HasJoinedRelay.ProbeResult> results = relay.probeAll(list, 200).get(5, TimeUnit.SECONDS);

        assertEquals(4, results.size());

        assertEquals("ok204", results.get(0).upstreamId());
        assertEquals(HasJoinedRelay.ProbeStatus.OK, results.get(0).status());
        assertEquals(204, results.get(0).httpStatus());
        assertEquals("204", results.get(0).detail());
        assertEquals(List.of(HasJoinedRelay.PROBE_QUERY), hits.get("ok204"));

        assertEquals("warn200", results.get(1).upstreamId());
        assertEquals(HasJoinedRelay.ProbeStatus.WARN, results.get(1).status());
        assertEquals(200, results.get(1).httpStatus());
        assertEquals("200", results.get(1).detail());

        assertEquals("err502", results.get(2).upstreamId());
        assertEquals(HasJoinedRelay.ProbeStatus.FAIL, results.get(2).status());
        assertEquals(502, results.get(2).httpStatus());
        assertEquals("status 502", results.get(2).detail());

        assertEquals("slow", results.get(3).upstreamId());
        assertEquals(HasJoinedRelay.ProbeStatus.FAIL, results.get(3).status());
        assertEquals(-1, results.get(3).httpStatus());
        assertEquals("timeout", results.get(3).detail());

        // Synthetic probes must never pollute normal login metrics.
        for (Upstream u : list) {
            UpstreamSnapshot snap = relay.metrics().snapshot(u.id());
            assertEquals(0L, snap.totalAttempts(), "Metrics polluted for " + u.id());
            assertEquals(0L, snap.sampleCount(), "Latency polluted for " + u.id());
        }
    }

    @Test
    void stripIpParamHandlesAllPositionsDuplicatesBareAndEncoding() {
        assertEquals("username=Notch&serverId=abc", HasJoinedRelay.stripIpParam("ip=1.2.3.4&username=Notch&serverId=abc"));
        assertEquals("username=Notch&serverId=abc", HasJoinedRelay.stripIpParam("username=Notch&ip=1.2.3.4&serverId=abc"));
        assertEquals("username=Notch&serverId=abc", HasJoinedRelay.stripIpParam("username=Notch&serverId=abc&ip=1.2.3.4"));
        assertEquals(
            "username=Notch&serverId=abc",
            HasJoinedRelay.stripIpParam("ip=1.1.1.1&username=Notch&ip=2.2.2.2&serverId=abc&ip=3.3.3.3")
        );
        assertEquals("username=Notch&serverId=abc", HasJoinedRelay.stripIpParam("username=Notch&ip&serverId=abc"));
        assertEquals("username=Notch&serverId=abc", HasJoinedRelay.stripIpParam("username=Notch&serverId=abc&ip="));
        assertEquals("username=Notch&serverId=abc", HasJoinedRelay.stripIpParam("username=Notch&%69p=1.2.3.4&serverId=abc"));
        assertEquals("", HasJoinedRelay.stripIpParam("ip=1.2.3.4"));

        String unchanged = "username=Steve%5F1&serverId=-1a%2Bb&ipAddress=1.2.3.4&myip=2&IP=3";
        assertEquals(unchanged, HasJoinedRelay.stripIpParam(unchanged));
        assertFalse(HasJoinedRelay.hasIpParam(unchanged));

        String encoded = "username=Steve%5F1&ip=2001%3Adb8%3A%3A1&serverId=-1a%2Bb&extra=hello%20world";
        assertTrue(HasJoinedRelay.hasIpParam(encoded));
        assertEquals("username=Steve%5F1&serverId=-1a%2Bb&extra=hello%20world", HasJoinedRelay.stripIpParam(encoded));
    }

    @Test
    void stripsIpOnlyForConfiguredUpstreamsWhilePreservingVerbatimForOthers() throws Exception {
        handlers.put("mojang", ex -> sendBytes(ex, 200, profileBytes));

        MineLinkConfig cfg = new MineLinkConfig(
            Map.of(
                "minehut", upstream("minehut"),
                "minekeep", upstream("minekeep"),
                "mojang", upstream("mojang")
            ),
            List.of("minehut", "minekeep", "mojang"),
            Set.of("minehut", "minekeep"),
            1000,
            250,
            2000,
            3,
            30_000,
            DirectBridgeConfig.disabled()
        );

        String rawQuery = "username=Steve%5F1&ip=203.0.113.9&serverId=-1a%2Bb";
        HasJoinedRelay.Result result = relay.fanOut(cfg.orderedUpstreams(), rawQuery, cfg).get(5, TimeUnit.SECONDS);

        HasJoinedRelay.Result.Match match = assertInstanceOf(HasJoinedRelay.Result.Match.class, result);
        assertEquals("mojang", match.upstream());
        assertEquals(List.of("username=Steve%5F1&serverId=-1a%2Bb"), hits.get("minehut"));
        assertEquals(List.of("username=Steve%5F1&serverId=-1a%2Bb"), hits.get("minekeep"));
        assertEquals(List.of(rawQuery), hits.get("mojang"));
    }

    @Test
    void softDemotionMovesFailingUpstreamToBackPreserves503AndExpiresWithClock() throws Exception {
        AtomicLong clockNanos = new AtomicLong(1_000_000_000L);
        List<String> warnLogs = new CopyOnWriteArrayList<>();
        List<String> infoLogs = new CopyOnWriteArrayList<>();
        Logger capturingLogger = capturingLogger(warnLogs, infoLogs);

        try (HasJoinedRelay trackedRelay = new HasJoinedRelay(capturingLogger, clockNanos::get)) {
            MineLinkConfig cfg = new MineLinkConfig(
                Map.of(
                    "minehut", upstream("minehut"),
                    "minekeep", upstream("minekeep"),
                    "mojang", upstream("mojang")
                ),
                List.of("minehut", "minekeep", "mojang"),
                Set.of(),
                1000,
                500,
                3000,
                3,
                30_000,
                DirectBridgeConfig.disabled()
            );

            handlers.put("minehut", ex -> {
                ex.sendResponseHeaders(502, -1);
                ex.close();
            });
            handlers.put("minekeep", ex -> sendBytes(ex, 200, profileBytes));

            // Failures 1 & 2: below threshold, not demoted yet.
            for (int i = 0; i < 2; i++) {
                HasJoinedRelay.Result r = trackedRelay.fanOut(cfg.orderedUpstreams(), "username=Notch&serverId=f" + i, cfg)
                    .get(5, TimeUnit.SECONDS);
                assertEquals("minekeep", assertInstanceOf(HasJoinedRelay.Result.Match.class, r).upstream());
                assertTrue(trackedRelay.demotedUpstreams(cfg).isEmpty());
                assertTrue(warnLogs.isEmpty());
            }

            // Failure 3: reaches threshold -> demoted for 30s, WARN logged once.
            HasJoinedRelay.Result third = trackedRelay.fanOut(cfg.orderedUpstreams(), "username=Notch&serverId=f2", cfg)
                .get(5, TimeUnit.SECONDS);
            assertEquals("minekeep", assertInstanceOf(HasJoinedRelay.Result.Match.class, third).upstream());
            List<HasJoinedRelay.DemotedUpstream> demoted = trackedRelay.demotedUpstreams(cfg);
            assertEquals(1, demoted.size());
            assertEquals("minehut", demoted.get(0).id());
            assertEquals(30_000L, demoted.get(0).remainingMs());
            assertEquals(1, warnLogs.size());
            assertTrue(warnLogs.get(0).contains("minehut"));

            // Next login: healthy minekeep answers immediately; demoted minehut is NEVER queried.
            hits.clear();
            arrivalOrder.clear();
            HasJoinedRelay.Result fast = trackedRelay.fanOut(cfg.orderedUpstreams(), "username=Notch&serverId=fast", cfg)
                .get(5, TimeUnit.SECONDS);
            assertEquals("minekeep", assertInstanceOf(HasJoinedRelay.Result.Match.class, fast).upstream());
            assertEquals(List.of("minekeep"), arrivalOrder);
            assertNull(hits.get("minehut"));

            // Healthy relative order preserved: minekeep (204) -> mojang (200), minehut untouched.
            handlers.remove("minekeep");
            handlers.put("mojang", ex -> sendBytes(ex, 200, profileBytes));
            hits.clear();
            arrivalOrder.clear();
            HasJoinedRelay.Result mojangMatch = trackedRelay.fanOut(cfg.orderedUpstreams(), "username=Notch&serverId=mj", cfg)
                .get(5, TimeUnit.SECONDS);
            assertEquals("mojang", assertInstanceOf(HasJoinedRelay.Result.Match.class, mojangMatch).upstream());
            assertEquals(List.of("minekeep", "mojang"), arrivalOrder);
            assertNull(hits.get("minehut"));

            // Critical invariant: if all healthy upstreams return 204, demoted minehut IS still checked
            // so 503 accuracy is preserved instead of falsely returning 204.
            handlers.remove("mojang");
            hits.clear();
            arrivalOrder.clear();
            clockNanos.addAndGet(TimeUnit.SECONDS.toNanos(10));
            HasJoinedRelay.Result allHealthy204 = trackedRelay.fanOut(cfg.orderedUpstreams(), "username=Notch&serverId=err", cfg)
                .get(5, TimeUnit.SECONDS);
            HasJoinedRelay.Result.Error err = assertInstanceOf(HasJoinedRelay.Result.Error.class, allHealthy204);
            assertTrue(err.summary().contains("minehut: status 502"), err.summary());
            assertEquals(List.of("minekeep", "mojang", "minehut"), arrivalOrder);
            assertEquals(1, warnLogs.size(), "Should not re-log WARN during active cooldown");
            assertEquals(20_000L, trackedRelay.demotedUpstreams(cfg).get(0).remainingMs());

            // Advance clock to cooldown expiry: minehut returns to primary priority automatically.
            clockNanos.addAndGet(TimeUnit.SECONDS.toNanos(20));
            assertTrue(trackedRelay.demotedUpstreams(cfg).isEmpty());
            handlers.put("minehut", ex -> sendBytes(ex, 200, profileBytes));
            arrivalOrder.clear();
            HasJoinedRelay.Result recovered = trackedRelay.fanOut(cfg.orderedUpstreams(), "username=Notch&serverId=rec", cfg)
                .get(5, TimeUnit.SECONDS);
            assertEquals("minehut", assertInstanceOf(HasJoinedRelay.Result.Match.class, recovered).upstream());
            assertEquals(List.of("minehut"), arrivalOrder);
            assertEquals(1, infoLogs.size());
            assertTrue(infoLogs.get(0).contains("minehut"));
        }
    }

    @Test
    void softDemotionRecoversImmediatelyOnClean204AndHonorsZeroDisable() throws Exception {
        AtomicLong clockNanos = new AtomicLong(1_000_000_000L);
        List<String> warnLogs = new CopyOnWriteArrayList<>();
        List<String> infoLogs = new CopyOnWriteArrayList<>();

        try (HasJoinedRelay trackedRelay = new HasJoinedRelay(capturingLogger(warnLogs, infoLogs), clockNanos::get)) {
            MineLinkConfig cfg = new MineLinkConfig(
                Map.of("minehut", upstream("minehut"), "minekeep", upstream("minekeep")),
                List.of("minehut", "minekeep"),
                Set.of(),
                1000,
                500,
                3000,
                2,
                30_000,
                DirectBridgeConfig.disabled()
            );

            handlers.put("minehut", ex -> sendBytes(ex, 200, "not-json".getBytes(StandardCharsets.UTF_8)));
            handlers.put("minekeep", ex -> sendBytes(ex, 200, profileBytes));

            trackedRelay.fanOut(cfg.orderedUpstreams(), "username=Notch&serverId=1", cfg).get(5, TimeUnit.SECONDS);
            trackedRelay.fanOut(cfg.orderedUpstreams(), "username=Notch&serverId=2", cfg).get(5, TimeUnit.SECONDS);
            assertEquals(1, trackedRelay.demotedUpstreams(cfg).size());

            // During cooldown, both upstreams return 204 -> minehut recovers immediately on 204.
            handlers.remove("minehut");
            handlers.remove("minekeep");
            arrivalOrder.clear();
            HasJoinedRelay.Result noMatch = trackedRelay.fanOut(cfg.orderedUpstreams(), "username=Notch&serverId=3", cfg)
                .get(5, TimeUnit.SECONDS);
            assertInstanceOf(HasJoinedRelay.Result.NoMatch.class, noMatch);
            assertEquals(List.of("minekeep", "minehut"), arrivalOrder);
            assertTrue(trackedRelay.demotedUpstreams(cfg).isEmpty());
            assertEquals(1, infoLogs.size());

            // Next login queries minehut first again.
            arrivalOrder.clear();
            trackedRelay.fanOut(cfg.orderedUpstreams(), "username=Notch&serverId=4", cfg).get(5, TimeUnit.SECONDS);
            assertEquals(List.of("minehut", "minekeep"), arrivalOrder);

            // Re-demote minehut, then verify immediate recovery on clean 200 during cooldown.
            handlers.put("minehut", ex -> {
                ex.sendResponseHeaders(500, -1);
                ex.close();
            });
            trackedRelay.fanOut(cfg.orderedUpstreams(), "username=Notch&serverId=5a", cfg).get(5, TimeUnit.SECONDS);
            trackedRelay.fanOut(cfg.orderedUpstreams(), "username=Notch&serverId=5b", cfg).get(5, TimeUnit.SECONDS);
            assertEquals(1, trackedRelay.demotedUpstreams(cfg).size());

            handlers.put("minehut", ex -> sendBytes(ex, 200, profileBytes));
            arrivalOrder.clear();
            HasJoinedRelay.Result matchDuringCooldown = trackedRelay.fanOut(cfg.orderedUpstreams(), "username=Notch&serverId=5c", cfg)
                .get(5, TimeUnit.SECONDS);
            assertEquals("minehut", assertInstanceOf(HasJoinedRelay.Result.Match.class, matchDuringCooldown).upstream());
            assertEquals(List.of("minekeep", "minehut"), arrivalOrder);
            assertTrue(trackedRelay.demotedUpstreams(cfg).isEmpty());
            assertEquals(2, infoLogs.size());

            // Re-demote minehut, then disable demotion via demote-after-failures = 0.
            handlers.put("minehut", ex -> {
                ex.sendResponseHeaders(500, -1);
                ex.close();
            });
            trackedRelay.fanOut(cfg.orderedUpstreams(), "username=Notch&serverId=5", cfg).get(5, TimeUnit.SECONDS);
            trackedRelay.fanOut(cfg.orderedUpstreams(), "username=Notch&serverId=6", cfg).get(5, TimeUnit.SECONDS);
            assertEquals(1, trackedRelay.demotedUpstreams(cfg).size());

            MineLinkConfig disabledCfg = new MineLinkConfig(
                cfg.upstreams(),
                cfg.order(),
                Set.of(),
                1000,
                500,
                3000,
                0,
                30_000,
                DirectBridgeConfig.disabled()
            );
            assertTrue(trackedRelay.demotedUpstreams(disabledCfg).isEmpty());
            handlers.put("minekeep", ex -> sendBytes(ex, 200, profileBytes));
            arrivalOrder.clear();
            trackedRelay.fanOut(disabledCfg.orderedUpstreams(), "username=Notch&serverId=7", disabledCfg)
                .get(5, TimeUnit.SECONDS);
            assertEquals(List.of("minehut", "minekeep"), arrivalOrder);
            assertTrue(trackedRelay.demotedUpstreams(cfg).isEmpty(), "Prior demotion state should be cleared when disabled");
        }
    }

    @Test
    void softDemotionCountsDeadlineHitsOnlyForInFlightAndIgnoresCancelledLosers() throws Exception {
        AtomicLong clockNanos = new AtomicLong(1_000_000_000L);
        try (HasJoinedRelay trackedRelay = new HasJoinedRelay(capturingLogger(new CopyOnWriteArrayList<>(), new CopyOnWriteArrayList<>()), clockNanos::get)) {
            MineLinkConfig cfg = new MineLinkConfig(
                Map.of("minehut", upstream("minehut"), "minekeep", upstream("minekeep")),
                List.of("minehut", "minekeep"),
                Set.of(),
                5000,
                5000,
                120,
                1,
                30_000,
                DirectBridgeConfig.disabled()
            );

            handlers.put("minehut", ex -> {
                sleepQuietly(1000);
                ex.sendResponseHeaders(204, -1);
                ex.close();
            });

            HasJoinedRelay.Result res = trackedRelay.fanOut(cfg.orderedUpstreams(), "username=Notch&serverId=dl", cfg)
                .get(5, TimeUnit.SECONDS);
            assertInstanceOf(HasJoinedRelay.Result.Error.class, res);

            List<HasJoinedRelay.DemotedUpstream> demoted = trackedRelay.demotedUpstreams(cfg);
            assertEquals(1, demoted.size());
            assertEquals("minehut", demoted.get(0).id(), "Only in-flight minehut should be demoted, not unreached minekeep");
        }
    }

    private static Logger capturingLogger(List<String> warnings, List<String> infos) {
        return (Logger) Proxy.newProxyInstance(
            Logger.class.getClassLoader(),
            new Class<?>[] {Logger.class},
            (proxy, method, args) -> {
                if ("warn".equals(method.getName()) && args != null && args.length >= 1) {
                    warnings.add(formatSlf4j(args));
                    return null;
                }
                if ("info".equals(method.getName()) && args != null && args.length >= 1) {
                    infos.add(formatSlf4j(args));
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

    private static String formatSlf4j(Object[] args) {
        String template = String.valueOf(args[0]);
        if (args.length == 1) {
            return template;
        }
        Object[] params;
        if (args.length == 2 && args[1] instanceof Object[] arr) {
            params = arr;
        } else {
            params = Arrays.copyOfRange(args, 1, args.length);
        }
        StringBuilder sb = new StringBuilder(template);
        for (Object p : params) {
            int idx = sb.indexOf("{}");
            if (idx < 0) {
                break;
            }
            sb.replace(idx, idx + 2, String.valueOf(p));
        }
        return sb.toString();
    }
}
