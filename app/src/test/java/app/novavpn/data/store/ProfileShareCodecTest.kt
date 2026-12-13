package app.novavpn.data.store

import app.novavpn.domain.model.RouteChain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [33])
class ProfileShareCodecTest {

    @Test
    fun `decodeFromText rejects FIREFOX and AETHER_FIREFOX shared profiles`() {
        val directFx = """{"name":"Legacy FX","routeChain":"FIREFOX"}"""
        val res1 = ProfileShareCodec.decodeFromText(directFx)
        assertTrue(res1.isFailure)
        assertEquals(ProfileShareCodec.FIREFOX_PROFILE_REJECTED_MESSAGE, res1.exceptionOrNull()?.message)

        val chainedFx = """{"name":"Legacy Chained FX","routeChain":"AETHER_FIREFOX"}"""
        val res2 = ProfileShareCodec.decodeFromText(chainedFx)
        assertTrue(res2.isFailure)
        assertEquals(ProfileShareCodec.FIREFOX_PROFILE_REJECTED_MESSAGE, res2.exceptionOrNull()?.message)
    }

    @Test
    fun `decodeFromText accepts standard profiles without Firefox routes`() {
        val regular = """{"name":"Work Aether","routeChain":"AETHER","mtu":1420}"""
        val res = ProfileShareCodec.decodeFromText(regular)
        assertTrue(res.isSuccess)
        val decoded = res.getOrThrow()
        assertEquals("Work Aether", decoded.name)
        assertEquals(RouteChain.AETHER, decoded.routeChain)
        assertEquals(1420, decoded.mtu)
        assertEquals("", decoded.exitCountryH3)
        assertEquals("", decoded.goolNat64)
        assertEquals("", decoded.opener)
    }

    @Test
    fun `encodeToText and decodeFromText round-trip exitCountryH3, goolNat64, and opener with normalization`() {
        val profile = app.novavpn.domain.model.VpnProfile(
            id = "round-trip",
            name = "H3 Exit Profile",
            routeChain = RouteChain.AETHER,
            aetherProtocol = app.novavpn.domain.model.AetherProtocol.WARP_IN_MASQUE,
            masqueOverH2 = false,
            exitCountryH3 = "de",
            goolNat64 = "nl,xx,gb",
            opener = "STUN"
        )
        val uri = ProfileShareCodec.encodeToUri(profile)
        val decoded = ProfileShareCodec.decodeFromText(uri).getOrThrow()
        assertEquals("DE", decoded.exitCountryH3)
        assertEquals("NL,GB", decoded.goolNat64)
        assertEquals("stun", decoded.opener)
    }
}
