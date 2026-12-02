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
    fun `libbox source directory is always wired into Kotlin sourceSet and stub is mutually exclusive with libbox aar`() {
        val buildGradle = locateRepoFile("app/build.gradle.kts").readText()
        assertTrue(
            "app/build.gradle.kts must wire src/libbox/kotlin via kotlin.srcDir so AGP built-in Kotlin compiles TypedLibboxBridge.kt",
            buildGradle.contains("kotlin.srcDir(\"src/libbox/kotlin\")")
        )
        assertFalse(
            "app/build.gradle.kts must NOT register src/libbox/kotlin under java.srcDir only",
            buildGradle.contains("java.srcDir(\"src/libbox/kotlin\")")
        )
        assertTrue(
            "app/build.gradle.kts must wire compile-only stub sources under src/libbox-stub/java when libbox.aar is absent",
            buildGradle.contains("java.srcDir(\"src/libbox-stub/java\")")
        )
        assertFalse(
            "src/libbox/kotlin must be compiled unconditionally even without libbox.aar",
            buildGradle.contains("if (file(\"libs/libbox.aar\").exists()) {\n    sourceSets.getByName(\"main\").kotlin.srcDir(\"src/libbox/kotlin\")")
        )
    }

    @Test
    fun `proguard keep rules protect LibboxBridge and TypedLibboxBridge reflection`() {
        val proguard = locateRepoFile("app/proguard-rules.pro").readText()
        assertTrue(proguard.contains("-keep interface app.novavpn.core.tun.LibboxBridge"))
        assertTrue(proguard.contains("-keep class * implements app.novavpn.core.tun.LibboxBridge"))
        assertTrue(proguard.contains("-keep class app.novavpn.core.tun.TypedLibboxBridge"))
        assertTrue(proguard.contains("-keep class io.nekohasekai.libbox.**"))
        assertTrue(proguard.contains("-keep class go.**"))
        assertTrue(proguard.contains("-dontwarn io.nekohasekai.**"))
        assertTrue(proguard.contains("-dontwarn go.**"))
    }

    @Test
    fun `TypedLibboxBridge always compiles and SingBoxTunEngine distinguishes real libbox aar from compile stub`() {
        val libboxAar = listOf(
            File("libs/libbox.aar"),
            File("app/libs/libbox.aar"),
            File("../app/libs/libbox.aar")
        ).firstOrNull { it.isFile && it.length() > 0L }

        SingBoxTunEngine.resetAvailabilityCacheForTest()
        try {
            val cl = javaClass.classLoader
            Class.forName("app.novavpn.core.tun.TypedLibboxBridge", false, cl)
            Class.forName("io.nekohasekai.libbox.Libbox", false, cl)
            if (libboxAar != null) {
                assertTrue(
                    "libbox.aar (${libboxAar.length()} bytes) is bundled, but SingBoxTunEngine.isAvailable() returned false: ${SingBoxTunEngine.lastAvailabilityError}",
                    SingBoxTunEngine.isAvailable()
                )
            } else {
                Class.forName("io.nekohasekai.libbox.StubMarker", false, cl)
                assertFalse(
                    "Without libbox.aar, SingBoxTunEngine.isAvailable() must return false for the compile-only stub",
                    SingBoxTunEngine.isAvailable()
                )
                org.junit.Assert.assertEquals(
                    "libbox is only the compile stub (libbox.aar not bundled)",
                    SingBoxTunEngine.lastAvailabilityError
                )
            }
        } finally {
            SingBoxTunEngine.resetAvailabilityCacheForTest()
        }
    }
}
