# Changelog

All notable user-facing changes to **Nova VPN** are documented in this file.
The format follows [Keep a Changelog](https://keepachangelog.com/en/1.1.0/).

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
#### Added
- **Optional Experimental `sing-box` (`libbox.aar` `v1.12.25`) TUN Engine**: Added opt-in **sing-box (experimental)** selector in Settings (kept **Auto (`hev-socks5-tunnel`)** as the safe default across upgrades) with a typed `PlatformInterface` adapter (`src/libbox/kotlin`), `Libbox.checkConfig` validation, TLS SNI sniffing + QUIC/UDP handling, an `8s` single-shot fatal-error watchdog to `hev-socks5-tunnel`, `ConnectBreakdown` engine timing logs, Diagnostics version/error reporting, and cached/tolerant CI `build-libbox` bundling.
- **AndroidX SplashScreen & Startup Gate**: App holds splash screen on `#060B10` up to 700 ms until DataStore settings finish loading, preventing any flash of onboarding or default theme.
- **Phone / TV Build Identification**: Added Phone/TV variant badge, running ABI, and detected device type in Settings → About, target APK filename + platform + size in update dialogs, and a one-time dismissible hint when running a TV build on a phone.
- **Bilingual Release Notes Pipeline**: Added support for `release-notes/<tag>.md` (`<!-- en -->` / `<!-- fa -->`), full-length (up to 4000 chars) scrollable/selectable notes in update dialogs, and CI commit-subject fallback.
- **Diagnostics v2**: Added parallelized Environment, Core Health, Routing/Geo (live direct Iranian host vs tunneled foreign host test), opt-in cancellable Cloudflare Speed + Bufferbloat test, Tunnel vs DoH DNS + Captive Portal detection, Clock Skew check, "Re-run failed only", and masked Copy/Share Diagnostic Report with last 200 log lines.

### فارسی
#### افزوده‌شده
- **موتور اختیاری و آزمایشی `sing-box` (`libbox.aar` نسخه `v1.12.25`)**: افزودن گزینه انتخابی **sing-box (آزمایشی)** در تنظیمات (با حفظ **خودکار (`hev-socks5-tunnel`)** به‌عنوان پیش‌فرض پایدار حتی پس از ارتقا)، همراه با آداپتور تایپ‌شده `PlatformInterface`، بررسی کانفیگ با `checkConfig`، تشخیص دامنه SNI و مدیریت QUIC/UDP، نگهبان بازگشت خودکار زیر ۸ ثانیه به `hev`، ثبت زمان راه‌اندازی موتور در `ConnectBreakdown`، نمایش نسخه و خطای موتور در عیب‌یابی، و ساخت کش‌شده در CI.
- **رفع پرش صفحه در شروع (SplashScreen)**: نگهداری صفحه اسپلش روی پس‌زمینه `#060B10` تا بارگذاری کامل تنظیمات از DataStore (حداکثر ۷۰۰ میلی‌ثانیه) برای جلوگیری از نمایش لحظه‌ای صفحه خوش‌آمدگویی یا تم پیش‌فرض.
- **تشخیص نسخه گوشی و تلویزیون**: نمایش نوع ساخت (گوشی/تلویزیون)، معماری فعال (ABI) و نوع دستگاه در بخش درباره، نمایش نام فایل APK مقصد + پلتفرم + حجم در پنجره به‌روزرسانی، و پیام راهنمای قابل بستن هنگام اجرای نسخه تلویزیون روی گوشی.
- **سیستم یادداشت انتشار دوزبانه**: پشتیبانی از `release-notes/<tag>.md` با نشانگرهای انگلیسی/فارسی، نمایش اسکرول‌پذیر و قابل انتخاب تا ۴۰۰۰ کاراکتر در پنجره آپدیت و پشتیبان خودکار در CI.
- **عیب‌یابی پیشرفته (نسخه ۲)**: اجرای موازی بررسی‌های محیط، سلامت هسته، مسیریابی/Geo (تست زنده سایت ایرانی مستقیم در برابر سایت خارجی از تونل)، تست اختیاری و قابل لغو سرعت + بافربلوت کلودفلر، مقایسه DNS و تشخیص Captive Portal، بررسی اختلاف ساعت دستگاه، اجرای مجدد موارد ناموفق، و کپی/اشتراک‌گذاری گزارش سانسورشده همراه با ۲۰۰ خط آخر لاگ.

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
