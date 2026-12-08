# Nova❤️‍🔥 (Nova VPN)

**Nova❤️‍🔥** is a modern, privacy-first Android VPN and local proxy client for **Phone & Android TV**, built with **Kotlin**, **Jetpack Compose**, **Material 3**, and a **Liquid Glass** UI powered by the Kyant `backdrop` library (`io.github.kyant0:backdrop:1.0.6`).

> **Minimum Android version:** Android 8.0 (API 26) · [View Changelog](CHANGELOG.md)

---

## Architecture & Traffic Flow

```text
Device Apps ──▶ Android VpnService TUN (tun0)
                      │
                      ▼
        TUN Engine (hev-socks5-tunnel v2.20.0 default; optional sing-box libbox)
                      │
                      ▼
        Local Authenticated SOCKS5 Listener (127.0.0.1:<random-port>)
                      │
                      ▼
   Multi-Route Core Chain (Aether · Psiphon · Tor + Lyrebird) ──▶ Internet
```

### TUN Engines (`TunEnginePreference`)
- **`Auto` (default)**: Uses **`sing-box` (`libbox.aar`, SagerNet/sing-box `v1.14.0`)** when bundled and automatically falls back to **`hev-socks5-tunnel` (`2.20.0`)** if absent or if startup fails.
  - **What `sing-box` adds**: **TLS SNI / HTTP host sniffing** (domain routing rules still match apps with DoH/Private DNS), **DNS over TCP via proxy** (no ISP resolver fallback), **instant QUIC (`UDP/443`) fallback** so HTTP/3 traffic fails over to TCP cleanly, and direct UDP relay on Aether/Smart Auto routes.
  - Adds ~15–20 MB per split ABI APK (`libbox.so`) and slightly higher memory/CPU vs `hev-socks5-tunnel`.
  - If `sing-box` fails to start or hits a fatal error within ~8 s, Nova falls back once to `hev-socks5-tunnel` without tearing down the upstream Aether/Psiphon/Tor session (`"sing-box failed, switched to hev"`).
- **`sing-box`**: Prefers `sing-box` (`libbox.aar`) with fallback notice if unavailable or incompatible. Shows *"not bundled in this build"* (plus exact class/loader reason) when absent.
- **`hev-socks5-tunnel`**: Lightweight JNI engine (`198.18.0.1/32` TUN, `198.18.0.2:53` `mapdns`). Users who explicitly pick `hev` remain on `hev` across upgrades.
- **`hev-socks5-tunnel (TCP only)` (`hev-tcp`)**: Runs `hev-socks5-tunnel` without UDP relay (`udp: 'udp'` omitted) for stricter TCP-only compatibility.

### Pause / Resume & Bounded Teardown
- **Fast Pause / Resume**: Tapping **Pause** closes only the TUN interface while keeping the upstream Aether/Psiphon/Tor core warm (`~2s` resume check); **Disconnect / Off** runs a bounded (`≤3s`), idempotent teardown across `sing-box` (`libbox`), `hev-socks5-tunnel`, `ParcelFileDescriptor`, foreground notification, and `VpnService` interface without triggering false crash alerts.
- **Zombie-State & Exit Classification**: A ~10s consistency monitor tears down stale sessions and surfaces `ExitReasonClassifier` diagnostics (`USER_STOP`, `SYSTEM_KILLED`, `CRASH`, `VPN_REVOKED`, `NETWORK_LOST`).

### Supported Route Chains & Protocols
- **Routes**: `SMART_AUTO`, `AETHER`, `AETHER_PSIPHON`, `AETHER_TOR`, `PSIPHON_ONLY`, `TOR_ONLY`, `FIREFOX`, `AETHER_FIREFOX`
  - `TOR_ONLY` and `AETHER_TOR` require **both** `libtor.so` and `liblyrebird.so`.
  - `PSIPHON_ONLY` and `AETHER_PSIPHON` require `libpsiphon.so`.
  - `FIREFOX` and `AETHER_FIREFOX` require `libfxcore.so` (with `AETHER_FIREFOX` chaining behind `libaether.so` via `-upstream`).
  - Missing required core binaries fail fast with `MISSING_BINARY` instead of hanging or simulating a connection.
