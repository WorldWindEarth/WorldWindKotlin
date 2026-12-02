package earth.worldwind.sensor

import earth.worldwind.geom.Angle
import earth.worldwind.geom.Angle.Companion.degrees
import earth.worldwind.geom.Position
import earth.worldwind.geom.Sector
import earth.worldwind.globe.Globe
import earth.worldwind.globe.elevation.coverage.AbstractElevationCoverage
import earth.worldwind.globe.geoid.Geoid
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.sqrt
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * The viewshed over synthetic terrain: flat ground, a single ridge, a ridge with a taller hill
 * beyond, a valley, a slope facing away, and the horizon of a flat plane, each checked at known
 * distances along the sensor's own azimuth, plus the contour tracing on its own.
 */
class ViewshedTest {
    private val lat0 = 46.19
    private val lon0 = -122.19
    private val plain = 500.0

    private object NoGeoid : Geoid {
        override val displayName = "none"
        override fun getOffset(latitude: Angle, longitude: Angle) = 0f
    }

    private class FunctionCoverage(val height: (lat: Double, lon: Double) -> Double) : AbstractElevationCoverage() {
        override fun clear() {}
        override fun doGetElevation(latitude: Angle, longitude: Angle, retrieve: Boolean) =
            height(latitude.inDegrees, longitude.inDegrees).toFloat()
        override fun doGetElevationGrid(gridSector: Sector, gridWidth: Int, gridHeight: Int, result: FloatArray) {
            val dLat = gridSector.deltaLatitude.inDegrees / (gridHeight - 1)
            val dLon = gridSector.deltaLongitude.inDegrees / (gridWidth - 1)
            for (r in 0 until gridHeight) for (c in 0 until gridWidth) {
                result[r * gridWidth + c] = height(
                    gridSector.minLatitude.inDegrees + r * dLat, gridSector.minLongitude.inDegrees + c * dLon
                ).toFloat()
            }
        }
        override fun doGetElevationLimits(sector: Sector, result: FloatArray) {}
    }

    private fun globeWith(height: (Double, Double) -> Double) = Globe(geoid = NoGeoid).apply {
        elevationModel.addCoverage(FunctionCoverage(height))
    }

    /** Metres north of the sensor. */
    private fun north(lat: Double) = (lat - lat0) * 111_320.0

    /** A ridge running east-west, [distance] metres north of the sensor, [height] metres above the plain. */
    private fun ridge(distance: Double, height: Double, sigma: Double = 150.0): (Double, Double) -> Double = { lat, _ ->
        val d = north(lat) - distance
        plain + height * exp(-d * d / (2 * sigma * sigma))
    }

    /** A sensor looking north from [altitude] metres above the plain. */
    private fun sensor(altitude: Double, depression: Double = 5.0, range: Double = 4000.0, hFov: Double = 60.0, vFov: Double = 40.0) =
        Sensor(
            position = Position.fromDegrees(lat0, lon0, plain + altitude),
            azimuth = 0.0.degrees, depression = depression.degrees,
            horizontalFov = hFov.degrees, verticalFov = vFov.degrees, maxRange = range,
        )

    /** The viewshed once every tile under the sensor is loaded. */
    private suspend fun solve(globe: Globe, sensor: Sensor): Viewshed = runBlocking {
        val solver = ViewshedSolver(DemTileCache(globe, this, resolutionMeters = 30.0))
        var input = solver.prepare(sensor)
        while (!input.isComplete) {
            delay(5)
            input = solver.prepare(sensor)
        }
        solver.sweep(input)
    }

    /** Whether the ground [distance] metres along the sensor's azimuth is seen. */
    private fun Viewshed.seenAt(distance: Double): Boolean {
        val column = ((sensor.azimuth.inRadians - startAzimuth) / columnAngle).toInt().coerceIn(0, columns - 1)
        val bin = (distance / binLength).toInt().coerceIn(0, bins - 1)
        return seen[column * bins + bin]
    }

