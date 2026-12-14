package dev.minelink.velocity;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpServer;
import com.velocitypowered.api.command.Command;
import com.velocitypowered.api.command.CommandManager;
import com.velocitypowered.api.command.CommandMeta;
import com.velocitypowered.api.command.CommandSource;
import com.velocitypowered.api.command.SimpleCommand;
import com.velocitypowered.api.event.EventManager;
import com.velocitypowered.api.event.connection.DisconnectEvent;
import com.velocitypowered.api.event.connection.PostLoginEvent;
import com.velocitypowered.api.event.proxy.ListenerBoundEvent;
import com.velocitypowered.api.event.proxy.ProxyInitializeEvent;
import com.velocitypowered.api.event.proxy.ProxyReloadEvent;
import com.velocitypowered.api.event.proxy.ProxyShutdownEvent;
import com.velocitypowered.api.network.ListenerType;
import com.velocitypowered.api.proxy.Player;
import com.velocitypowered.api.proxy.ProxyServer;
import com.velocitypowered.api.proxy.config.ProxyConfig;
import dev.minelink.velocity.api.MineLinkApi;
import dev.minelink.velocity.api.MineLinkProvider;
import dev.minelink.velocity.api.PlayerUpstreamAuthenticatedEvent;
import dev.minelink.velocity.api.UpstreamSnapshot;
import dev.minelink.velocity.command.MineLinkCommand;
import java.io.DataInputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Proxy;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;

class MineLinkPluginAndCommandTest {

    private String originalSessionServerProperty;

    @BeforeEach
    void saveProperty() {
        originalSessionServerProperty = System.getProperty(MineLinkPlugin.SESSION_SERVER_PROPERTY);
        System.clearProperty(MineLinkPlugin.SESSION_SERVER_PROPERTY);
    }

    @AfterEach
    void restoreProperty() {
        if (originalSessionServerProperty == null) {
            System.clearProperty(MineLinkPlugin.SESSION_SERVER_PROPERTY);
        } else {
            System.setProperty(MineLinkPlugin.SESSION_SERVER_PROPERTY, originalSessionServerProperty);
        }
    }

    @Test
    void initializesHooksSessionPropertyReloadsAndHandlesBadReload(@TempDir Path dataDir) throws Exception {
        AtomicReference<Command> registered = new AtomicReference<>();
        ProxyServer proxy = stubProxy(true, registered);
        MineLinkPlugin plugin = new MineLinkPlugin(
            proxy,
            LoggerFactory.getLogger(MineLinkPluginAndCommandTest.class),
            dataDir
        );

        try {
            plugin.onProxyInitialize(new ProxyInitializeEvent());
            assertEquals(MineLinkPlugin.Status.ACTIVE, plugin.status());
            assertTrue(plugin.loopbackPort() > 0);
            assertNotNull(registered.get());

            String prop = System.getProperty(MineLinkPlugin.SESSION_SERVER_PROPERTY);
            assertNotNull(prop);
            assertTrue(prop.startsWith("http://127.0.0.1:" + plugin.loopbackPort() + "/"));

            SimpleCommand cmd = (SimpleCommand) registered.get();
            assertEquals(List.of("status", "reload", "test", "who", "debug"), cmd.suggest(invocation(stubSource(true, new ArrayList<>()))));
            assertEquals(List.of("reload"), cmd.suggest(invocation(stubSource(true, new ArrayList<>()), "re")));
            assertEquals(List.of(), cmd.suggest(invocation(stubSource(true, new ArrayList<>()), "status", "extra")));
            assertTrue(cmd.hasPermission(invocation(stubSource(true, new ArrayList<>()))));
            assertFalse(cmd.hasPermission(invocation(stubSource(false, new ArrayList<>()))));

            List<String> statusOut = new ArrayList<>();
            cmd.execute(invocation(stubSource(true, statusOut)));
            assertTrue(statusOut.stream().anyMatch(s -> s.contains("Active")));
            assertTrue(statusOut.stream().anyMatch(s -> s.contains("127.0.0.1:" + plugin.loopbackPort())));
            assertTrue(statusOut.stream().anyMatch(s -> s.contains("Online: 0")));
            assertTrue(statusOut.stream().anyMatch(s -> s.contains("minehut:")));

            Files.writeString(dataDir.resolve("config.toml"), "order = [");
            List<String> badReloadOut = new ArrayList<>();
            cmd.execute(invocation(stubSource(true, badReloadOut), "reload"));
            assertTrue(badReloadOut.stream().anyMatch(s -> s.contains("Reload failed:")));
            assertEquals(List.of("minehut", "minekeep"), plugin.currentConfig().order());

            Files.writeString(dataDir.resolve("config.toml"), "order = [\"minekeep\"]\nstager-ms = 0\n");
            List<String> okReloadOut = new ArrayList<>();
            cmd.execute(invocation(stubSource(true, okReloadOut), "reload"));
            assertTrue(okReloadOut.stream().anyMatch(s -> s.contains("Config reloaded.")));
            assertTrue(okReloadOut.stream().anyMatch(s -> s.contains("stager-ms")));
            assertEquals(List.of("minekeep"), plugin.currentConfig().order());

            plugin.onProxyReload(new ProxyReloadEvent());

            // Ensure PostLoginEvent / DisconnectEvent handle null EventManager gracefully.
            Player stub = stubPlayer(UUID.randomUUID(), "NullEventMgr");
            plugin.onPostLogin(new PostLoginEvent(stub));
            plugin.onDisconnect(new DisconnectEvent(stub, DisconnectEvent.LoginStatus.SUCCESSFUL_LOGIN));

            List<String> usageOut = new ArrayList<>();
            cmd.execute(invocation(stubSource(true, usageOut), "unknown"));
            assertTrue(usageOut.stream().anyMatch(s -> s.contains("Usage: /minelink <status|reload|test|who|debug>")));
        } finally {
            plugin.onProxyShutdown(new ProxyShutdownEvent());
        }
        assertEquals(MineLinkPlugin.Status.NOT_STARTED, plugin.status());
        assertTrue(MineLinkProvider.api().isEmpty());
        assertThrows(IllegalStateException.class, MineLinkProvider::get);
    }