- **Aether `2.4.8` Protocols & Automatic MASQUE SNI**: `MASQUE`, `WIREGUARD`, `WARP_IN_MASQUE`, `WARP_IN_WARP`, `MASQUE_IN_MASQUE` built from `clubapp8/Aether`, defaulting `--masque-sni` to `auto` (with optional `--masque-sni-list`), adaptive validation (`8s` → `12s` → `15s`), and fail-fast gateway error detection.
- **Firefox Account (Firefox VPN)**: Sign in with a Mozilla Firefox account (direct or in-app browser WebChannel flow), choose locations with ping testing, rotate multiple accounts at a custom usage threshold, track daily data usage with low-data alerts, export/import encrypted backups, and optionally fall back through Aether (`AETHER_FIREFOX`). Unofficial; not affiliated with Mozilla.
- **Obfuscation Profiles**: `AUTO`, `NONE`, `QUIC_TLS_CAMO`, `WIREGUARD_NOISE`, `AGGRESSIVE_DPI` (plus MASQUE H2/H3 carrier & `--fragment` TLS ClientHello split options).
- **Operation Modes**: Full device **VPN** (`VpnService`) or **Proxy Only** (`SOCKS5` + `HTTP` local listeners on per-install randomized ports `20000..44999` with per-session credentials and optional LAN sharing).

---

## Key Features
- **One-Tap Connect & Live Telemetry**: 5 connect control styles (`ZED_GLASS` default, `ORB`, `BUTTON`, responsive draggable `SLIDER` & `SWITCH`), uptime timer, live HTTPS ping, download/upload speeds + sparkline, exit IP + country flag, and classified last-drop diagnostics.
- **Auto-Heal Watchdog & Seamless Core Failover**: Background health prober with configurable sensitivity (`Normal`, `Aggressive`, `Battery saver`), TX-up/RX-0 stall detection, `sing-box` ↔ `hev-socks5` automatic failover (`1/60s` rate limit with 2-strike session lock), physical network identity debounce, automatic reconnect when switching TUN cores or changing active network/routing settings, monotonic session history across all cores, and Auto-Heal + Speed-Test endpoint diagnostics (mobile `User-Agent`, Cloudflare/Hetzner/OVH fallback mirrors, `403`/`429` session skip, host display).
- **Liquid Glass UI, Dynamic Color & Feature Tour**: Powered by `io.github.kyant0:backdrop:1.0.6` with a draggable liquid-glass bottom pill tab bar (`Home`, `Profiles`, `Firefox Account`, `Stats`, `Settings`) supporting LTR and RTL, 5 wallpapers, 13 accent tints, **Clear** / **Tinted** glass materials, Android 12+ (`API 31+`) live Material You wallpaper colors, motion tilt highlights, **Reduce Transparency** mode, and a skippable 6-step visual Feature Tour (replayable from Settings).
- **Split Tunneling, Unlimited Geo Rules & Extensions Store**: Exclude or include apps; import unlimited `.dat`/`.srs`/`.txt`/`.yaml`/`.acl` GeoIP/GeoSite files from storage, URL, QR code, or the **Extensions Store** (powered by `Chocolate4U/Iran-sing-box-rules`, `Chocolate4U/Iran-v2ray-rules`, `bootmortis/sing-geosite`, and `bootmortis/iran-hosted-domains` with jsDelivr mirrors, live GitHub catalog refresh, custom HTTPS URL download, VPN-proxied fetches when connected, and core-aware sorting). Compiles rules without truncation (`sing-box` JSON supports unlimited rules; Aether CLI displays a 96 KB limit warning when clipped).
- **Bilingual UI (English + فارسی)**: Full RTL support (`Nova❤️‍🔥` launcher label on Android 12+ / `Nova` on older APIs across both English and Persian), bundled `Vazirmatn`, `Plus Jakarta Sans`, and `JetBrains Mono` fonts, and Latin/Persian digit formatting.

