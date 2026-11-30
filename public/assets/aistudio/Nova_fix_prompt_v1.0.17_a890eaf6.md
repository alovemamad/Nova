# Nova VPN — Fix connection-speed regression (v1.0.16 → v1.0.17)

You are working on the Android app **Nova VPN** (Kotlin, package `app.novavpn`, repo `alovemamad/Nova`).

## Context
- **v1.0.14** (commit `3df8cf1`) = fast connect, good throughput, stable. This is the BASELINE.
- **v1.0.15** (commit `4c8a0cc`) was buggy. Its GitHub release was deleted, **but its code was never reverted** — all of it is still inside v1.0.16.
- **v1.0.16** (commit `3f727f4`, adds `fcca5ea`) = slower connect, lower speed, worse overall feel.

So the regression comes from changes introduced in **1.0.15 + 1.0.16** to the connect path. Do NOT touch UI/diagnostics/settings screens except where noted. Keep all new features compiling, but restore the 1.0.14 behaviour of the **data path and connect path**.

---

## Root causes found (fix ALL of them)

### 1. IPv6 is now ALWAYS captured by the TUN, then dropped (biggest throughput / latency cause)
File: `core/tun/TunIpv6Policy.kt`
```kotlin
fun shouldConfigureTunIpv6Capture(ipv6Enabled: Boolean): Boolean = true   // ← regression
```
Used in `NovaVpnService` (`builder.addAddress("fd00::1",64)` + `addRoute("::",0)`) and in `SingBoxTunEngine` (TUN address). In 1.0.14 IPv6 was added **only if `profile.ipv6Enabled`**.

Effect: on dual-stack/mobile networks apps get AAAA records, try IPv6 first, packets go into the TUN and are rejected (sing-box) or **silently dropped** (hev-socks5-tunnel has no `ipv6:` in its YAML when disabled → lwIP drops, no RST). Every app then waits for the Happy-Eyeballs/IPv6 timeout before falling back to IPv4 → slow page loads, slow connect, "speed feels low".

