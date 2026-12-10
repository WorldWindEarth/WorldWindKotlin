package earth.worldwind.render.oit

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Checks when the OIT targets are made again for a new viewport size: when outgrown, or well over twice its area. */
class OitTargetsTest {
    @Test
    fun targetsServeViewportsUpToHalfTheirArea() {
        assertTrue(OitTargets.fits(1920, 1080, 1920, 1080), "the same size")
        assertTrue(OitTargets.fits(1920, 1080, 1900, 1070), "a few pixels smaller")
        assertTrue(OitTargets.fits(1920, 1080, 1358, 764), "just over half the area")
    }

    @Test
    fun targetsAreMadeAgainWhenOutgrown() {
        assertFalse(OitTargets.fits(1920, 1080, 1921, 1080))
        assertFalse(OitTargets.fits(1920, 1080, 1000, 1081))
    }

    @Test
    fun targetsAreMadeAgainForAMuchSmallerViewport() {
        assertFalse(OitTargets.fits(3840, 2160, 1920, 1080), "4K down to full HD: a quarter of the area")
        assertFalse(OitTargets.fits(1920, 1080, 1280, 720))
    }
}
