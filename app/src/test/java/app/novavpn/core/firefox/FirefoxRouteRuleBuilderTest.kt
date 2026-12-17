package app.novavpn.core.firefox

import app.novavpn.domain.model.RouteChain
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class FirefoxRouteRuleBuilderTest {

    @Test
    fun `builds 3 fast-reject rules only for AETHER_FIREFOX when enabled`() {
        val rules = FirefoxRouteRuleBuilder.buildFastRejectRules(
            route = RouteChain.AETHER_FIREFOX,
            enabled = true
        )
        assertEquals(3, rules.size)

        // Rule 0: reject non-web TCP ports
        assertEquals("tcp", rules[0]["network"]!!.jsonPrimitive.content)
        assertEquals(true, rules[0]["invert"]!!.jsonPrimitive.booleanOrNull)
        assertEquals("reject", rules[0]["action"]!!.jsonPrimitive.content)
        val tcpPorts = rules[0]["port"]!!.jsonArray.map { it.jsonPrimitive.content.toInt() }
        assertEquals(listOf(80, 443, 8080, 8443), tcpPorts)

        // Rule 1: reject QUIC (UDP/443)
        assertEquals("udp", rules[1]["network"]!!.jsonPrimitive.content)
        assertEquals("reject", rules[1]["action"]!!.jsonPrimitive.content)
        assertEquals(listOf("443"), rules[1]["port"]!!.jsonArray.map { it.jsonPrimitive.content })

        // Rule 2: reject all UDP except port 53
        assertEquals("udp", rules[2]["network"]!!.jsonPrimitive.content)
        assertEquals(true, rules[2]["invert"]!!.jsonPrimitive.booleanOrNull)
        assertEquals(listOf("53"), rules[2]["port"]!!.jsonArray.map { it.jsonPrimitive.content })
    }

    @Test
    fun `returns empty rules when disabled or on non-Firefox route chains`() {
        assertTrue(
            FirefoxRouteRuleBuilder.buildFastRejectRules(RouteChain.AETHER_FIREFOX, enabled = false).isEmpty()
        )
        RouteChain.entries
            .filter { it != RouteChain.AETHER_FIREFOX }
            .forEach { otherRoute ->
                assertTrue(
                    "Expected no Firefox fast-reject rules for $otherRoute",
                    FirefoxRouteRuleBuilder.buildFastRejectRules(otherRoute, enabled = true).isEmpty()
                )
            }
    }
}
