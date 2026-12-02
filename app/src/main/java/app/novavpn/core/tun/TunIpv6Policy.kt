package app.novavpn.core.tun

import app.novavpn.domain.model.TunEngineType

/**
 * Pure IPv6 TUN capture & drop policy.
 *
 * By default (matching v1.0.14), IPv6 (`fd00::1/64` + `::/0`) is configured on the VPN TUN
 * interface ONLY when [ipv6Enabled] is true, preventing Happy-Eyeballs IPv6 stall/timeouts on
 * dual-stack mobile networks when IPv6 egress is disabled.
 *
 * When [blockIpv6Leak] is explicitly opted-in while [ipv6Enabled] is false, `sing-box` captures
 * and immediately rejects `::/0` (`action: reject` -> RST/ICMP), while `hev-socks5-tunnel`
 * avoids capturing IPv6 rather than silently dropping packets.
 */
object TunIpv6Policy {
    const val TUN_IPV6_ADDRESS = "fc00::1"
    const val TUN_IPV6_PREFIX = 128
    const val TUN_IPV6_CIDR = "$TUN_IPV6_ADDRESS/$TUN_IPV6_PREFIX"
    const val TUN_IPV6_DEFAULT_ROUTE = "::"
    const val TUN_IPV6_DEFAULT_ROUTE_PREFIX = 0

    fun shouldConfigureTunIpv6Capture(ipv6Enabled: Boolean): Boolean = ipv6Enabled

    fun shouldConfigureTunIpv6Capture(
        ipv6Enabled: Boolean,
        blockIpv6Leak: Boolean,
        engineType: TunEngineType
    ): Boolean {
        if (ipv6Enabled) return true
        return blockIpv6Leak && engineType == TunEngineType.SING_BOX_LIBBOX
    }

    fun shouldDropIpv6InEngine(ipv6Enabled: Boolean): Boolean = false

    fun shouldDropIpv6InEngine(
        ipv6Enabled: Boolean,
        blockIpv6Leak: Boolean
    ): Boolean = !ipv6Enabled && blockIpv6Leak

    fun engineRejectsIpv6Explicitly(
        engineType: TunEngineType,
        ipv6Enabled: Boolean,
        blockIpv6Leak: Boolean = false
    ): Boolean {
        if (ipv6Enabled || !blockIpv6Leak) return false
        return engineType == TunEngineType.SING_BOX_LIBBOX
    }
}
