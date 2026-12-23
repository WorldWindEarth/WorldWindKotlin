package earth.worldwind.layer.ogc3d.content

import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Splats are stored most opaque first, so the shadow pass draws the ones the colour pass draws as one range. */
class GaussianContentAlphaOrderTest {
    /** Alpha bytes per splat; splat i sits at x = i. */
    private val alphas = intArrayOf(20, 255, 5, 13)

    private val content = GaussianContent(rtcCenter = null).apply {
        val count = alphas.size
        prepareGaussianContent(
            GaussianPayload(
                splatCount = count,
                centers = FloatArray(count * 3) { if (it % 3 == 0) (it / 3).toFloat() else 0f },
                scales = FloatArray(count * 3) { 0.1f * (it + 1) },
                rotations = FloatArray(count * 4) { if (it % 4 == 3) 1f else 0f },
                opacities = FloatArray(count) { alphas[it] / 255f },
                rgba = ByteArray(count * 4) { if (it % 4 == 3) alphas[it / 4].toByte() else -1 },
            ),
            contentUri = "tile.spz",
        )
    }

    @Test fun onlySplatsAboveTheCutoffAreCounted() {
        assertEquals(4, content.splatCount)
        assertEquals(3, content.visibleSplatCount(0.05f)) // bytes above 12.75: 255, 20, 13
        assertEquals(4, content.visibleSplatCount(0.01f))
        assertEquals(1, content.visibleSplatCount(0.5f))
    }

    @Test fun theSplatsAboveTheCutoffComeFirst() {
        val first = List(content.visibleSplatCount(0.05f)) { storedX(it) }
        assertEquals(setOf(0, 1, 3), first.map { kotlin.math.round(it).toInt() }.toSet())
        assertTrue(abs(storedX(3) - 2.0) < 1e-3, "the faint splat comes last")
    }

    @Test fun theLargestScaleIsKept() {
        assertEquals(1.2f, content.maxSplatScale, 1e-6f)
    }

    private fun storedX(slot: Int): Double {
        val q = content.centerArrayQ!![slot * 3].toInt() + 32768
        return q * content.qScaleX.toDouble()
    }
}
