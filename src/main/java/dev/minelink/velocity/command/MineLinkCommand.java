package dev.minelink.velocity.command;

import com.velocitypowered.api.command.CommandSource;
import com.velocitypowered.api.command.SimpleCommand;
import com.velocitypowered.api.proxy.Player;
import dev.minelink.velocity.BuildConstants;
import dev.minelink.velocity.MineLinkPlugin;
import dev.minelink.velocity.api.UpstreamSnapshot;
import dev.minelink.velocity.config.DirectBridgeConfig;
import dev.minelink.velocity.config.MineLinkConfig;
import dev.minelink.velocity.relay.HasJoinedRelay;
import dev.minelink.velocity.relay.UpstreamTracker;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.TextComponent;
import net.kyori.adventure.text.format.TextColor;
import net.kyori.adventure.text.format.TextDecoration;

public final class MineLinkCommand implements SimpleCommand {

    public static final String PERMISSION = "minelink.admin";

    private static final List<String> SUBCOMMANDS = List.of("status", "reload", "test", "who", "debug");
    private static final List<String> DEBUG_ARGS = List.of("on", "off");
    private static final DateTimeFormatter UTC_TIME = DateTimeFormatter.ofPattern("HH:mm:ss'Z'")
        .withZone(ZoneOffset.UTC);

    private static final TextColor ACCENT = TextColor.color(0x38BDF8);
    private static final TextColor MUTED = TextColor.color(0x94A3B8);
    private static final TextColor DIM = TextColor.color(0x64748B);
    private static final TextColor VALUE = TextColor.color(0xF8FAFC);
    private static final TextColor SUCCESS = TextColor.color(0x4ADE80);
    private static final TextColor WARN = TextColor.color(0xFBBF24);
    private static final TextColor ERROR = TextColor.color(0xF87171);

    private final MineLinkPlugin plugin;

    public MineLinkCommand(MineLinkPlugin plugin) {
        this.plugin = plugin;
    }

    @Override
    public void execute(Invocation invocation) {
        CommandSource source = invocation.source();
        String[] args = invocation.arguments();

        if (args.length == 0 || "status".equalsIgnoreCase(args[0])) {
            sendStatus(source);
            return;
        }
        if ("reload".equalsIgnoreCase(args[0])) {
            handleReload(source);
            return;
        }
        if ("who".equalsIgnoreCase(args[0])) {
            handleWho(source, args);
            return;
        }
        if ("test".equalsIgnoreCase(args[0])) {
            handleTest(source);
            return;
        }
        if ("debug".equalsIgnoreCase(args[0])) {
            handleDebug(source, args);
            return;
        }

        source.sendMessage(prefix().append(Component.text("Usage: /minelink <status|reload|test|who|debug>", WARN)));
    }

    @Override
    public List<String> suggest(Invocation invocation) {
        String[] args = invocation.arguments();
        if (args.length <= 1) {
            String prefix = args.length == 0 ? "" : args[0].toLowerCase(Locale.ROOT);
            return SUBCOMMANDS.stream()
                .filter(s -> s.startsWith(prefix))
                .toList();
        }
        if (args.length == 2) {
            String sub = args[0].toLowerCase(Locale.ROOT);
            String prefix = args[1].toLowerCase(Locale.ROOT);
            if ("who".equals(sub)) {
                return plugin.onlinePlayerNames().stream()
                    .filter(name -> name.toLowerCase(Locale.ROOT).startsWith(prefix))
                    .sorted(String.CASE_INSENSITIVE_ORDER)
                    .toList();
            }
            if ("debug".equals(sub)) {
                return DEBUG_ARGS.stream()
                    .filter(s -> s.startsWith(prefix))
                    .toList();
            }
        }
        return List.of();
    }

    @Override
    public boolean hasPermission(Invocation invocation) {
        return invocation.source().hasPermission(PERMISSION);
    }

