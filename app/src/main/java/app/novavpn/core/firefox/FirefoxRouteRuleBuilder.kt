package app.novavpn.core.firefox

import app.novavpn.domain.model.RouteChain
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

object FirefoxRouteRuleBuilder {
    val ALLOWED_TCP_PORTS: List<Int> = listOf(80, 443, 8080, 8443)
    val ALLOWED_UDP_PORTS: List<Int> = listOf(53)

    /**
     * Builds sing-box route rules for [RouteChain.AETHER_FIREFOX] so ports refused by Mozilla's proxy
     * fail fast instead of stalling app sockets. Returns empty for any other route or when disabled.
     */
    fun buildFastRejectRules(
        route: RouteChain,
        enabled: Boolean
    ): List<JsonObject> {
        if (route != RouteChain.AETHER_FIREFOX || !enabled) return emptyList()
        return listOf(
            // Reject any TCP destination port outside {80, 443, 8080, 8443}
            buildJsonObject {
                put("network", "tcp")
                put("port", buildJsonArray { ALLOWED_TCP_PORTS.forEach { add(it) } })
                put("invert", true)
                put("action", "reject")
                put("method", "default")
            },
            // Explicitly reject QUIC (UDP/443)
            buildJsonObject {
                put("network", "udp")
                put("port", buildJsonArray { add(443) })
                put("action", "reject")
                put("method", "default")
            },
            // Reject all UDP except local DNS (UDP/53)
            buildJsonObject {
                put("network", "udp")
                put("port", buildJsonArray { ALLOWED_UDP_PORTS.forEach { add(it) } })
                put("invert", true)
                put("action", "reject")
                put("method", "default")
            }
        )
    }
}