    @Test
    fun flatGroundIsSeenToTheRangeInOneRegion() = runBlocking {
        val viewshed = solve(globeWith { _, _ -> plain }, sensor(altitude = 100.0, depression = 10.0))
        assertTrue(viewshed.isComplete)
        assertEquals(1, viewshed.regions.size, "one region")
        assertTrue(viewshed.seenAt(500.0) && viewshed.seenAt(2000.0) && viewshed.seenAt(3500.0))
        // No gaps along the axis once the frame's near edge is passed
        val column = ((viewshed.sensor.azimuth.inRadians - viewshed.startAzimuth) / viewshed.columnAngle).toInt()
        val run = (0 until viewshed.bins).map { viewshed.seen[column * viewshed.bins + it] }
        val first = run.indexOf(true)
        val last = run.lastIndexOf(true)
        assertTrue(first >= 0 && (first..last).all { run[it] }, "seen cells along the axis are contiguous")
    }

    @Test
    fun aRidgeHidesTheGroundBehindIt() = runBlocking {
        val viewshed = solve(globeWith(ridge(distance = 1500.0, height = 300.0)), sensor(altitude = 2.0, depression = 0.0))
        assertTrue(viewshed.seenAt(1000.0), "the near slope is seen")
        assertFalse(viewshed.seenAt(2500.0), "the ground behind the crest is hidden")
        assertFalse(viewshed.seenAt(3500.0))
        assertEquals(1, viewshed.regions.size)
    }

    @Test
    fun aTallerHillBeyondTheRidgeIsASecondRegion() = runBlocking {
        val terrain: (Double, Double) -> Double = { lat, lon -> ridge(1500.0, 300.0)(lat, lon) + (ridge(3200.0, 900.0, 250.0)(lat, lon) - plain) }
        val viewshed = solve(globeWith(terrain), sensor(altitude = 2.0, depression = 0.0, vFov = 60.0))
        assertTrue(viewshed.seenAt(1000.0))
        assertFalse(viewshed.seenAt(2200.0), "the dip behind the ridge is hidden")
        assertTrue(viewshed.seenAt(3100.0), "the taller hill's face shows over the ridge")
        assertEquals(2, viewshed.regions.size)
    }

    @Test
    fun aValleyShowsItsFarSlopeFromTheRim() = runBlocking {
        val valley: (Double, Double) -> Double = { lat, _ ->
            val d = north(lat) - 1200.0
            plain - 250.0 * exp(-d * d / (2 * 400.0 * 400.0))
        }
        // High enough over the rim: from lower down the near slope's shoulder hides the floor, rightly
        val viewshed = solve(globeWith(valley), sensor(altitude = 150.0, depression = 15.0, vFov = 50.0))
        assertTrue(viewshed.seenAt(600.0), "the near slope going down")
        assertTrue(viewshed.seenAt(1900.0), "the far slope coming up")
        assertTrue(viewshed.seenAt(1200.0), "the floor, from above the rim")
    }

    @Test
    fun aSlopeFacingAwayHidesEverythingPastItsCrest() = runBlocking {
        val hill: (Double, Double) -> Double = { lat, _ ->
            val d = north(lat)
            plain + if (d < 800.0) d * 0.25 else 200.0 - (d - 800.0) * 0.1
        }
        val viewshed = solve(globeWith(hill), sensor(altitude = 2.0, depression = 0.0, vFov = 60.0))
        assertTrue(viewshed.seenAt(500.0), "the slope facing the sensor")
        assertFalse(viewshed.seenAt(1500.0), "the far side of the crest")
        assertFalse(viewshed.seenAt(3000.0))
    }

    @Test
    fun theHorizonCutsAFlatPlaneWhereTheCurvatureSays() = runBlocking {
        val viewshed = solve(globeWith { _, _ -> plain }, sensor(altitude = 2.0, depression = 0.0, range = 20_000.0, vFov = 60.0))
        val horizon = sqrt(2 * 6_371_000.0 * 2.0) // about 5 km for a 2 m eye
        assertTrue(viewshed.seenAt(horizon * 0.6), "well inside the horizon")
        assertFalse(viewshed.seenAt(horizon * 1.6), "well beyond it")
    }

    @Test
    fun theSameInputGivesTheSameViewshed() = runBlocking {
        val globe = globeWith(ridge(1500.0, 300.0))
        val a = solve(globe, sensor(altitude = 20.0))
        val b = solve(globe, sensor(altitude = 20.0))
        assertContentEquals(a.seen, b.seen)
        assertEquals(a.regions, b.regions)
    }

