package earth.worldwind

import earth.worldwind.geom.Vec2
import earth.worldwind.geom.Viewport
import kotlin.math.floor
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class PickAreaTest {
    private val viewport = Viewport(0, 0, 800, 600)

    private fun pointPick(x: Double, y: Double) = assertNotNull(PickArea.of(x, y, 0.0, 0.0, viewport))

    @Test
    fun aPointPickReadsThePixelUnderThePoint() {
        for (x in listOf(0.0, 0.5, 1.0, 399.0, 400.0, 400.4, 400.5, 400.9, 798.0, 799.0, 799.9))
            for (y in listOf(0.0, 0.5, 1.0, 299.0, 300.0, 300.4, 300.5, 300.9, 598.0, 599.0, 599.9))
                assertEquals(Vec2(floor(x) + 0.5, 599 - floor(y) + 0.5), pointPick(x, y).center, "$x, $y")
    }

    @Test
    fun aPointPickReadsThePixelUnderThePointerAtEachPixelRatio() {
        for (ratio in listOf(1.0, 1.25, 2.0)) for (css in listOf(0, 1, 7, 150, 151, 299)) {
            val x = css * ratio
            val y = css * ratio
            assertEquals(Vec2(floor(x) + 0.5, 599 - floor(y) + 0.5), pointPick(x, y).center, "$css at $ratio")
        }
    }

    @Test
    fun aPointPickReadsAPixelOnEachSideOfThePixel() {
        assertEquals(Viewport(399, 298, 3, 3), pointPick(400.7, 300.2).viewport)
    }

    @Test
    fun aPointPickAtAnEdgeIsCutWithoutMovingItsPixel() {
        assertEquals(Viewport(0, 298, 2, 3), pointPick(0.0, 300.0).viewport)
        assertEquals(Viewport(798, 298, 2, 3), pointPick(799.0, 300.0).viewport)
        assertEquals(Viewport(399, 598, 3, 2), pointPick(400.0, 0.0).viewport)
        assertEquals(Viewport(399, 0, 3, 2), pointPick(400.0, 599.0).viewport)
    }

    @Test
    fun aPointOnTheFarEdgePicksTheLastPixel() {
        assertEquals(Vec2(799.5, 0.5), pointPick(800.0, 600.0).center)
    }

    @Test
    fun aPointOutsideTheWindowPicksNothing() {
        for ((x, y) in listOf(-2.0 to 300.0, 802.0 to 300.0, 400.0 to -2.0, 400.0 to 602.0))
            assertNull(PickArea.of(x, y, 0.0, 0.0, viewport), "$x, $y")
    }

    @Test
    fun aRegionPickReadsThePixelInTheMiddleOfTheRegionFirst() {
        for (side in listOf(4.0, 5.0, 12.3, 15.0, 16.0)) for (x in listOf(400.0, 400.5, 400.9)) {
            val area = assertNotNull(PickArea.of(x - side / 2, 300.0 - side / 2, side, side, viewport))
            assertEquals(Vec2(floor(x) + 0.5, 299.5), area.center, "$x, side $side")
        }
    }

    @Test
    fun aRegionOverAnEdgeIsCutWithoutMovingItsMiddle() {
        val area = assertNotNull(PickArea.of(-6.0, 592.0, 16.0, 16.0, viewport))

        assertEquals(Viewport(0, 0, 10, 8), area.viewport)
        assertEquals(Vec2(2.5, 0.5), assertNotNull(PickArea.of(-6.0, 591.0, 17.0, 17.0, viewport)).center)
    }
}
