package earth.worldwind.sensor

import earth.worldwind.geom.Angle
import earth.worldwind.geom.Sector
import earth.worldwind.globe.Globe
import earth.worldwind.globe.elevation.coverage.AbstractElevationCoverage
import earth.worldwind.globe.geoid.Geoid
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals

/** The elevation tile cache on its own: its grid of tiles around the antimeridian, and its reads when they are cancelled. */
class DemTileCacheTest {
    private object NoGeoid : Geoid {
        override val displayName = "none"
        override fun getOffset(latitude: Angle, longitude: Angle) = 0f
    }

    private class FlatCoverage(val height: Float) : AbstractElevationCoverage() {
        override fun clear() {}
        override fun doGetElevation(latitude: Angle, longitude: Angle, retrieve: Boolean) = height
        override fun doGetElevationGrid(gridSector: Sector, gridWidth: Int, gridHeight: Int, result: FloatArray) =
            result.fill(height, 0, gridWidth * gridHeight)
        override fun doGetElevationLimits(sector: Sector, result: FloatArray) {}
    }

    private fun flatGlobe() = Globe(geoid = NoGeoid).apply { elevationModel.addCoverage(FlatCoverage(500f)) }

    @Test
    fun tileColumnsWrapAroundTheAntimeridian() = runBlocking {
        val tiles = DemTileCache(flatGlobe(), this, resolutionMeters = 30.0)
        val last = tiles.columnOf(179.999)
        assertEquals(0, tiles.columnOf(-180.0))
        assertEquals(0, tiles.columnOf(180.0))
        assertEquals(last, tiles.columnOf(-180.001))
        assertEquals(tiles.columnOf(10.0), tiles.columnOf(10.0 + 720.0))
        assertContentEquals(intArrayOf(last, 0), tiles.columnsOf(179.99, 180.01))
        assertContentEquals(intArrayOf(last, 0), tiles.columnsOf(-180.01, -179.99))
        val all = tiles.columnsOf(-400.0, 400.0)
        assertEquals(last + 1, all.size, "a span past the full circle gives each column once")
        assertEquals(all.size, all.toSet().size)
    }

    @Test
    fun readsCancelledBeforeTheyStartDoNotBlockLaterOnes() = runBlocking {
        val tiles = DemTileCache(flatGlobe(), this, resolutionMeters = 30.0)
        // As many as may run at once, cancelled in the same turn, before any is dispatched
        repeat(tiles.maxConcurrentFetches) { tiles.tile(100, it) }
        assertEquals(tiles.maxConcurrentFetches, tiles.pendingFetches)
        tiles.clear()
        assertEquals(0, tiles.pendingFetches, "a cancelled read gives its slot back")
        withTimeout(30_000) { while (tiles.tile(100, 0) == null) delay(5) }
        assertEquals(0, tiles.pendingFetches)
    }
}
