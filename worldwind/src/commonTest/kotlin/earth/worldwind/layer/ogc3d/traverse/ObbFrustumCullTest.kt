package earth.worldwind.layer.ogc3d.traverse

import earth.worldwind.geom.Frustum
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** [obbIntersectsFrustum] against the unit frustum (the cube [-1, 1]^3). */
class ObbFrustumCullTest {
    private val frustum = Frustum().setToUnitFrustum()

    /** centre, then half-axes X, Y, Z. */
    private fun obb(cx: Double, cy: Double, cz: Double, hx: DoubleArray, hy: DoubleArray, hz: DoubleArray) =
        doubleArrayOf(cx, cy, cz, *hx, *hy, *hz)

    @Test
    fun boxInsideIsVisible() {
        assertTrue(obbIntersectsFrustum(obb(0.0, 0.0, 0.0, d(0.5, 0.0, 0.0), d(0.0, 0.5, 0.0), d(0.0, 0.0, 0.5)), frustum))
    }

    @Test
    fun boxStraddlingAPlaneIsVisible() {
        assertTrue(obbIntersectsFrustum(obb(1.4, 0.0, 0.0, d(0.5, 0.0, 0.0), d(0.0, 0.5, 0.0), d(0.0, 0.0, 0.5)), frustum))
    }

    @Test
    fun flatBoxWhoseSphereOverlapsButBoxDoesNotIsCulled() {
        // x in [2, 3], long along y: the bounding sphere (radius ~3.04 at x = 2.5) reaches into the
        // cube, the box does not. This is the case sphere-only culling gets wrong.
        assertFalse(obbIntersectsFrustum(obb(2.5, 0.0, 0.0, d(0.5, 0.0, 0.0), d(0.0, 3.0, 0.0), d(0.0, 0.0, 0.1)), frustum))
    }

    @Test
    fun rotatedBoxTouchingTheFrustumIsVisible() {
        // Long axis along (1, 1, 0) from a centre outside the cube; the box's end reaches inside.
        val s = 3.0 / kotlin.math.sqrt(2.0)
        val t = 0.1 / kotlin.math.sqrt(2.0)
        assertTrue(obbIntersectsFrustum(obb(2.0, 2.0, 0.0, d(s, s, 0.0), d(-t, t, 0.0), d(0.0, 0.0, 0.1)), frustum))
    }

    @Test
    fun aBoxJustOutsideIsVisibleWhenItsContentReachesPastIt() {
        // x in [1.1, 1.3]: outside the cube by 0.1, so splats reaching 0.15 past their box still show.
        val box = obb(1.2, 0.0, 0.0, d(0.1, 0.0, 0.0), d(0.0, 0.5, 0.0), d(0.0, 0.0, 0.5))
        assertFalse(obbIntersectsFrustum(box, frustum))
        assertTrue(obbIntersectsFrustum(box, frustum, margin = 0.15))
        assertFalse(obbIntersectsFrustum(box, frustum, margin = 0.05))
    }

    private fun d(x: Double, y: Double, z: Double) = doubleArrayOf(x, y, z)
}
