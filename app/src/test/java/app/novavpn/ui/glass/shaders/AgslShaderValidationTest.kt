package app.novavpn.ui.glass.shaders

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AgslShaderValidationTest {

    private val shaders: List<Pair<String, String>> = listOf(
        "LIQUID_LENS_AGSL" to LIQUID_LENS_AGSL,
        "MOTION_GLASS_AGSL" to MOTION_GLASS_AGSL,
        "BANNER_SILK_AGSL" to BANNER_SILK_AGSL,
        "SELECTION_MASK_AGSL" to SELECTION_MASK_AGSL
    )

    @Test
    fun `AGSL shaders contain no invalid h-suffix float literals`() {
        val invalidHalfLiteral = Regex("""\b\d+(?:\.\d+)?(?:e[+-]?\d+)?h\b""", RegexOption.IGNORE_CASE)
        for ((name, source) in shaders) {
            val matches = invalidHalfLiteral.findAll(source).map { it.value }.toList()
            assertTrue(
                "$name contains invalid AGSL half literal suffixes: $matches",
                matches.isEmpty()
            )
        }
    }

    @Test
    fun `every declared AGSL uniform is referenced in shader body`() {
        val uniformDecl = Regex("""uniform\s+\w+\s+(\w+)\s*;""")
        for ((name, source) in shaders) {
            val body = source.substringAfter("half4 main", missingDelimiterValue = source)
            val helpersAndBody = source.lineSequence()
                .filterNot { it.trimStart().startsWith("uniform ") }
                .joinToString("\n")
            val declared = uniformDecl.findAll(source).map { it.groupValues[1] }.toList()
            assertFalse("$name should declare uniforms", declared.isEmpty())
            assertTrue("$name should define main()", body.isNotBlank())
            for (uniformName in declared) {
                val refs = Regex("""\b${Regex.escape(uniformName)}\b""").findAll(helpersAndBody).count()
                assertTrue(
                    "$name declares unused uniform '$uniformName' (Skia strips it and setFloatUniform throws)",
                    refs >= 1
                )
            }
        }
    }
}
