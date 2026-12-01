package app.novavpn.core.tun

import app.novavpn.core.SessionProxyAuth
import app.novavpn.domain.model.DnsMode
import app.novavpn.domain.model.VpnProfile
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SingBoxConfigTest {

    private val auth = SessionProxyAuth("nova_user", "p@ss\"word\\test")

    @Test
    fun `generates modern sing-box 1_12 DoH config without deprecated fields and escapes credentials`() {
        val profile = VpnProfile(
            id = "p1",
            name = "DoH",
            dnsMode = DnsMode.DOH,
            customDnsPrimary = "https://dns.quad9.net:8443/dns-query",
            directRules = "domain:example.com\n192.168.0.0/16\n*.ir",
            blockRules = "bad\"site.com\nport:5353"
        )

        val raw = SingBoxTunEngine.buildSingBoxConfig("127.0.0.1", 24808, auth, profile)
        val root = Json.parseToJsonElement(raw).jsonObject

        // DNS server checks
        val dnsServers = root["dns"]!!.jsonObject["servers"]!!.jsonArray
        val remoteDns = dnsServers.first().jsonObject
        assertEquals("https", remoteDns["type"]!!.jsonPrimitive.content)
        assertEquals("dns.quad9.net", remoteDns["server"]!!.jsonPrimitive.content)
        assertEquals("8443", remoteDns["server_port"]!!.jsonPrimitive.content)
        assertEquals("/dns-query", remoteDns["path"]!!.jsonPrimitive.content)
        assertEquals("local", dnsServers[1].jsonObject["type"]!!.jsonPrimitive.content)

        // Inbound should not contain deprecated sniff flag
        val inbound = root["inbounds"]!!.jsonArray.first().jsonObject
        assertFalse(inbound.containsKey("sniff"))

        // Route rules use action sniff / hijack-dns / reject
        val routeRules = root["route"]!!.jsonObject["rules"]!!.jsonArray
        assertEquals("sniff", routeRules[0].jsonObject["action"]!!.jsonPrimitive.content)
        assertEquals("hijack-dns", routeRules[1].jsonObject["action"]!!.jsonPrimitive.content)
        assertTrue(routeRules.any { it.jsonObject["action"]?.jsonPrimitive?.content == "reject" })

        // Outbounds have NO deprecated dns-out or block outbounds, and proxy has escaped credentials
        val outbounds = root["outbounds"]!!.jsonArray.map { it.jsonObject }
        assertFalse(outbounds.any { it["type"]?.jsonPrimitive?.content in setOf("dns", "block") })
        val socksOutbound = outbounds.first { it["tag"]?.jsonPrimitive?.content == "proxy" }
        assertEquals("socks", socksOutbound["type"]!!.jsonPrimitive.content)
        assertEquals("nova_user", socksOutbound["username"]!!.jsonPrimitive.content)
        assertEquals("p@ss\"word\\test", socksOutbound["password"]!!.jsonPrimitive.content)
    }

    @Test
    fun `generates typed DoT and PLAIN DNS servers properly`() {
        val dotProfile = VpnProfile(
            id = "dot",
            name = "DoT",
            dnsMode = DnsMode.DOT,
            customDnsPrimary = "tls://one.one.one.one:853"
        )
        val dotJson = Json.parseToJsonElement(
            SingBoxTunEngine.buildSingBoxConfig("127.0.0.1", 24808, auth, dotProfile)
        ).jsonObject
        val dotServer = dotJson["dns"]!!.jsonObject["servers"]!!.jsonArray.first().jsonObject
        assertEquals("tls", dotServer["type"]!!.jsonPrimitive.content)
        assertEquals("one.one.one.one", dotServer["server"]!!.jsonPrimitive.content)
        assertEquals("853", dotServer["server_port"]!!.jsonPrimitive.content)

        val plainProfile = VpnProfile(
            id = "plain",
            name = "Plain",
            dnsMode = DnsMode.PLAIN,
            customDnsPrimary = "9.9.9.9:5353"
        )
        val plainJson = Json.parseToJsonElement(
            SingBoxTunEngine.buildSingBoxConfig("127.0.0.1", 24808, auth, plainProfile)
        ).jsonObject
        val plainServer = plainJson["dns"]!!.jsonObject["servers"]!!.jsonArray.first().jsonObject
        assertEquals("udp", plainServer["type"]!!.jsonPrimitive.content)
        assertEquals("9.9.9.9", plainServer["server"]!!.jsonPrimitive.content)
        assertEquals("5353", plainServer["server_port"]!!.jsonPrimitive.content)
    }

    @Test
    fun `omits socks5 credentials in sing-box JSON and hev YAML when auth is null`() {
        val profile = VpnProfile(id = "noauth", name = "NoAuth", mtu = 1280)

        val singJson = Json.parseToJsonElement(
            SingBoxTunEngine.buildSingBoxConfig("127.0.0.1", 24808, null, profile)
        ).jsonObject
        val proxyOutbound = singJson["outbounds"]!!.jsonArray
            .map { it.jsonObject }
            .first { it["tag"]?.jsonPrimitive?.content == "proxy" }
        assertFalse(proxyOutbound.containsKey("username"))
        assertFalse(proxyOutbound.containsKey("password"))

        val hevNoAuth = HevSocks5TunEngine.buildHevYaml("127.0.0.1", 24808, null, profile)
        assertTrue(hevNoAuth.contains("port: 24808"))
        assertTrue(hevNoAuth.contains("address: 127.0.0.1"))
        assertTrue(hevNoAuth.contains("address: 10.10.0.2"))
        assertTrue(hevNoAuth.contains("network: 100.64.0.0"))
        assertTrue(hevNoAuth.contains("netmask: 255.192.0.0"))
        assertTrue(hevNoAuth.contains("connect-timeout: 15000"))
        assertTrue(hevNoAuth.contains("tcp-read-write-timeout: 300000"))
        assertTrue(hevNoAuth.contains("udp-read-write-timeout: 60000"))
        assertFalse(hevNoAuth.contains("username:"))
        assertFalse(hevNoAuth.contains("password:"))

        val hevTor = HevSocks5TunEngine.buildHevYaml(
            "127.0.0.1",
            24808,
            null,
            profile.copy(routeChain = app.novavpn.domain.model.RouteChain.AETHER_TOR)
        )
        assertTrue(hevTor.contains("connect-timeout: 30000"))
        assertTrue(hevTor.contains("max-session-count: 1024"))

        val singTorJson = Json.parseToJsonElement(
            SingBoxTunEngine.buildSingBoxConfig(
                "127.0.0.1",
                24808,
                null,
                profile.copy(routeChain = app.novavpn.domain.model.RouteChain.TOR_ONLY)
            )
        ).jsonObject
        val torRules = singTorJson["route"]!!.jsonObject["rules"]!!.jsonArray.map { it.jsonObject }
        assertTrue(torRules.any { it["network"]?.jsonPrimitive?.content == "udp" && it["port"]?.jsonPrimitive?.content == "443" && it["action"]?.jsonPrimitive?.content == "reject" })
        assertTrue(torRules.any { it["network"]?.jsonPrimitive?.content == "udp" && !it.containsKey("port") && it["action"]?.jsonPrimitive?.content == "reject" })

        val hevWithAuth = HevSocks5TunEngine.buildHevYaml("127.0.0.1", 24808, auth, profile)
        assertTrue(hevWithAuth.contains("username: 'nova_user'"))
        assertTrue(hevWithAuth.contains("password: 'p@ss\"word\\test'"))
    }

    @Test
    fun `ipv6Disabled omits TUN IPv6 capture and v6 default reject by default and supports opt-in blockIpv6Leak for sing-box`() {
        assertFalse(TunIpv6Policy.shouldConfigureTunIpv6Capture(ipv6Enabled = false))
        assertTrue(TunIpv6Policy.shouldConfigureTunIpv6Capture(ipv6Enabled = true))
        assertFalse(TunIpv6Policy.shouldDropIpv6InEngine(ipv6Enabled = false))
        assertFalse(TunIpv6Policy.shouldDropIpv6InEngine(ipv6Enabled = true))

        assertTrue(
            TunIpv6Policy.shouldConfigureTunIpv6Capture(
                ipv6Enabled = false,
                blockIpv6Leak = true,
                engineType = app.novavpn.domain.model.TunEngineType.SING_BOX_LIBBOX
            )
        )
        assertFalse(
            TunIpv6Policy.shouldConfigureTunIpv6Capture(
                ipv6Enabled = false,
                blockIpv6Leak = true,
                engineType = app.novavpn.domain.model.TunEngineType.HEV_SOCKS5_TUNNEL
            )
        )

        val noV6Profile = VpnProfile(id = "nov6", name = "NoV6", ipv6Enabled = false)
        val singNoV6 = Json.parseToJsonElement(
            SingBoxTunEngine.buildSingBoxConfig("127.0.0.1", 24808, null, noV6Profile)
        ).jsonObject
        val dnsStrategy = singNoV6["dns"]!!.jsonObject["strategy"]!!.jsonPrimitive.content
        assertEquals("ipv4_only", dnsStrategy)
        val tunAddressesNoV6 = singNoV6["inbounds"]!!.jsonArray.first().jsonObject["address"]!!.jsonArray
            .map { it.jsonPrimitive.content }
        assertFalse(tunAddressesNoV6.contains(TunIpv6Policy.TUN_IPV6_CIDR))
        val rulesNoV6 = singNoV6["route"]!!.jsonObject["rules"]!!.jsonArray.map { it.jsonObject }
        assertFalse(
            rulesNoV6.any {
                it["ip_cidr"]?.toString()?.contains("::/0") == true &&
                    it["action"]?.jsonPrimitive?.content == "reject"
            }
        )

        val optInLeakBlock = Json.parseToJsonElement(
            SingBoxTunEngine.buildSingBoxConfig(
                socksHost = "127.0.0.1",
                socksPort = 24808,
                auth = null,
                profile = noV6Profile,
                settings = app.novavpn.domain.model.AppSettings(blockIpv6Leak = true)
            )
        ).jsonObject
        val optInTunAddrs = optInLeakBlock["inbounds"]!!.jsonArray.first().jsonObject["address"]!!.jsonArray
            .map { it.jsonPrimitive.content }
        assertTrue(optInTunAddrs.contains(TunIpv6Policy.TUN_IPV6_CIDR))
        val optInRules = optInLeakBlock["route"]!!.jsonObject["rules"]!!.jsonArray.map { it.jsonObject }
        assertTrue(
            optInRules.any {
                it["ip_cidr"]?.toString()?.contains("::/0") == true &&
                    it["action"]?.jsonPrimitive?.content == "reject"
            }
        )

        val hevNoV6 = HevSocks5TunEngine.buildHevYaml("127.0.0.1", 24808, null, noV6Profile)
        assertFalse(hevNoV6.contains("ipv6:"))

        val withV6Profile = VpnProfile(id = "v6", name = "WithV6", ipv6Enabled = true)
        val singWithV6 = Json.parseToJsonElement(
            SingBoxTunEngine.buildSingBoxConfig("127.0.0.1", 24808, null, withV6Profile)
        ).jsonObject
        val withV6Addrs = singWithV6["inbounds"]!!.jsonArray.first().jsonObject["address"]!!.jsonArray
            .map { it.jsonPrimitive.content }
        assertTrue(withV6Addrs.contains(TunIpv6Policy.TUN_IPV6_CIDR))
        val rulesWithV6 = singWithV6["route"]!!.jsonObject["rules"]!!.jsonArray.map { it.jsonObject }
        assertFalse(
            rulesWithV6.any {
                it["ip_cidr"]?.toString()?.contains("::/0") == true &&
                    it["action"]?.jsonPrimitive?.content == "reject"
            }
        )
        val hevWithV6 = HevSocks5TunEngine.buildHevYaml("127.0.0.1", 24808, null, withV6Profile)
        assertTrue(hevWithV6.contains("ipv6: 'fd00::1'"))
    }

    @Test
    fun `hev YAML respects debugConnections log-level while preserving udp tunnel setting`() {
        val profile = VpnProfile(id = "dbg", name = "Dbg")
        val normalYaml = HevSocks5TunEngine.buildHevYaml("127.0.0.1", 24808, null, profile, debugConnections = false)
        assertTrue(normalYaml.contains("log-level: warn"))
        assertTrue(normalYaml.contains("udp: 'udp'"))

        val debugYaml = HevSocks5TunEngine.buildHevYaml("127.0.0.1", 24808, null, profile, debugConnections = true)
        assertTrue(debugYaml.contains("log-level: info"))
        assertTrue(debugYaml.contains("udp: 'udp'"))
    }

    @Test
    fun `sing-box omits extra geo direct rules on AETHER_PSIPHON unless applyGeoDirectOnChainedRoutes is true`() {
        val profile = VpnProfile(
            id = "sb-chain",
            name = "Chain",
            routeChain = app.novavpn.domain.model.RouteChain.AETHER_PSIPHON,
            directRules = "*.ir\ncustom.example.org"
        )
        val skippedJson = Json.parseToJsonElement(
            SingBoxTunEngine.buildSingBoxConfig(
                socksHost = "127.0.0.1",
                socksPort = 24808,
                auth = null,
                profile = profile,
                extraDirectDomains = listOf("*.digikala.com"),
                settings = app.novavpn.domain.model.AppSettings(applyGeoDirectOnChainedRoutes = false),
                effectiveRoute = app.novavpn.domain.model.RouteChain.AETHER_PSIPHON
            )
        ).jsonObject
        val skippedRulesText = skippedJson["route"]!!.jsonObject["rules"]!!.toString()
        assertFalse(skippedRulesText.contains("digikala.com"))
        assertFalse(skippedRulesText.contains("custom.example.org"))
        assertTrue(skippedRulesText.contains("\"ir\""))

        val forcedJson = Json.parseToJsonElement(
            SingBoxTunEngine.buildSingBoxConfig(
                socksHost = "127.0.0.1",
                socksPort = 24808,
                auth = null,
                profile = profile,
                extraDirectDomains = listOf("*.digikala.com"),
                settings = app.novavpn.domain.model.AppSettings(applyGeoDirectOnChainedRoutes = true),
                effectiveRoute = app.novavpn.domain.model.RouteChain.AETHER_PSIPHON
            )
        ).jsonObject
        val forcedRulesText = forcedJson["route"]!!.jsonObject["rules"]!!.toString()
        assertTrue(forcedRulesText.contains("digikala.com"))
    }

    @Test
    fun `sing-box builds correct TCP-only vs UDP-capable outbounds, PLAIN DNS type, strict_route and route defaults per RouteChain`() {
        val baseProfile = VpnProfile(
            id = "routes",
            name = "Routes",
            dnsMode = DnsMode.PLAIN,
            customDnsPrimary = "1.1.1.1:53",
            mtu = 1320
        )

        val tcpOnlyChains = listOf(
            app.novavpn.domain.model.RouteChain.PSIPHON_ONLY,
            app.novavpn.domain.model.RouteChain.AETHER_PSIPHON,
            app.novavpn.domain.model.RouteChain.TOR_ONLY,
            app.novavpn.domain.model.RouteChain.AETHER_TOR
        )
        for (chain in tcpOnlyChains) {
            val root = Json.parseToJsonElement(
                SingBoxTunEngine.buildSingBoxConfig(
                    socksHost = "127.0.0.1",
                    socksPort = 24808,
                    auth = auth,
                    profile = baseProfile.copy(routeChain = chain),
                    effectiveRoute = chain
                )
            ).jsonObject

            val inbound = root["inbounds"]!!.jsonArray.first().jsonObject
            assertEquals("gvisor", inbound["stack"]!!.jsonPrimitive.content)
            assertEquals("1320", inbound["mtu"]!!.jsonPrimitive.content)
            assertEquals("false", inbound["auto_route"]!!.jsonPrimitive.content)
            assertEquals("false", inbound["strict_route"]!!.jsonPrimitive.content)

            val proxy = root["outbounds"]!!.jsonArray
                .map { it.jsonObject }
                .first { it["tag"]?.jsonPrimitive?.content == "proxy" }
            assertEquals("tcp", proxy["network"]?.jsonPrimitive?.content)

            val remoteDns = root["dns"]!!.jsonObject["servers"]!!.jsonArray.first().jsonObject
            assertEquals("tcp", remoteDns["type"]!!.jsonPrimitive.content)
            assertEquals("proxy", remoteDns["detour"]!!.jsonPrimitive.content)

            val routeObj = root["route"]!!.jsonObject
            assertEquals("local", routeObj["default_domain_resolver"]!!.jsonPrimitive.content)
            assertEquals("false", routeObj["auto_detect_interface"]!!.jsonPrimitive.content)
            val rules = routeObj["rules"]!!.jsonArray.map { it.jsonObject }
            assertTrue(rules.any { it["network"]?.jsonPrimitive?.content == "udp" && !it.containsKey("port") && it["action"]?.jsonPrimitive?.content == "reject" })
        }

        val udpChains = listOf(
            app.novavpn.domain.model.RouteChain.AETHER,
            app.novavpn.domain.model.RouteChain.SMART_AUTO
        )
        for (chain in udpChains) {
            val root = Json.parseToJsonElement(
                SingBoxTunEngine.buildSingBoxConfig(
                    socksHost = "127.0.0.1",
                    socksPort = 24808,
                    auth = auth,
                    profile = baseProfile.copy(routeChain = chain),
                    effectiveRoute = chain,
                    extraDirectCidrs = listOf("10.0.0.0/8"),
                    extraDirectDomains = listOf("*.bankmellat.ir", "local.example"),
                    extraBlockCidrs = listOf("198.51.100.0/24"),
                    extraBlockDomains = listOf("ads.example.com"),
                    debugConnections = true
                )
            ).jsonObject

            assertEquals("info", root["log"]!!.jsonObject["level"]!!.jsonPrimitive.content)

            val proxy = root["outbounds"]!!.jsonArray
                .map { it.jsonObject }
                .first { it["tag"]?.jsonPrimitive?.content == "proxy" }
            assertFalse(proxy.containsKey("network"))

            val remoteDns = root["dns"]!!.jsonObject["servers"]!!.jsonArray.first().jsonObject
            assertEquals("udp", remoteDns["type"]!!.jsonPrimitive.content)

            val rules = root["route"]!!.jsonObject["rules"]!!.jsonArray.map { it.jsonObject }
            assertTrue(rules.any { it["network"]?.jsonPrimitive?.content == "udp" && it["port"]?.jsonPrimitive?.content == "443" && it["action"]?.jsonPrimitive?.content == "reject" })
            assertFalse(rules.any { it["network"]?.jsonPrimitive?.content == "udp" && !it.containsKey("port") && it["action"]?.jsonPrimitive?.content == "reject" })
            assertTrue(rules.any { it["action"]?.jsonPrimitive?.content == "route" && it["outbound"]?.jsonPrimitive?.content == "direct" && it["ip_cidr"]?.toString()?.contains("10.0.0.0/8") == true })
            assertTrue(rules.any { it["action"]?.jsonPrimitive?.content == "route" && it["outbound"]?.jsonPrimitive?.content == "direct" && it["domain_suffix"]?.toString()?.contains("bankmellat.ir") == true })
            assertTrue(rules.any { it["action"]?.jsonPrimitive?.content == "reject" && it["method"]?.jsonPrimitive?.content == "default" && it["domain"]?.toString()?.contains("ads.example.com") == true })
        }
    }
}
