package app.novavpn.domain.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ExtensionCatalogTest {

    @Test
    fun `all plugins have unique ids, filenames, valid https URLs, zero db entries, and security-ip dat`() {
        val ids = ExtensionCatalog.plugins.map { it.id }
        assertEquals(ids.size, ids.toSet().size)

        val fileNames = ExtensionCatalog.plugins.map { it.fileName }
        assertEquals(fileNames.size, fileNames.toSet().size)

        ExtensionCatalog.plugins.forEach { plugin ->
            assertTrue("Expected https URL for ${plugin.id}", plugin.downloadUrl.startsWith("https://"))
            assertTrue("Expected non-blank filename for ${plugin.id}", plugin.fileName.isNotBlank())
            assertFalse("Unexpected .db plugin ${plugin.fileName}", plugin.fileName.endsWith(".db", ignoreCase = true))
        }

        val securityIp = ExtensionCatalog.plugins.firstOrNull { it.fileName == "security-ip.dat" }
        assertNotNull("Expected security-ip.dat plugin to be cataloged", securityIp)
        assertTrue(securityIp!!.mirrorUrls.any { it.contains("cdn.jsdelivr.net/gh/Chocolate4U/Iran-v2ray-rules@release/security-ip.dat") })
    }

    @Test
    fun `sing-box active core prioritizes srs and universal plugins over hev-only`() {
        assertTrue(
            ExtensionCatalog.usesSingBoxCore(
                preference = TunEnginePreference.SINGBOX_ONLY,
                singBoxAvailable = true
            )
        )
        assertTrue(
            ExtensionCatalog.usesSingBoxCore(
                preference = TunEnginePreference.AUTO_SINGBOX_FALLBACK_HEV,
                singBoxAvailable = true
            )
        )
        assertFalse(
            ExtensionCatalog.usesSingBoxCore(
                preference = TunEnginePreference.SINGBOX_ONLY,
                singBoxAvailable = false
            )
        )

        val singBoxPack = ExtensionCatalog.recommendedPack(
            preference = TunEnginePreference.SINGBOX_ONLY,
            singBoxAvailable = true
        )
        assertTrue(singBoxPack.any { it.compat == ExtensionCoreCompat.SING_BOX && it.fileName.endsWith(".srs") })
        assertFalse(singBoxPack.any { it.compat == ExtensionCoreCompat.HEV_AETHER })

        val sortedForSingBox = ExtensionCatalog.sortPluginsForCore(ExtensionCatalog.plugins, singBoxActive = true)
        assertEquals(ExtensionCoreCompat.SING_BOX, sortedForSingBox.first().compat)
        assertEquals(ExtensionCoreCompat.HEV_AETHER, sortedForSingBox.last().compat)
    }

    @Test
    fun `hev or unavailable sing-box recommends lightweight dat and txt plugins`() {
        val hevPack = ExtensionCatalog.recommendedPack(
            preference = TunEnginePreference.HEV_SOCKS5_ONLY,
            singBoxAvailable = true
        )
        assertTrue(hevPack.isNotEmpty())
        assertFalse(hevPack.any { it.compat == ExtensionCoreCompat.SING_BOX })
        assertTrue(hevPack.all {
            ExtensionCatalog.isRecommendedFor(it, TunEnginePreference.HEV_SOCKS5_ONLY, singBoxAvailable = true)
        })

        val fallbackPack = ExtensionCatalog.recommendedPack(
            preference = TunEnginePreference.AUTO_SINGBOX_FALLBACK_HEV,
            singBoxAvailable = false
        )
        assertFalse(fallbackPack.any { it.compat == ExtensionCoreCompat.SING_BOX })

        val sortedForHev = ExtensionCatalog.sortPluginsForCore(ExtensionCatalog.plugins, singBoxActive = false)
        assertEquals(ExtensionCoreCompat.HEV_AETHER, sortedForHev.first().compat)
        assertEquals(ExtensionCoreCompat.SING_BOX, sortedForHev.last().compat)
    }

    @Test
    fun `parseGitHubContentsSrsJson accepts only srs files and ignores db and dirs`() {
        val jsonPayload = """
            [
              {"name": "geosite-ir.srs", "type": "file", "download_url": "https://raw.githubusercontent.com/Chocolate4U/Iran-sing-box-rules/rule-set/geosite-ir.srs"},
              {"name": "geosite-youtube.srs", "type": "file", "download_url": "https://raw.githubusercontent.com/Chocolate4U/Iran-sing-box-rules/rule-set/geosite-youtube.srs"},
              {"name": "legacy.db", "type": "file", "download_url": "https://example.com/legacy.db"},
              {"name": "README.md", "type": "file", "download_url": "https://example.com/README.md"},
              {"name": "nested", "type": "dir", "download_url": null}
            ]
        """.trimIndent()

        val parsed = ExtensionCatalog.parseGitHubContentsSrsJson(jsonPayload)
        assertEquals(2, parsed.size)
        assertTrue(parsed.all { it.fileName.endsWith(".srs") })
        assertTrue(parsed.first { it.fileName == "geosite-ir.srs" }.hasDirectRules)
        assertFalse(parsed.first { it.fileName == "geosite-youtube.srs" }.hasDirectRules)
        assertTrue(parsed.first { it.fileName == "geosite-youtube.srs" }.mirrorUrls.isNotEmpty())
    }

    @Test
    fun `parseJsDelivrFlatSrsJson accepts only srs files from jsDelivr flat structure`() {
        val jsonPayload = """
            {
              "type": "gh",
              "name": "Chocolate4U/Iran-sing-box-rules",
              "version": "rule-set",
              "files": [
                {"name": "/geosite-ir.srs", "hash": "abc", "size": 1024},
                {"name": "/geosite-twitch.srs", "hash": "def", "size": 2048},
                {"name": "/legacy.db", "hash": "ghi", "size": 512},
                {"name": "/README.md", "hash": "jkl", "size": 128}
              ]
            }
        """.trimIndent()

        val parsed = ExtensionCatalog.parseJsDelivrFlatSrsJson(jsonPayload)
        assertEquals(2, parsed.size)
        assertTrue(parsed.all { it.fileName.endsWith(".srs") })
        assertTrue(parsed.any { it.fileName == "geosite-twitch.srs" && it.mirrorUrls.isNotEmpty() })
    }
}
