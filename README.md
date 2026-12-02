# Nova VPN

**Nova VPN** is a modern, privacy-first Android VPN and local proxy client for **Phone & Android TV**, built with **Kotlin**, **Jetpack Compose**, **Material 3**, and a **Liquid Glass** UI powered by the Kyant `backdrop` library (`io.github.kyant0:backdrop:1.0.6`).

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
- **`Auto` (default)**: Uses **`sing-box` (`libbox.aar`, SagerNet/sing-box `v1.12.25`)** when bundled and automatically falls back to **`hev-socks5-tunnel` (`2.20.0`)** if absent or if startup fails.
  - **What `sing-box` adds**: **TLS SNI / HTTP host sniffing** (domain routing rules still match apps with DoH/Private DNS), **DNS over TCP via proxy** (no ISP resolver fallback), **instant QUIC (`UDP/443`) fallback** so HTTP/3 traffic fails over to TCP cleanly, and direct UDP relay on Aether/Smart Auto routes.
  - Adds ~15–20 MB per split ABI APK (`libbox.so`) and slightly higher memory/CPU vs `hev-socks5-tunnel`.
  - If `sing-box` fails to start or hits a fatal error within ~8 s, Nova falls back once to `hev-socks5-tunnel` without tearing down the upstream Aether/Psiphon/Tor session (`"sing-box failed, switched to hev"`).
- **`sing-box`**: Prefers `sing-box` (`libbox.aar`) with fallback notice if unavailable or incompatible. Shows *"not bundled in this build"* (plus exact class/loader reason) when absent.
- **`hev-socks5-tunnel`**: Lightweight JNI engine (`198.18.0.1/32` TUN, `198.18.0.2:53` `mapdns`). Users who explicitly pick `hev` remain on `hev` across upgrades.
- **`hev-socks5-tunnel (TCP only)` (`hev-tcp`)**: Runs `hev-socks5-tunnel` without UDP relay (`udp: 'udp'` omitted) for stricter TCP-only compatibility.

### Pause / Resume (Fast Reconnect)
- Tapping Stop / Pause in VPN mode closes only the TUN interface while keeping the upstream Aether/Psiphon/Tor core alive; tapping Start / Resume probes the live SOCKS port (~2 s) and restores the TUN immediately without re-scanning gateways.
- Safeguards: automatic core stop after **N minutes** (default `10 min`, configurable in Settings), immediate core teardown on network change or core exit, orphan cleanup (`libaether`/`libpsiphon`/`liblyrebird`), `"Paused - tap to resume"` status across notification/tile/widget/Home, and a separate **Disconnect completely** action.

### Supported Route Chains & Protocols
- **Routes**: `SMART_AUTO`, `AETHER`, `AETHER_PSIPHON`, `AETHER_TOR`, `PSIPHON_ONLY`, `TOR_ONLY`
  - `TOR_ONLY` and `AETHER_TOR` require **both** `libtor.so` and `liblyrebird.so`.
  - `PSIPHON_ONLY` and `AETHER_PSIPHON` require `libpsiphon.so`.
  - Missing required core binaries fail fast with `MISSING_BINARY` instead of hanging or simulating a connection.
- **Aether Protocols**: `MASQUE`, `WIREGUARD`, `WARP_IN_MASQUE`, `WARP_IN_WARP`, `MASQUE_IN_MASQUE` (default validation window: `8s`).
- **Obfuscation Profiles**: `AUTO`, `NONE`, `QUIC_TLS_CAMO`, `WIREGUARD_NOISE`, `AGGRESSIVE_DPI` (plus MASQUE H2/H3 carrier & `--fragment` TLS ClientHello split options).
- **Operation Modes**: Full device **VPN** (`VpnService`) or **Proxy Only** (`SOCKS5` + `HTTP` local listeners on per-install randomized ports `20000..44999` with per-session credentials and optional LAN sharing).

---

