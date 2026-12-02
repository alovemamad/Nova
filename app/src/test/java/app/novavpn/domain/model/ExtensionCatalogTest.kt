package app.novavpn.domain.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ExtensionCatalogTest {

    @Test
    fun `all plugins have unique ids, filenames, and valid https URLs`() {
        val ids = ExtensionCatalog.plugins.map { it.id }
        assertEquals(ids.size, ids.toSet().size)

        val fileNames = ExtensionCatalog.plugins.map { it.fileName }
        assertEquals(fileNames.size, fileNames.toSet().size)

        ExtensionCatalog.plugins.forEach { plugin ->
            assertTrue("Expected https URL for ${plugin.id}", plugin.downloadUrl.startsWith("https://"))
            assertTrue("Expected non-blank filename for ${plugin.id}", plugin.fileName.isNotBlank())
        }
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
    }

    @Test
    fun `hev or unavailable sing-box recommends lightweight dat and txt plugins`() {
        val hevPack = ExtensionCatalog.recommendedPack(
            preference = TunEnginePreference.HEV_ONLY,
            singBoxAvailable = true
        )
        assertTrue(hevPack.isNotEmpty())
        assertFalse(hevPack.any { it.compat == ExtensionCoreCompat.SING_BOX })
        assertTrue(hevPack.all {
            ExtensionCatalog.isRecommendedFor(it, TunEnginePreference.HEV_ONLY, singBoxAvailable = true)
        })

        val fallbackPack = ExtensionCatalog.recommendedPack(
            preference = TunEnginePreference.AUTO_SINGBOX_FALLBACK_HEV,
            singBoxAvailable = false
        )
        assertFalse(fallbackPack.any { it.compat == ExtensionCoreCompat.SING_BOX })
    }
}
