package earth.worldwind.draw

import earth.worldwind.geom.Sector
import kotlin.test.Test
import kotlin.test.assertEquals

class SurfaceLineProportionsTest {
    @Test
    fun aTileOnTheEquatorKeepsItsWidth() {
        val sector = Sector.fromDegrees(-0.5, 10.0, 1.0, 1.0)

        assertEquals(512f, DrawableSurfaceShape.groundScreenWidth(512, 512, sector), 0.01f)
    }

    @Test
    fun aTileAtSixtyDegreesIsHalfAsWideOnTheGround() {
        val sector = Sector.fromDegrees(59.5, 10.0, 1.0, 1.0)

        assertEquals(256f, DrawableSurfaceShape.groundScreenWidth(512, 512, sector), 0.1f)
    }

    @Test
    fun aTileTwiceAsWideInLongitudeIsTwiceAsWideOnTheGround() {
        val sector = Sector.fromDegrees(-0.5, 10.0, 1.0, 2.0)

        assertEquals(1024f, DrawableSurfaceShape.groundScreenWidth(512, 512, sector), 0.01f)
    }
}