## Key Features
- **One-Tap Connect & Live Telemetry**: 5 connect control styles (`ORB`, `ZED_GLASS`, `BUTTON`, `SWITCH`, `SLIDER`), uptime timer, live HTTPS ping, download/upload speeds + sparkline, exit IP + country flag, and last drop diagnostics.
- **Liquid Glass UI & Customization**: Powered by `io.github.kyant0:backdrop:1.0.6` with a draggable liquid-glass bottom pill tab bar (`Home`, `Profiles`, `Stats`, `Settings`) supporting LTR and RTL, 5 wallpapers (`Mist`, `Lagoon`, `Dusk`, `Graphite`, `Plain`), 13 accent tints, **Clear** / **Tinted** glass materials, Material 3 dynamic colors, motion tilt highlights, and **Reduce Transparency** mode.
- **Android TV Support (`-PtvBuild=true`)**: D-pad focus highlights and navigation rail layout, Leanback launcher manifest (`src/tv/AndroidManifest.xml`), and separate TV APK assets (`NovaVPN-TV-<tag>-{a64,a32,intel,all}.apk`).
- **Smart Auto & Scored Parallel Racing**: Keeps a ~1–7 s fast cached path per network (`SSID` / mobile carrier). On failure or slow/degraded latency, runs a bounded **2-candidate parallel race** on isolated ports/workdirs (**never** starting Tor in parallel, keeping Tor as sequential last resort), picks the first passing real HTTPS validation, stops the loser cleanly, tracks per-network `(route, protocol, carrier)` scores with ~24 h half-life decay and 3-failure/30-min demotion, and logs a human-readable `"Smart Auto chose ..."` reason in Diagnostics.
- **Split Tunneling & Smart Geo Routing (`.dat`)**: Exclude or include specific apps via Android package queries; import `.dat` GeoIP/GeoSite files from storage, URL, or QR code; safe direct compilation uses built-in `*.ir`/RFC1918 + `geoip:ir` CIDRs + a curated non-`.ir` Iranian services allow-list pre-filtered against a global deny-list and `.dat` `proxy` entries (no blind alphabetical `geosite:other`/`ir` 512 cut unless *"Use full iran.dat list"* is enabled), automatically skips geo-derived direct rules on chained routes (`AETHER_PSIPHON`, `PSIPHON_ONLY`, `AETHER_TOR`, `TOR_ONLY`) unless overridden, and includes a searchable **Compiled rules preview** with per-rule **Exclude** toggles and `iran.dat` category tooltips.
- **Diagnostics Suite (`عیب یابی`)**: Organized into **5 auto-expanding groups** (*Connection*, *Routing & Geo*, *Leaks & DNS*, *Device*, *Speed* — collapsed when OK, expanded on Warning/Fail) with per-finding **Fix** buttons, session **Undo**, **Fix all** summary, an interactive **Domain Tester** (showing matched `DIRECT`/`BLOCK`/`PROXY` rule, system vs tunnel DoH DNS resolution with `10.10.34.34–36` detection, classified errors, and one-tap direct-rule exclusion), disconnected ISP DNS block-page recognition, opt-in **Debug connections** logging under Privacy settings, TUN IPv6 leak check, opt-in Cloudflare Download + Upload + Bufferbloat test, and masked **Copy / Share Report**.
- **In-App GitHub Updater**: Checks `alovemamad/Nova` GitHub Releases (with optional 3-day snoozable prompt), selects the right Phone or TV + ABI APK, verifies `SHA-256` and package signing certificate before launch, and displays bilingual (`<!-- en -->` / `<!-- fa -->`) release notes.
- **System Integration & Shortcuts**: Always-on VPN / Block connections shortcut, Keep-TUN-on-reconnect protection, direct **Battery Optimization Exemption** shortcut, **Quick Settings Tile** & **Home Screen Widget** (Phone), `BootReceiver` auto-connect notice, JSON backup/restore, and QR/URI (`novavpn://profile?data=...`) profile sharing via zero-permission Android Photo Picker (`PickVisualMedia`).
- **Bilingual UI (English + فارسی)**: Full RTL support, live in-app language switching, bundled `Vazirmatn`, `Plus Jakarta Sans`, and `JetBrains Mono` fonts, and Latin/Persian digit formatting.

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
Run `scripts/build-native.sh` to fetch & verify prebuilt `arm64-v8a`, `armeabi-v7a`, and `x86_64` artifacts from upstream releases (`CluvexStudio/Aether` **`v2.4.0`** for `libaether.so`, `libpsiphon.so`, `liblyrebird.so`, and `heiher/hev-socks5-tunnel` **`2.20.0`** for `app/libs/hev-socks5-tunnel.aar`):
```bash
chmod +x scripts/build-native.sh
./scripts/build-native.sh
```

