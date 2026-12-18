package app.novavpn.core.net

import java.util.Locale

enum class FailureCause {
    NONE,
    UDP_QUIC_BLOCKED,
    TCP_THROTTLED,
    WG_UDP_BLOCKED,
    PSIPHON_BOOTSTRAP_BLOCKED,
    SNI_OR_IDENTITY_BLOCKED,
    DNS_POISONED_FAILURE,
    LINK_FLAP
}

data class ClassifiedFailure(
    val cause: FailureCause,
    val summaryFa: String,
    val nextActionFa: String,
    val skipH3Hours: Int = 0,
    val skipWgHours: Int = 0,
    val skipPsiphonMinutes: Int = 0,
    val rotateSni: Boolean = false,
    val reRegisterIdentity: Boolean = false,
    val useIpLiteralOnly: Boolean = false,
    val isLinkFlap: Boolean = false
)

object FailureClassifier {
    fun classify(logLines: List<String>, profile: NetworkProfile?): ClassifiedFailure {
        val joined = logLines.joinToString("\n").lowercase(Locale.US)

        if (joined.contains("linkdown") || joined.contains("network_lost") || joined.contains("network lost")) {
            return ClassifiedFailure(
                cause = FailureCause.LINK_FLAP,
                summaryFa = "قطع لحظه‌ای لینک شبکه",
                nextActionFa = "تلاش مجدد با همان ترکیب پس از پایداری شبکه",
                isLinkFlap = true
            )
        }

        if (profile?.dnsPoisoned == true && (joined.contains("resolve") || joined.contains("dns") || joined.contains("no such host"))) {
            return ClassifiedFailure(
                cause = FailureCause.DNS_POISONED_FAILURE,
                summaryFa = "مسمومیت DNS و خطای حل نام",
                nextActionFa = "استفاده صرف از دروازه‌های IP-literal بدون اتکا به DNS سیستم",
                useIpLiteralOnly = true
            )
        }

        if (joined.contains("no usable masque gateway found") || profile?.quicReachable == false) {
            return ClassifiedFailure(
                cause = FailureCause.UDP_QUIC_BLOCKED,
                summaryFa = "بسته‌های UDP/QUIC مسدود یا بی‌پاسخ است",
                nextActionFa = "غیرفعال‌سازی H3 برای ۶ ساعت و سوئیچ به H2",
                skipH3Hours = 6
            )
        }

        if (joined.contains("wg no valid data from peer") || joined.contains("wireguard handshake timeout")) {
            return ClassifiedFailure(
                cause = FailureCause.WG_UDP_BLOCKED,
                summaryFa = "ترافیک UDP پروتکل WireGuard مسدود است",
                nextActionFa = "موقوف‌سازی WireGuard برای ۲ ساعت",
                skipWgHours = 2
            )
        }

        if (joined.contains("psiphon: failed to fetch common remote server list") || joined.contains("handoff helper not up")) {
            return ClassifiedFailure(
                cause = FailureCause.PSIPHON_BOOTSTRAP_BLOCKED,
                summaryFa = "مسدودسازی بوت‌استرپ Psiphon",
                nextActionFa = "تلاش مجدد بدون Psiphon یا بدون handshake-via برای ۳۰ دقیقه",
                skipPsiphonMinutes = 30
            )
        }

        if (joined.contains("connect-ip status: 4") || joined.contains("connect-ip status: 5") ||
            joined.contains("tls handshake eof") || joined.contains("tls handshake reset") ||
            joined.contains("tls handshake alert")
        ) {
            return ClassifiedFailure(
                cause = FailureCause.SNI_OR_IDENTITY_BLOCKED,
                summaryFa = "مسدودسازی SNI یا هویت MASQUE",
                nextActionFa = "چرخش SNI بعدی و در صورت نیاز بازسازی هویت MASQUE",
                rotateSni = true,
                reRegisterIdentity = true
            )
        }

        if (joined.contains("no ping response from edge") || joined.contains("h2 keepalive timeout") || joined.contains("broken pipe")) {
            return ClassifiedFailure(
                cause = FailureCause.TCP_THROTTLED,
                summaryFa = "افت یا محدودیت سرعت TCP/H2",
                nextActionFa = "تلاش با پورت دیگر دروازه (۴۵۰۰، ۸۴۴۳، ۴۴۴۳) یا سوئیچ به H3/WireGuard"
            )
        }

        return ClassifiedFailure(
            cause = FailureCause.TCP_THROTTLED,
            summaryFa = "خطای ناشناخته اتصال",
            nextActionFa = "تلاش با ترکیب جایگزین"
        )
    }
}
