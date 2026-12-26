package app.novavpn.core.net

import app.novavpn.domain.model.AetherProtocol
import app.novavpn.domain.model.DnsMode
import app.novavpn.domain.model.VpnProfile

enum class DiagnosticSeverity {
    INFO,
    WARNING,
    FAIL
}

data class ProfileChange(
    val modify: (VpnProfile) -> VpnProfile,
    val summaryFa: String,
    val markH3Blocked6h: Boolean = false
)

data class Finding(
    val id: String,
    val severity: DiagnosticSeverity,
    val titleFa: String,
    val causeFa: String,
    val actionFa: String,
    val fix: ProfileChange?,
    val fixed: Boolean = false
)

/**
 * Evidence-based diagnostic planner that generates actionable findings and safe profile fixes
 * derived from NetworkProfile measurements, MTU probes, and recent connection history.
 */
object DiagnosisPlanner {
    fun plan(
        profile: NetworkProfile,
        currentProfile: VpnProfile,
        probedMtu: Int?,
        recentConnects: List<String>,
        h3AlreadyBlocked: Boolean = false
    ): List<Finding> {
        val findings = mutableListOf<Finding>()

        // 1. QUIC / H3 unreachable in direct probe (R1/R7/R8: never create persistent 6h mark from direct probe)
        if (!profile.quicReachable) {
            val needsH3BlockFix = !currentProfile.masqueOverH2 || !h3AlreadyBlocked
            findings.add(
                Finding(
                    id = "h3_blocked",
                    severity = DiagnosticSeverity.WARNING,
                    titleFa = "H3 در تست مستقیم پاسخ نداد (نامشخص/نوسانی)",
                    causeFa = "دروازه‌های کلودفلر به بسته‌های QUIC روی UDP/443 پاسخ ندادند (امتیاز UDP=${profile.udpScore}/4)؛ این فقط یک فرضیه موقت است و نیاز به تأیید با تونل واقعی دارد.",
                    actionFa = "آزمایش موقت H2 (حداکثر ۱۰ دقیقه override، بدون مارک ۶ ساعته).",
                    fix = if (needsH3BlockFix) {
                        ProfileChange(
                            modify = { p -> if (p.masqueOverH2) p else p.copy(masqueOverH2 = true) },
                            summaryFa = "override موقت H2 برای تست با تونل واقعی (بدون مارک دائمی H3)",
                            markH3Blocked6h = false
                        )
                    } else null
                )
            )
        }

        // 2. DNS Poisoning + DoH probe gating
        if (profile.dnsPoisoned) {
            if (profile.dohReachable) {
                val dohFix = if (currentProfile.dnsMode != DnsMode.DOH) {
                    ProfileChange(
                        modify = { p ->
                            p.copy(
                                dnsMode = DnsMode.DOH,
                                customDnsPrimary = "https://cloudflare-dns.com/dns-query",
                                customDnsSecondary = "1.1.1.1"
                            )
                        },
                        summaryFa = "DNS: ${currentProfile.dnsMode.name} -> DoH (1.1.1.1)"
                    )
                } else null
                findings.add(
                    Finding(
                        id = "dns_poisoned",
                        severity = DiagnosticSeverity.WARNING,
                        titleFa = "DNS سیستم آلوده است (DoH قابل دسترس)",
                        causeFa = "DNS سیستم پاسخ جعلی برمی‌گرداند اما DoH روی 1.1.1.1 پاسخ داد.",
                        actionFa = "عدم اتکا به DNS سیستم؛ استفاده از DoH یا مسیر DNS درون تونل.",
                        fix = dohFix
                    )
                )
            } else {
                val needsLiteralFix = currentProfile.dnsMode == DnsMode.DOH ||
                    !isIpLiteral(currentProfile.customDnsPrimary)
                val dnsFix = if (needsLiteralFix) {
                    ProfileChange(
                        modify = { p ->
                            p.copy(
                                dnsMode = DnsMode.PLAIN,
                                customDnsPrimary = "1.1.1.1",
                                customDnsSecondary = "8.8.8.8"
                            )
                        },
                        summaryFa = "DNS: ${currentProfile.dnsMode.name} -> IP-literal 1.1.1.1 (بدون DoH مسدود)"
                    )
                } else null
                findings.add(
                    Finding(
                        id = "dns_poisoned",
                        severity = DiagnosticSeverity.WARNING,
                        titleFa = "DNS سیستم آلوده و DoH مسدود است",
                        causeFa = "DNS سیستم جعلی است (در شبکه‌های ایران رایج است) و دسترسی مستقیم DoH پاسخ نداد.",
                        actionFa = "پیشنهاد: از DNS درون تونل یا IP-literal استفاده کنید.",
                        fix = dnsFix
                    )
                )
            }
        } else if (!profile.dohReachable && currentProfile.dnsMode == DnsMode.DOH) {
            findings.add(
                Finding(
                    id = "doh_blocked",
                    severity = DiagnosticSeverity.WARNING,
                    titleFa = "پروتکل DoH روی شبکه مسدود است",
                    causeFa = "درخواست آزمایشی DoH به 1.1.1.1 با موفقیت برنگشت.",
                    actionFa = "تغییر تنظیم DNS به IP-literal درون تونل (1.1.1.1).",
                    fix = ProfileChange(
                        modify = { p ->
                            p.copy(
                                dnsMode = DnsMode.PLAIN,
                                customDnsPrimary = "1.1.1.1",
                                customDnsSecondary = "8.8.8.8"
                            )
                        },
                        summaryFa = "DNS: DoH -> IP-literal 1.1.1.1"
                    )
                )
            )
        }

        // 3. TCP Jitter / Throttle detection
        val jitterRaw = profile.tcpJitterStats.orEmpty()
        if (jitterRaw.contains("THROTTLE", ignoreCase = true) || isSevereJitter(jitterRaw)) {
            val needsJitterFix = currentProfile.aetherProtocol == AetherProtocol.WIREGUARD ||
                currentProfile.pingIntervalSec > 5 ||
                currentProfile.pingFailureLimit > 2 ||
                !currentProfile.masqueOverH2
            findings.add(
                Finding(
                    id = "tcp_throttle",
                    severity = DiagnosticSeverity.WARNING,
                    titleFa = "خط ناپایدار / Throttle",
                    causeFa = "در ۵ هندشیک متوالی TLS نوسان شدید یا خطا دیده شد ($jitterRaw).",
                    actionFa = "ترجیح مسیرهای بدون WireGuard و نگهداشت کوتاه‌تر H2.",
                    fix = if (needsJitterFix) {
                        ProfileChange(
                            modify = { p ->
                                p.copy(
                                    aetherProtocol = if (p.aetherProtocol == AetherProtocol.WIREGUARD) AetherProtocol.MASQUE else p.aetherProtocol,
                                    masqueOverH2 = true,
                                    pingIntervalSec = minOf(p.pingIntervalSec, 5),
                                    pingFailureLimit = minOf(p.pingFailureLimit, 2)
                                )
                            },
                            summaryFa = "خط ناپایدار: حذف WireGuard، H2 keepalive=${minOf(currentProfile.pingIntervalSec, 5)}s/${minOf(currentProfile.pingFailureLimit, 2)}"
                        )
                    } else null
                )
            )
        }

        // 4. Proven MTU optimization (only when measured size is strictly below current profile MTU)
        val effectiveProbedMtu = probedMtu ?: profile.probedMtu
        if (effectiveProbedMtu != null && effectiveProbedMtu in 576 until currentProfile.mtu) {
            findings.add(
                Finding(
                    id = "mtu_tuning",
                    severity = DiagnosticSeverity.INFO,
                    titleFa = "کاهش MTU به مقدار آزمایش‌شده ($effectiveProbedMtu)",
                    causeFa = "حداکثر MTU موفق روی این شبکه ($effectiveProbedMtu) کمتر از مقدار فعلی پروفایل (${currentProfile.mtu}) است.",
                    actionFa = "تنظیم MTU روی $effectiveProbedMtu برای جلوگیری از تکه‌تکه شدن بسته‌ها.",
                    fix = ProfileChange(
                        modify = { p -> p.copy(mtu = effectiveProbedMtu) },
                        summaryFa = "MTU: ${currentProfile.mtu} -> $effectiveProbedMtu"
                    )
                )
            )
        }

        // 5. IPv6 broken while IPv4 succeeds
        if (!profile.ipv6Working && profile.tcp443 && currentProfile.ipv6Enabled) {
            findings.add(
                Finding(
                    id = "ipv6_broken",
                    severity = DiagnosticSeverity.WARNING,
                    titleFa = "IPv6 روی این شبکه قطع است",
                    causeFa = "اتصال IPv4 روی پورت ۴۴۳ برقرار است اما تست IPv6 ناموفق بود.",
                    actionFa = "خاموش کردن IPv6 در پروفایل برای جلوگیری از کندی Fallback.",
                    fix = ProfileChange(
                        modify = { p -> p.copy(ipv6Enabled = false) },
                        summaryFa = "IPv6: روشن -> خاموش"
                    )
                )
            )
        }

        if (recentConnects.count { it.contains("fail", ignoreCase = true) || it.contains("timeout", ignoreCase = true) } >= 3 &&
            findings.none { it.id == "tcp_throttle" }
        ) {
            findings.add(
                Finding(
                    id = "recent_connect_drops",
                    severity = DiagnosticSeverity.INFO,
                    titleFa = "تکرار خطا در اتصال‌های اخیر",
                    causeFa = "در ۵ اتصال اخیر چند خطا ثبت شده است (${recentConnects.take(5).joinToString(" | ")}).",
                    actionFa = "پیشنهاد می‌شود در صورت افت مجدد از مسیر H2 استفاده کنید.",
                    fix = null
                )
            )
        }

        return findings
    }

