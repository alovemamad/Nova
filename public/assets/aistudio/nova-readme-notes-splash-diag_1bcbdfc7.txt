TASK: 4 improvements for Nova VPN (current main, v1.0.13). Do not touch connection-speed logic, signing/secrets, or the geo/TUN logic. Phone behaviour must stay the same unless stated.

======================================================================
1) Startup flash: the first-run onboarding page flashes for a moment every time the app opens
======================================================================
Root cause (from code): NovaVpnViewModel.settings = settingsRepo.settingsFlow.stateIn(viewModelScope, Eagerly, AppSettings()). The initial value AppSettings() has onboardingCompleted=false, so NovaVpnRoot (AnimatedContent on settings.onboardingCompleted) shows OnboardingScreen until DataStore emits, then switches.
Fix:
 - Make the "settings loaded" state explicit: e.g. `val settingsLoaded: StateFlow<Boolean>` (or make the stateIn initial value null and use a nullable AppSettings). Until loaded, render ONLY the wallpaper/background (no Onboarding, no Home, no bottom bar).
 - Additionally use the AndroidX SplashScreen API (androidx.core:core-splashscreen) with setKeepOnScreenCondition { !settingsLoaded } so the system splash stays until settings are read (cap at ~700 ms so a slow DataStore never blocks the app). Splash icon = existing launcher icon, background = the dark wallpaper colour, no animation required. Also make sure Theme.NovaVpn windowBackground matches the wallpaper base colour so there is no white flash on cold start.
 - The theme (NovaVpnTheme(settings=...)) must not flash the default glass tint / language / RTL direction before settings load; use the loaded settings only.
 - Test: unit test for the "loaded" gating logic; confirm onboarding is NOT composed before settings load for a user whose onboardingCompleted=true.

======================================================================
2) Phone vs TV build identification (user cannot tell which APK is installed on a phone)
======================================================================
 - Add a build variant label in Settings -> About: "v1.0.13 (14) - Phone" or "- TV" (from BuildConfig.IS_TV), plus the ABI that is running (Build.SUPPORTED_ABIS[0]) and the real device type (DevicePlatform.isTv).
 - In the update dialog/section show which asset will be downloaded (file name, size) so the user sees "NovaVPN-v1.0.14-arm64-v8a.apk (phone)".
 - If the TV build is running on a non-TV device (BuildConfig.IS_TV true but DevicePlatform.isTv false), show a one-time hint: "This is the TV build. Updating will install the phone build automatically." The updater already picks assets by real device type; just make this visible and add it to the diagnostics report (section 4).

======================================================================
3) README fully in sync with the app + release notes shown in the update dialog
======================================================================
3a) README.md (English) and the Persian section must be rewritten to match what the app REALLY does now. Read the code before writing; known stale items:
   - It says the default TUN engine is sing-box with fallback to hev. Reality: libbox.aar is NOT bundled by default (optional build via scripts/build-libbox.sh; CI step is commented out), so hev-socks5-tunnel is the engine in the released APKs; the sing-box option is shown disabled when unavailable.
   - Missing features: Android TV build (D-pad UI, separate asset names NovaVPN-TV-<tag>-{a64,a32,intel,all}.apk), in-app update check + download + install with SHA-256 check, geo resources (import of .dat / iran-hosted-domains, geo rules, one-tap iran.dat suggestion, 512 rules cap + suffix-first), draggable Liquid Glass bottom bar with the Kyant backdrop library, themes/wallpapers/tints/reduce transparency, direct battery-optimization request, split tunneling, widget/tile (phone only), Always-on VPN shortcut, fast reconnect/cached gateway, validate-secs defaults, boot receiver, bilingual UI.
   - Download section: which APK to choose (phone arm64-v8a / armeabi-v7a / x86_64 / universal; TV a64 / a32 / intel / all), how to verify with SHA256SUMS.txt, minimum Android 8.0 (API 26).
   - Build section: current CI (phone + TV, signing secrets names only, never values), how to build locally, what `-PtvBuild=true` and `-PsplitApks=true` do, optional libbox build, native binaries (Aether v2.4.0, hev-socks5-tunnel version pinned in scripts/build-native.sh).
   - Known limitations / honest notes (sing-box optional, TV not tested on every box, etc.).
   Keep English and Persian sections equivalent. Do not invent features: every bullet must be traceable to code. Add a short "Changelog" link to CHANGELOG.md.