    @Test
    fun contoursCloseAroundSeenCellsAndDropASingleCell() {
        val columns = 6
        val bins = 6
        val margin = FloatArray(columns * bins) { -1f }
        for (c in 1..2) for (b in 1..2) margin[c * bins + b] = 1f          // a 2 × 2 block
        margin[4 * bins + 4] = 1f                                           // a lone cell
        val rings = ViewshedSolver.contours(margin, columns, bins)
        assertEquals(1, rings.size, "the block gives one ring, the lone cell none")
        val ring = rings.single()
        assertTrue(ring.size >= 8)
        assertTrue(ring.all { (x, y) -> x in 0.5..3.5 && y in 0.5..3.5 }, "the ring sits around the block")
    }

    @Test
    fun contoursRunStraightWhereTheMarginDoes() {
        val columns = 8
        val bins = 8
        // Zero along the diagonal: seen below it, hidden on and above it
        val margin = FloatArray(columns * bins) { index -> (index / bins - index % bins).toFloat() }
        val ring = ViewshedSolver.contours(margin, columns, bins).single()
        val interior = ring.filter { (x, y) -> x in 0.5..columns - 0.5 && y in 0.5..bins - 0.5 }
        assertTrue(interior.size >= columns - 2)
        assertTrue(interior.all { (x, y) -> abs(x - y) < 1e-9 }, "every crossing lies on the diagonal, not on a cell edge's middle")
    }

    /** The mask's value, 0 to 255, at the cell [distance] metres along the sensor's azimuth. */
    private fun ViewshedMask.valueAt(viewshed: Viewshed, distance: Double): Int {
        val column = ((viewshed.sensor.azimuth.inRadians - startAzimuth) / (span / columns)).toInt().coerceIn(0, columns - 1)
        val bin = (distance / (reach / bins)).toInt().coerceIn(0, bins - 1)
        return data[4 * ((bin + 1) * width + (column + 1))].toInt() and 0xFF
    }

    @Test
    fun aMaskSampledByBlocksLaysEachTexelOverItsOwnCells() = runBlocking {
        val viewshed = solve(globeWith(ridge(1500.0, 300.0)), sensor(altitude = 20.0))
        val kept = ViewshedMask.maxTexels
        try {
            // Few enough texels that the grid is not a whole number of blocks either way
            var mask: ViewshedMask
            var step: Int
            var texels = viewshed.columns * viewshed.bins / 8
            do {
                ViewshedMask.maxTexels = texels--
                mask = ViewshedMask.of(viewshed)
                step = (viewshed.columns + mask.columns - 1) / mask.columns
            } while (viewshed.columns % step == 0 || viewshed.bins % step == 0)
            assertTrue(step > 1)
            assertEquals(viewshed.columnAngle * step, mask.span / mask.columns, 1e-12, "a texel column is a block of columns wide")
            assertEquals(viewshed.binLength * step, mask.reach / mask.bins, 1e-9, "a texel bin is a block of bins long")
            assertTrue(mask.span > viewshed.columnAngle * viewshed.columns && mask.reach > viewshed.binLength * viewshed.bins)
            assertTrue(mask.valueAt(viewshed, 1000.0) < 128, "in front of the ridge the mask is clear")
            assertTrue(mask.valueAt(viewshed, 2500.0) >= 128, "behind the ridge the mask is hidden")
        } finally {
            ViewshedMask.maxTexels = kept
        }
    }

    @Test
    fun flatGroundHidesNothingAndHasNoTerrainEdges() = runBlocking {
        val viewshed = solve(globeWith { _, _ -> plain }, sensor(altitude = 100.0, depression = 10.0))
        assertTrue(viewshed.terrainEdges.isEmpty(), "no edge is made by terrain on a plane")
        assertTrue(viewshed.hiddenMargin.all { it <= 0f }, "no cell is hidden")
        val mask = viewshed.hiddenMask()
        assertTrue(mask.valueAt(viewshed, 2000.0) < 128 && mask.valueAt(viewshed, 3500.0) < 128)
    }