    private void handleReload(CommandSource source) {
        MineLinkPlugin.ReloadResult result = plugin.reloadConfig();
        if (result.ok()) {
            if (plugin.status() == MineLinkPlugin.Status.ACTIVE) {
                source.sendMessage(prefix().append(Component.text("Config reloaded.", SUCCESS)));
            } else {
                source.sendMessage(prefix().append(Component.text("Config reloaded (plugin is inactive).", WARN)));
            }
            for (String warning : result.warnings()) {
                source.sendMessage(Component.text("Warning: " + warning, WARN));
            }
        } else {
            source.sendMessage(prefix().append(Component.text("Reload failed: " + result.error(), ERROR)));
        }
    }

    private void handleWho(CommandSource source, String[] args) {
        if (args.length != 2 || args[1].isBlank()) {
            source.sendMessage(prefix().append(Component.text("Usage: /minelink who <player>", WARN)));
            return;
        }
        String queryName = args[1];
        Optional<Player> playerOpt = plugin.findOnlinePlayer(queryName);
        if (playerOpt.isEmpty()) {
            source.sendMessage(prefix().append(Component.text("Player '" + queryName + "' is not online.", WARN)));
            return;
        }

        Player player = playerOpt.get();
        Optional<UpstreamTracker.Attribution> attrOpt = plugin.attributionOf(player.getUniqueId());
        if (attrOpt.isEmpty()) {
            source.sendMessage(Component.text()
                .append(prefix())
                .append(Component.text(player.getUsername(), VALUE))
                .append(Component.text(" has no tracked upstream (online-mode may be false or joined before tracking).", MUTED))
                .build());
            return;
        }

        UpstreamTracker.Attribution attr = attrOpt.get();
        Instant now = Instant.now();
        String age = formatAge(attr.authenticatedAt(), now);
        String atUtc = UTC_TIME.format(attr.authenticatedAt());
        source.sendMessage(Component.text()
            .append(prefix())
            .append(Component.text(player.getUsername(), VALUE))
            .append(Component.text(" authenticated via ", MUTED))
            .append(Component.text(attr.upstream(), SUCCESS))
            .append(Component.text(" (" + age + " ago, " + atUtc + ")", DIM))
            .build());
    }

    private void handleTest(CommandSource source) {
        Optional<CompletableFuture<List<HasJoinedRelay.ProbeResult>>> started = plugin.startDiagnosticProbe();
        if (started.isEmpty()) {
            source.sendMessage(prefix().append(Component.text("A diagnostic probe is already in progress.", WARN)));
            return;
        }

        int upstreamCount = plugin.currentConfig().order().size();
        source.sendMessage(prefix().append(Component.text(
            "Probing " + upstreamCount + (upstreamCount == 1 ? " upstream..." : " upstreams..."),
            MUTED
        )));

        started.get().whenComplete((results, ex) -> {
            if (ex != null) {
                Throwable cause = ex.getCause() != null ? ex.getCause() : ex;
                String msg = cause.getMessage();
                if (msg == null || msg.isBlank()) {
                    msg = cause.getClass().getSimpleName();
                }
                source.sendMessage(prefix().append(Component.text("Diagnostic probe failed: " + msg, ERROR)));
                return;
            }
            sendProbeReport(source, results);
        });
    }