*(Optional)* Build `app/libs/libbox.aar` (`SagerNet/sing-box` `v1.12.25`, `gomobile@v0.1.8`) with Go `1.23.1+`, Android NDK `28.0.13004108`, and Java 17+:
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
`.github/workflows/android-ci.yml` includes a cached **`build-libbox`** job (Go `1.23.1`, NDK `28.0.13004108`, Java `17`) that compiles `app/libs/libbox.aar` and passes it to debug and release builds (`continue-on-error: true` so releases still succeed with `hev-socks5-tunnel` and note *"sing-box not included"* if `libbox` build fails). It runs Phone + TV unit tests, builds split Phone & TV APKs, generates `SHA256SUMS.txt`, and publishes GitHub Releases. Signing uses repository secrets `KEYSTORE_BASE64`, `KEYSTORE_PASSWORD`, `KEY_ALIAS`, and `KEY_PASSWORD` (falling back to `debug.keystore` if absent).

---

## How to Publish a Release
1. Create `release-notes/<tag>.md` (for example `release-notes/v1.0.13.md`) using bilingual markers:
   ```markdown
   <!-- en -->
   - Summary of changes in English

   <!-- fa -->
   - خلاصه تغییرات به زبان فارسی
   ```
2. Commit your changes and push a matching version tag (e.g., `git tag v1.0.13 && git push origin v1.0.13`), or trigger the **Nova VPN Android CI & Release** workflow manually via `workflow_dispatch`.
3. CI reads `release-notes/<tag>.md` (or falls back to commit subjects since the previous tag if missing), attaches Phone + TV APKs and `SHA256SUMS.txt`, and publishes the release.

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
- موتور پیش‌فرض در حالت **خودکار (Auto)**: در صورت وجود `libbox.aar` (`SagerNet/sing-box v1.12.25`) از **`sing-box`** استفاده کرده و در نبود یا بروز خطا، به‌صورت خودکار روی **`hev-socks5-tunnel` (`2.20.0`)** برمی‌گردد.
- قابلیت‌های `sing-box`: **تشخیص دامنه TLS SNI / HTTP Host**، **ارسال DNS از طریق TCP روی پروکسی** (بدون استفاده از DNS ارائه‌دهنده اینترنت)، و **جایگزینی سریع QUIC (`UDP/443`) با TCP**. وجود `libbox.so` حجم APK هر معماری را حدود ۱۵ تا ۲۰ مگابایت افزایش می‌دهد.
- گزینه‌های صریح موتور TUN در تنظیمات: **خودکار (`sing-box + hev`)**، **`sing-box`**، **`hev-socks5-tunnel`** و **`hev-socks5-tunnel (فقط TCP)`**. کاربرانی که قبلاً `hev` را انتخاب کرده باشند روی `hev` باقی می‌مانند.
- **مکث و ادامه سریع (Pause / Resume)**: دکمه توقف/مکث در حالت VPN فقط رابط TUN را می‌بندد و هسته را زنده نگه می‌دارد تا اتصال بعدی با تست سریع پورت SOCKS (~۲ ثانیه) بدون اسکن مجدد برقرار شود؛ به‌همراه **توقف خودکار پس از ۱۰ دقیقه** (قابل تنظیم)، توقف فوری هنگام تغییر شبکه یا مرگ هسته، پیام **«متوقف موقت — برای ادامه لمس کنید»** در اعلان/کاشی/ویجت/خانه و دکمه جداگانه **«قطع کامل»**.
- مسیرهای ترکیبی پشتیبانی‌شده: `SMART_AUTO`، `AETHER`، `AETHER_PSIPHON`، `AETHER_TOR`، `PSIPHON_ONLY`، `TOR_ONLY` با پروتکل‌های `MASQUE` و `WireGuard` و حالت‌های مبهم‌سازی (`AUTO` تا `AGGRESSIVE_DPI`) و تکه‌تکه‌سازی TLS (`--fragment`).