---

## Downloads (GitHub Releases)

All builds require **Android 8.0 (API 26)+**. Phone and TV APKs share the same release tag but use distinct asset names:

| Device Type | Architecture / ABI | File Pattern | When to Choose |
| --- | --- | --- | --- |
| **Phone / Tablet** | `arm64-v8a` | `NovaVPN-<tag>-arm64-v8a.apk` | Most modern 64-bit Android phones/tablets |
| **Phone / Tablet** | `armeabi-v7a` | `NovaVPN-<tag>-armeabi-v7a.apk` | Older 32-bit ARM devices |
| **Phone / Tablet** | `x86_64` | `NovaVPN-<tag>-x86_64.apk` | x86_64 emulators / Chromebooks |
| **Phone / Tablet** | Universal | `NovaVPN-<tag>-universal.apk` | Unsure of ABI (larger APK) |
| **Android TV** | `arm64-v8a` | `NovaVPN-TV-<tag>-a64.apk` | Most modern 64-bit TV boxes / sticks |
| **Android TV** | `armeabi-v7a` | `NovaVPN-TV-<tag>-a32.apk` | Older 32-bit Android TV boxes |
| **Android TV** | `x86_64` | `NovaVPN-TV-<tag>-intel.apk` | x86_64 TV emulators / PC boxes |
| **Android TV** | Universal | `NovaVPN-TV-<tag>-all.apk` | Unsure of TV box ABI |

### Verifying Downloaded APKs
Each release includes `SHA256SUMS.txt`. Verify your APK locally before installing:
```bash
sha256sum -c SHA256SUMS.txt --ignore-missing
```

---

## Building Locally & CI

### 1. Native Core Binaries
CI builds `libaether.so`, `libpsiphon.so`, and `liblyrebird.so` directly from the **`clubapp8/Aether`** (`v2.4.8`) fork (`native` job) and `libfxcore.so` from **`armanlife/arman-vpn-client`** (`fxcore` job), replacing the pre-bundled binaries in `app/src/main/jniLibs/<abi>/`. For local offline builds, committed fallback binaries remain in `app/src/main/jniLibs/` alongside `app/libs/hev-socks5-tunnel.aar` (`2.20.0`). You can still run `scripts/build-native.sh` when needed:
```bash
chmod +x scripts/build-native.sh
./scripts/build-native.sh
```

*(Optional)* Build `app/libs/libbox.aar` (`SagerNet/sing-box` `v1.14.0`, `gomobile@v0.1.13`) with Go `1.25.5+`, Android NDK `28.0.13004108`, and Java 17+:
```bash
chmod +x scripts/build-libbox.sh
./scripts/build-libbox.sh
```
> Without `libbox.aar`, Gradle compiles `src/libbox/kotlin` against the compile-only stub in `src/libbox-stub/java` and `SingBoxTunEngine` reports stub-only fallback (`hev-socks5-tunnel`). Without `jniLibs/` core binaries, UI and unit tests run normally while live connects return `MISSING_BINARY`.
>
> **Note (sing-box / CI):** `sing-box` (`libbox.aar`) is built by GitHub Actions CI (`build-libbox`); local builds without `app/libs/libbox.aar` compile against the stub and use `hev-socks5-tunnel` only. (See [`docs/SINGBOX.md`](docs/SINGBOX.md))
> **توجه (`sing-box`):** هسته `sing-box` (`libbox.aar`) در CI ساخته می‌شود؛ بیلدهای محلی بدون فایل `libbox.aar` با نسخهٔ استاب کامپایل شده و فقط از موتور `hev` استفاده می‌کنند.

### 2. Gradle Build Flags
- **`-PtvBuild=true`**: Sets `BuildConfig.IS_TV = true` and swaps in `app/src/tv/AndroidManifest.xml` + `app/src/tv/res` for Leanback TV launcher support.
- **`-PsplitApks=true`**: Enables per-ABI split APKs (`arm64-v8a`, `armeabi-v7a`, `x86_64`, `universal`).