    @Test
    void respectsExistingSystemPropertyAndReportsInactiveInStatus(@TempDir Path dataDir) {
        System.setProperty(MineLinkPlugin.SESSION_SERVER_PROPERTY, "https://custom.example/hasJoined");
        AtomicReference<Command> registered = new AtomicReference<>();
        MineLinkPlugin plugin = new MineLinkPlugin(
            stubProxy(false, registered),
            LoggerFactory.getLogger(MineLinkPluginAndCommandTest.class),
            dataDir
        );

        try {
            plugin.onProxyInitialize(new ProxyInitializeEvent());
            assertEquals(MineLinkPlugin.Status.EXTERNAL_PROPERTY, plugin.status());
            assertTrue(MineLinkProvider.api().isEmpty());
            assertEquals("https://custom.example/hasJoined", System.getProperty(MineLinkPlugin.SESSION_SERVER_PROPERTY));
            assertNotNull(registered.get());

            List<String> out = new ArrayList<>();
            SimpleCommand cmd = (SimpleCommand) registered.get();
            cmd.execute(invocation(stubSource(true, out), "status"));
            assertTrue(out.stream().anyMatch(s -> s.contains("Inactive")));
            assertTrue(out.stream().anyMatch(s -> s.contains("External -Dmojang.sessionserver is set")));
            assertTrue(out.stream().anyMatch(s -> s.contains("online-mode is false")));

            List<String> reloadOut = new ArrayList<>();
            cmd.execute(invocation(stubSource(true, reloadOut), "reload"));
            assertTrue(reloadOut.stream().anyMatch(s -> s.contains("inactive")));
        } finally {
            plugin.onProxyShutdown(new ProxyShutdownEvent());
        }
    }

    @Test
    void handlesBrokenConfigAtStartupWithoutThrowing(@TempDir Path dataDir) throws Exception {
        Files.writeString(dataDir.resolve("config.toml"), "order = \"minehut\"");
        AtomicReference<Command> registered = new AtomicReference<>();
        MineLinkPlugin plugin = new MineLinkPlugin(
            stubProxy(true, registered),
            LoggerFactory.getLogger(MineLinkPluginAndCommandTest.class),
            dataDir
        );

        plugin.onProxyInitialize(new ProxyInitializeEvent());
        assertEquals(MineLinkPlugin.Status.NOT_STARTED, plugin.status());
        assertNull(registered.get());
        assertNull(System.getProperty(MineLinkPlugin.SESSION_SERVER_PROPERTY));
    }

    @Test
    void managesDirectBridgeLifecycleAcrossReloadsAndReportsInStatus(@TempDir Path dataDir) throws Exception {
        InetAddress loopback = InetAddress.getByAddress(new byte[] {127, 0, 0, 1});
        try (ServerSocket fakeVelocity = new ServerSocket(0, 8, loopback)) {
            int velocityPort = fakeVelocity.getLocalPort();
            int bridgePort;
            try (ServerSocket portProbe = new ServerSocket(0, 1, loopback)) {
                bridgePort = portProbe.getLocalPort();
            }

            AtomicReference<Command> registered = new AtomicReference<>();
            ProxyServer proxy = stubProxy(
                true,
                new InetSocketAddress(InetAddress.getByName("0.0.0.0"), velocityPort),
                registered
            );
            MineLinkPlugin plugin = new MineLinkPlugin(
                proxy,
                LoggerFactory.getLogger(MineLinkPluginAndCommandTest.class),
                dataDir
            );

            try {
                plugin.onProxyInitialize(new ProxyInitializeEvent());
                assertFalse(plugin.isDirectBridgeActive());

                Files.writeString(dataDir.resolve("config.toml"), """
                    order = ["minehut", "minekeep", "mojang"]

                    [direct-bridge]
                    enabled = true
                    bind = "127.0.0.1:%d"
                    """.formatted(bridgePort));

                SimpleCommand cmd = (SimpleCommand) registered.get();
                List<String> reloadOut = new ArrayList<>();
                cmd.execute(invocation(stubSource(true, reloadOut), "reload"));
                assertTrue(reloadOut.stream().anyMatch(s -> s.contains("Config reloaded.")));
                assertTrue(plugin.isDirectBridgeActive());
                assertEquals(bridgePort, plugin.directBridgeBoundAddress().getPort());
                assertEquals(velocityPort, plugin.directBridgeTargetAddress().getPort());
                assertEquals("127.0.0.1", plugin.directBridgeTargetAddress().getAddress().getHostAddress());

                List<String> statusOut = new ArrayList<>();
                cmd.execute(invocation(stubSource(true, statusOut), "status"));
                assertTrue(statusOut.stream().anyMatch(s -> s.contains("Direct bridge:") && s.contains("127.0.0.1:" + bridgePort)));

                try (Socket client = new Socket(loopback, bridgePort);
                     Socket accepted = fakeVelocity.accept()) {
                    accepted.setSoTimeout(3_000);
                    DataInputStream in = new DataInputStream(accepted.getInputStream());
                    byte[] header = new byte[28];
                    in.readFully(header);
                    assertEquals(0x21, header[12] & 0xFF);
                    assertEquals(0x11, header[13] & 0xFF);
                    assertEquals(client.getLocalPort(), ((header[24] & 0xFF) << 8) | (header[25] & 0xFF));
                }

                Files.writeString(dataDir.resolve("config.toml"), """
                    order = ["minehut", "minekeep"]

                    [direct-bridge]
                    enabled = false
                    bind = "127.0.0.1:%d"
                    """.formatted(bridgePort));
                cmd.execute(invocation(stubSource(true, new ArrayList<>()), "reload"));
                assertFalse(plugin.isDirectBridgeActive());
            } finally {
                plugin.onProxyShutdown(new ProxyShutdownEvent());
            }
        }
    }