    private void sendProbeReport(CommandSource source, List<HasJoinedRelay.ProbeResult> results) {
        source.sendMessage(Component.text()
            .append(Component.text("MineLink", ACCENT, TextDecoration.BOLD))
            .append(Component.text(" · ", DIM))
            .append(Component.text("Diagnostics", VALUE))
            .build());

        MineLinkPlugin.Status status = plugin.status();
        if (status == MineLinkPlugin.Status.ACTIVE) {
            source.sendMessage(Component.text()
                .append(Component.text("Hook: ", MUTED))
                .append(Component.text("Active", SUCCESS))
                .append(Component.text(" (127.0.0.1:" + plugin.loopbackPort() + ")", DIM))
                .build());
        } else if (status == MineLinkPlugin.Status.EXTERNAL_PROPERTY) {
            source.sendMessage(Component.text()
                .append(Component.text("Hook: ", MUTED))
                .append(Component.text("Inactive (external -Dmojang.sessionserver)", ERROR))
                .build());
        } else {
            source.sendMessage(Component.text()
                .append(Component.text("Hook: ", MUTED))
                .append(Component.text("Inactive", ERROR))
                .build());
        }

        if (plugin.isOnlineMode()) {
            source.sendMessage(Component.text()
                .append(Component.text("online-mode: ", MUTED))
                .append(Component.text("true", SUCCESS))
                .build());
        } else {
            source.sendMessage(Component.text()
                .append(Component.text("online-mode: ", MUTED))
                .append(Component.text("false (session verification bypassed)", WARN))
                .build());
        }

        sendDirectBridgeLine(source);

        source.sendMessage(Component.text("Upstreams:", MUTED));
        for (HasJoinedRelay.ProbeResult r : results) {
            TextColor statusColor = switch (r.status()) {
                case OK -> SUCCESS;
                case WARN -> WARN;
                case FAIL -> ERROR;
            };
            String label = r.status().name();
            source.sendMessage(Component.text()
                .append(Component.text("  " + r.upstreamId() + ": ", VALUE))
                .append(Component.text(label, statusColor))
                .append(Component.text(" (" + r.detail() + ", " + r.latencyMs() + "ms)", MUTED))
                .build());
        }
    }

    private void handleDebug(CommandSource source, String[] args) {
        boolean next;
        if (args.length == 1) {
            next = plugin.toggleDebug();
        } else if (args.length == 2 && "on".equalsIgnoreCase(args[1])) {
            plugin.setDebugEnabled(true);
            next = true;
        } else if (args.length == 2 && "off".equalsIgnoreCase(args[1])) {
            plugin.setDebugEnabled(false);
            next = false;
        } else {
            source.sendMessage(prefix().append(Component.text("Usage: /minelink debug [on|off]", WARN)));
            return;
        }

        if (next) {
            source.sendMessage(prefix().append(Component.text("Debug logging enabled.", SUCCESS)));
        } else {
            source.sendMessage(prefix().append(Component.text("Debug logging disabled.", MUTED)));
        }
    }