    @Test
    fun aRidgeHidesTheGroundBehindItByTerrainAndMakesTerrainEdges() = runBlocking {
        val viewshed = solve(globeWith(ridge(1500.0, 300.0)), sensor(altitude = 20.0))
        assertFalse(viewshed.seenAt(2500.0))
        assertTrue(viewshed.terrainEdges.isNotEmpty(), "the ridge's shadow has a boundary of its own")
        val hidden = viewshed.hiddenMargin.indices.filter { viewshed.hiddenMargin[it] > 0f }
        assertTrue(hidden.isNotEmpty(), "ground behind the ridge is hidden")
        assertTrue(hidden.all { !viewshed.seen[it] && viewshed.limiter[it] == Viewshed.LIMIT_TERRAIN },
            "every hidden cell is unseen because of nearer ground, not the frame or the range")
        val mask = viewshed.hiddenMask()
        assertTrue(mask.valueAt(viewshed, 1000.0) < 128, "in front of the ridge the mask is clear")
        assertTrue(mask.valueAt(viewshed, 2500.0) >= 128, "behind the ridge the mask is hidden")
        // The terrain edges run along the shadow's near boundary, well inside the range
        val maxReach = viewshed.binLength * viewshed.bins
        assertTrue(viewshed.terrainEdges.flatten().all { position ->
            north(position.latitude.inDegrees) < maxReach - viewshed.binLength
        }, "no terrain edge lies at the range")
    }

    @Test
    fun terrainRunsKeepTheSegmentsNearerGroundMakesAndReachTheFrame() {
        fun c(x: Double, terrain: Boolean) = Crossing(x, 0.0, terrain)
        // A ring of four crossings: two made by terrain, two by the frame
        val ring = listOf(c(0.0, true), c(1.0, true), c(2.0, false), c(3.0, false))
        val runs = ViewshedSolver.terrainRuns(listOf(ring))
        assertEquals(1, runs.size)
        // 3 -> 0 -> 1 -> 2: the segment on the frame between 2 and 3 is left out
        assertEquals(listOf(3.0, 0.0, 1.0, 2.0), runs.single().map { it.column })
        // A ring made by terrain all round comes back closed
        val closed = ViewshedSolver.terrainRuns(listOf(listOf(c(0.0, true), c(1.0, true), c(2.0, true))))
        assertEquals(listOf(0.0, 1.0, 2.0, 0.0), closed.single().map { it.column })
        // A ring made by the frame alone gives nothing
        assertTrue(ViewshedSolver.terrainRuns(listOf(listOf(c(0.0, false), c(1.0, false), c(2.0, false)))).isEmpty())
    }

    @Test
    fun frameRunsAreTheRestOfTheRingAndJoinTheTerrainRunsExactly() {
        fun c(x: Double, terrain: Boolean) = Crossing(x, 0.0, terrain)
        val ring = listOf(c(0.0, true), c(1.0, true), c(2.0, false), c(3.0, false))
        val terrain = ViewshedSolver.terrainRuns(listOf(ring)).single()
        val frame = ViewshedSolver.frameRuns(listOf(ring)).single()
        // 2 -> 3 is the frame's: it starts where the terrain run ends and ends where it starts
        assertEquals(listOf(2.0, 3.0), frame.map { it.column })
        assertSame(terrain.last(), frame.first())
        assertSame(frame.last(), terrain.first())
        // A ring made by the frame alone comes back closed, one made by terrain alone gives nothing
        val closed = ViewshedSolver.frameRuns(listOf(listOf(c(0.0, false), c(1.0, false), c(2.0, false))))
        assertEquals(listOf(0.0, 1.0, 2.0, 0.0), closed.single().map { it.column })
        assertTrue(ViewshedSolver.frameRuns(listOf(listOf(c(0.0, true), c(1.0, true), c(2.0, true)))).isEmpty())
    }

    @Test
    fun aRidgesContourIsItsTerrainEdgesAndItsFrameEdges() = runBlocking {
        val viewshed = solve(globeWith(ridge(1500.0, 300.0)), sensor(altitude = 20.0))
        assertTrue(viewshed.frameEdges.isNotEmpty(), "the seen ground in front of the ridge is bounded by the frame too")
        val segments = { lines: List<List<Position>> -> lines.sumOf { it.size - 1 } }
        val ringSegments = viewshed.regions.sumOf { it.size }
        assertEquals(ringSegments, segments(viewshed.terrainEdges) + segments(viewshed.frameEdges),
            "every segment of every ring is in exactly one of the two")
    }

