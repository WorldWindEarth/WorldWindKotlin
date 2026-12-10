package earth.worldwind.render.oit

import earth.worldwind.render.batch.quad.QuadBatchProgram
import earth.worldwind.render.program.AbstractShaderProgram
import earth.worldwind.render.program.BasicShaderProgram
import earth.worldwind.render.program.BasicTextureProgram
import earth.worldwind.render.program.OitCompositeProgram
import earth.worldwind.render.program.TriangleShaderProgram
import earth.worldwind.render.program.TriangleShaderProgramShadow
import earth.worldwind.util.kgl.translateLegacyGlslToGles3
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class OitShaderTest {
    @Test
    fun theWeightSumsStayInHalfFloatRangeForDenseStacks() {
        val oit = OitShader.fragmentSource("void main() { gl_FragColor = vec4(1.0); }")
        assertTrue("clamp(10.0 / (1e-5 + d * d * d), ${OitShader.MIN_WEIGHT}, ${OitShader.MAX_WEIGHT})" in oit)
        // Overlapping opaque-alpha fragments at the largest weight before a sum reaches infinity.
        val fragments = (OitShader.HALF_MAX / OitShader.MAX_WEIGHT).toInt()
        assertTrue(fragments >= 512, "only $fragments fragments")
    }

    @Test
    fun rewritesMainAndFragColor() {
        val source = """
            precision mediump float;
            uniform vec4 color;
            void main() {
                gl_FragColor = color;
                gl_FragColor.rgb *= 0.5;
            }
        """.trimIndent()
        val oit = OitShader.fragmentSource(source)
        assertFalse("gl_FragColor" in oit)
        assertEquals(1, Regex("""void\s+main\s*\(""").findAll(oit).count())
        assertTrue("void wwOitMain()" in oit)
        assertTrue("wwOitColor.rgb *= 0.5;" in oit)
        assertTrue("layout(location = 0) out vec4 wwOitAccum;" in oit)
        assertTrue("layout(location = 1) out vec4 wwOitReveal;" in oit)
        // Declarations precede the renamed main, which the new main calls.
        assertTrue(oit.indexOf("vec4 wwOitColor;") < oit.indexOf("void wwOitMain()"))
        assertTrue(oit.indexOf("void wwOitMain()") < oit.indexOf("wwOitMain();"))
    }

    @Test
    fun rejectsSourceWithoutMain() {
        assertFailsWith<IllegalStateException> { OitShader.fragmentSource("void other() {}") }
    }

    @Test
    fun programsMakeOneOitVariantOfTheirOwnConfiguration() {
        val program = TriangleShaderProgramShadow()
        val variant = program.oitVariant
        assertTrue(variant is TriangleShaderProgram && variant.isOitVariant)
        assertFalse(program.isOitVariant)
        assertNotSame<AbstractShaderProgram?>(program, variant)
        assertSame(variant, program.oitVariant, "created once")
        assertEquals(sourcesOf(program), sourcesOf(variant), "same configuration (shadow receiver)")
        assertNull(OitCompositeProgram().oitVariant, "programs without a variant")
    }

    /**
     * The OIT variant of every program that has one survives the GLES 3 translation the Android and iOS backends
     * apply: no legacy output is injected next to the two OIT outputs, and the fragment stage's floats are high
     * precision, as the vertex stage's, so uniforms both stages declare link (ES 3.00 drivers refuse mismatched
     * precisions). The translated sources are written to `build/oit-shaders` for an offline compile check (`glslc`).
     */
    @Test
    fun programVariantsTranslateToGles3() {
        val programs = listOf(
            TriangleShaderProgram(), TriangleShaderProgramShadow(), BasicTextureProgram(),
            BasicTextureProgram(shadowsEnabled = true), BasicShaderProgram(), QuadBatchProgram(),
        )
        val out = File("build/oit-shaders").apply { mkdirs() }
        for ((i, program) in programs.withIndex()) {
            val (vertex, fragment) = sourcesOf(program.oitVariant!!)
            val prefix = "#version 300 es\n"
            val fs = translateLegacyGlslToGles3(prefix + OitShader.fragmentSource(fragment), isVertex = false)
            val vs = translateLegacyGlslToGles3(prefix + vertex, isVertex = true)
            val name = "${program::class.simpleName}$i"
            assertFalse("gl_FragColor" in fs, name)
            assertFalse("_wwFragColor" in fs, "$name: legacy output injected beside the OIT outputs")
            assertTrue("wwOitAccum" in fs && "wwOitReveal" in fs, name)
            val firstUniform = fs.indexOf("uniform ")
            val precision = Regex("precision (\\w+) float;").findAll(fs.substring(0, firstUniform)).lastOrNull()
            assertEquals("highp", precision?.groupValues?.get(1), "$name: uniforms shared with the vertex stage")
            File(out, "$name.frag").writeText(fs)
            File(out, "$name.vert").writeText(vs)
        }
    }

    private fun sourcesOf(program: AbstractShaderProgram): Pair<String, String> {
        val getter = AbstractShaderProgram::class.java.getDeclaredMethod("getProgramSources")
        getter.isAccessible = true
        @Suppress("UNCHECKED_CAST")
        val sources = getter.invoke(program) as Array<String>
        return sources[0] to sources[1]
    }
}