    private void sendStatus(CommandSource source) {
        MineLinkConfig config = plugin.currentConfig();
        MineLinkPlugin.Status status = plugin.status();

        Component header = Component.text()
            .append(Component.text("MineLink", ACCENT, TextDecoration.BOLD))
            .append(Component.text(" v" + BuildConstants.VERSION, MUTED))
            .append(Component.text(" · ", DIM))
            .append(status == MineLinkPlugin.Status.ACTIVE
                ? Component.text("Active", SUCCESS)
                : Component.text("Inactive", ERROR))
            .build();
        source.sendMessage(header);

        if (status == MineLinkPlugin.Status.ACTIVE) {
            source.sendMessage(field("Loopback", "127.0.0.1:" + plugin.loopbackPort()));
        } else if (status == MineLinkPlugin.Status.EXTERNAL_PROPERTY) {
            source.sendMessage(Component.text("External -Dmojang.sessionserver is set", ERROR));
        } else {
            source.sendMessage(Component.text("Loopback server is not running", ERROR));
        }

        if (!plugin.isOnlineMode()) {
            source.sendMessage(Component.text("Warning: online-mode is false in velocity.toml", WARN));
        }

        TextComponent.Builder orderLine = Component.text()
            .append(Component.text("Order: ", MUTED));
        List<String> order = config.order();
        for (int i = 0; i < order.size(); i++) {
            if (i > 0) {
                orderLine.append(Component.text(" → ", DIM));
            }
            orderLine.append(Component.text(order.get(i), VALUE));
        }
        source.sendMessage(orderLine.build());

        Map<String, Integer> onlineCounts = plugin.onlineCountsByUpstream();
        TextComponent.Builder onlineLine = Component.text()
            .append(Component.text("Online: ", MUTED));
        if (onlineCounts.isEmpty()) {
            onlineLine.append(Component.text("0", DIM));
        } else {
            int idx = 0;
            for (Map.Entry<String, Integer> entry : onlineCounts.entrySet()) {
                if (idx++ > 0) {
                    onlineLine.append(Component.text(" · ", DIM));
                }
                onlineLine.append(Component.text(String.valueOf(entry.getValue()), VALUE))
                    .append(Component.text(" " + entry.getKey(), MUTED));
            }
        }
        source.sendMessage(onlineLine.build());

        if (!config.stripIpUpstreams().isEmpty()) {
            source.sendMessage(field("Strip IP", String.join(", ", config.stripIpUpstreams())));
        }

        List<HasJoinedRelay.DemotedUpstream> demoted = plugin.demotedUpstreams();
        if (!demoted.isEmpty()) {
            TextComponent.Builder demotedLine = Component.text()
                .append(Component.text("Demoted: ", MUTED));
            for (int i = 0; i < demoted.size(); i++) {
                if (i > 0) {
                    demotedLine.append(Component.text(", ", DIM));
                }
                HasJoinedRelay.DemotedUpstream d = demoted.get(i);
                long secsLeft = Math.max(1L, (d.remainingMs() + 999L) / 1000L);
                demotedLine.append(Component.text(d.id(), WARN));
                demotedLine.append(Component.text(" (" + secsLeft + "s left)", MUTED));
            }
            source.sendMessage(demotedLine.build());
        }

        source.sendMessage(Component.text()
            .append(Component.text("Timeout: ", MUTED))
            .append(Component.text(config.upstreamTimeoutMs() + "ms", VALUE))
            .append(Component.text(" · ", DIM))
            .append(Component.text("Stagger: ", MUTED))
            .append(Component.text(config.staggerMs() + "ms", VALUE))
            .build());

        TextComponent.Builder deadlineLine = Component.text()
            .append(Component.text("Deadline: ", MUTED))
            .append(Component.text(config.deadlineMs() + "ms", VALUE));
        if (plugin.isDebugEnabled()) {
            deadlineLine.append(Component.text(" · ", DIM))
                .append(Component.text("Debug: ", MUTED))
                .append(Component.text("On", WARN));
        }
        source.sendMessage(deadlineLine.build());

        sendDirectBridgeLine(source);

        Map<String, UpstreamSnapshot> stats = plugin.upstreamStats();
        Instant now = Instant.now();
        source.sendMessage(Component.text("Upstreams:", MUTED));
        for (String id : order) {
            UpstreamSnapshot snap = stats.get(id);
            if (snap == null) {
                snap = new UpstreamSnapshot(id, 0L, 0L, 0L, 0L, 0L, 0L, 0L, null, null);
            }
            TextComponent.Builder line = Component.text()
                .append(Component.text("  " + id + ": ", VALUE))
                .append(Component.text(snap.matches() + " match", snap.matches() > 0 ? SUCCESS : DIM))
                .append(Component.text(" · ", DIM))
                .append(Component.text(snap.misses() + " miss", MUTED))
                .append(Component.text(" · ", DIM))
                .append(Component.text(snap.errors() + " err", snap.errors() > 0 ? ERROR : DIM));

            if (snap.sampleCount() > 0) {
                line.append(Component.text(" · ", DIM))
                    .append(Component.text("avg ", MUTED))
                    .append(Component.text(snap.averageLatencyMs() + "ms", VALUE))
                    .append(Component.text(" / p95 ", MUTED))
                    .append(Component.text(snap.p95LatencyMs() + "ms", VALUE));
            }
            if (snap.lastError() != null) {
                String ageSuffix = snap.lastErrorAt() != null
                    ? " (" + formatAge(snap.lastErrorAt(), now) + " ago)"
                    : "";
                line.append(Component.text(" · ", DIM))
                    .append(Component.text("last err: " + snap.lastError(), ERROR))
                    .append(Component.text(ageSuffix, DIM));
            }
            source.sendMessage(line.build());
        }
    }