### امکانات اصلی
- **اتصال تک‌لمسی و تله‌متری زنده**: ۵ نوع دکمه اتصال، تایمر، پینگ واقعی HTTPS، سرعت لحظه‌ای، آی‌پی خروجی و دلیل آخرین قطع اتصال.
- **ظاهر Liquid Glass**: نوار پایین شیشه‌ای با کپسول قابل کشیدن (سازگار با راست‌به‌چپ فارسی)، ۵ پس‌زمینه، ۱۳ رنگ تاکیدی، جنس شیشه شفاف/رنگی و حالت کاهش شفافیت.
- **نسخه اندروید تی‌وی**: رابط بهینه برای کنترل D-pad و فایل‌های نصبی مجزا (`NovaVPN-TV-<tag>-{a64,a32,intel,all}.apk`).
- **مسیریابی هوشمند (Smart Auto) و فایل‌های `.dat`**: مسیر سریع کش‌شده برای هر شبکه را حفظ می‌کند (~۱ تا ۷ ثانیه) و هنگام خطا یا افت سرعت، حداکثر **۲ مسیر غیرتور** را به‌صورت موازی با پورت‌های مجزا مسابقه می‌دهد. قوانین مستقیم ایمن به‌طور پیش‌فرض از `*.ir`، رنج‌های محلی، `geoip:ir` و فهرست گلچین سرویس‌های ایرانی غیر‌`.ir` (با حذف خودکار پلتفرم‌های جهانی و دسته `proxy` قبل از سقف ۵۱۲ تایی) استفاده کرده و در زنجیره‌های `Psiphon` و `Tor` به‌صورت خودکار غیرفعال می‌شوند (قابل تغییر در تنظیمات منابع جغرافیایی به‌همراه پیش‌نمایش قابل جستجو و حذف تک‌تک قوانین).
- **عیب‌یابی ۵ گروهه و تستر دامنه**: بررسی وضعیت اتصال، مسیریابی، نشت DNS/IPv6 (با تشخیص صفحه فیلترینگ `10.10.34.x` هنگام قطع بودن VPN)، **تستر تعاملی دامنه** (نمایش قانون منطبق، آی‌پی سیستم در برابر DoH تونل و حذف تک‌لمسی از قوانین مستقیم)، گزینه **اشکال‌زدایی اتصال‌ها** در حریم خصوصی، و تست اختیاری سرعت + بافربلوت کلودفلر با دکمه‌های رفع خطا، بازگشت (Undo) و رفع همه.
- **به‌روزرسانی مستقیم داخل برنامه**: بررسی انتشارهای گیت‌هاب، انتخاب خودکار نسخه گوشی یا تلویزیون بر اساس ABI، بررسی SHA-256 و امضا، و نمایش یادداشت‌های انتشار دوزبانه.
- **ابزارهای سیستمی**: میان‌بر Always-on VPN، محافظت TUN حین اتصال مجدد، درخواست مستقیم استثنای باتری، تونل‌زنی انتخابی برنامه‌ها، کاشی تنظیمات سریع و ویجت صفحه اصلی (گوشی)، و پشتیبانی کامل از زبان فارسی با فونت **وزیرمتن**.

### راهنمای دانلود فایل مناسب
- **گوشی و تبلت**: برای اغلب گوشی‌های جدید `arm64-v8a`، برای گوشی‌های قدیمی ۳۲ بیتی `armeabi-v7a`، برای پردازنده‌های اینتل `x86_64` و در صورت اطمینان نداشتن `universal` را دانلود کنید.
- **اندروید تی‌وی**: برای اغلب باکس‌های جدید `NovaVPN-TV-<tag>-a64.apk`، برای مدل‌های قدیمی `-a32.apk` و برای سازگاری همگانی `-all.apk` مناسب است.
- برای اطمینان از سلامت فایل، هش SHA-256 را با `SHA256SUMS.txt` تطبیق دهید.

### محدودیت‌های شناخته‌شده
- در نبود `libbox.aar` در ساخت‌های محلی، موتور `hev-socks5-tunnel` به‌صورت خودکار فعال است.
- رفتار برخی رام‌های متفرقه اندروید تی‌وی در باز کردن صفحه تنظیمات باتری یا مجوز نصب ممکن است متفاوت باشد.
- تست سرعت کلودفلر تنها با کلیک کاربر اجرا می‌شود (حدود ۴ مگابایت ترافیک مصرف می‌کند).