    @Test
    fun aSensorAtTheAntimeridianSeesFlatGroundOnBothSides() = runBlocking {
        for (longitude in listOf(179.99, -179.99)) {
            val sensor = Sensor(
                position = Position.fromDegrees(lat0, longitude, plain + 100.0),
                azimuth = 0.0.degrees, depression = 10.0.degrees,
                horizontalFov = 60.0.degrees, verticalFov = 40.0.degrees, maxRange = 4000.0,
            )
            val solver = ViewshedSolver(DemTileCache(globeWith { _, _ -> plain }, this, resolutionMeters = 30.0))
            var input = solver.prepare(sensor)
            withTimeout(30_000) {
                while (!input.isComplete) {
                    delay(5)
                    input = solver.prepare(sensor)
                }
            }
            val viewshed = solver.sweep(input)
            assertTrue(viewshed.isComplete, "every tile under the range is found at $longitude")
            assertEquals(1, viewshed.regions.size, "one region at $longitude")
            // The frame looks north, so its left and right halves lie on either side of the antimeridian
            val bin = (2000.0 / viewshed.binLength).toInt()
            val middle = viewshed.columns / 2
            val quarter = viewshed.columns / 4
            assertTrue(viewshed.seen[(middle - quarter) * viewshed.bins + bin], "the west half is seen at $longitude")
            assertTrue(viewshed.seen[(middle + quarter) * viewshed.bins + bin], "the east half is seen at $longitude")
        }
    }

    @Test
    fun aRangeOverMoreTilesThanTheCacheHoldsIsTruncatedAndSettles() = runBlocking {
        val globe = globeWith { _, _ -> plain }
        // The 4 km range lies over four tiles or more, the cache holds two
        val tiles = DemTileCache(globe, this, resolutionMeters = 30.0, capacity = 2)
        val engine = ViewshedEngine(tiles, this)
        val sensor = sensor(altitude = 100.0, depression = 10.0)
        var delivered = 0
        engine.add(sensor) { delivered++ }
        withTimeout(30_000) { while (engine.update()) delay(5) }
        val viewshed = engine.viewshed(sensor)!!
        assertTrue(viewshed.isTruncated)
        assertTrue(viewshed.isComplete, "complete with the tiles it can have")
        assertTrue(viewshed.seenAt(500.0), "the ground near the sensor is swept")
        // Settled: no further sweeps, and no tile pushed out and read again
        val sweeps = delivered
        val generation = tiles.generation
        repeat(10) { assertFalse(engine.update()); delay(5) }
        assertEquals(sweeps, delivered, "a truncated viewshed is not swept again")
        assertEquals(generation, tiles.generation, "its tiles stay in the cache")
        engine.clear()
    }

    @Test
    fun aRangeTheCacheHoldsIsNotTruncated() = runBlocking {
        val viewshed = solve(globeWith { _, _ -> plain }, sensor(altitude = 100.0, depression = 10.0))
        assertFalse(viewshed.isTruncated)
    }

    @Test
    fun tileColumnsWrapAroundTheAntimeridian() = runBlocking {
        val tiles = DemTileCache(globeWith { _, _ -> plain }, this, resolutionMeters = 30.0)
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
        val tiles = DemTileCache(globeWith { _, _ -> plain }, this, resolutionMeters = 30.0)
        // More than may run at once, cancelled in the same turn, before any is dispatched
        repeat(tiles.maxConcurrentFetches) { tiles.tile(100, it) }
        assertEquals(tiles.maxConcurrentFetches, tiles.pendingFetches)
        tiles.clear()
        assertEquals(0, tiles.pendingFetches, "a cancelled read gives its slot back")
        withTimeout(30_000) { while (tiles.tile(100, 0) == null) delay(5) }
        assertEquals(0, tiles.pendingFetches)
    }

    @Test
    fun theEngineSweepsOnceAndAgainOnlyForAMoveTheDataResolves() = runBlocking {
        val globe = globeWith(ridge(1500.0, 300.0))
        val engine = ViewshedEngine(globe, this, resolutionMeters = 30.0)
        val sensor = sensor(altitude = 20.0)
        var delivered = 0
        engine.add(sensor) { delivered++ }
        while (engine.update()) delay(5)
        while (delivered == 0) { engine.update(); delay(5) }
        val after = delivered
        repeat(5) { engine.update(); delay(5) }
        assertEquals(after, delivered, "a still sensor is not swept again")
        sensor.position.latitude = (lat0 + 5.0 / 111_320.0).degrees   // 5 m: less than half a cell
        repeat(5) { engine.update(); delay(5) }
        assertEquals(after, delivered, "a move the data cannot resolve is ignored")
        sensor.azimuth = 2.0.degrees   // more than a cell's angle at 4 km
        while (delivered == after) { engine.update(); delay(5) }
        assertEquals(after + 1, delivered)
        engine.clear()
    }
}
