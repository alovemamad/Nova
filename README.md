<div dir="rtl" align="right">

# Nova VPN (Nova❤️‍🔥)

**کلاینت مدرن و متن‌باز VPN و پروکسی محلی برای گوشی و اندروید تی‌وی**

[![License: AGPL v3+](https://img.shields.io/badge/License-AGPL%20v3%2B-blue.svg)](LICENSE)
[![Android API 26+](https://img.shields.io/badge/Android-8.0%2B%20(API%2026)-brightgreen.svg)](CHANGELOG.md)
[![Releases](https://img.shields.io/github/v/release/alovemamad/Nova)](https://github.com/alovemamad/Nova/releases)

</div>

---

## فهرست مطالب

1. [معرفی](#۱-معرفی)
2. [ویژگی‌ها و معماری](#۲-ویژگیها-و-معماری)
3. [دانلود و نصب](#۳-دانلود-و-نصب)
4. [ساخت و تست محلی](#۴-ساخت-و-تست-محلی)
5. [منابع، مراجع و مجوزها](#۵-منابع-مراجع-و-مجوزها)
6. [پیوست‌ها](#۶-پیوستها)

---

## ۱. معرفی

**Nova VPN (Nova❤️‍🔥)** یک کلاینت VPN و پروکسی محلی (`SOCKS5` و `HTTP`) برای **گوشی، تبلت و اندروید تی‌وی (Android 8.0+ / API 26)** است که با **Kotlin**، **Jetpack Compose**، **Material 3** و رابط کاربری شیشه‌ای **Liquid Glass** ساخته شده است.

---

## ۲. ویژگی‌ها و معماری

```text
Device Apps ──▶ Android VpnService TUN (tun0)
                      │
                      ▼
        TUN Engine (hev-socks5-tunnel 2.20.0 یا sing-box libbox)
                      │
                      ▼
        Local SOCKS5 / HTTP Proxy (127.0.0.1:<random-port>)
                      │
                      ▼
      Core Chain (Aether · Psiphon · Tor + Lyrebird) ──▶ Internet
```

- **موتورهای TUN**: به‌صورت پیش‌فرض در حالت `Auto` در صورت وجود `libbox.aar` از `sing-box` و در غیر این صورت یا هنگام خطا از `hev-socks5-tunnel` (`2.20.0`) استفاده می‌کند. امکان انتخاب `hev` (با و بدون UDP) و `sing-box` در تنظیمات وجود دارد.
- **مسیرهای اتصال**: `SMART_AUTO`، `AETHER`، `AETHER_PSIPHON`، `AETHER_TOR`، `PSIPHON_ONLY`، `TOR_ONLY` و پروفایل‌های `MASQUE` / `WireGuard` / `WARP-in-MASQUE` از هسته **Aether 2.5.0** با پیش‌فرض SNI روی `chatgpt.com`، **تشخیص و جایگزینی خودکار SNI مسدودشده** در بخش عیب‌یابی، و **انتخاب کشور خروجی روی H3 (`--handshake-via`) و gool (`--nat64`)** همراه با تنظیم پیشرفتهٔ `--opener`.
- **بخش مستقل Firefox VPN**: اتصال از طریق حساب شخصی موزیلا (`libfxcore.so`) با قابلیت انتخاب و پینگ سرورها (ذخیرهٔ پینگ در نشست جاری با زمان آخرین تست)، پشتیبانی از چند حساب با چرخش خودکار، همگام‌سازی مصرف روزانه (`/api/usage`)، پشتیبان‌گیری رمزنگاری‌شدهٔ محلی و امکان عبور از Aether (غیررسمی و بدون وابستگی به موزیلا).
- **ترمیم خودکار و مسیریابی جغرافیایی**: پایش مداوم اتصال (Auto-Heal)، تست سرعت دوطرفه، فروشگاه افزونه‌ها برای قوانین ایران (`sing-box` بدون محدودیت و `Aether` با هشدار ۹۶ کیلوبایت)، اشتراک پروکسی در LAN و پشتیبانی کامل از RTL فارسی و انگلیسی.

---

## ۳. دانلود و نصب

نسخه‌های آماده برای **Android 8.0 (API 26)+** در صفحهٔ [Releases](https://github.com/alovemamad/Nova/releases) منتشر می‌شوند:

| نوع دستگاه | معماری (ABI) | الگوی نام فایل |
| --- | --- | --- |
| **گوشی و تبلت** | `arm64-v8a` / `armeabi-v7a` / `x86_64` / `universal` | `NovaVPN-<tag>-<abi>.apk` |
| **اندروید تی‌وی** | `arm64-v8a` / `armeabi-v7a` / `x86_64` / Universal | `NovaVPN-TV-<tag>-<a64\|a32\|intel\|all>.apk` |

بررسی سلامت فایل پس از دانلود:

```bash
sha256sum -c SHA256SUMS.txt --ignore-missing
```

---

## ۴. ساخت و تست محلی

```bash
# اجرای تست‌های واحد (گوشی و تی‌وی)
./gradlew :app:testDebugUnitTest
./gradlew :app:testDebugUnitTest -PtvBuild=true

# ساخت نسخه Debug یا Release (Split APKs)
./gradlew :app:assembleDebug
./gradlew :app:assembleRelease -PsplitApks=true

# ساخت اختیاری libbox.aar (نیازمند Go و NDK)
./scripts/build-libbox.sh

# دریافت فایل‌های واقعی مجوز (LICENSE و THIRD_PARTY_LICENSES)
./scripts/fetch-licenses.sh
```

> **توضیح نسخهٔ `sing-box`:** در [`.github/workflows/android-ci.yml`](.github/workflows/android-ci.yml) نسخهٔ `v1.12.25` و در اسکریپت محلی [`scripts/build-libbox.sh`](scripts/build-libbox.sh) نسخهٔ `v1.14.0` تنظیم شده است. در صورت نبود `app/libs/libbox.aar` در ساخت محلی، پروژه به‌طور خودکار با نسخهٔ stub کامپایل شده و از `hev-socks5-tunnel` استفاده می‌کند.

---

## ۵. منابع، مراجع و مجوزها

### منابع و مراجع

| جزء / پروژه | مخزن | کاربرد در Nova VPN | مجوز |
| --- | --- | --- | --- |
| **Aether (`libaether.so`, `libpsiphon.so`, `liblyrebird.so`)** | [CluvexStudio/Aether](https://github.com/CluvexStudio/Aether) | هسته MASQUE / WireGuard / Psiphon / Tor (`88393a6`) | AGPL-3.0 |
| **arman-vpn-client (`libfxcore.so`)** | [armanlife/arman-vpn-client](https://github.com/armanlife/arman-vpn-client) | هستهٔ کلاینت Firefox VPN (`984fcea`) | GPL-3.0 |
| **8VPN** | [clubapp8/8vpn](https://github.com/clubapp8/8vpn) | الگوی رابط کاربری و مدیریت حساب Firefox VPN | AGPL-3.0 |
| **sing-box (`libbox.aar`)** | [SagerNet/sing-box](https://github.com/SagerNet/sing-box) | موتور TUN اختیاری با SNI/HTTP Sniffing (`v1.12.25` CI / `v1.14.0` اسکریپت) | GPL-3.0-or-later |
| **hev-socks5-tunnel (`2.20.0`)** | [heiher/hev-socks5-tunnel](https://github.com/heiher/hev-socks5-tunnel) | موتور TUN پیش‌فرض و سبک | MIT |
| **AndroidLiquidGlass (`backdrop 1.0.6`)** | [Kyant0/AndroidLiquidGlass](https://github.com/Kyant0/AndroidLiquidGlass) | افکت شیشه‌ای Liquid Glass و تب‌بار | Apache-2.0 |
| **قوانین مسیریابی ایران** | [Chocolate4U](https://github.com/Chocolate4U/Iran-sing-box-rules) · [bootmortis](https://github.com/bootmortis/sing-geosite) | لیست دامنه‌ها و آی‌پی‌های مستقیم ایران در فروشگاه افزونه‌ها | متن‌باز |

> **سلب مسئولیت:** Nova VPN یک کلاینت مستقل و غیررسمی است و هیچ وابستگی یا تأییدی از سوی **Mozilla** ندارد. Firefox و Mozilla علائم تجاری بنیاد موزیلا هستند.

### سایر مراجع

| کتابخانه / ابزار | کاربرد |
| --- | --- |
| **Jetpack Compose & Material 3** | رابط کاربری مدرن گوشی و اندروید تی‌وی |
| **Kotlin Coroutines & Serialization** | همزمانی، مدیریت جریان داده و مسیریابی امن |
| **Robolectric & JUnit** | تست‌های واحد محلی بدون نیاز به شبیه‌ساز |

متن کامل مجوز پروژه (**AGPL-3.0-or-later**) و اعلان‌های حقوقی در [`NOTICE.md`](NOTICE.md) موجود است؛ برای دریافت متن کامل تمام مجوزها [`scripts/fetch-licenses.sh`](scripts/fetch-licenses.sh) را اجرا کنید.

---

## ۶. پیوست‌ها

- [`NOTICE.md`](NOTICE.md) — اعلان‌های حقوقی، کامیت‌های دقیق CI و مجوز اجزای شخص ثالث
- [`CHANGELOG.md`](CHANGELOG.md) — تاریخچهٔ تغییرات نسخه‌ها
- [`docs/SINGBOX.md`](docs/SINGBOX.md) — جزئیات فنی ادغام `sing-box`
- [`scripts/fetch-licenses.sh`](scripts/fetch-licenses.sh) — اسکریپت دریافت فایل‌های مجوز بالادستی