```bash
# Run unit tests (Phone & TV)
./gradlew :app:testDebugUnitTest
./gradlew :app:testDebugUnitTest -PtvBuild=true

# Build Debug APKs
./gradlew :app:assembleDebug
./gradlew :app:assembleDebug -PtvBuild=true

# Build Split Release APKs
./gradlew :app:assembleRelease -PsplitApks=true
./gradlew :app:assembleRelease -PsplitApks=true -PtvBuild=true
```

### 3. GitHub Actions CI
`.github/workflows/android-ci.yml` includes the **`native`** matrix job (`clubapp8/Aether` `v2.4.8` + Psiphon + Lyrebird), **`fxcore`** matrix job (`armanlife/arman-vpn-client` `libfxcore.so`), and a cached **`build-libbox`** job (Go `1.23.1`, NDK `28.0.13004108`, Java `17`) that compiles `app/libs/libbox.aar` (`continue-on-error: true`). It runs Phone + TV unit tests, verifies `masque-sni-list`, `2.4.8`, and `libfxcore.so`, builds split Phone & TV APKs, generates `SHA256SUMS.txt`, and publishes GitHub Releases. Signing uses repository secrets `KEYSTORE_BASE64`, `KEYSTORE_PASSWORD`, `KEY_ALIAS`, and `KEY_PASSWORD` (falling back to `debug.keystore` if absent).

---

## How to Publish a Release
1. Create `release-notes/<tag>.md` (for example `release-notes/v2.0.0.md`) using bilingual markers:
   ```markdown
   <!-- en -->
   - Summary of changes in English

   <!-- fa -->
   - خلاصه تغییرات به زبان فارسی
   ```
2. Commit your changes and push a matching version tag (e.g., `git tag v2.0.0 && git push origin v2.0.0`), or trigger the **Nova VPN Android CI & Release** workflow manually via `workflow_dispatch`.
3. CI reads `release-notes/<tag>.md` (or falls back to commit subjects in `<!-- en -->` and Persian summary in `<!-- fa -->`), attaches Phone + TV APKs and `SHA256SUMS.txt`, and publishes the release.

---