    @Test
    void usesListenerBoundAddressOverVelocityTomlAndSurfacesReloadTargetError(@TempDir Path dataDir) throws Exception {
        InetAddress loopback = InetAddress.getByAddress(new byte[] {127, 0, 0, 1});
        try (ServerSocket fakeVelocity = new ServerSocket(0, 8, loopback)) {
            int cliOverridePort = fakeVelocity.getLocalPort();
            int bridgePort;
            try (ServerSocket portProbe = new ServerSocket(0, 1, loopback)) {
                bridgePort = portProbe.getLocalPort();
            }

            Files.writeString(dataDir.resolve("config.toml"), """
                order = ["minehut", "minekeep", "mojang"]

                [direct-bridge]
                enabled = true
                bind = "127.0.0.1:%d"
                """.formatted(bridgePort));

            AtomicReference<Command> registered = new AtomicReference<>();
            // velocity.toml reports 25577, while Velocity actually binds cliOverridePort via --port.
            ProxyServer proxy = stubProxy(
                true,
                new InetSocketAddress(InetAddress.getByName("0.0.0.0"), 25577),
                registered
            );
            MineLinkPlugin plugin = new MineLinkPlugin(
                proxy,
                LoggerFactory.getLogger(MineLinkPluginAndCommandTest.class),
                dataDir
            );

            try {
                plugin.onProxyInitialize(new ProxyInitializeEvent());
                assertFalse(plugin.isDirectBridgeActive(), "Auto-target bridge should wait for ListenerBoundEvent");

                // Non-Minecraft listeners (GS4 query) must be ignored.
                plugin.onListenerBound(new ListenerBoundEvent(
                    new InetSocketAddress(InetAddress.getByName("0.0.0.0"), 19132),
                    ListenerType.QUERY
                ));
                assertFalse(plugin.isDirectBridgeActive());

                plugin.onListenerBound(new ListenerBoundEvent(
                    new InetSocketAddress(InetAddress.getByName("0.0.0.0"), cliOverridePort),
                    ListenerType.MINECRAFT
                ));
                assertTrue(plugin.isDirectBridgeActive());
                assertEquals(cliOverridePort, plugin.directBridgeTargetAddress().getPort());
                assertEquals("127.0.0.1", plugin.directBridgeTargetAddress().getAddress().getHostAddress());

                // Reload without changing direct-bridge keeps using the ListenerBoundEvent port.
                SimpleCommand cmd = (SimpleCommand) registered.get();
                List<String> reloadOk = new ArrayList<>();
                cmd.execute(invocation(stubSource(true, reloadOk), "reload"));
                assertTrue(reloadOk.stream().anyMatch(s -> s.contains("Config reloaded.")));
                assertEquals(cliOverridePort, plugin.directBridgeTargetAddress().getPort());

                // Reload with an unresolved target keeps the existing bridge active and surfaces the error in status.
                Files.writeString(dataDir.resolve("config.toml"), """
                    order = ["minehut", "minekeep", "mojang"]

                    [direct-bridge]
                    enabled = true
                    bind = "127.0.0.1:%d"
                    target = "unresolved.invalid.:25577"
                    """.formatted(bridgePort));
                List<String> reloadBadTarget = new ArrayList<>();
                cmd.execute(invocation(stubSource(true, reloadBadTarget), "reload"));
                assertTrue(reloadBadTarget.stream().anyMatch(s -> s.contains("unresolved.invalid.")));
                assertTrue(plugin.isDirectBridgeActive());
                assertEquals(cliOverridePort, plugin.directBridgeTargetAddress().getPort());

                List<String> statusOut = new ArrayList<>();
                cmd.execute(invocation(stubSource(true, statusOut), "status"));
                assertTrue(statusOut.stream().anyMatch(s -> s.contains("Direct bridge:") && s.contains("127.0.0.1:" + bridgePort)));
                assertTrue(statusOut.stream().anyMatch(s -> s.contains("Direct bridge error:") && s.contains("unresolved.invalid.")));

                // Reload with an unresolved bind also keeps the existing bridge active rather than tearing it down first.
                Files.writeString(dataDir.resolve("config.toml"), """
                    order = ["minehut", "minekeep", "mojang"]

                    [direct-bridge]
                    enabled = true
                    bind = "unresolved.invalid.:%d"
                    """.formatted(bridgePort));
                List<String> reloadBadBind = new ArrayList<>();
                cmd.execute(invocation(stubSource(true, reloadBadBind), "reload"));
                assertTrue(reloadBadBind.stream().anyMatch(s -> s.contains("unresolved.invalid.")));
                assertTrue(plugin.isDirectBridgeActive());
                assertEquals(bridgePort, plugin.directBridgeBoundAddress().getPort());
                assertEquals(cliOverridePort, plugin.directBridgeTargetAddress().getPort());
            } finally {
                plugin.onProxyShutdown(new ProxyShutdownEvent());
            }
        }
    }

    @Test
    void startsExplicitTargetBridgeOnInitializeAndIgnoresSubsequentListenerBound(@TempDir Path dataDir) throws Exception {
        InetAddress loopback = InetAddress.getByAddress(new byte[] {127, 0, 0, 1});
        try (ServerSocket fakeVelocity = new ServerSocket(0, 8, loopback)) {
            int explicitPort = fakeVelocity.getLocalPort();
            int bridgePort;
            try (ServerSocket portProbe = new ServerSocket(0, 1, loopback)) {
                bridgePort = portProbe.getLocalPort();
            }

            Files.writeString(dataDir.resolve("config.toml"), """
                order = ["minehut", "minekeep", "mojang"]

                [direct-bridge]
                enabled = true
                bind = "127.0.0.1:%d"
                target = "127.0.0.1:%d"
                """.formatted(bridgePort, explicitPort));

            AtomicReference<Command> registered = new AtomicReference<>();
            ProxyServer proxy = stubProxy(
                true,
                new InetSocketAddress(InetAddress.getByName("0.0.0.0"), 25577),
                registered
            );
            MineLinkPlugin plugin = new MineLinkPlugin(
                proxy,
                LoggerFactory.getLogger(MineLinkPluginAndCommandTest.class),
                dataDir
            );

            try {
                plugin.onProxyInitialize(new ProxyInitializeEvent());
                assertTrue(plugin.isDirectBridgeActive());
                assertEquals(explicitPort, plugin.directBridgeTargetAddress().getPort());

                // ListenerBoundEvent with a different port must not disturb an explicit target bridge.
                plugin.onListenerBound(new ListenerBoundEvent(
                    new InetSocketAddress(InetAddress.getByName("0.0.0.0"), 25599),
                    ListenerType.MINECRAFT
                ));
                assertTrue(plugin.isDirectBridgeActive());
                assertEquals(explicitPort, plugin.directBridgeTargetAddress().getPort());
            } finally {
                plugin.onProxyShutdown(new ProxyShutdownEvent());
            }
        }
    }

