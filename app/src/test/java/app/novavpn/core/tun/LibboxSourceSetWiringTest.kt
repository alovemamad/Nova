package app.novavpn.core.tun

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class LibboxSourceSetWiringTest {

    private fun locateRepoFile(relativePath: String): File {
        val candidates = listOf(
            File(relativePath),
            File("..", relativePath),
            File("../..", relativePath)
        )
        return candidates.firstOrNull { it.isFile }
            ?: error("Could not locate $relativePath from working dir ${File(".").absolutePath}")
    }

    @Test
    fun `libbox source directory is wired into Kotlin sourceSet rather than Java-only sourceSet`() {
        val buildGradle = locateRepoFile("app/build.gradle.kts").readText()
        assertTrue(
            "app/build.gradle.kts must wire src/libbox/kotlin via kotlin.srcDir so AGP built-in Kotlin compiles TypedLibboxBridge.kt",
            buildGradle.contains("kotlin.srcDir(\"src/libbox/kotlin\")")
        )
        assertFalse(
            "app/build.gradle.kts must NOT register src/libbox/kotlin under java.srcDir only",
            buildGradle.contains("java.srcDir(\"src/libbox/kotlin\")")
        )
    }

    @Test
    fun `proguard keep rules protect LibboxBridge and TypedLibboxBridge reflection`() {
        val proguard = locateRepoFile("app/proguard-rules.pro").readText()
        assertTrue(proguard.contains("-keep interface app.novavpn.core.tun.LibboxBridge"))
        assertTrue(proguard.contains("-keep class * implements app.novavpn.core.tun.LibboxBridge"))
        assertTrue(proguard.contains("-keep class app.novavpn.core.tun.TypedLibboxBridge"))
        assertTrue(proguard.contains("-keep class io.nekohasekai.libbox.**"))
    }

    @Test
    fun `when libbox aar is bundled both Libbox and TypedLibboxBridge are compiled and loadable`() {
        val libboxAar = listOf(
            File("libs/libbox.aar"),
            File("app/libs/libbox.aar"),
            File("../app/libs/libbox.aar")
        ).firstOrNull { it.isFile && it.length() > 0L } ?: return

        SingBoxTunEngine.resetAvailabilityCacheForTest()
        assertTrue(
            "libbox.aar (${libboxAar.length()} bytes) is bundled, but SingBoxTunEngine.isAvailable() returned false: ${SingBoxTunEngine.lastAvailabilityError}",
            SingBoxTunEngine.isAvailable()
        )
        Class.forName("app.novavpn.core.tun.TypedLibboxBridge")
    }
}
