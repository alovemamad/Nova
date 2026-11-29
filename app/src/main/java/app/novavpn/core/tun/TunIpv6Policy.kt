package app.novavpn.core.tun

import app.novavpn.domain.model.TunEngineType

/**
 * Pure IPv6 TUN capture & drop policy.
 *
 * Even when [ipv6Enabled] is false, the Android VPN TUN interface MUST still capture
 * IPv6 (`fd00::1/64` + `::/0`) on dual-stack networks so other apps' IPv6 traffic does
 * not silently bypass the VPN interface. The TUN engine then explicitly drops captured IPv6
 * packets when [ipv6Enabled] is false.
 */
object TunIpv6Policy {
    const val TUN_IPV6_ADDRESS = "fd00::1"
    const val TUN_IPV6_PREFIX = 64
    const val TUN_IPV6_CIDR = "$TUN_IPV6_ADDRESS/$TUN_IPV6_PREFIX"
    const val TUN_IPV6_DEFAULT_ROUTE = "::"
    const val TUN_IPV6_DEFAULT_ROUTE_PREFIX = 0

    fun shouldConfigureTunIpv6Capture(ipv6Enabled: Boolean): Boolean = true

    fun shouldDropIpv6InEngine(ipv6Enabled: Boolean): Boolean = !ipv6Enabled

    fun engineRejectsIpv6Explicitly(engineType: TunEngineType, ipv6Enabled: Boolean): Boolean {
        if (ipv6Enabled) return false
        return engineType == TunEngineType.SING_BOX_LIBBOX || engineType == TunEngineType.HEV_SOCKS5_TUNNEL
    }
}