    private void sendDirectBridgeLine(CommandSource source) {
        String bridgeError = plugin.directBridgeError();
        if (plugin.isDirectBridgeActive()) {
            InetSocketAddress bound = plugin.directBridgeBoundAddress();
            InetSocketAddress target = plugin.directBridgeTargetAddress();
            int active = plugin.directBridgeActiveConnections();
            int maxConn = plugin.directBridgeMaxConnections();
            int maxPerIp = plugin.directBridgeMaxConnectionsPerIp();
            long rejected = plugin.directBridgeRejectedConnections();
            TextComponent.Builder bridgeLine = Component.text()
                .append(Component.text("Direct bridge: ", MUTED))
                .append(Component.text(formatAddress(bound) + " → " + formatAddress(target), VALUE))
                .append(Component.text(" (", MUTED))
                .append(Component.text(maxConn > 0 ? active + "/" + maxConn + " active" : active + " active", MUTED));
            if (maxPerIp > 0) {
                bridgeLine.append(Component.text(", " + maxPerIp + "/IP", MUTED));
            } else if (maxConn == 0) {
                bridgeLine.append(Component.text(", unlimited", MUTED));
            }
            if (rejected > 0) {
                bridgeLine.append(Component.text(", ", MUTED));
                bridgeLine.append(Component.text(rejected + " rejected", WARN));
            }
            bridgeLine.append(Component.text(")", MUTED));
            source.sendMessage(bridgeLine.build());
            if (bridgeError != null) {
                source.sendMessage(Component.text()
                    .append(Component.text("Direct bridge error: ", MUTED))
                    .append(Component.text(bridgeError, ERROR))
                    .build());
            }
        } else if (bridgeError != null) {
            source.sendMessage(Component.text()
                .append(Component.text("Direct bridge: ", MUTED))
                .append(Component.text("Error (" + bridgeError + ")", ERROR))
                .build());
        } else {
            source.sendMessage(Component.text()
                .append(Component.text("Direct bridge: ", MUTED))
                .append(Component.text("Disabled", DIM))
                .build());
        }
    }

    static String formatAge(Instant since, Instant now) {
        long seconds = Math.max(0L, Duration.between(since, now).getSeconds());
        if (seconds < 60) {
            return seconds + "s";
        }
        long minutes = seconds / 60;
        long remSeconds = seconds % 60;
        if (minutes < 60) {
            return remSeconds == 0 ? minutes + "m" : minutes + "m " + remSeconds + "s";
        }
        long hours = minutes / 60;
        long remMinutes = minutes % 60;
        if (hours < 24) {
            return remMinutes == 0 ? hours + "h" : hours + "h " + remMinutes + "m";
        }
        long days = hours / 24;
        long remHours = hours % 24;
        return remHours == 0 ? days + "d" : days + "d " + remHours + "h";
    }

    private static String formatAddress(InetSocketAddress address) {
        if (address == null) {
            return "unknown";
        }
        InetAddress addr = address.getAddress();
        String host = addr != null ? addr.getHostAddress() : address.getHostString();
        return DirectBridgeConfig.formatHostPort(host, address.getPort());
    }

    private static Component prefix() {
        return Component.text()
            .append(Component.text("MineLink", ACCENT, TextDecoration.BOLD))
            .append(Component.text(" · ", DIM))
            .build();
    }

    private static Component field(String label, String value) {
        return Component.text()
            .append(Component.text(label + ": ", MUTED))
            .append(Component.text(value, VALUE))
            .build();
    }
}
