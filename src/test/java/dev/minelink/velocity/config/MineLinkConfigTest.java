package dev.minelink.velocity.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class MineLinkConfigTest {

    @Test
    void loadOrCreateWritesDefaultConfigAndParsesCleanly(@TempDir Path tempDir) throws IOException {
        List<String> warnings = new ArrayList<>();
        MineLinkConfig cfg = MineLinkConfig.loadOrCreate(tempDir, warnings::add);
        assertTrue(Files.exists(tempDir.resolve("config.toml")));
        assertTrue(warnings.isEmpty());
        assertEquals(List.of("minehut", "minekeep"), cfg.order());
        assertEquals(Set.of(), cfg.stripIpUpstreams());
        assertEquals(3500, cfg.upstreamTimeoutMs());
        assertEquals(250, cfg.staggerMs());
        assertEquals(4500, cfg.deadlineMs());
        assertEquals(3, cfg.demoteAfterFailures());
        assertEquals(30_000, cfg.demoteCooldownMs());
        assertEquals(
            "https://api.minehut.com/mitm/proxy/session/minecraft/hasJoined",
            cfg.upstreams().get("minehut").hasJoinedUrl()
        );
        assertEquals(
            "https://sessionserver.minekeep.net/session/minecraft/hasJoined",
            cfg.upstreams().get("minekeep").hasJoinedUrl()
        );
        assertEquals(
            "https://sessionserver.mojang.com/session/minecraft/hasJoined",
            cfg.upstreams().get("mojang").hasJoinedUrl()
        );
        assertFalse(cfg.debug());
        assertFalse(cfg.directBridge().enabled());
        assertEquals("0.0.0.0", cfg.directBridge().bindHost());
        assertEquals(25566, cfg.directBridge().bindPort());
        assertNull(cfg.directBridge().targetHost());
        assertEquals(1024, cfg.directBridge().maxConnections());
        assertEquals(16, cfg.directBridge().maxConnectionsPerIp());
    }

    @Test
    void parsesStripIpDemotionAndBridgeConnectionLimitKeys() {
        List<String> warnings = new ArrayList<>();
        MineLinkConfig cfg = MineLinkConfig.parse("""
            order = ["minehut", "minekeep", "custom", "mojang"]
            strip-ip-upstreams = ["minehut", "  ", "custom", "minehut", "minekeep"]
            demote-after-failures = 0
            demote-cooldown-ms = 1000

            [upstreams]
            custom = "https://auth.example.com/hasJoined"

            [direct-bridge]
            enabled = true
            bind = "127.0.0.1:25566"
            max-connections = 0
            max-connections-per-ip = 65535
            """, warnings::add);

        assertTrue(warnings.isEmpty(), "Unexpected warnings: " + warnings);
        assertEquals(Set.of("minehut", "custom", "minekeep"), cfg.stripIpUpstreams());
        assertEquals(List.of("minehut", "custom", "minekeep"), List.copyOf(cfg.stripIpUpstreams()));
        assertEquals(0, cfg.demoteAfterFailures());
        assertEquals(1000, cfg.demoteCooldownMs());
        assertEquals(0, cfg.directBridge().maxConnections());
        assertEquals(65535, cfg.directBridge().maxConnectionsPerIp());

        MineLinkConfig maxBounds = MineLinkConfig.parse("""
            strip-ip-upstreams = []
            demote-after-failures = 100
            demote-cooldown-ms = 300000

            [direct-bridge]
            max-connections = 65535
            max-connections-per-ip = 0
            """);
        assertEquals(Set.of(), maxBounds.stripIpUpstreams());
        assertEquals(100, maxBounds.demoteAfterFailures());
        assertEquals(300_000, maxBounds.demoteCooldownMs());
        assertEquals(65535, maxBounds.directBridge().maxConnections());
        assertEquals(0, maxBounds.directBridge().maxConnectionsPerIp());
    }

    @Test
    void validatesDirectBridgeConfigLimitsAndSameEndpoints() {
        DirectBridgeConfig a = new DirectBridgeConfig(true, "0.0.0.0", 25566, "127.0.0.1", 25577, 1024, 16);
        DirectBridgeConfig b = new DirectBridgeConfig(true, "0.0.0.0", 25566, "127.0.0.1", 25577, 512, 8);
        DirectBridgeConfig c = new DirectBridgeConfig(true, "0.0.0.0", 25567, "127.0.0.1", 25577, 1024, 16);
        assertTrue(a.sameEndpoints(b));
        assertFalse(a.sameEndpoints(c));
        assertFalse(a.sameEndpoints(null));
        assertThrows(
            IllegalArgumentException.class,
            () -> new DirectBridgeConfig(true, "0.0.0.0", 25566, null, 0, -1, 16)
        );
        assertThrows(
            IllegalArgumentException.class,
            () -> new DirectBridgeConfig(true, "0.0.0.0", 25566, null, 0, 65536, 16)
        );
        assertThrows(
            IllegalArgumentException.class,
            () -> new DirectBridgeConfig(true, "0.0.0.0", 25566, null, 0, 1024, -1)
        );
        assertThrows(
            IllegalArgumentException.class,
            () -> new DirectBridgeConfig(true, "0.0.0.0", 25566, null, 0, 1024, 65536)
        );
    }

    @Test
    void parsesDirectBridgeConfigAndBuiltinMojangUpstream() {
        List<String> warnings = new ArrayList<>();
        MineLinkConfig cfg = MineLinkConfig.parse("""
            order = ["minehut", "minekeep", "mojang"]
            debug = true

            [direct-bridge]
            enabled = true
            bind = "[::]:25566"
            target = "127.0.0.1:25577"
            """, warnings::add);

        assertTrue(warnings.isEmpty());
        assertTrue(cfg.debug());
        assertEquals(List.of("minehut", "minekeep", "mojang"), cfg.order());
        assertTrue(cfg.directBridge().enabled());
        assertEquals("::", cfg.directBridge().bindHost());
        assertEquals(25566, cfg.directBridge().bindPort());
        assertEquals("127.0.0.1", cfg.directBridge().targetHost());
        assertEquals(25577, cfg.directBridge().targetPort());
    }

    @Test
    void warnsWhenDirectBridgeEnabledWithoutMojangAndOnUnknownBridgeKeys() {
        List<String> warnings = new ArrayList<>();
        MineLinkConfig.parse("""
            order = ["minehut", "minekeep"]

            [direct-bridge]
            enabled = true
            bind = "0.0.0.0:25566"
            extra = "ignored"
            """, warnings::add);

        assertEquals(2, warnings.size());
        assertTrue(warnings.stream().anyMatch(w -> w.contains("extra")));
        assertTrue(warnings.stream().anyMatch(w -> w.contains("mojang")));
    }

    @Test
    void parsesCustomUpstreamsQuotedKeysBomLoopbackHttpAndDeduplicatesOrder() {
        String toml = "\uFEFF" + """
            order = ["minekeep", "custom-net", "minekeep", "local", "minehut"]
            upstream-timeout-ms = 2000
            stagger-ms = 0
            deadline-ms = 4000

            [upstreams]
            minehut = "https://new.minehut.example/hasJoined"
            "custom-net" = "https://auth.example.com/session/minecraft/hasJoined"
            local = "http://127.0.0.1:8080/session/minecraft/hasJoined"
            """;

        MineLinkConfig cfg = MineLinkConfig.parse(toml);
        assertEquals(List.of("minekeep", "custom-net", "local", "minehut"), cfg.order());
        assertEquals(2000, cfg.upstreamTimeoutMs());
        assertEquals(0, cfg.staggerMs());
        assertEquals(4000, cfg.deadlineMs());
        assertEquals("https://new.minehut.example/hasJoined", cfg.upstreams().get("minehut").hasJoinedUrl());
        assertEquals(
            "https://auth.example.com/session/minecraft/hasJoined",
            cfg.upstreams().get("custom-net").hasJoinedUrl()
        );
        assertEquals(
            "http://127.0.0.1:8080/session/minecraft/hasJoined",
            cfg.upstreams().get("local").hasJoinedUrl()
        );
    }

    @Test
    void warnsOnUnknownTopLevelKeysAndDeadlineBelowTimeout() {
        List<String> warnings = new ArrayList<>();
        MineLinkConfig.parse("""
            stager-ms = 100
            upstream-timeout-ms = 4000
            deadline-ms = 2000
            """, warnings::add);

        assertEquals(2, warnings.size());
        assertTrue(warnings.stream().anyMatch(w -> w.contains("stager-ms")));
        assertTrue(warnings.stream().anyMatch(w -> w.contains("deadline-ms")));

        MineLinkConfig.parse("stager-ms = 100\n", null);
    }

    @Test
    void rejectsMalformedTomlWrongTypesAndInvalidValuesAsIllegalArgumentException() {
        List<String> invalid = List.of(
            "order = [",
            "order = \"minehut\"",
            "\"order\" = [\"minekeep\"]",
            "\"stagger-ms\" = 0",
            "[\"upstreams\"]\nminehut = \"https://other.example/hasJoined\"",
            "['upstreams']\nminehut = \"https://other.example/hasJoined\"",
            "[upstreams]\nfoo = \"https://a.example/hasJoined\"\n\"foo\" = \"https://b.example/hasJoined\"",
            "order = [1]",
            "order = []",
            "order = [\"   \"]",
            "order = [\"unknown\"]",
            "upstreams = \"https://example.com/hasJoined\"",
            "[upstreams]\nBad_ID = \"https://example.com/hasJoined\"",
            "[upstreams]\na = \"https://example.com/hasJoined?x=1\"",
            "[upstreams]\na = \"https://example.com/hasJoined#frag\"",
            "[upstreams]\na = \"https://user:pass@example.com/hasJoined\"",
            "[upstreams]\na = \"http://auth.example.com/hasJoined\"",
            "[upstreams]\na = \"ftp://auth.example.com/hasJoined\"",
            "[upstreams]\na = \"https://auth.example.com:0/hasJoined\"",
            "[upstreams]\na = \"https://auth.example.com:99999/hasJoined\"",
            "upstream-timeout-ms = 50",
            "deadline-ms = 99999",
            "stagger-ms = -1",
            "stagger-ms = \"fast\"",
            "debug = \"true\"",
            "debug = 1",
            "\"debug\" = true",
            "direct-bridge = true",
            "[direct-bridge]\n\"enabled\" = true",
            "[direct-bridge]\nenabled = \"yes\"",
            "[direct-bridge]\nbind = 25566",
            "[direct-bridge]\nbind = \"0.0.0.0\"",
            "[direct-bridge]\nbind = \"0.0.0.0:0\"",
            "[direct-bridge]\nbind = \"0.0.0.0:70000\"",
            "[direct-bridge]\nbind = \":::25566\"",
            "[direct-bridge]\nbind = \"[::]:abc\"",
            "[direct-bridge]\ntarget = \"127.0.0.1\"",
            "strip-ip-upstreams = \"minehut\"",
            "\"strip-ip-upstreams\" = [\"minehut\"]",
            "strip-ip-upstreams = [1]",
            "strip-ip-upstreams = [\"unknown\"]",
            "demote-after-failures = -1",
            "demote-after-failures = 101",
            "demote-after-failures = \"three\"",
            "\"demote-after-failures\" = 3",
            "demote-cooldown-ms = 999",
            "demote-cooldown-ms = 300001",
            "demote-cooldown-ms = \"30s\"",
            "\"demote-cooldown-ms\" = 30000",
            "[direct-bridge]\nmax-connections = -1",
            "[direct-bridge]\nmax-connections = 65536",
            "[direct-bridge]\nmax-connections = \"many\"",
            "[direct-bridge]\n\"max-connections\" = 100",
            "[direct-bridge]\nmax-connections-per-ip = -1",
            "[direct-bridge]\nmax-connections-per-ip = 65536",
            "[direct-bridge]\nmax-connections-per-ip = \"few\"",
            "[direct-bridge]\n\"max-connections-per-ip\" = 16"
        );

        for (String toml : invalid) {
            assertThrows(IllegalArgumentException.class, () -> MineLinkConfig.parse(toml), "Expected failure for:\n" + toml);
        }
    }
}