## Third-party components
- **Aether (`libaether.so`, `libpsiphon.so`, `liblyrebird.so`)** — [clubapp8/Aether](https://github.com/clubapp8/Aether) (AGPL-3.0)
- **Arman VPN core (`libfxcore.so`)** — [armanlife/arman-vpn-client](https://github.com/armanlife/arman-vpn-client) (GPL-3.0)
- **8VPN (Firefox Account / `fxcore` runner & UI patterns adapted)** — [clubapp8/8vpn](https://github.com/clubapp8/8vpn) (AGPL-3.0)
- *Disclaimer:* Nova VPN is an unofficial client and is not affiliated with Mozilla.

---

## Known Limitations
- **`sing-box` is experimental**: `hev-socks5-tunnel` stays the safe default for stability, smaller APK size, and lower battery consumption; `sing-box` is strictly opt-in from Settings.
- **Android TV coverage**: TV navigation and Leanback manifest are tested via Robolectric/unit suites and standard Android TV specs, not on every third-party Android TV box OEM firmware (some boxes restrict battery-optimization or unknown-source intents).
- **Cloudflare Speed Test uses data**: The Speed & Bufferbloat test is strictly opt-in (~4 MB download) so no unexpected mobile data is consumed.

---

## معرفی کامل (فارسی)

**نوا وی‌پی‌ان (Nova VPN)** یک کلاینت مدرن و متن‌باز VPN و پروکسی محلی برای **گوشی و اندروید تی‌وی** است که با **Kotlin**، **Jetpack Compose**، **Material 3** و رابط کاربری شیشه‌ای **Liquid Glass** (مبتنی بر کتابخانه `io.github.kyant0:backdrop:1.0.6`) ساخته شده است.

> **حداقل نسخه اندروید:** اندروید ۸.۰ (API 26) · [مشاهده تاریخچه تغییرات](CHANGELOG.md)

### معماری و موتورهای TUN
- موتور پیش‌فرض در حالت **خودکار (Auto)**: در صورت وجود `libbox.aar` (`SagerNet/sing-box v1.14.0`) از **`sing-box`** استفاده کرده و در نبود یا بروز خطا، به‌صورت خودکار روی **`hev-socks5-tunnel` (`2.20.0`)** برمی‌گردد.
- قابلیت‌های `sing-box`: **تشخیص دامنه TLS SNI / HTTP Host**، **ارسال DNS از طریق TCP روی پروکسی** (بدون استفاده از DNS ارائه‌دهنده اینترنت)، و **جایگزینی سریع QUIC (`UDP/443`) با TCP**. وجود `libbox.so` حجم APK هر معماری را حدود ۱۵ تا ۲۰ مگابایت افزایش می‌دهد.
- گزینه‌های صریح موتور TUN در تنظیمات: **خودکار (`sing-box + hev`)**، **`sing-box`**، **`hev-socks5-tunnel`** و **`hev-socks5-tunnel (فقط TCP)`**. کاربرانی که قبلاً `hev` را انتخاب کرده باشند روی `hev` باقی می‌مانند.
- **مکث، ادامه سریع و قطع کامل مطمئن**: دکمه مکث فقط رابط TUN را می‌بندد، اما دکمه خاموش/قطع حتی در هسته `sing-box` طی حداکثر ۳ ثانیه هسته، فایل‌دیسکریپتور و سرویس VPN را کامل می‌بندد. پایشگر ۱۰ ثانیه‌ای نیز از باقی‌ماندن اعلان شبح جلوگیری کرده و دلیل خروج هسته (`ExitReasonClassifier`) را نمایش می‌دهد.
- **اتصال سریع Aether (Hedged Racing)**: مسابقه موازی حالت توربو پس از ۳.۵ ثانیه توقف در اعتبارسنجی یا بلافاصله با تشخیص خطای سریع (`connect-ip status: 400`) همراه با پنجره تطبیقی اعتبارسنجی (`۸→۱۲→۱۵` ثانیه).
- **امکانات اصلی**: ۵ کنترل اتصال شیشه‌ای (پیش‌فرض `ZED_GLASS` به‌همراه سوییچ و اسلایدر کاملاً لمسی)، تم پویای Material You واقعی، راهنمای تصویری ۶ مرحله‌ای، فروشگاه افزونه‌ها، تاریخچه تمام هسته‌ها و تست سرعت مقاوم با سرورهای پشتیبان (جلوگیری از خطای ۴۰۳ کلودفلر).

### راهنمای دانلود فایل مناسب
- **گوشی و تبلت**: برای اغلب گوشی‌های جدید `arm64-v8a`، برای گوشی‌های قدیمی ۳۲ بیتی `armeabi-v7a`، برای پردازنده‌های اینتل `x86_64` و در صورت اطمینان نداشتن `universal` را دانلود کنید.
- **اندروید تی‌وی**: برای اغلب باکس‌های جدید `NovaVPN-TV-<tag>-a64.apk`، برای مدل‌های قدیمی `-a32.apk` و برای سازگاری همگانی `-all.apk` مناسب است.
- برای اطمینان از سلامت فایل، هش SHA-256 را با `SHA256SUMS.txt` تطبیق دهید.

### محدودیت‌های شناخته‌شده
- در نبود `libbox.aar` در ساخت‌های محلی، موتور `hev-socks5-tunnel` به‌صورت خودکار فعال است.
- رفتار برخی رام‌های متفرقه اندروید تی‌وی در باز کردن صفحه تنظیمات باتری یا مجوز نصب ممکن است متفاوت باشد.
- تست سرعت کلودفلر تنها با کلیک کاربر اجرا می‌شود (حدود ۴ مگابایت ترافیک مصرف می‌کند).
