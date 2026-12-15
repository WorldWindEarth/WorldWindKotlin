package earth.worldwind.layer.clouds

import earth.worldwind.layer.atmosphere.scattering.AtmosphereParameters
import kotlin.test.*

class CloudShadersTest {
    private val sources = listOf(
        CloudProgram.VERTEX_SOURCE, CloudProgram.fragmentSource(AtmosphereParameters()),
        CloudNoiseProgram.VERTEX_SOURCE, CloudNoiseProgram.FRAGMENT_SOURCE,
        CloudTerrainProgram.VERTEX_SOURCE, CloudTerrainProgram.FRAGMENT_SOURCE,
        CloudCompositeProgram.VERTEX_SOURCE, CloudCompositeProgram.FRAGMENT_SOURCE,
        CloudProgram.fragmentSource(AtmosphereParameters(), CloudShadowProgram.MAIN), CloudShadowCompositeProgram.FRAGMENT_SOURCE
    )

    @Test
    fun shaderSourcesAreAscii() {
        for (source in sources) assertTrue(source.all { it.code < 128 })
    }

    @Test
    fun floatConstantsHaveADecimalPoint() {
        // Kotlin/JS writes a whole Double without one, and GLSL ES takes no int for a float.
        for (source in sources) assertFalse(Regex("const float \\w+ = -?\\d+;").containsMatchIn(source))
    }

    @Test
    fun shadowsAreMarchedFromTheAltitudeOfTheGroundAndNotOfTheEye() {
        assertTrue("ShellSegment(point, Altitude(place), sunDirection" in CloudShadowProgram.MAIN)
    }

    @Test
    fun theMarchLooksUpItsNoiseOnlyWithAStatedMipLevel() {
        // In a loop, a GPU has no derivatives to pick a mip level by: what texture() gives there is undefined.
        val march = CloudProgram.fragmentSource(AtmosphereParameters()).substringAfter("float CloudDensity")

        assertFalse(Regex("\\btexture\\(noiseTexture").containsMatchIn(march))
    }

    @Test
    fun aHigherQualityMarchesMoreRaysInMoreAndShorterSteps() {
        val qualities = CloudLayer.Quality.entries

        assertEquals(qualities.sortedBy { it.steps }, qualities)
        assertEquals(qualities.sortedByDescending { it.shortestStep }, qualities)
        assertEquals(qualities.sortedByDescending { it.raySize }, qualities)
    }
}