    private fun isIpLiteral(value: String): Boolean {
        val clean = value.trim().removePrefix("https://").removePrefix("http://").substringBefore('/').substringBefore(':')
        return clean.matches(Regex("^\\d{1,3}(\\.\\d{1,3}){3}$")) || clean.contains(':')
    }

    private fun isSevereJitter(stats: String): Boolean {
        val med = Regex("median=(\\d+)").find(stats)?.groupValues?.getOrNull(1)?.toLongOrNull() ?: 0L
        val max = Regex("max=(\\d+)").find(stats)?.groupValues?.getOrNull(1)?.toLongOrNull() ?: 0L
        val fail = Regex("fail=(\\d+)").find(stats)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 0
        return fail > 0 || (med > 0L && max > med * 4L)
    }

    fun mergeVerifiedFixedFindings(
        replanned: List<Finding>,
        newlyApplied: List<Finding>,
        previouslyFixed: List<Finding>,
        checkPassedById: Map<String, Boolean>
    ): List<Finding> {
        val appliedById = newlyApplied.associateBy { it.id }
        val prevFixedById = previouslyFixed.associateBy { it.id }
        val result = replanned.map { f ->
            val wasApplied = appliedById.containsKey(f.id)
            val recheckPassed = checkPassedById[f.id] ?: true
            val stillNeedsFix = f.fix != null
            if (wasApplied && recheckPassed && !stillNeedsFix) {
                f.copy(fixed = true, fix = null)
            } else if (!wasApplied && prevFixedById[f.id]?.fixed == true && !stillNeedsFix) {
                f.copy(fixed = true, fix = null)
            } else {
                f
            }
        }.toMutableList()

        // If a resolved condition disappears from replanned completely after check passed, preserve the fixed badge card
        newlyApplied.forEach { applied ->
            val recheckPassed = checkPassedById[applied.id] ?: true
            if (recheckPassed && result.none { it.id == applied.id }) {
                result.add(applied.copy(fixed = true, fix = null, severity = DiagnosticSeverity.INFO))
            }
        }
        previouslyFixed.forEach { prev ->
            if (prev.fixed && result.none { it.id == prev.id }) {
                result.add(prev)
            }
        }
        return result
    }

    fun formatReportAppendix(
        findings: List<Finding>,
        recentConnects: List<String>,
        engineDecisions: List<String> = emptyList()
    ): String {
        val sb = StringBuilder()
        if (findings.isNotEmpty()) {
            sb.appendLine()
            sb.appendLine("findings (${findings.size}):")
            findings.forEach { f ->
                val tag = if (f.fixed) "FIXED" else f.severity.name
                sb.appendLine("- [$tag] ${f.id}: ${f.titleFa} | ${f.actionFa}")
            }
        }
        if (engineDecisions.isNotEmpty()) {
            sb.appendLine()
            sb.appendLine("engine_decisions (${engineDecisions.size}):")
            engineDecisions.forEach { d ->
                sb.appendLine("- $d")
            }
        }
        val last5 = recentConnects.take(5)
        if (last5.isNotEmpty()) {
            sb.appendLine()
            sb.appendLine("recent_connects (last ${last5.size}):")
            last5.forEach { summary ->
                sb.appendLine("- $summary")
            }
        }
        return sb.toString().trimEnd()
    }
}
