package app.novavpn.core.firefox

import app.novavpn.core.tun.SingBoxTunEngine
import app.novavpn.domain.model.RouteChain
import app.novavpn.domain.model.VpnProfile
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FirefoxRouteRuleBuilderTest {

    @Test
    fun `builds 3 fast-reject rules for both FIREFOX and AETHER_FIREFOX when enabled`() {
        listOf(RouteChain.FIREFOX, RouteChain.AETHER_FIREFOX).forEach { fxRoute ->
            val rules = FirefoxRouteRuleBuilder.buildFastRejectRules(
                route = fxRoute,
                enabled = true
            )
            assertEquals("Expected 3 fast-reject rules for $fxRoute", 3, rules.size)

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
    }

    @Test
    fun `returns empty rules when disabled or on non-Firefox route chains`() {
        listOf(RouteChain.FIREFOX, RouteChain.AETHER_FIREFOX).forEach { fxRoute ->
            assertTrue(
                FirefoxRouteRuleBuilder.buildFastRejectRules(fxRoute, enabled = false).isEmpty()
            )
        }
        RouteChain.entries
            .filter { !RouteChain.isFirefoxRoute(it) }
            .forEach { otherRoute ->
                assertTrue(
                    "Expected no Firefox fast-reject rules for $otherRoute",
                    FirefoxRouteRuleBuilder.buildFastRejectRules(otherRoute, enabled = true).isEmpty()
                )
            }
    }

    @Test
    fun `sing-box config on Firefox routes handles DNS locally without leak and includes fast-reject rules`() {
        listOf(RouteChain.FIREFOX, RouteChain.AETHER_FIREFOX).forEach { fxRoute ->
            val profile = VpnProfile(
                id = "fx-$fxRoute",
                name = "Firefox",
                routeChain = fxRoute,
                firefoxFastRejectPorts = true
            )
            val json = SingBoxTunEngine.buildSingBoxConfig(
                socksHost = "127.0.0.1",
                socksPort = 20817,
                auth = null,
                profile = profile,
                effectiveRoute = fxRoute
            )
            val root = Json.parseToJsonElement(json).jsonObject

            // DNS is answered locally via hijack-dns -> single remote HTTPS DoH via proxy outbound; NO local ISP DNS server
            val dnsServers = root["dns"]!!.jsonObject["servers"]!!.jsonArray.map { it.jsonObject }
            assertEquals(1, dnsServers.size)
            assertEquals("remote", dnsServers.first()["tag"]!!.jsonPrimitive.content)
            assertEquals("https", dnsServers.first()["type"]!!.jsonPrimitive.content)
            assertEquals("proxy", dnsServers.first()["detour"]!!.jsonPrimitive.content)
            assertFalse(dnsServers.any { it["type"]?.jsonPrimitive?.content == "local" })

            val rules = root["route"]!!.jsonObject["rules"]!!.jsonArray.map { it.jsonObject }
            val hijackIdx = rules.indexOfFirst {
                it["protocol"]?.jsonPrimitive?.content == "dns" &&
                    it["action"]?.jsonPrimitive?.content == "hijack-dns"
            }
            assertTrue("Expected hijack-dns rule before fast-reject", hijackIdx >= 0)

            val nonWebTcpIdx = rules.indexOfFirst {
                it["network"]?.jsonPrimitive?.content == "tcp" &&
                    it["invert"]?.jsonPrimitive?.booleanOrNull == true &&
                    it["action"]?.jsonPrimitive?.content == "reject"
            }
            val nonDnsUdpIdx = rules.indexOfFirst {
                it["network"]?.jsonPrimitive?.content == "udp" &&
                    it["invert"]?.jsonPrimitive?.booleanOrNull == true &&
                    it["port"]?.jsonArray?.map { p -> p.jsonPrimitive.content } == listOf("53") &&
                    it["action"]?.jsonPrimitive?.content == "reject"
            }
            assertTrue("Expected TCP fast-reject rule after hijack-dns", nonWebTcpIdx > hijackIdx)
            assertTrue("Expected UDP!=53 fast-reject rule after hijack-dns", nonDnsUdpIdx > hijackIdx)
        }
    }
}