    @Test
    void tracksAttributionFiresApiEventUpdatesStatusWhoAndDebugReload(@TempDir Path dataDir) throws Exception {
        byte[] notchBytes;
        try (InputStream in = getClass().getResourceAsStream("/notch-profile-signed.json")) {
            notchBytes = in.readAllBytes();
        }
        UUID notchId = UUID.fromString("069a79f4-44e9-4726-a5be-fca90e38aaf5");
        UUID alexId = UUID.fromString("11111111-2222-3333-4444-555555555555");
        UUID offlineId = UUID.fromString("99999999-8888-7777-6666-555555555555");
        byte[] alexBytes = """
            {"id":"11111111222233334444555555555555","name":"Alex","properties":[]}
            """.getBytes(StandardCharsets.UTF_8);

        ExecutorService mockExec = Executors.newCachedThreadPool();
        HttpServer mockUpstreams = HttpServer.create(
            new InetSocketAddress(InetAddress.getByAddress(new byte[] {127, 0, 0, 1}), 0),
            0
        );
        mockUpstreams.setExecutor(mockExec);
        mockUpstreams.createContext("/", ex -> {
            String path = ex.getRequestURI().getRawPath();
            String query = ex.getRequestURI().getRawQuery();
            if (path.startsWith("/minehut") && query != null && query.contains("username=Notch")) {
                ex.getResponseHeaders().set("Content-Type", "application/json");
                ex.sendResponseHeaders(200, notchBytes.length);
                try (OutputStream out = ex.getResponseBody()) {
                    out.write(notchBytes);
                }
            } else if (path.startsWith("/minekeep") && query != null && query.contains("username=Alex")) {
                ex.getResponseHeaders().set("Content-Type", "application/json");
                ex.sendResponseHeaders(200, alexBytes.length);
                try (OutputStream out = ex.getResponseBody()) {
                    out.write(alexBytes);
                }
            } else if (path.startsWith("/minekeep") && query != null && query.contains("username=Broken")) {
                ex.sendResponseHeaders(502, -1);
                ex.close();
            } else {
                ex.sendResponseHeaders(204, -1);
                ex.close();
            }
        });
        mockUpstreams.start();
        String mockBase = "http://127.0.0.1:" + mockUpstreams.getAddress().getPort();

        Files.writeString(dataDir.resolve("config.toml"), """
            order = ["minehut", "minekeep"]
            debug = false

            [upstreams]
            minehut = "%s/minehut/hasJoined"
            minekeep = "%s/minekeep/hasJoined"
            """.formatted(mockBase, mockBase));

        List<Player> onlinePlayers = new CopyOnWriteArrayList<>();
        List<Object> firedEvents = new CopyOnWriteArrayList<>();
        AtomicReference<Command> registered = new AtomicReference<>();
        ProxyServer proxy = stubProxy(
            true,
            new InetSocketAddress("0.0.0.0", 25577),
            registered,
            onlinePlayers,
            firedEvents
        );

        MineLinkPlugin plugin = new MineLinkPlugin(
            proxy,
            LoggerFactory.getLogger(MineLinkPluginAndCommandTest.class),
            dataDir
        );

        try {
            plugin.onProxyInitialize(new ProxyInitializeEvent());
            MineLinkApi api = MineLinkProvider.get();
            assertEquals(Optional.of(api), MineLinkProvider.api());

            String sessionUrl = System.getProperty(MineLinkPlugin.SESSION_SERVER_PROPERTY);
            HttpClient http = HttpClient.newHttpClient();

            // 1. Notch matches on minehut
            HttpResponse<byte[]> notchRes = http.send(
                HttpRequest.newBuilder(URI.create(sessionUrl + "?username=Notch&serverId=s1")).GET().build(),
                HttpResponse.BodyHandlers.ofByteArray()
            );
            assertEquals(200, notchRes.statusCode());
            // Visible as pending before PostLoginEvent (e.g. during LoginEvent)
            assertEquals(Optional.of("minehut"), api.upstreamOf(notchId));

            Player notch = stubPlayer(notchId, "Notch");
            onlinePlayers.add(notch);
            plugin.onPostLogin(new PostLoginEvent(notch));

            assertEquals(Optional.of("minehut"), api.upstreamOf(notch));
            assertEquals(1, firedEvents.size());
            PlayerUpstreamAuthenticatedEvent authEvent =
                assertInstanceOf(PlayerUpstreamAuthenticatedEvent.class, firedEvents.get(0));
            assertEquals(notch, authEvent.player());
            assertEquals(notchId, authEvent.playerId());
            assertEquals("Notch", authEvent.username());
            assertEquals("minehut", authEvent.upstream());
            assertNotNull(authEvent.authenticatedAt());

            // 2. Alex matches on minekeep (miss on minehut, match on minekeep)
            HttpResponse<byte[]> alexRes = http.send(
                HttpRequest.newBuilder(URI.create(sessionUrl + "?username=Alex&serverId=s2")).GET().build(),
                HttpResponse.BodyHandlers.ofByteArray()
            );
            assertEquals(200, alexRes.statusCode());
            Player alex = stubPlayer(alexId, "Alex");
            onlinePlayers.add(alex);
            plugin.onPostLogin(new PostLoginEvent(alex));

            // 3. Broken fails on minekeep (502) so status displays error metrics + last err
            HttpResponse<byte[]> brokenRes = http.send(
                HttpRequest.newBuilder(URI.create(sessionUrl + "?username=Broken&serverId=s3")).GET().build(),
                HttpResponse.BodyHandlers.ofByteArray()
            );
            assertEquals(503, brokenRes.statusCode());

            // 4. Offline-mode / untracked player
            Player untracked = stubPlayer(offlineId, "Steve");
            onlinePlayers.add(untracked);
            plugin.onPostLogin(new PostLoginEvent(untracked));
            assertTrue(api.upstreamOf(untracked).isEmpty());

            // Verify API snapshots
            assertEquals(Map.of("minehut", 1, "minekeep", 1), api.onlineCountsByUpstream());
            Map<String, UpstreamSnapshot> stats = api.upstreamStats();
            assertEquals(1L, stats.get("minehut").matches());
            assertEquals(2L, stats.get("minehut").misses());
            assertEquals(0L, stats.get("minehut").errors());
            assertEquals(1L, stats.get("minekeep").matches());
            assertEquals(1L, stats.get("minekeep").errors());
            assertEquals("status 502", stats.get("minekeep").lastError());

            SimpleCommand cmd = (SimpleCommand) registered.get();

            // Verify /minelink status shows Online counts and per-upstream metrics
            List<String> statusOut = new ArrayList<>();
            cmd.execute(invocation(stubSource(true, statusOut), "status"));
            assertTrue(statusOut.stream().anyMatch(s -> s.contains("Online: 1 minehut · 1 minekeep")));
            assertTrue(statusOut.stream().anyMatch(s -> s.contains("minehut:") && s.contains("1 match") && s.contains("avg ")));
            assertTrue(statusOut.stream().anyMatch(s -> s.contains("minekeep:") && s.contains("1 err") && s.contains("last err: status 502")));

            // Verify /minelink who and tab completion
            assertEquals(List.of("Alex", "Notch", "Steve"), cmd.suggest(invocation(stubSource(true, new ArrayList<>()), "who", "")));
            assertEquals(List.of("Notch"), cmd.suggest(invocation(stubSource(true, new ArrayList<>()), "who", "no")));

            List<String> whoNotch = new ArrayList<>();
            cmd.execute(invocation(stubSource(true, whoNotch), "who", "notch"));
            assertTrue(whoNotch.stream().anyMatch(s -> s.contains("Notch") && s.contains("minehut") && s.contains("ago")));

            List<String> whoUntracked = new ArrayList<>();
            cmd.execute(invocation(stubSource(true, whoUntracked), "who", "Steve"));
            assertTrue(whoUntracked.stream().anyMatch(s -> s.contains("Steve") && s.contains("no tracked upstream")));

            List<String> whoMissing = new ArrayList<>();
            cmd.execute(invocation(stubSource(true, whoMissing), "who", "Ghost"));
            assertTrue(whoMissing.stream().anyMatch(s -> s.contains("Ghost") && s.contains("not online")));

            List<String> whoUsage = new ArrayList<>();
            cmd.execute(invocation(stubSource(true, whoUsage), "who"));
            assertTrue(whoUsage.stream().anyMatch(s -> s.contains("Usage: /minelink who <player>")));

            // Conflicting login disconnect must not wipe existing active player attribution
            plugin.onDisconnect(new DisconnectEvent(notch, DisconnectEvent.LoginStatus.CONFLICTING_LOGIN));
            assertEquals(Optional.of("minehut"), api.upstreamOf(notchId));

            // Real disconnect clears attribution and updates online counts
            onlinePlayers.remove(notch);
            plugin.onDisconnect(new DisconnectEvent(notch, DisconnectEvent.LoginStatus.SUCCESSFUL_LOGIN));
            assertTrue(api.upstreamOf(notchId).isEmpty());
            assertEquals(Map.of("minekeep", 1), api.onlineCountsByUpstream());

            // Verify /minelink debug [on|off], suggestions, and reload reset
            assertEquals(List.of("on", "off"), cmd.suggest(invocation(stubSource(true, new ArrayList<>()), "debug", "")));
            assertEquals(List.of("off"), cmd.suggest(invocation(stubSource(true, new ArrayList<>()), "debug", "of")));
            assertFalse(plugin.isDebugEnabled());

            List<String> debugToggle = new ArrayList<>();
            cmd.execute(invocation(stubSource(true, debugToggle), "debug"));
            assertTrue(plugin.isDebugEnabled());
            assertTrue(debugToggle.stream().anyMatch(s -> s.contains("Debug logging enabled")));

            List<String> statusWithDebug = new ArrayList<>();
            cmd.execute(invocation(stubSource(true, statusWithDebug), "status"));
            assertTrue(statusWithDebug.stream().anyMatch(s -> s.contains("Debug: On")));

            // Reload resets runtime debug back to config.toml value (false)
            cmd.execute(invocation(stubSource(true, new ArrayList<>()), "reload"));
            assertFalse(plugin.isDebugEnabled());

            cmd.execute(invocation(stubSource(true, new ArrayList<>()), "debug", "on"));
            assertTrue(plugin.isDebugEnabled());
            cmd.execute(invocation(stubSource(true, new ArrayList<>()), "debug", "off"));
            assertFalse(plugin.isDebugEnabled());

            List<String> debugBadArg = new ArrayList<>();
            cmd.execute(invocation(stubSource(true, debugBadArg), "debug", "verbose"));
            assertTrue(debugBadArg.stream().anyMatch(s -> s.contains("Usage: /minelink debug [on|off]")));
        } finally {
            plugin.onProxyShutdown(new ProxyShutdownEvent());
            mockUpstreams.stop(0);
            mockExec.shutdownNow();
        }
        assertTrue(MineLinkProvider.api().isEmpty());
    }

