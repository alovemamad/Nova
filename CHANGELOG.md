# Changelog

All notable user-facing changes to **Nova VPN** are documented in this file.
The format follows [Keep a Changelog](https://keepachangelog.com/en/1.1.0/).

---

## [Unreleased]

### English
#### Added & Changed
- **Robust Dead Tunnel Recovery & Fast Probing**: Added local network security config for cleartext loopback (`127.0.0.1`), high-capacity filtered `LogRepository` (3000 entries + 400 pinned critical ring buffer), precise `TunnelHealthSampler` via Clash API connections/traffic, 6s fast probes with warmup periods, and staged core restarts (`keepTunOpen = true` soft restart followed by full fresh scan if unrecovered) protected by an anti-loop rate limiter.
- **Upgraded Aether Core to Official `v2.5.0` (`CluvexStudio/Aether`)**: Switched SNI list passing to `--masque-sni` with comma-separated lists and auto-migration from legacy `--masque-sni-list`, mapped legacy `"base"` SNI to `www.cloudflare.com`, upgraded CI to Go 1.26 and Android NDK PIE builds for `lyrebird` and `psiphon-tunnel-core` (with Linux fallback), and updated version references across docs and UI.
- **Exit Country on H3 (`--handshake-via`) & `gool` (`--nat64`) + `--opener`**: Added HTTP/3 exit country selection (via Psiphon helper or custom `socks5://`/`http://` handshake proxy + `--native-lib-dir`), `WARP-in-MASQUE` (`gool`) NAT64 exit country selector (`NL`, `GB`, `FI`, `US`, `off`), and advanced `--opener` control (`auto`, `stun`, `quic-v2`, `off`) with full H2 fallback compatibility and exit-location mismatch recovery.

### فارسی
#### افزوده‌شده و تغییرات
- **بازیابی هوشمند و پلکانی تونل‌های مرده و بهینه‌سازی لاگ**: افزودن تنظیمات امنیت شبکه برای لوکال‌هاست، افزایش ظرفیت لاگ به ۳۰۰۰ رکورد با بافر سنجاق‌شده‌ی ۴۰۰تایی برای رویدادهای بحرانی و فیلتر اسپم لاگ‌های libbox، نمابرداری واقعی سلامت تونل از Clash API، تست‌های سریع ۶ ثانیه‌ای با دورهٔ گرم‌شدن، و بازیابی پلکانی تونل مرده (راهپیمایی نرم هسته با حفظ TUN و در صورت نیاز راه‌اندازی کامل با fresh scan) مجهز به محدودکنندهٔ ضدحلقه.
- **ارتقای هستهٔ Aether به نسخهٔ رسمی `2.5.0` (`CluvexStudio/Aether`)**: ارسال فهرست SNI از طریق `--masque-sni` و مهاجرت خودکار از `--masque-sni-list` حذف‌شده، نگاشت `"base"` به `www.cloudflare.com`، ساخت PIE با Go 1.26 و NDK برای `psiphon-tunnel-core` و `lyrebird` در CI (همراه با مسیر fallback لینوکس) و به‌روزرسانی ارجاع‌های نسخه.
- **انتخاب کشور خروجی روی H3 (`--handshake-via`) و gool (`--nat64`) با Aether 2.5.0 + `--opener`**: افزودن انتخاب کشور خروجی برای HTTP/3 (با کمک Psiphon یا URL پروکسی و `--native-lib-dir`)، اولویت‌دهی به H3 پیش از H2 هنگام درخواست کشور خروجی، کاتالوگ پویای کشورهای پشتیبانی‌شدهٔ Psiphon و هشدار برای کدهای ناشناخته مانند RU، تفکیک اعلان «کشور اعمال نشد» از خطای مغایرت، و ایزوله‌سازی learned combo برای جلوگیری از یادگیری مجدد H2.
- **پایداری اتصال و بازیابی شبکه بدون انتظار**: بازنویسی ردگیر شبکه روی `NetworkCallback` با لغو فوری probeهای قدیمی هنگام جابه‌جایی Wi-Fi/موبایل، کوتاه‌شدن آستانهٔ auto-heal (۶ ثانیه)، رفع race condition در شروع تونل و همگام‌سازی بسته‌شدن هسته و رابط گرافیکی.
- **بهبودهای عمیق Firefox VPN (غیررسمی / وابسته به Mozilla نیست)**: اضافه شدن پروکسی محلی با سرویس foreground، بازیابی پیشگیرانه و نرمِ `FirefoxStuckDetector` بدون قطعِ اشتباهی تونل، نمایش کد خطای دقیق در وضعیت اتصال، نگهداشتن لاگ‌های قطع/بازسازی در logcat و ارتقای پایداری `fxcore/main.go`.
- **رفع باگ جنس شیشه و خوانایی در پس‌زمینهٔ روشن**: اصلاح ترتیب کادرها در `GlassSegmented` با کشیدنِ کپسول انتخاب روی لایهٔ جداگانه زیر برچسب‌ها، تنظیم خودکار کنتراست متن/آیکن برای حالت Clear/Tinted روی پس‌زمینهٔ روشن و تیره، و حفظ تنظیمات هنگام تغییر حالت.
- **انتخاب تصویر پس‌زمینه از گالری و تم تطبیقی**: حذف عکس‌های سنگین پیش‌فرض از assets و جایگزینی با انتخاب تصویر خصوصی از Photo Picker، فشرده‌سازی امن به WebP، ساخت خودکار گرادیان و رنگ‌های تاکیدی بر اساس روشنایی و رنگ تصویر.
- **ساده‌سازی تنظیمات و بهبود ورود**: حذف بخش راهنمای اولیه (`TourOverlay`) و ردیف نوع دستگاه، و دسترسی سریع به شخصی‌سازی پس‌زمینه و تم در صفحهٔ تنظیمات.
- **سخت‌سازی منابع جغرافیایی (`.dat`) و افزونه‌های `.srs`**: پشتیبان‌گیری و بازیابی خودکار `index.json.bak`، پاک‌سازی فایل‌های ناقص/یتیم هنگام شروع، جایگزینی اتمیک فایل با `NonCancellable`، اعتبارسنجی هدر باینری در دانلودهای تکه‌تکه و جلوگیری از ذخیرهٔ صفحات خطای HTML.
- **کاتالوگ آفلاین/کش ۶ ساعته برای افزونه‌ها**: پشتیبانی از mirrorهای jsDelivr و fallback بی‌صدا به کاتالوگ داخلی در نبود دسترسی به گیت‌هاب، به‌همراه نمایش پیشرفت لحظه‌ای و محافظت در برابر دابل‌کلیک در UI.
- **پاک‌سازی و کاهش حجم برنامه**: حذف فایل‌های بدون ارجاع (`disconnect_clip.mp4`، طرح‌واره و آیکن‌های قدیمی ویجت)، تبدیل پیش‌نمایش ویجت‌ها به WebP، و محدودسازی منابع به زبان‌های فارسی و انگلیسی.

---

## [v2.0.0]

### English
#### Added & Changed
- **Aether `v2.4.8` Core**: Upgraded Aether core built from the `clubapp8/Aether` fork with automatic MASQUE SNI selection (`auto`, `base`, custom hostname, and `--masque-sni-list`) and live core version reporting in Settings → About and connection logs.
- **Firefox Account (Firefox VPN)**: Added `libfxcore.so`, `FIREFOX` and `AETHER_FIREFOX` routes, multi-account management with usage rotation & low-data alerts, in-app WebView sign-in fallback, location picker & ping test, encrypted backups, and DoH DNS in `sing-box`.
- **8VPN-Aligned Connection Flow & Persian Updater**: Stabilized port conflict handling on automatic restarts and updated the in-app updater dialog and release notes fallback to natural Persian.

### فارسی
#### افزوده‌شده و تغییرات
- **ارتقای هسته Aether به نسخه 2.4.8**: ساخته‌شده از فورک `clubapp8/Aether` همراه با انتخاب خودکار MASQUE SNI (`auto`، `base`، دامنه دلخواه و `--masque-sni-list`) و نمایش نسخه زنده هسته در تنظیمات ← درباره برنامه.
- **بخش جدید Firefox Account (Firefox VPN)**: افزودن هسته `libfxcore.so`، مسیرهای `FIREFOX` و `AETHER_FIREFOX`، مدیریت چند اکانت و چرخش خودکار با هشدار حجم، ورود با مرورگر داخلی، انتخاب لوکیشن و تست پینگ، بکاپ رمزنگاری‌شده و پشتیبانی DoH در `sing-box`.
- **هماهنگی روند اتصال و فارسی‌سازی کامل به‌روزرسانی**: رفع خطای تداخل پورت در راه‌اندازی مجدد خودکار و فارسی‌سازی پنجره به‌روزرسانی و توضیحات نسخه.

---

## [v1.0.17] - 2026-11-30

### English
#### Fixed
- Restore 1.0.14 connection performance: IPv6 capture only when enabled, sequential Smart Auto fallback, no tunnel teardown on slow first probe, Iran direct rules restored.

### فارسی
#### رفع‌شده
- **بازگردانی سرعت اتصال و پایداری نسخه ۱.۰.۱۴**: ثبت مسیر IPv6 در TUN فقط در صورت فعال‌بودن در پروفایل، بازگشت به روش ترتیبی Smart Auto (بدون اجرای هم‌زمان دو هسته)، عدم قطع تونل سالم به‌خاطر تاخیر تست اولیه، و فعال‌شدن پیش‌فرض قوانین مستقیم ایران (`iran.dat` و مسیرهای زنجیره‌ای).

---

## [Unreleased]

### English
#### Fixed & Changed
- **Fixed `sing-box` (`libbox.aar`) Runtime Detection & Compilation**: Wired `app/src/libbox/kotlin` to the `kotlin` source set in `app/build.gradle.kts` (fixing AGP 9 built-in Kotlin skipping `TypedLibboxBridge.kt`), kept `LibboxBridge` implementations in `proguard-rules.pro`, recorded exact `lastAvailabilityError` reasons (Settings, Diagnostics, startup logs), non-sticky negative caching, duplicated `tunFd` via `ParcelFileDescriptor.fromFd`, and added a CI DEX + `libbox.so` verification guard.
- **8VPN-Aligned `sing-box` & `hev` TUN Configs**: Switched TUN subnet to `198.18.0.1/32` (`198.18.0.2` virtual DNS / `fc00::1/128` IPv6), single TCP DNS over `detour: "proxy"` (no ISP `local` resolver), ordered rules (`sniff` → `hijack-dns` → `udp/443` QUIC reject → TCP-only UDP reject → IPv6 policy → block/direct), `Auto` (`sing-box` + `hev` fallback when bundled) with one-time Settings migration notice, explicit `hev-tcp` option, and `SetupOptions.logMaxLines = 300`.
- **Pause / Resume with Live Core & Safeguards**: Stopping in VPN mode closes only the TUN while keeping the core alive; resuming probes SOCKS (~2 s) and restores TUN instantly without re-scanning, with auto-stop timeout (`10 min` default setting), immediate teardown on network change or core death, `"Paused - tap to resume"` across notification/tile/widget/Home, and a separate **Disconnect completely** action.
- **AndroidX SplashScreen & Diagnostics v2**: Held splash screen up to 700 ms on `#060B10`, added Phone/TV build identification, bilingual `release-notes/<tag>.md` pipeline, and 5-group Diagnostics + Domain Tester + Cloudflare Speed/Bufferbloat test.

### فارسی
#### رفع‌شده و تغییرات
- **رفع مشکل شناسایی `sing-box` در زمان اجرا**: ثبت `app/src/libbox/kotlin` در source set کاتلین (رفع کامپایل نشدن `TypedLibboxBridge.kt` در AGP 9)، افزودن قوانین R8 برای `LibboxBridge`، ثبت دلیل دقیق عدم دسترسی در تنظیمات/عیب‌یابی/لاگ شروع، حذف کش دائمی نتیجه منفی، dup امن `tunFd` و افزودن بررسی خودکار DEX و `libbox.so` در CI.
- **هماهنگ‌سازی پیکربندی `sing-box` و `hev` با 8VPN**: تغییر رنج TUN به `198.18.0.1/32` (`198.18.0.2` DNS مجازی / `fc00::1/128`)، سرور تکی DNS از نوع `tcp` با `detour: "proxy"` بدون وابستگی به DNS محلی، اولویت `Auto` به `sing-box + hev` همراه با اعلان یک‌باره در تنظیمات (با حفظ انتخاب کاربران `hev`) و افزودن گزینه `hev-tcp`.
- **مکث/ادامه با زنده نگه‌داشتن هسته و محافظ‌ها**: توقف در حالت VPN فقط TUN را می‌بندد و شروع مجدد پس از تست سریع SOCKS (~۲ ثانیه) بدون اسکن مجدد انجام می‌شود؛ به‌همراه تایمر توقف خودکار (پیش‌فرض ۱۰ دقیقه)، توقف فوری هنگام تغییر شبکه یا مرگ هسته، نمایش **«متوقف موقت — برای ادامه لمس کنید»** در اعلان/کاشی/ویجت/خانه و دکمه **«قطع کامل»**.
- **بهبودهای عیب‌یابی و اسپلش**: نگهداری اسپلش تا ۷۰۰ میلی‌ثانیه روی `#060B10`، تشخیص نسخه گوشی/تلویزیون، یادداشت‌های انتشار دوزبانه و عیب‌یابی ۵ گروهه + تست سرعت کلودفلر.

---

## [v1.0.12] - 2026-11-28

### English
#### Added
- **Android TV Edition (`-PtvBuild=true`)**: D-pad navigation focus rings, Navigation Rail layout, TV manifest/leanback launcher support, and dedicated `NovaVPN-TV-<tag>-{a64,a32,intel,all}.apk` release assets.
- **Direct APK Self-Updater**: In-app GitHub Releases checker with SHA-256 verification, APK package/signature validation, Android unknown-sources permission flow, and 3-day snoozable prompt.
- **Geo-Resource Manager (`.dat`)**: Import local `.dat`, download from URL, or scan QR; one-tap `iran.dat` preset suggestion; suffix-first 512-rule compiler cap and unresolved rule warnings.
- **Battery Optimization Shortcut**: Direct Settings row and onboarding shortcut reporting exemption status on resume.

#### Changed
- **Liquid Glass Engine (`io.github.kyant0:backdrop:1.0.6`)**: Migrated glass chrome rendering to Kyant `backdrop`, clipped blur/lens layers, added draggable pill bottom bar in LTR and RTL, 5 wallpapers, 13 accent tints, Clear/Tinted materials, and Reduce Transparency mode.
- **TUN & Reconnect Defaults**: Defaulted Aether validation window to 8 seconds (`DEFAULT_VALIDATE_SECS = 8`, migrating legacy `5` on upgrade); removed App Lock / `FLAG_SECURE` / `excludeFromRecents` to align with clean Android task behavior; `hev-socks5-tunnel` (`2.20.0`) set as the active TUN engine in standard builds while showing `sing-box` disabled unless `libbox.aar` is bundled.

#### Fixed
- Fixed unclipped backdrop/RenderEffect rectangle artifacts on Stats, Settings, Profiles, and dialogs.
- Fixed Compose `FlowRow` overload crash across Settings chip grids.

### فارسی
#### افزوده‌شده
- **نسخه اندروید تی‌وی (`-PtvBuild=true`)**: پشتیبانی کامل از کنترل D-pad و ریل ناوبری، مانیفست Leanback و فایل‌های خروجی مجزا با نام `NovaVPN-TV-<tag>-{a64,a32,intel,all}.apk`.
- **به‌روزرسانی مستقیم داخل برنامه**: بررسی انتشارهای گیت‌هاب، تطبیق خودکار ABI و گوشی/تلویزیون، بررسی SHA-256 و امضای APK، و یادآور ۳ روزه.
- **مدیریت فایل‌های جغرافیایی (`.dat`)**: افزودن فایل از حافظه، لینک URL یا QR، پیشنهاد خودکار قوانین `iran.dat` و محدودیت هوشمند ۵۱۲ قانون با اولویت پسوند دامنه.
- **میان‌بر بهینه‌سازی باتری**: ردیف اختصاصی در تنظیمات و صفحه اول با بررسی زنده وضعیت معافیت.

#### تغییریافته
- **موتور Liquid Glass (`backdrop 1.0.6`)**: بازنویسی افکت شیشه‌ای با کتابخانه Kyant، نوار پایین با کپسول قابل کشیدن (RTL و LTR)، ۵ پس‌زمینه، ۱۳ رنگ تاکیدی و حالت کاهش شفافیت.
- **تنظیمات پیش‌فرض تونل**: افزایش زمان اعتبارسنجی پیش‌فرض Aether به ۸ ثانیه و انتخاب `hev-socks5-tunnel` به‌عنوان موتور فعال پیش‌فرض در نسخه‌های استاندارد (گزینه `sing-box` در نبود `libbox.aar` غیرفعال نمایش داده می‌شود).

#### رفع‌شده
- رفع مستطیل‌های برش‌نخورده روی کارت‌ها و تب‌های آمار و تنظیمات.
- رفع کرش `FlowRow` در صفحه تنظیمات.

---

## [v1.0.11] - 2026-11-26

### English
#### Changed
- Updated Liquid Glass UI kit and bottom tab chrome refinements across Home, Profiles, Stats, and Settings.
- Improved split-APK CI workflow (`NovaVPN-<tag>-<abi>.apk`) with deterministic ABI matching.

#### Fixed
- Fixed RTL layout mirroring and typography alignment for Persian (`Vazirmatn`) and numeric formatting modes.

### فارسی
#### تغییریافته
- بهبود اجزای رابط شیشه‌ای و نوار ناوبری پایین در صفحات خانه، پروفایل‌ها، آمار و تنظیمات.
- بهبود تولید خروجی‌های تفکیک‌شده بر اساس معماری پردازنده در CI.

#### رفع‌شده
- رفع مشکلات راست‌به‌چپ (RTL) و هم‌ترازی فونت وزیرمتن و حالت‌های نمایش ارقام.

---

## [v1.0.10] - 2026-11-25

### English
#### Added
- Independent Aether profile preset (connects directly without requiring a Psiphon country selection).
- Per-session randomized local SOCKS5/HTTP proxy authentication and LAN sharing toggle with reachable interface discovery.

#### Changed
- Hardened reconnect state machine (`ReconnectStateMachine`) with exponential backoff, offline pause, and network-handoff debouncing.

#### Fixed
- Fixed local DNS poisoning issues during diagnostics probes by preserving hostnames over SOCKS5 (`Socks5RemoteDns`).

### فارسی
#### افزوده‌شده
- پروفایل مستقل Aether بدون نیاز به انتخاب کشور سایفون.
- احراز هویت تصادفی برای هر نشست پروکسی محلی و اشتراک‌گذاری امن در شبکه محلی (LAN).

#### تغییریافته
- بهینه‌سازی ماشین وضعیت اتصال مجدد خودکار هنگام قطعی موقت یا جابه‌جایی بین وای‌فای و اینترنت همراه.

#### رفع‌شده
- رفع مشکل مسمومیت DNS محلی در تست‌های عیب‌یابی با ارسال نام دامنه روی SOCKS5.

---

## [v1.0.9] - 2026-11-24

### English
#### Added
- Multi-route core engine support (`SMART_AUTO`, `AETHER`, `AETHER_PSIPHON`, `AETHER_TOR`, `PSIPHON_ONLY`, `TOR_ONLY`) backed by Aether, Psiphon, and Tor + Lyrebird binaries.
- Built-in Network Diagnostics (`Exit IP`, `DoH DNS Leak`, `IPv6 Leak`, 3-endpoint TCP latency, `MTU Probe`, and `Fix Connection`).
- Quick Settings Tile, Home Screen AppWidget, Boot Receiver auto-start, Split Tunneling, and JSON Backup & Restore.

### فارسی
#### افزوده‌شده
- پشتیبانی از مسیرهای ترکیبی (`SMART_AUTO`, `AETHER`, `AETHER_PSIPHON`, `AETHER_TOR`, `PSIPHON_ONLY`, `TOR_ONLY`) با هسته‌های Aether، Psiphon و Tor/Lyrebird.
- عیب‌یابی داخلی شامل بررسی آی‌پی خروجی، نشت DNS/IPv6، تاخیر ۳ سرور و تست MTU.
- کاشی تنظیمات سریع، ویجت صفحه اصلی، اجرای خودکار پس از راه‌اندازی، تونل‌زنی انتخابی و پشتیبان‌گیری JSON.