3b) CHANGELOG.md + release notes pipeline:
   - Create CHANGELOG.md (Keep a Changelog style) with sections per version, each with an English block and a Persian block, starting from v1.0.9 through the current version, based on `git log` (summarise commits into user-facing items: Added / Changed / Fixed).
   - For every future release the notes live in `release-notes/<tag>.md` with this exact structure:
         <!-- en -->
         - item
         <!-- fa -->
         - مورد
     CI (android-ci.yml, release step): if release-notes/${TAG}.md exists, use it as the release body (via --notes-file) followed by the APK/checksum table and the TV line; otherwise fall back to the current --generate-notes. Never fail the release if the file is missing. If no release-notes file exists for the tag, generate a minimal one from the commit subjects since the previous tag (exclude "chore(release)" commits) so the update dialog is never empty.
   - GitHubUpdater: parse the release body: pick the block for the current app language (en/fa) using the <!-- en --> / <!-- fa --> markers; if markers are absent show the whole body. Strip markdown noise (headers #, **, links -> text, HTML comments, the auto "Full Changelog" line and the asset table). Do NOT truncate at 800 characters in the parser; keep up to ~4000 chars in UpdateInfo and show it in a scrollable, selectable text area in the update dialog (NovaVpnRoot ~line 516) and in Settings (~line 674). On TV make the area focusable/scrollable with D-pad.
   - Show "What's new in vX.Y.Z" as the dialog title section and keep the Download/Install buttons visible (pinned) while notes scroll.
   - Unit tests: parsing with markers, without markers, language choice, markdown stripping, very long notes, empty notes.
   - Add a short section to README "How to publish a release" (write release-notes/<tag>.md, tag, run workflow).

======================================================================
4) Diagnostics ("عیب یابی") - keep what works, make it better
======================================================================
The current DiagnosticsEngine.runFullDiagnostics covers exit IP/geo, DoH DNS leak, IPv6 leak, 3-endpoint latency, MTU probe and Fix Connection. Keep all of it, then add (each as its own row with status icon OK / Warning / Fail, duration in ms, and a one-line human explanation + suggested fix in the user's language):
 a) Environment: Android version, device ABI, build variant (Phone/TV), app version, network type (Wi-Fi/mobile), VPN permission granted, Always-on VPN state, battery optimization ignored yes/no, notification permission yes/no (all via try/catch; never crash).
 b) Core health: which binaries are present (libaether/libpsiphon/libtor/liblyrebird), active core and route, active TUN engine (hev / sing-box), saved endpoint/gateway age, last connect failure reason, last "Core ready" timing.
 c) Routing/geo: Compiled geo rules counts (direct=N, block=N), warnings for tokens that resolved to 0 entries, and a LIVE direct test: request one well-known Iranian site directly (not through the tunnel) and one foreign site through the tunnel; show which path each used and the latency. Use a neutral Iranian host such as https://www.aparat.com or https://www.digikala.com (HEAD/GET with a short timeout) and clearly label it "Iranian site (direct)".
 d) Speed: a short optional download test (e.g. 2-4 MB from Cloudflare speed endpoint https://speed.cloudflare.com/__down?bytes=4000000) with result in Mbps, and a bufferbloat hint test: measure latency while the download runs and report "latency under load" difference (this explains the slowdown while uploading). Make the speed test opt-in (button) so it does not use data unexpectedly, and cancellable.
 e) DNS: compare resolution time of a domain via the tunnel DNS vs DoH; detect captive portal (HTTP 204 check) and report it.
 f) Time check: device clock skew vs the HTTP Date header of the probe (TLS/WireGuard fail with a wrong clock) -> Warning if > 2 minutes.
 g) Report: a "Copy report" and "Share report" button producing a plain-text report of all rows + the last 200 log lines, with IPs partly masked (e.g. 162.159.x.x), profile keys/passwords/private keys/endpoints credentials NEVER included. Add a unit test that scans the generated report for patterns of secrets (private keys, "password", full IPs) and fails if found.
 h) UX: run checks in parallel where independent (limit concurrency to 4), show live progress per row, cancel button, "Re-run failed only", keep the last result timestamp; results screen must be readable on TV (focusable rows) and on small phones. Strings in English and Persian (res/values and res/values-fa) - StringResourcesParityTest must still pass.
 i) Tests: unit tests for report masking and for each new check's pure parsing logic (clock skew, captive portal, mbps calculation).

======================================================================
FINAL CHECKS
======================================================================
Run ./gradlew testDebugUnitTest and assembleDebug for phone and with -PtvBuild=true. Report what you could not test (real devices, real update flow, real release body). List all changed files. Do not bump versions manually (CI does it).