    @Test
    void testCommandProbesAsynchronouslyGuardsOverlapIsolatesMetricsAndNeverLeaksToken(@TempDir Path dataDir) throws Exception {
        CountDownLatch releaseSlow = new CountDownLatch(1);
        CountDownLatch slowEntered = new CountDownLatch(1);
        byte[] okJson = "{\"id\":\"069a79f444e94726a5befca90e38aaf5\",\"name\":\"Notch\",\"properties\":[]}"
            .getBytes(StandardCharsets.UTF_8);

        ExecutorService mockExec = Executors.newCachedThreadPool();
        HttpServer mockUpstreams = HttpServer.create(
            new InetSocketAddress(InetAddress.getByAddress(new byte[] {127, 0, 0, 1}), 0),
            0
        );
        mockUpstreams.setExecutor(mockExec);
        mockUpstreams.createContext("/", ex -> {
            String path = ex.getRequestURI().getRawPath();
            if (path.startsWith("/ok")) {
                ex.sendResponseHeaders(204, -1);
                ex.close();
            } else if (path.startsWith("/warn")) {
                ex.sendResponseHeaders(200, okJson.length);
                try (OutputStream out = ex.getResponseBody()) {
                    out.write(okJson);
                }
            } else if (path.startsWith("/fail")) {
                ex.sendResponseHeaders(502, -1);
                ex.close();
            } else if (path.startsWith("/slow")) {
                slowEntered.countDown();
                try {
                    releaseSlow.await(2, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                ex.sendResponseHeaders(204, -1);
                ex.close();
            } else {
                ex.sendResponseHeaders(404, -1);
                ex.close();
            }
        });
        mockUpstreams.start();
        String mockBase = "http://127.0.0.1:" + mockUpstreams.getAddress().getPort();

        Files.writeString(dataDir.resolve("config.toml"), """
            order = ["ok", "warn", "fail", "slow"]
            upstream-timeout-ms = 250
            deadline-ms = 500

            [upstreams]
            ok = "%s/ok/hasJoined"
            warn = "%s/warn/hasJoined"
            fail = "%s/fail/hasJoined"
            slow = "%s/slow/hasJoined"
            """.formatted(mockBase, mockBase, mockBase, mockBase));

        AtomicReference<Command> registered = new AtomicReference<>();
        MineLinkPlugin plugin = new MineLinkPlugin(
            stubProxy(true, registered),
            LoggerFactory.getLogger(MineLinkPluginAndCommandTest.class),
            dataDir
        );

        try {
            plugin.onProxyInitialize(new ProxyInitializeEvent());
            String secretSegment = URI.create(System.getProperty(MineLinkPlugin.SESSION_SERVER_PROPERTY))
                .getRawPath()
                .split("/")[1];

            SimpleCommand cmd = (SimpleCommand) registered.get();
            List<String> probeOut = new CopyOnWriteArrayList<>();
            CountDownLatch reportFinished = new CountDownLatch(1);
            CommandSource asyncSource = (CommandSource) Proxy.newProxyInstance(
                CommandSource.class.getClassLoader(),
                new Class<?>[] {CommandSource.class},
                (proxyObj, method, args) -> {
                    if ("hasPermission".equals(method.getName())) {
                        return MineLinkCommand.PERMISSION.equals(args[0]);
                    }
                    if ("sendMessage".equals(method.getName()) && args != null && args.length >= 1 && args[0] instanceof Component c) {
                        String text = PlainTextComponentSerializer.plainText().serialize(c);
                        probeOut.add(text);
                        if (text.contains("slow:")) {
                            reportFinished.countDown();
                        }
                        return null;
                    }
                    return defaultValue(method.getReturnType());
                }
            );

            // Command returns immediately without blocking on slow upstream
            long t0 = System.currentTimeMillis();
            cmd.execute(invocation(asyncSource, "test"));
            long cmdElapsed = System.currentTimeMillis() - t0;
            assertTrue(cmdElapsed < 150, "Expected non-blocking /minelink test, took " + cmdElapsed + "ms");
            assertTrue(probeOut.stream().anyMatch(s -> s.contains("Probing 4 upstreams...")));

            // Overlapping invocation is cleanly rejected while probe is in flight
            assertTrue(slowEntered.await(2, TimeUnit.SECONDS));
            List<String> overlapOut = new ArrayList<>();
            cmd.execute(invocation(stubSource(true, overlapOut), "test"));
            assertTrue(overlapOut.stream().anyMatch(s -> s.contains("already in progress")));

            assertTrue(reportFinished.await(5, TimeUnit.SECONDS), "Timed out waiting for async probe report: " + probeOut);
            assertTrue(probeOut.stream().anyMatch(s -> s.contains("Hook: Active (127.0.0.1:" + plugin.loopbackPort() + ")")));
            assertTrue(probeOut.stream().anyMatch(s -> s.contains("online-mode: true")));
            assertTrue(probeOut.stream().anyMatch(s -> s.contains("Direct bridge: Disabled")));
            assertTrue(probeOut.stream().anyMatch(s -> s.contains("ok: OK (204,")));
            assertTrue(probeOut.stream().anyMatch(s -> s.contains("warn: WARN (200,")));
            assertTrue(probeOut.stream().anyMatch(s -> s.contains("fail: FAIL (status 502,")));
            assertTrue(probeOut.stream().anyMatch(s -> s.contains("slow: FAIL (timeout,")));

            for (String line : probeOut) {
                assertFalse(line.contains(secretSegment), "Secret token leaked in /minelink test output: " + line);
            }

            // Metrics remain completely untouched by /minelink test
            for (UpstreamSnapshot snap : plugin.upstreamStats().values()) {
                assertEquals(0L, snap.totalAttempts());
                assertEquals(0L, snap.sampleCount());
            }
        } finally {
            releaseSlow.countDown();
            plugin.onProxyShutdown(new ProxyShutdownEvent());
            mockUpstreams.stop(0);
            mockExec.shutdownNow();
        }
    }

    @Test
    void testCommandStillWorksUnderExternalPropertyAndReportsInactiveHook(@TempDir Path dataDir) throws Exception {
        System.setProperty(MineLinkPlugin.SESSION_SERVER_PROPERTY, "https://external.example/hasJoined");
        ExecutorService mockExec = Executors.newCachedThreadPool();
        HttpServer mockUpstreams = HttpServer.create(
            new InetSocketAddress(InetAddress.getByAddress(new byte[] {127, 0, 0, 1}), 0),
            0
        );
        mockUpstreams.setExecutor(mockExec);
        mockUpstreams.createContext("/", ex -> {
            ex.sendResponseHeaders(204, -1);
            ex.close();
        });
        mockUpstreams.start();
        String mockBase = "http://127.0.0.1:" + mockUpstreams.getAddress().getPort();

        Files.writeString(dataDir.resolve("config.toml"), """
            order = ["minehut"]

            [upstreams]
            minehut = "%s/minehut/hasJoined"
            """.formatted(mockBase));

        AtomicReference<Command> registered = new AtomicReference<>();
        MineLinkPlugin plugin = new MineLinkPlugin(
            stubProxy(false, registered),
            LoggerFactory.getLogger(MineLinkPluginAndCommandTest.class),
            dataDir
        );

        try {
            plugin.onProxyInitialize(new ProxyInitializeEvent());
            SimpleCommand cmd = (SimpleCommand) registered.get();
            List<String> out = new CopyOnWriteArrayList<>();
            CountDownLatch done = new CountDownLatch(1);
            CommandSource source = (CommandSource) Proxy.newProxyInstance(
                CommandSource.class.getClassLoader(),
                new Class<?>[] {CommandSource.class},
                (proxyObj, method, args) -> {
                    if ("sendMessage".equals(method.getName()) && args != null && args.length >= 1 && args[0] instanceof Component c) {
                        String text = PlainTextComponentSerializer.plainText().serialize(c);
                        out.add(text);
                        if (text.contains("minehut:")) {
                            done.countDown();
                        }
                        return null;
                    }
                    return defaultValue(method.getReturnType());
                }
            );

            cmd.execute(invocation(source, "test"));
            assertTrue(done.await(5, TimeUnit.SECONDS));
            assertTrue(out.stream().anyMatch(s -> s.contains("Hook: Inactive (external -Dmojang.sessionserver)")));
            assertTrue(out.stream().anyMatch(s -> s.contains("online-mode: false")));
            assertTrue(out.stream().anyMatch(s -> s.contains("minehut: OK (204,")));
        } finally {
            plugin.onProxyShutdown(new ProxyShutdownEvent());
            mockUpstreams.stop(0);
            mockExec.shutdownNow();
        }
    }

    @Test
    void reloadsDirectBridgeLimitsLiveWithoutDroppingConnectionsAndReportsInStatus(@TempDir Path dataDir) throws Exception {
        InetAddress loopback = InetAddress.getByAddress(new byte[] {127, 0, 0, 1});
        try (ServerSocket fakeVelocity = new ServerSocket(0, 8, loopback)) {
            int velocityPort = fakeVelocity.getLocalPort();
            int bridgePort;
            try (ServerSocket portProbe = new ServerSocket(0, 1, loopback)) {
                bridgePort = portProbe.getLocalPort();
            }

            Files.writeString(dataDir.resolve("config.toml"), """
                order = ["minehut", "minekeep", "mojang"]

                [direct-bridge]
                enabled = true
                bind = "127.0.0.1:%d"
                target = "127.0.0.1:%d"
                max-connections = 2
                max-connections-per-ip = 2
                """.formatted(bridgePort, velocityPort));

            AtomicReference<Command> registered = new AtomicReference<>();
            MineLinkPlugin plugin = new MineLinkPlugin(
                stubProxy(true, registered),
                LoggerFactory.getLogger(MineLinkPluginAndCommandTest.class),
                dataDir
            );

            try {
                plugin.onProxyInitialize(new ProxyInitializeEvent());
                assertTrue(plugin.isDirectBridgeActive());
                SimpleCommand cmd = (SimpleCommand) registered.get();

                try (Socket client1 = new Socket(loopback, bridgePort);
                     Socket backend1 = fakeVelocity.accept()) {
                    client1.setSoTimeout(3_000);
                    backend1.setSoTimeout(3_000);
                    DataInputStream backendIn = new DataInputStream(backend1.getInputStream());
                    backendIn.readFully(new byte[28]);

                    // Update limits only; bind and target are unchanged so bridge must NOT restart.
                    Files.writeString(dataDir.resolve("config.toml"), """
                        order = ["minehut", "minekeep", "mojang"]

                        [direct-bridge]
                        enabled = true
                        bind = "127.0.0.1:%d"
                        target = "127.0.0.1:%d"
                        max-connections = 5
                        max-connections-per-ip = 1
                        """.formatted(bridgePort, velocityPort));
                    List<String> reloadOut = new ArrayList<>();
                    cmd.execute(invocation(stubSource(true, reloadOut), "reload"));
                    assertTrue(reloadOut.stream().anyMatch(s -> s.contains("Config reloaded.")));

                    // Existing connection still passes bytes cleanly after reload.
                    client1.getOutputStream().write("still-alive".getBytes(StandardCharsets.UTF_8));
                    client1.getOutputStream().flush();
                    byte[] ping = new byte["still-alive".length()];
                    backendIn.readFully(ping);
                    assertEquals("still-alive", new String(ping, StandardCharsets.UTF_8));

                    // 2nd connection from 127.0.0.1 is now rejected by the newly lowered per-IP cap of 1.
                    try (Socket client2 = new Socket(loopback, bridgePort)) {
                        client2.setSoTimeout(3_000);
                        assertEquals(-1, client2.getInputStream().read());
                    }
                    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
                    while (plugin.directBridgeRejectedConnections() < 1L && System.nanoTime() < deadline) {
                        Thread.sleep(10);
                    }
                    assertEquals(1L, plugin.directBridgeRejectedConnections());

                    List<String> statusOut = new ArrayList<>();
                    cmd.execute(invocation(stubSource(true, statusOut), "status"));
                    assertTrue(
                        statusOut.stream().anyMatch(s ->
                            s.contains("Direct bridge:")
                                && s.contains("1/5 active")
                                && s.contains("1/IP")
                                && s.contains("1 rejected")),
                        "Unexpected status output: " + statusOut
                    );
                }
            } finally {
                plugin.onProxyShutdown(new ProxyShutdownEvent());
            }
        }
    }

    @Test
    void statusDisplaysDemotedUpstreamsAndStripIpWithoutLeakingSecretPath(@TempDir Path dataDir) throws Exception {
        InetAddress loopback = InetAddress.getByAddress(new byte[] {127, 0, 0, 1});
        HttpServer mockUpstreams = HttpServer.create(new InetSocketAddress(loopback, 0), 0);
        mockUpstreams.createContext("/minehut", exchange -> {
            exchange.sendResponseHeaders(502, -1);
            exchange.close();
        });
        mockUpstreams.createContext("/minekeep", exchange -> {
            exchange.sendResponseHeaders(204, -1);
            exchange.close();
        });
        mockUpstreams.start();

        String base = "http://127.0.0.1:" + mockUpstreams.getAddress().getPort();
        Files.writeString(dataDir.resolve("config.toml"), """
            order = ["minehut", "minekeep"]
            strip-ip-upstreams = ["minekeep"]
            demote-after-failures = 2
            demote-cooldown-ms = 30000

            [upstreams]
            minehut = "%s/minehut"
            minekeep = "%s/minekeep"
            """.formatted(base, base));

        AtomicReference<Command> registered = new AtomicReference<>();
        MineLinkPlugin plugin = new MineLinkPlugin(
            stubProxy(true, registered),
            LoggerFactory.getLogger(MineLinkPluginAndCommandTest.class),
            dataDir
        );

        try {
            plugin.onProxyInitialize(new ProxyInitializeEvent());
            assertEquals(MineLinkPlugin.Status.ACTIVE, plugin.status());

            String sessionUrl = System.getProperty(MineLinkPlugin.SESSION_SERVER_PROPERTY);
            String secretSegment = URI.create(sessionUrl).getRawPath().split("/")[1];
            HttpClient client = HttpClient.newHttpClient();
            for (int i = 0; i < 2; i++) {
                HttpResponse<byte[]> res = client.send(
                    HttpRequest.newBuilder(URI.create(sessionUrl + "?username=Notch&serverId=s" + i)).GET().build(),
                    HttpResponse.BodyHandlers.ofByteArray()
                );
                assertEquals(503, res.statusCode());
            }

            assertEquals(1, plugin.demotedUpstreams().size());
            assertEquals("minehut", plugin.demotedUpstreams().get(0).id());

            SimpleCommand cmd = (SimpleCommand) registered.get();
            List<String> statusOut = new ArrayList<>();
            cmd.execute(invocation(stubSource(true, statusOut), "status"));
            assertTrue(statusOut.stream().anyMatch(s -> s.contains("Strip IP: minekeep")), "statusOut=" + statusOut);
            assertTrue(
                statusOut.stream().anyMatch(s -> s.contains("Demoted: minehut (") && s.contains("s left)")),
                "statusOut=" + statusOut
            );
            assertTrue(
                statusOut.stream().noneMatch(s -> s.contains(secretSegment)),
                "Status output must never leak secret token"
            );

            // Disabling demotion on reload clears demoted state immediately.
            Files.writeString(dataDir.resolve("config.toml"), """
                order = ["minehut", "minekeep"]
                demote-after-failures = 0

                [upstreams]
                minehut = "%s/minehut"
                minekeep = "%s/minekeep"
                """.formatted(base, base));
            cmd.execute(invocation(stubSource(true, new ArrayList<>()), "reload"));
            assertTrue(plugin.demotedUpstreams().isEmpty());

            List<String> afterDisableOut = new ArrayList<>();
            cmd.execute(invocation(stubSource(true, afterDisableOut), "status"));
            assertTrue(afterDisableOut.stream().noneMatch(s -> s.contains("Demoted:")), "afterDisableOut=" + afterDisableOut);
        } finally {
            plugin.onProxyShutdown(new ProxyShutdownEvent());
            mockUpstreams.stop(0);
        }
    }

    private static SimpleCommand.Invocation invocation(CommandSource source, String... args) {
        return new SimpleCommand.Invocation() {
            @Override
            public String alias() {
                return "minelink";
            }

            @Override
            public CommandSource source() {
                return source;
            }

            @Override
            public String[] arguments() {
                return args;
            }
        };
    }

    private static CommandSource stubSource(boolean permitted, List<String> messages) {
        return (CommandSource) Proxy.newProxyInstance(
            CommandSource.class.getClassLoader(),
            new Class<?>[] {CommandSource.class},
            (proxy, method, args) -> {
                if ("hasPermission".equals(method.getName())) {
                    return permitted && MineLinkCommand.PERMISSION.equals(args[0]);
                }
                if ("sendMessage".equals(method.getName()) && args != null && args.length >= 1 && args[0] instanceof Component c) {
                    messages.add(PlainTextComponentSerializer.plainText().serialize(c));
                    return null;
                }
                return defaultValue(method.getReturnType());
            }
        );
    }

    private static Player stubPlayer(UUID uuid, String username) {
        return (Player) Proxy.newProxyInstance(
            Player.class.getClassLoader(),
            new Class<?>[] {Player.class},
            (proxy, method, args) -> {
                if ("getUniqueId".equals(method.getName())) {
                    return uuid;
                }
                if ("getUsername".equals(method.getName())) {
                    return username;
                }
                if ("equals".equals(method.getName())) {
                    return proxy == args[0];
                }
                if ("hashCode".equals(method.getName())) {
                    return System.identityHashCode(proxy);
                }
                if ("toString".equals(method.getName())) {
                    return "StubPlayer(" + username + ")";
                }
                return defaultValue(method.getReturnType());
            }
        );
    }

    private static ProxyServer stubProxy(boolean onlineMode, AtomicReference<Command> registeredCommand) {
        return stubProxy(onlineMode, new InetSocketAddress("0.0.0.0", 25577), registeredCommand, List.of(), null);
    }

    private static ProxyServer stubProxy(
        boolean onlineMode,
        InetSocketAddress boundAddress,
        AtomicReference<Command> registeredCommand
    ) {
        return stubProxy(onlineMode, boundAddress, registeredCommand, List.of(), null);
    }

    private static ProxyServer stubProxy(
        boolean onlineMode,
        InetSocketAddress boundAddress,
        AtomicReference<Command> registeredCommand,
        Collection<Player> onlinePlayers,
        List<Object> firedEvents
    ) {
        ProxyConfig config = (ProxyConfig) Proxy.newProxyInstance(
            ProxyConfig.class.getClassLoader(),
            new Class<?>[] {ProxyConfig.class},
            (proxy, method, args) -> "isOnlineMode".equals(method.getName()) ? onlineMode : defaultValue(method.getReturnType())
        );

        CommandMeta meta = (CommandMeta) Proxy.newProxyInstance(
            CommandMeta.class.getClassLoader(),
            new Class<?>[] {CommandMeta.class},
            (proxy, method, args) -> defaultValue(method.getReturnType())
        );

        CommandMeta.Builder metaBuilder = (CommandMeta.Builder) Proxy.newProxyInstance(
            CommandMeta.Builder.class.getClassLoader(),
            new Class<?>[] {CommandMeta.Builder.class},
            (proxy, method, args) -> "build".equals(method.getName()) ? meta : proxy
        );

        CommandManager commandManager = (CommandManager) Proxy.newProxyInstance(
            CommandManager.class.getClassLoader(),
            new Class<?>[] {CommandManager.class},
            (proxy, method, args) -> {
                if ("metaBuilder".equals(method.getName())) {
                    return metaBuilder;
                }
                if ("register".equals(method.getName()) && args != null && args.length == 2 && args[1] instanceof Command c) {
                    registeredCommand.set(c);
                    return null;
                }
                return defaultValue(method.getReturnType());
            }
        );

        EventManager eventManager = firedEvents == null ? null : (EventManager) Proxy.newProxyInstance(
            EventManager.class.getClassLoader(),
            new Class<?>[] {EventManager.class},
            (proxy, method, args) -> {
                if ("fireAndForget".equals(method.getName()) && args != null && args.length == 1) {
                    firedEvents.add(args[0]);
                    return null;
                }
                return defaultValue(method.getReturnType());
            }
        );

        return (ProxyServer) Proxy.newProxyInstance(
            ProxyServer.class.getClassLoader(),
            new Class<?>[] {ProxyServer.class},
            (proxy, method, args) -> {
                if ("getConfiguration".equals(method.getName())) {
                    return config;
                }
                if ("getCommandManager".equals(method.getName())) {
                    return commandManager;
                }
                if ("getEventManager".equals(method.getName())) {
                    return eventManager;
                }
                if ("getBoundAddress".equals(method.getName())) {
                    return boundAddress;
                }
                if ("getAllPlayers".equals(method.getName())) {
                    return List.copyOf(onlinePlayers);
                }
                if ("getPlayer".equals(method.getName()) && args != null && args.length == 1) {
                    if (args[0] instanceof String name) {
                        return onlinePlayers.stream()
                            .filter(p -> p.getUsername().equalsIgnoreCase(name))
                            .findFirst();
                    }
                    if (args[0] instanceof UUID uuid) {
                        return onlinePlayers.stream()
                            .filter(p -> p.getUniqueId().equals(uuid))
                            .findFirst();
                    }
                }
                return defaultValue(method.getReturnType());
            }
        );
    }

    private static Object defaultValue(Class<?> type) {
        if (type == boolean.class) {
            return false;
        }
        if (type == int.class) {
            return 0;
        }
        if (type == long.class) {
            return 0L;
        }
        return null;
    }
}
