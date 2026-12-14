[![Available on Hangar](https://cdn.jsdelivr.net/npm/@intergrav/devins-badges@3/assets/cozy/available/hangar_vector.svg)](https://hangar.papermc.io/danielmillar/MineLink)
[![Available on Modrinth](https://cdn.jsdelivr.net/npm/@intergrav/devins-badges@3/assets/cozy/available/modrinth_vector.svg)](https://modrinth.com/plugin/minelink-auth)

[![Hangar downloads](https://img.shields.io/hangar/dt/MineLink?logo=paper&label=Hangar)](https://hangar.papermc.io/danielmillar/MineLink)
[![Modrinth downloads](https://img.shields.io/modrinth/dt/minelink?logo=modrinth&label=Modrinth)](https://modrinth.com/plugin/minelink-auth)

# MineLink

MineLink is a self-hosted multi-upstream authentication, diagnostics, and PROXY v2 bridge plugin for Velocity. It verifies player logins directly from your own proxy across [Minehut](https://minehut.com), [MineKeep](https://minekeep.net), Mojang, and any custom HTTPS `hasJoined` session servers—with no third-party session relay and no custom proxy fork.

Any hosted relay sits in a position of complete trust: whoever runs the session server can vouch for any player on every server pointing at it. Moving that lookup inside your proxy takes the middleman out. Your Velocity instance talks straight to your configured upstreams over HTTPS, and because the plugin has zero runtime dependencies and relies only on public Velocity APIs, you stay on upstream Velocity 3.4+ or 4.x and update normally when PaperMC cuts a release.

MineLink is an independent project and isn't affiliated with Minehut, MineKeep, PaperMC, or Mojang.

## Features

- **Multi-upstream session verification:** Staggered hedging, strict profile JSON validation, temporary failure demotion during upstream outages, accurate `204` vs `503` disconnect semantics, and optional per-upstream `&ip=` stripping (`prevent-client-proxy-connections` compatibility).
- **Built-in direct PROXY v2 bridge:** Optional non-blocking TCP bridge with live-reloadable global and per-IP connection limits so direct Mojang clients can join alongside `haproxy-protocol = true`.
- **Player upstream attribution & Java API:** Tracks which upstream verified each online player (`/minelink who`, live counts in `/minelink status`) and exposes a zero-dependency Java API plus an async Velocity event (`dev.minelink.velocity.api`).
- **Live diagnostics & telemetry:** Per-upstream match/miss/error counters, rolling avg/p95 latency, asynchronous `/minelink test` reachability probes, and live-toggleable `/minelink debug` logging.
- **Built-in presets & custom upstreams:** Ships with `minehut`, `minekeep`, and `mojang` presets out of the box, and supports adding or overriding any trusted HTTPS `hasJoined` endpoint.

## How it works

When Velocity boots, it fires `ProxyInitializeEvent` before opening its listening socket or loading `InitialLoginSessionHandler`. MineLink catches that window and starts a lightweight HTTP server bound strictly to `127.0.0.1` on an OS-assigned port. It then points `mojang.sessionserver` at that local URL, behind a fresh 16-byte random hex token (`/session/minecraft/hasJoined` under a 32-character secret) generated on every boot—nothing off the machine can reach the socket, and other local processes can't guess the route.

From there, Velocity verifies joins the same way it would against Mojang—just aimed at loopback instead. **Upstream order** decides which session server gets asked first (`minehut`, then `minekeep` by default). If the first upstream answers `204` or fails, the next one fires right away. If it stalls past `stagger-ms` (`250 ms` by default), the next upstream starts in parallel while the first keeps running, so a slow response from one upstream doesn't stall joins from another. Fast primary logins never touch fallback upstreams at all. If an upstream fails `demote-after-failures` times in a row (timeouts, bad HTTP statuses, invalid `200` bodies, I/O errors, or deadline hits), MineLink temporarily demotes it to the back of the lookup order for `demote-cooldown-ms` so healthy upstreams answer immediately—while still checking the demoted upstream if every healthy upstream returns `204`, and restoring it immediately on any clean `200` or `204`.

Before accepting any `200`, the plugin checks that the JSON body has an undashed 32-character hex `id`, a non-empty `name` up to 64 characters, and a `properties` array of objects with string `name` and `value` fields (plus an optional `signature` that's a string or `null`). HTML error or challenge pages fail that check and fall through instead of breaking Velocity's parser. Once an upstream matches, any remaining in-flight lookups are cancelled and the raw response bytes go straight back to Velocity untouched—Mojang skin signatures and any extra fields survive intact. The original query string goes out verbatim with `User-Agent: minelink/<version>` (except upstreams listed in `strip-ip-upstreams`, which have only the `ip` parameter removed), and redirects are never followed.

Disconnect codes stay accurate too. Velocity receives `204` ("online mode only") only when every configured upstream returns `204` cleanly; any timeout, bad status, invalid `200`, or `deadline-ms` hit turns into `503` ("authentication servers are down") when nothing matched.

## Setup

You'll need Velocity 3.4+ (Java 17+) or Velocity 4.x (Java 25); MineLink compiles against Velocity API 3.4.0 to Java 17 bytecode so the same JAR runs on both.

1. Download the latest `minelink-<version>.jar` release (or build it from source) and drop it into `plugins/`.
2. Remove any `-Dmojang.sessionserver` flag from your startup script. If that property is already set at boot, the plugin leaves it alone and logs a warning instead of fighting your launch flags.
3. In `velocity.toml`, keep `online-mode = true`. If you accept Minehut players alongside MineKeep, turn on `haproxy-protocol = true` in `velocity.toml` and enable PROXY protocol in MineKeep's panel too—Minehut requires it, and Velocity applies it to every incoming connection. Firewall the Velocity listener so only trusted Minehut and MineKeep ingress can reach it; anyone connecting directly to an exposed PROXY-protocol port can spoof player IPs. With `haproxy-protocol = true`, players connecting straight to your IP are rejected; to accept them too, enable the [direct bridge](#direct-mojang-connections-under-haproxy-protocol--true).
4. Start Velocity. On first boot, a default `plugins/minelink/config.toml` is created and the log prints:

```text
MineLink v<version> active on 127.0.0.1:<port> (order=minehut -> minekeep)
```

With the direct bridge enabled, a second line follows:

```text
Direct PROXY v2 bridge listening on 0.0.0.0:25566 -> 127.0.0.1:25577
```

## Configuration

Here's the default `plugins/minelink/config.toml`:

```toml
order = ["minehut", "minekeep"]
upstream-timeout-ms = 3500
stagger-ms = 250
deadline-ms = 4500
demote-after-failures = 3
demote-cooldown-ms = 30000
debug = false
# strip-ip-upstreams = ["minehut", "minekeep"]

[upstreams]
minehut = "https://api.minehut.com/mitm/proxy/session/minecraft/hasJoined"
minekeep = "https://sessionserver.minekeep.net/session/minecraft/hasJoined"

[direct-bridge]
enabled = false
bind = "0.0.0.0:25566"
max-connections = 1024
max-connections-per-ip = 16
```

| Key | Default | Bounds | Role |
|---|---|---|---|
| `order` | `["minehut", "minekeep"]` | At least one known ID | Priority list for lookups; blank entries and duplicates are ignored, and omitted upstreams aren't queried. |
| `strip-ip-upstreams` | `[]` | Known upstream IDs | Upstreams from which only the `ip` query parameter is stripped before forwarding (useful when `prevent-client-proxy-connections = true` in `velocity.toml`, while keeping `&ip=` intact for `mojang`). |
| `upstream-timeout-ms` | `3500` | `100`–`20000` | Per-upstream HTTP timeout in milliseconds before that call fails. |
| `stagger-ms` | `250` | `0`–`20000` | Wait before firing the next upstream while the current one is still in flight (`0` queries all upstreams at once). |
| `deadline-ms` | `4500` | `100`–`20000` | Hard ceiling for the whole login check; keep it at or above `upstream-timeout-ms` so the deadline doesn't cut off a single request early. |
| `demote-after-failures` | `3` | `0`–`100` | Consecutive upstream errors before temporarily moving that upstream to the back of the lookup order (`0` disables demotion). |
| `demote-cooldown-ms` | `30000` | `1000`–`300000` | Duration in milliseconds a failing upstream stays demoted before returning to its configured priority (cleared early on a clean `200` or `204`). |
| `debug` | `false` | Boolean | Logs each `hasJoined` lookup outcome and elapsed time at INFO (can also be toggled live with `/minelink debug`). |
| `direct-bridge.enabled` | `false` | Boolean | Starts the direct PROXY v2 bridge (see below). |
| `direct-bridge.bind` | `"0.0.0.0:25566"` | `host:port`, port `1`–`65535` | Address direct players connect to. |
| `direct-bridge.target` | Velocity's bound port on loopback | `host:port` | Where the bridge forwards connections; set it if Velocity's bound address can't be detected. |
| `direct-bridge.max-connections` | `1024` | `0`–`65535` | Maximum total concurrent tunnels accepted by the direct bridge (`0` disables the global cap). |
| `direct-bridge.max-connections-per-ip` | `16` | `0`–`65535` | Maximum concurrent tunnels per client IP (IPv4-mapped IPv6 addresses share the same bucket as IPv4; `0` disables the per-IP cap). |

### Direct Mojang connections under `haproxy-protocol = true`

When `haproxy-protocol = true` is enabled in `velocity.toml` (required for Minehut and shared with MineKeep), Velocity rejects direct Minecraft clients because they don't send a PROXY protocol header.

MineLink includes a built-in `mojang` upstream (disabled by default) and an optional non-blocking **direct PROXY v2 bridge**. When enabled, MineLink listens on a second port, accepts raw Minecraft connections, prepends a PROXY protocol v2 header containing the client's real IP and port, and forwards the stream to Velocity over loopback:

```toml
order = ["minehut", "minekeep", "mojang"]

[direct-bridge]
enabled = true
bind = "0.0.0.0:25566"
# target = "127.0.0.1:25577" # optional; defaults to Velocity's bound port on loopback
```

- Keep Velocity's main port firewalled to Minehut, MineKeep, and `127.0.0.1` so nobody can spoof PROXY headers directly.
- Expose only `direct-bridge.bind` to direct players—the bridge always generates a fresh PROXY v2 header from the actual TCP peer IP.
- Add `mojang` to `order` when you enable the bridge. If it's missing, MineLink logs a warning, and direct players fail authentication unless another upstream verifies them.
- Reloading with `/minelink reload` leaves the bridge running without disconnecting players if `bind` and `target` haven't changed—changes to `max-connections` and `max-connections-per-ip` apply live. Changing `bind` or `target` restarts the bridge and drops connections already open through it; setting `enabled = false` stops it.
- If you keep `prevent-client-proxy-connections = true` in `velocity.toml` for direct Mojang players, add `strip-ip-upstreams = ["minehut", "minekeep"]` in `config.toml` so Velocity's `&ip=` parameter is stripped only for MITM upstreams while `mojang` still receives it verbatim. MineLink logs a one-time warning if it sees `&ip=` headed to `minehut` or `minekeep` without stripping configured.

### Built-in presets and custom upstreams

`minehut`, `minekeep`, and `mojang` are built in (`order` defaults to `["minehut", "minekeep"]`). `mojang` (`https://sessionserver.mojang.com/session/minecraft/hasJoined`) is only queried when you list it in `order`—check your upstream network's rules before enabling direct joins alongside Minehut or MineKeep. To add another session server or override a built-in endpoint, define it under `[upstreams]` and list its ID in `order`:

```toml
order = ["minehut", "custom", "minekeep"]

[upstreams]
custom = "https://sessions.example.com/session/minecraft/hasJoined"
```

Keep in mind that any upstream listed in `order` can authenticate players on your proxy, so only add endpoints you trust. Upstream IDs must match `^[a-z0-9-]{1,32}$`, and URLs must be absolute `https://` endpoints with a valid host and port (`http://` is only allowed for loopback hosts)—strip query strings and fragments, and don't embed credentials in the URL.

Edit `config.toml` and run `/minelink reload` (or `/velocity reload`) to apply changes live without changing the loopback port or path token. If the updated file fails validation, the previous config stays active and the error prints to chat or the log. If the file is broken at initial startup, the error goes to the log and neither the loopback hook nor `/minelink` registers.

## Commands and debugging

All subcommands require `minelink.admin` (or the proxy console) and support tab completion:

- `/minelink` or `/minelink status`: prints the version, hook status, loopback port, upstream order (plus any `strip-ip-upstreams` entries and currently demoted upstreams with remaining cooldown), live online player counts per upstream, current timeouts, debug state, direct bridge state (`bind → target` with active/limit counts and rejected connections if any, `Disabled`, or the startup error), and per-upstream attempt metrics (matches, misses, errors, rolling avg/p95 latency, and last error). It also flags when `online-mode` is off or an external `-Dmojang.sessionserver` property blocked startup.
- `/minelink who <player>`: shows which upstream authenticated an online player along with when they were verified (tab-completes online player names).
- `/minelink test`: runs an asynchronous live diagnostic probe against every configured upstream in `order` (without polluting login metrics) alongside local health checks (hook status, `online-mode`, direct bridge).
- `/minelink debug [on|off]`: toggles verbose per-login `hasJoined` logging at INFO without editing `config.toml` (reloading `config.toml` resets it to the configured `debug` value).
- `/minelink reload`: rereads `plugins/minelink/config.toml` on the fly, applies `[direct-bridge]` and `debug` changes, and prints any config warnings or bridge startup errors.

When a join fails with an upstream error, the log prints `Session verification failed (<summary>)` naming each upstream and its reason (`timeout`, `status <code>`, `invalid 200 profile body`, `deadline`, or `not reached`). Seeing `not reached` means `deadline-ms` expired before MineLink got to that network—raise `deadline-ms` or lower `stagger-ms` if an earlier upstream is consistently slow. If every player sees "online mode only," every configured upstream returned `204`.

If the bridge can't start, the log prints `Failed to start direct PROXY v2 bridge on <bind>: <reason>` (usually the port is already in use), or `Failed to resolve direct bridge target` when Velocity's bound address is unavailable. In that case, set `direct-bridge.target` explicitly.

## Public Java API

Other Velocity plugins can query player upstream attribution and live upstream metrics through `dev.minelink.velocity.api` (declare an optional dependency on `minelink` in your `@Plugin`):

```java
import dev.minelink.velocity.api.MineLinkApi;
import dev.minelink.velocity.api.MineLinkProvider;
import dev.minelink.velocity.api.PlayerUpstreamAuthenticatedEvent;
import dev.minelink.velocity.api.UpstreamSnapshot;

// Query which upstream verified an online (or currently logging-in) player
MineLinkProvider.api().flatMap(api -> api.upstreamOf(player))
    .ifPresent(upstream -> logger.info("{} joined via {}", player.getUsername(), upstream));

// Snapshot live online counts and per-upstream metrics
MineLinkApi api = MineLinkProvider.get();
Map<String, Integer> onlineByUpstream = api.onlineCountsByUpstream();
Map<String, UpstreamSnapshot> stats = api.upstreamStats();

// Or react asynchronously as players finish authenticating
@Subscribe
public void onAuthenticated(PlayerUpstreamAuthenticatedEvent event) {
    logger.info("{} ({}) authenticated via {}", event.username(), event.playerId(), event.upstream());
}
```

## Building from source

Requires JDK 17 or later (CI builds and runs the JUnit 5 suite on Java 17, 21, and 25):

```sh
./gradlew build
```

Gradle outputs `build/libs/minelink-<version>.jar`, using the version in `gradle.properties`.

## License

MIT (see [LICENSE](LICENSE)).
