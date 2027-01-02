package earth.worldwind.globe.terrain

import earth.worldwind.geom.Angle
import earth.worldwind.geom.Camera
import earth.worldwind.geom.Location
import earth.worldwind.geom.Sector
import earth.worldwind.globe.Globe
import earth.worldwind.globe.elevation.ElevationModel
import earth.worldwind.globe.elevation.coverage.AbstractElevationCoverage
import earth.worldwind.globe.geoid.Geoid
import earth.worldwind.render.RenderContext
import earth.worldwind.util.LevelSet
import kotlin.math.sqrt
import kotlin.test.Test
import kotlin.test.assertEquals

/** Skirts hang a few grid cells under the edge, and down to the ground of a lower neighbour. */
class TerrainTileSkirtTest {
    /** Ground at [plateau] meters west of [cliffLongitude] and at sea level east of it, as with no elevation there. */
    private class CliffCoverage(val plateau: Float, val cliffLongitude: Double) : AbstractElevationCoverage() {
        override fun clear() {}
        override fun doGetElevation(latitude: Angle, longitude: Angle, retrieve: Boolean) = height(longitude.inDegrees)
        override fun doGetElevationGrid(gridSector: Sector, gridWidth: Int, gridHeight: Int, result: FloatArray) {
            for (r in 0 until gridHeight) for (c in 0 until gridWidth) {
                val lon = gridSector.minLongitude.inDegrees + gridSector.deltaLongitude.inDegrees * c / (gridWidth - 1)
                result[r * gridWidth + c] = height(lon)
            }
        }
        override fun doGetElevationLimits(sector: Sector, result: FloatArray) { result[0] = 0f; result[1] = plateau }
        fun height(lon: Double) = if (lon <= cliffLongitude + 1e-9) plateau else 0f
    }

    private object NoGeoid : Geoid {
        override val displayName = "None"
        override fun getOffset(latitude: Angle, longitude: Angle) = 0f
    }

    private class SkirtTile(sector: Sector, level: earth.worldwind.util.Level) : TerrainTile(sector, level, 0, 0) {
        /** Distance from the skirt vertex at [skirtRow], [skirtCol] to the edge vertex above it, in meters. */
        fun skirtLength(skirtRow: Int, skirtCol: Int, edgeRow: Int, edgeCol: Int): Double {
            val cols = level.tileWidth + 2
            val s = (skirtRow * cols + skirtCol) * 3
            val e = (edgeRow * cols + edgeCol) * 3
            val dx = (points[s] - points[e]).toDouble()
            val dy = (points[s + 1] - points[e + 1]).toDouble()
            val dz = (points[s + 2] - points[e + 2]).toDouble()
            return sqrt(dx * dx + dy * dy + dz * dz)
        }
    }

    private val fullSphere = Sector().setFullSphere()
    private val levelSet = LevelSet(fullSphere, fullSphere, Location.fromDegrees(0.1, 0.1), 1, 32, 32)
    private val sector = Sector.fromDegrees(48.0, 37.0, 0.1, 0.1)
    private val cell = sector.deltaLatitude.inRadians * Globe().equatorialRadius / 31

    private fun prepare(tile: TerrainTile, coverage: CliffCoverage, ve: Double = 1.0) =
        tile.prepare(renderContext(coverage, ve))

    private fun renderContext(coverage: CliffCoverage, ve: Double = 1.0): RenderContext {
        val globe = Globe(geoid = NoGeoid).also {
            it.elevationModel = ElevationModel().also { model -> model.addCoverage(coverage) }
            it.verticalExaggeration = ve
        }
        val rc = RenderContext().also { it.camera = Camera() }
        rc.globe = globe
        rc.globeState = globe.state
        rc.elevationModelTimestamp = globe.elevationModel.timestamp
        return rc
    }

    @Test
    fun testSkirtHangsFourCellsUnderFlatGround() {
        val tile = SkirtTile(sector, levelSet.firstLevel)
        prepare(tile, CliffCoverage(plateau = 300f, cliffLongitude = 90.0))
        assertEquals(4 * cell, tile.skirtLength(0, 5, 1, 5), 0.05) // south
        assertEquals(4 * cell, tile.skirtLength(33, 5, 32, 5), 0.05) // north
        assertEquals(4 * cell, tile.skirtLength(5, 0, 5, 1), 0.05) // west
        assertEquals(4 * cell, tile.skirtLength(5, 33, 5, 32), 0.05) // east
    }

    @Test
    fun testSkirtReachesTheGroundOfALowerNeighbour() {
        val tile = SkirtTile(sector, levelSet.firstLevel)
        prepare(tile, CliffCoverage(plateau = 1000f, cliffLongitude = sector.maxLongitude.inDegrees))
        assertEquals(1000 + 4 * cell, tile.skirtLength(5, 33, 5, 32), 0.05) // east, over the cliff
        assertEquals(4 * cell, tile.skirtLength(5, 0, 5, 1), 0.05) // west, on the plateau
    }

    @Test
    fun testSkirtScalesWithVerticalExaggeration() {
        val tile = SkirtTile(sector, levelSet.firstLevel)
        prepare(tile, CliffCoverage(plateau = 1000f, cliffLongitude = sector.maxLongitude.inDegrees), ve = 2.0)
        assertEquals(2 * (1000 + 4 * cell), tile.skirtLength(5, 33, 5, 32), 0.1)
    }

    @Test
    fun testChangedSkirtDepthIsApplied() {
        val tile = SkirtTile(sector, levelSet.firstLevel)
        val rc = renderContext(CliffCoverage(plateau = 300f, cliffLongitude = 90.0))
        tile.prepare(rc)
        tile.skirtDepth = 1.0
        tile.prepare(rc)
        assertEquals(cell, tile.skirtLength(0, 5, 1, 5), 0.05)
    }
}