**Fix:**
```kotlin
fun shouldConfigureTunIpv6Capture(ipv6Enabled: Boolean): Boolean = ipv6Enabled
fun shouldDropIpv6InEngine(ipv6Enabled: Boolean): Boolean = false
```
- In `NovaVpnService` and `SingBoxTunEngine.buildConfig`, add IPv6 address/route only when `profile.ipv6Enabled` (exactly like 1.0.14).
- Remove the `"::/0" → reject` route rule from the sing-box config when IPv6 is disabled (not needed once IPv6 isn't routed into the TUN).
- If you want leak protection for IPv6 when disabled, make it an **opt-in** setting (`blockIpv6Leak`, default `false`), and when enabled, sing-box must use `action: reject` (sends RST/ICMP immediately) — never a silent drop. For hev engine, if opt-in is on, prefer to not capture IPv6 at all instead of silent dropping.
- Keep sing-box DNS `strategy = "ipv4_only"` when IPv6 is disabled (already the case — do not change it), so apps never receive AAAA records.
- Default `ipv6Enabled` must stay `false` (IPv6 on Iranian networks is unreliable/filtered; the goal is IPv6 fully OFF, like 1.0.14 — not enabling it).
- Update `TunIpv6Policy` unit tests accordingly.

### 2. Smart Auto throws away a working connection because of a too-strict "degraded" check
File: `core/tun/SmartAutoScorer.kt` → `isDegraded()`
```kotlin
if (measuredProbeLatencyMs >= 2_500) return true
val threshold = maxOf(stored.probeLatencyMs * 3, stored.probeLatencyMs + 900)
```
`pingMs` comes from the **first** HTTPS request through a brand-new tunnel (`verifyRealHttpsConnectivity` → includes TCP + TLS handshake through Aether/Psiphon). On Iranian networks this is routinely > 2.5 s. Result: the fast-path tunnel that already works is torn down, `cleanupAllBeforeRace()` kills everything, and a 2-way race starts from zero → connect becomes much slower.

**Fix:**
- Never tear down a working fast-path result just for latency. If `fastRes` is `Success`, **always accept it** (finalize success). Only record the latency in scores.
- If you want to keep the degradation idea: raise the absolute threshold to `>= 8_000 ms` AND require the stored score to have ≥ 3 samples; and even then, do a background re-evaluation on the NEXT connect, not now.
- Do not count the first (cold TLS) probe as latency — if you need a latency number, do a **second** quick request on the same OkHttp client (connection reused) and use that.

### 3. Parallel 2-candidate race runs two heavy cores at once
File: `core/tun/TunnelStartOrchestrator.kt` → `executeSmartAuto` / `runBoundedTwoCandidateRace`, `CoreProcessManager.createRaceSlot()/adoptFrom()/raceWorkDir()`.

Problems:
- Two Aether/Psiphon processes scan/handshake at the same time → they compete for CPU, bandwidth and the same gateways; on low/mid devices and weak mobile links both get slower and the "winner" is often the worse one.
- `raceWorkDir(slot)` creates `nova_core/race_N/` and only copies `aether.toml`. **Psiphon's datastore / server list / Aether endpoint cache from the main workDir are NOT there**, so a race slot does a cold bootstrap every time, and whatever the winner learns is saved in `race_N/`, not in the main dir → next connect is cold again.
- `adoptFrom()` moves processes between managers; `stopAll()` returns early on `adoptedOut`, which can leave zombie cores eating bandwidth.

**Fix (preferred): restore the 1.0.14 sequential fallback for Smart Auto.**
- In `executeSmartAuto`, after the fast path (or when there is no trusted cache), DO NOT race. Try candidates **sequentially** in the ranked order (the 1.0.14 order from `ReconnectStateMachine.SMART_AUTO_FALLBACK_ORDER` / `buildLaunchCandidates`), using the **main** `coreManager` and the **main** `workDir()` (slotIndex = null), exactly like 1.0.14 did.
- Keep `SmartAutoScorer` only for **ordering** the candidates (rank by stored score), not for racing.
- Remove usage of `createRaceSlot`, `raceWorkDir`, `adoptFrom` from the connect path (you may leave the functions but unused, or delete them and their tests).
- Make sure every failed candidate is fully stopped (`stopAll(killOrphans = true)`) before the next one starts, like 1.0.14.

### 4. Smart Auto forces scan level 1 for Aether
In `runCandidate`: `scanLevelOverride = if (route == AETHER || route == AETHER_PSIPHON) 1 else null`.
In 1.0.14 the deep step used `profile.scanLevel` when the turbo scan failed. Restore that: first try with 1 (turbo), and if it fails, retry once with `profile.scanLevel` when `profile.scanLevel > 1` — same as 1.0.14's step 3.

### 5. Geo direct rules: Iranian sites now go through the tunnel
File: `data/store/GeoResourceRepository.kt`, `domain/routing/GeoRulePolicy.kt`, `CoreAdapter.kt`, `TunEngine.kt`.
- In 1.0.14, geosite tags like `ir`, `other`, `all`, `tld-ir` were fully extracted into direct rules (up to `maxPerDirection`). In 1.0.16 these big tags are ignored unless `useFullIranDatDirectList == true` (default false) → only a ~220-domain curated list + `*.ir` go direct. Every other Iranian site / CDN / IP range now goes through Aether/Psiphon → those sites are slower and the tunnel carries much more traffic.
- On Psiphon/Tor chains (`shouldSkipGeoDirectForChain` with `applyGeoDirectOnChainedRoutes = false` by default) **all** geo-direct rules are skipped → 100% of domestic traffic goes through Psiphon.

**Fix:**
- Change default `useFullIranDatDirectList` to `true` (and migrate existing saved settings: if the user never touched it, set it to true).
- **GeoIP `ir` CIDRs** must always be applied as direct when the user has selected them (don't let them depend on the full-list switch). Domestic IP ranges going direct are the most important for speed.
- Change default `applyGeoDirectOnChainedRoutes` to `true` so Psiphon/Aether+Psiphon behave like 1.0.14. (Keep the deny-list filter so blocked foreign domains can never go direct — that part of the new code is good.)
- Keep `excludedGeoRules` and the deny list — they are fine.

### 6. Misc. smaller regressions to check
- `ConnectionResetTracker.inspectLine()` runs regex on **every** core log line on the reader thread. Only run it when `settings.debugConnections == true`.
- `debugConnections` sets sing-box/hev log level to `info` — make sure the default is `false` and it's never auto-enabled.
- `SharedHttpClient.forProxy`: keep timeouts but ensure `callTimeoutMs = 0` for the probe client is not causing hung probes; HTTPS verification timeout for fast routes is 6.5 s — fine.
- `BatteryOptimizationPlanner` (from 1.0.15): keep it, but it must only be shown on user action, never block or delay the connect flow.

---

## Acceptance criteria
1. On a phone with IPv6 enabled on the network and `ipv6Enabled = false` in profile, the VPN interface has **no** IPv6 address/route; websites open as fast as on 1.0.14.
2. Smart Auto with a cached gateway connects on the fast path and **keeps** that tunnel (no "looks degraded; starting 2-way race" in logs).
3. When the fast path fails, candidates are tried **one by one** (never two cores at the same time). Only one `libaether`/`libpsiphon` process is alive after connect (`ps` check).
4. Psiphon's datastore and Aether's endpoint cache live only in `files/nova_core/` (no `race_N` dirs used). Delete leftover `nova_core/race_*` dirs on app start.
5. Iranian sites from `geoip:ir` / `geosite:ir` go direct by default (check with the Domain test dialog).
6. Project builds (`./gradlew assembleRelease`) and all unit tests pass; update/delete tests that asserted the old behaviour (`TunnelStartOrchestratorTest`, `SmartAutoScorerTest`, `TunIpv6Policy`-related tests, `GeoRuleCompilationTest`).
7. Bump version to **1.0.17** (`app/version.properties`: `VERSION_CODE=18`, `VERSION_NAME=1.0.17`) and add a CHANGELOG entry: "Restore 1.0.14 connection performance: IPv6 capture only when enabled, sequential Smart Auto fallback, no tunnel teardown on slow first probe, Iran direct rules restored".

## Plan B (if the above is too risky)
Restore these files exactly from tag **v1.0.14** (`git checkout v1.0.14 -- <file>`), then fix compile errors in callers by adding default parameters (not by changing behaviour):
- `core/tun/TunnelStartOrchestrator.kt`
- `core/tun/TunEngine.kt`
- `core/process/CoreProcessManager.kt`
- `core/process/CoreAdapter.kt`
- `core/process/AetherCommandBuilder.kt`
- `service/NovaVpnService.kt`
- `data/store/GeoResourceRepository.kt`
Remove `TunIpv6Policy.kt` and `SmartAutoScorer` usage from the connect path. Keep the UI/diagnostics/settings features of 1.0.16 where they compile; stub out settings that no longer have an effect.

Return the full content of every changed file (no partial snippets), and list which files you changed.
