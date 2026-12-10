package earth.worldwind.render.batch.shape

import earth.worldwind.draw.DrawableQueue
import earth.worldwind.draw.UploadQueue
import earth.worldwind.geom.AltitudeMode
import earth.worldwind.geom.Camera
import earth.worldwind.geom.Position
import earth.worldwind.geom.Sector
import earth.worldwind.globe.Globe
import earth.worldwind.globe.terrain.BasicTerrain
import earth.worldwind.layer.RenderableLayer
import earth.worldwind.render.Color
import earth.worldwind.render.RenderContext
import earth.worldwind.render.RenderResourceCache
import earth.worldwind.shape.AbstractShape
import earth.worldwind.shape.Path
import earth.worldwind.shape.Polygon
import earth.worldwind.util.NumericArray
import kotlin.math.abs
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Checks that a batching [ShapeCells] index draws static surface paths and polygons from one [SurfaceShapeBatch]
 * drawable per cell once their geometry is assembled: without rendering them on their own, with geometry equal to the
 * shapes' own, restyled without a rebuild, and rendered on their own while their geometry changes.
 */
class SurfaceShapeBatchTest {
    private class CountingPath(positions: List<Position>) : Path(positions) {
        var renders = 0

        override fun doRender(rc: RenderContext) {
            renders++
            super.doRender(rc)
        }
    }

    private class CountingPolygon(positions: List<Position>) : Polygon(positions) {
        var renders = 0

        override fun doRender(rc: RenderContext) {
            renders++
            super.doRender(rc)
        }
    }

    /** Keeps the arrays offered for upload, which the test reads instead of a GL thread. */
    private class CapturingUploads : UploadQueue() {
        fun arrays() = (0 until count).mapNotNull { entries[it]?.array }
    }

    private lateinit var rc: RenderContext
    private lateinit var uploads: CapturingUploads

    private var savedAssemblyTime = 0L

    @BeforeTest
    fun setUp() {
        // The per-frame assembly time budget is reset only by a full RenderContext reset, which these frames skip:
        // a slow first assembly (a cold JIT) would otherwise spend it for the whole test, and later shapes never
        // assemble.
        savedAssemblyTime = RenderContext.maxAssemblyTimeMillis
        RenderContext.maxAssemblyTimeMillis = 1_000_000L
        val globe = Globe()
        rc = RenderContext()
        // Batching frames always have an OIT pass (see RenderableLayer).
        rc.isOitAvailable = true
        rc.globe = globe
        rc.globeState = globe.state
        rc.camera = Camera()
        rc.viewport.set(0, 0, 1000, 1000)
        rc.terrain = BasicTerrain(emptyList(), Sector.fromDegrees(45.0, 25.0, 10.0, 10.0), null)
        rc.renderResourceCache = RenderResourceCache()
        rc.currentLayer = RenderableLayer()
        rc.frustum.setToUnitFrustum()
        for (plane in rc.frustum.planes) plane.distance = 1.0e8
    }

    private fun surfacePath() = CountingPath(
        listOf(Position.fromDegrees(50.40, 30.40, 0.0), Position.fromDegrees(50.50, 30.60, 0.0))
    ).apply {
        altitudeMode = AltitudeMode.CLAMP_TO_GROUND
        isFollowTerrain = true
    }

    private fun surfacePolygon() = CountingPolygon(
        listOf(
            Position.fromDegrees(50.30, 30.30, 0.0), Position.fromDegrees(50.30, 30.50, 0.0),
            Position.fromDegrees(50.45, 30.50, 0.0)
        )
    ).apply {
        altitudeMode = AltitudeMode.CLAMP_TO_GROUND
        isFollowTerrain = true
    }

    @AfterTest
    fun tearDown() {
        RenderContext.maxAssemblyTimeMillis = savedAssemblyTime
    }

    /** Renders one frame into a fresh queue and returns the batch drawables it holds. */
    private fun frame(cells: ShapeCells, shapes: List<AbstractShape>): List<DrawableSurfaceShapeBatch> {
        val queue = DrawableQueue()
        rc.drawableQueue = queue
        // A new, equal State per frame, as WorldWind sets it.
        rc.globeState = rc.globe.state
        // One upload queue for the whole test: nothing uploads it, so a chunk waits for its first upload to finish
        // instead of offering the same data again each frame.
        if (!::uploads.isInitialized) uploads = CapturingUploads()
        rc.uploadQueue = uploads
        cells.beginFrame(rc)
        for (shape in shapes) cells.render(rc, shape)
        cells.endFrame(rc)
        return (0 until queue.count).mapNotNull { queue.getDrawable(it) as? DrawableSurfaceShapeBatch }
    }

    /** Frames until the shapes are assembled, placed and built into their cell's batch. */
    private fun settle(cells: ShapeCells, shapes: List<AbstractShape>) = repeat(3) { frame(cells, shapes) }

    @Test
    fun staticSurfaceShapesDrawFromOneBatchDrawable() {
        val cells = ShapeCells()
        val polygon = surfacePolygon()
        val path = surfacePath()
        settle(cells, listOf(polygon, path))
        val polygonRenders = polygon.renders
        val pathRenders = path.renders

        val batches = frame(cells, listOf(polygon, path))
        assertEquals(1, batches.size, "one drawable for the cell")
        // Polygon fill, polygon outline, path outline: the outlines differ in width (surface paths add 1/2 pixel).
        assertEquals(3, batches[0].runCount)
        assertEquals(polygonRenders, polygon.renders, "the polygon made no drawable of its own")
        assertEquals(pathRenders, path.renders, "the path made no drawable of its own")
    }

    @Test
    fun batchedVerticesMatchTheShapesOwn() {
        val cells = ShapeCells()
        val polygon = surfacePolygon()
        val path = surfacePath()
        settle(cells, listOf(polygon, path))
        val batch = frame(cells, listOf(polygon, path)).single()
        val origin = batch.drawState.vertexOrigin
        // Uploads in order: fill vertices, fill elements, line vertices, line elements; vertices as raw float bits.
        val ints = uploads.arrays().filterIsInstance<NumericArray.Ints>().takeLast(4)
        assertEquals(4, ints.size, "fill and line vertices and elements")
        fun floatsOf(upload: NumericArray.Ints) =
            FloatArray(upload.byteCount / Int.SIZE_BYTES) { Float.fromBits(upload.array[it]) }
        val fill = floatsOf(ints[0])
        val line = floatsOf(ints[2])

        val polygonGeometry = SurfaceBatchGeometry().also { assertTrue(polygon.surfaceBatchGeometry(rc.globeState, it)) }
        val pathGeometry = SurfaceBatchGeometry().also { assertTrue(path.surfaceBatchGeometry(rc.globeState, it)) }
        assertSameAbsolute(polygonGeometry.fillVertices!!, polygonGeometry.origin.x, polygonGeometry.origin.y, fill, 0, origin.x, origin.y)
        val polygonLines = polygonGeometry.lineVertices!!
        assertSameAbsolute(polygonLines, polygonGeometry.origin.x, polygonGeometry.origin.y, line, 0, origin.x, origin.y)
        assertSameAbsolute(
            pathGeometry.lineVertices!!, pathGeometry.origin.x, pathGeometry.origin.y,
            line, polygonLines.size, origin.x, origin.y
        )
        assertEquals(polygonLines.size + pathGeometry.lineVertices!!.size, line.size)

        // The path's line elements follow the polygon's, shifted by the polygon's line vertices.
        val lineElements = ints[3].array
        val polygonLineElements = polygonGeometry.lineElements!!.size
        val firstPathElement = lineElements[polygonLineElements]
        assertEquals(pathGeometry.lineElements!![0] + polygonLines.size / 5, firstPathElement)
    }

    @Test
    fun attributeChangeRestylesWithoutRebuild() {
        val cells = ShapeCells()
        val path = surfacePath()
        settle(cells, listOf(path))
        val uploadsBefore = uploads.count
        val renders = path.renders

        path.attributes.outlineColor = Color(1f, 0f, 0f, 1f)
        val before = frame(cells, listOf(path)).single().textureHash()
        path.attributes.outlineColor = Color(0f, 0f, 1f, 1f)
        val after = frame(cells, listOf(path)).single().textureHash()

        assertTrue(before != after, "the tile textures see the new color")
        assertEquals(uploadsBefore, uploads.count, "no rebuild (which uploads) for a style change")
        assertEquals(renders, path.renders, "still drawn from the batch")
    }

    @Test
    fun changedGeometryRendersOnItsOwnUntilItHoldsStill() {
        val cells = ShapeCells()
        val path = surfacePath()
        val polygon = surfacePolygon()
        settle(cells, listOf(polygon, path))
        val renders = path.renders

        // Moved in place within its cell: assembled again by the batch's checks, without a render of its own, then on
        // its own until it held still; the frame it joins draws it from the build made at the end of that frame.
        // Builds for changed shapes keep their interval, so it may wait a few frames more for one.
        path.positions[1].setDegrees(50.55, 30.65, 0.0)
        var batch: DrawableSurfaceShapeBatch? = null
        for (i in 0..ShapeBatch.JOIN_DELAY_FRAMES + ShapeBatch.REBUILD_INTERVAL_FRAMES) {
            val before = path.renders
            val batches = frame(cells, listOf(polygon, path))
            if (path.renders == before) {
                batch = batches.single()
                break
            }
        }
        val ownFrames = path.renders - renders
        assertTrue(ownFrames >= ShapeBatch.JOIN_DELAY_FRAMES, "on its own until it held still: $ownFrames frames")
        assertTrue(ownFrames <= ShapeBatch.JOIN_DELAY_FRAMES + ShapeBatch.REBUILD_INTERVAL_FRAMES, "batched again after $ownFrames frames")
        assertEquals(3, assertNotNull(batch).runCount, "the frame it joins draws it from the batch")
        frame(cells, listOf(polygon, path))
        assertEquals(ownFrames, path.renders - renders, "not on its own any more")
    }

    @Test
    fun shapesChangingOneAfterAnotherShareBuilds() {
        val cells = ShapeCells()
        val paths = List(8) { i ->
            CountingPath(
                listOf(Position.fromDegrees(50.40 + 0.01 * i, 30.40, 0.0), Position.fromDegrees(50.50 + 0.01 * i, 30.60, 0.0))
            ).apply {
                altitudeMode = AltitudeMode.CLAMP_TO_GROUND
                isFollowTerrain = true
            }
        }
        settle(cells, paths)

        // Each path moves once, two frames after the previous one: each joins the batch once it held still, but a
        // build lays out and uploads the whole cell, so joins close together share one.
        val cell = assertNotNull(cells.slotOf(paths[0])?.cell)
        assertTrue(paths.all { cells.slotOf(it)?.cell === cell }, "one cell")
        val buildsBefore = cell.buildCount
        val frames = 2 * paths.size + ShapeBatch.JOIN_DELAY_FRAMES + 2 * ShapeBatch.REBUILD_INTERVAL_FRAMES
        for (f in 0 until frames) {
            if (f % 2 == 0 && f / 2 < paths.size) paths[f / 2].positions[1].setDegrees(50.55 + 0.01 * f, 30.65, 0.0)
            frame(cells, paths)
        }
        val builds = cell.buildCount - buildsBefore
        val joinSpan = 2 * (paths.size - 1)
        assertTrue(builds <= joinSpan / ShapeBatch.REBUILD_INTERVAL_FRAMES + 2, "$builds builds for ${paths.size} joins")

        val renders = paths.map { it.renders }
        assertEquals(1, frame(cells, paths).single().runCount, "every path back in the batch")
        assertEquals(renders, paths.map { it.renders }, "none renders on its own")
    }

    @Test
    fun hiddenShapeKeepsItsGeometry() {
        val cells = ShapeCells()
        val path = surfacePath()
        var isVisible = true
        path.isVisible = { _, _ -> isVisible }
        settle(cells, listOf(path))
        val uploadsBefore = uploads.count

        isVisible = false
        assertEquals(0, frame(cells, listOf(path)).sumOf { it.runCount }, "hidden: no run")
        isVisible = true
        assertEquals(1, frame(cells, listOf(path)).single().runCount, "shown again at once")
        assertEquals(uploadsBefore, uploads.count, "without a rebuild (which uploads)")
    }

    @Test
    fun litShapesAreBatchedAndTheLeadingFillLightsTheComposite() {
        val cells = ShapeCells()
        val polygon = surfacePolygon().apply { attributes.isLightingEnabled = true }
        val path = surfacePath().apply { attributes.isLightingEnabled = true }
        settle(cells, listOf(polygon, path))
        val renders = polygon.renders + path.renders

        val polygonFirst = frame(cells, listOf(polygon, path)).single()
        assertEquals(renders, polygon.renders + path.renders, "lit surface shapes are batched")
        assertTrue(polygonFirst.drawState.enableLighting, "a lit polygon's fill leads, as its own drawable would")

        val pathCells = ShapeCells()
        settle(pathCells, listOf(path))
        val pathFirst = frame(pathCells, listOf(path)).single()
        assertTrue(!pathFirst.drawState.enableLighting, "a path leads with a line, which is never lit")
    }

    @Test
    fun nonSurfaceShapesTheBatchesCannotTakeRenderOnTheirOwn() {
        // A 3D shape draws in the shape group, not into the terrain textures: the surface batch does not take it.
        val cells = ShapeCells()
        val path = surfacePath().apply {
            altitudeMode = AltitudeMode.ABSOLUTE
            attributes.isDepthTest = false
        }
        settle(cells, listOf(path))
        val renders = path.renders
        assertTrue(frame(cells, listOf(path)).isEmpty())
        assertEquals(renders + 1, path.renders)
    }

    /** A short surface path near [latitude], [longitude]. */
    private fun smallPath(latitude: Double, longitude: Double) = CountingPath(
        listOf(Position.fromDegrees(latitude, longitude, 0.0), Position.fromDegrees(latitude + 0.05, longitude + 0.05, 0.0))
    ).apply {
        altitudeMode = AltitudeMode.CLAMP_TO_GROUND
        isFollowTerrain = true
    }

    /**
     * Enough small paths in the north-west and north-east 45 degree children of one top-level cell that it splits, and
     * a polygon over both, which stays in the parent's cell. Terrain covers all of them.
     */
    private class SplitScene(val west: List<AbstractShape>, val east: List<AbstractShape>, val wide: AbstractShape)

    private fun splitScene(): SplitScene {
        rc.terrain = BasicTerrain(emptyList(), Sector.fromDegrees(40.0, 20.0, 20.0, 50.0), null)
        val count = ShapeCells.MAX_CELL_SHAPES / 2 + 10
        val west = List(count) { smallPath(48.0 + (it % 20) * 0.2, 28.0 + (it / 20) * 0.2) }
        val east = List(count) { smallPath(48.0 + (it % 20) * 0.2, 58.0 + (it / 20) * 0.2) }
        val wide = CountingPolygon(
            listOf(
                Position.fromDegrees(49.0, 29.0, 0.0), Position.fromDegrees(49.0, 61.0, 0.0),
                Position.fromDegrees(51.0, 61.0, 0.0), Position.fromDegrees(51.0, 29.0, 0.0)
            )
        ).apply {
            altitudeMode = AltitudeMode.CLAMP_TO_GROUND
            isFollowTerrain = true
        }
        return SplitScene(west, east, wide)
    }

    private val DrawableSurfaceShapeBatch.centerLongitude get() =
        (sector.minLongitude.inDegrees + sector.maxLongitude.inDegrees) / 2

    @Test
    fun aShapeOfAnAncestorCellBetweenACellsShapesSplitsItsDrawable() {
        // The wide polygon lies over the west shapes: drawn between two halves of them in the layer, it must cover the
        // first half and be covered by the second, as it is without batching.
        val scene = splitScene()
        val half = scene.west.size / 2
        val shapes = scene.west.subList(0, half) + scene.wide + scene.west.subList(half, scene.west.size) + scene.east
        val cells = ShapeCells()
        repeat(5) { frame(cells, shapes) }
        val order = frame(cells, shapes).map { it.centerLongitude }
        assertEquals(4, order.size, "west, wide, west again, east: $order")
        assertTrue(order[0] < 40 && order[2] < 40, "the west cell's two drawables: $order")
        assertTrue(order[1] in 40.0..50.0, "the wide polygon's cell in between: $order")
        assertTrue(order[3] > 50, "then the east cell: $order")
    }

    @Test
    fun cellsOfOtherBranchesInterleavedInTheLayerDoNotSplitDrawables() {
        // West and east shapes lie in disjoint cells: alternating them in the layer cannot change what covers what.
        val scene = splitScene()
        val shapes = scene.west.zip(scene.east).flatMap { listOf(it.first, it.second) } + scene.wide
        val cells = ShapeCells()
        repeat(5) { frame(cells, shapes) }
        val order = frame(cells, shapes).map { it.centerLongitude }
        assertEquals(3, order.size, "one drawable per cell: $order")
    }

    @Test
    fun aShapeOfTheCellDrawnOnItsOwnSplitsTheDrawable() {
        // A 3D path without the depth test renders on its own: the batched shapes after it in the layer must draw
        // after it too.
        val first = surfacePath()
        val inAir = surfacePath().apply {
            altitudeMode = AltitudeMode.ABSOLUTE
            attributes.isDepthTest = false
        }
        val last = CountingPath(
            listOf(Position.fromDegrees(50.32, 30.32, 0.0), Position.fromDegrees(50.42, 30.52, 0.0))
        ).apply {
            altitudeMode = AltitudeMode.CLAMP_TO_GROUND
            isFollowTerrain = true
        }
        val shapes = listOf(first, inAir, last)
        val cells = ShapeCells()
        repeat(8) { frame(cells, shapes) }
        val queue = DrawableQueue()
        rc.drawableQueue = queue
        rc.globeState = rc.globe.state
        rc.uploadQueue = CapturingUploads()
        cells.beginFrame(rc)
        for (shape in shapes) cells.render(rc, shape)
        cells.endFrame(rc)
        val drawables = (0 until queue.count).mapNotNull { queue.getDrawable(it) }
        val batches = drawables.withIndex().filter { it.value is DrawableSurfaceShapeBatch }.map { it.index }
        val own = drawables.withIndex().filter { it.value !is DrawableSurfaceShapeBatch }.map { it.index }
        assertEquals(2, batches.size, "the batch drawable is split around the 3D path: $drawables")
        assertTrue(own.isNotEmpty() && own.all { it > batches[0] && it < batches[1] }, "order: $drawables")
    }

    private fun assertSameAbsolute(
        expected: FloatArray, expectedX: Double, expectedY: Double,
        actual: FloatArray, actualStart: Int, actualX: Double, actualY: Double
    ) {
        var i = 0
        while (i < expected.size) {
            val ex = expected[i] + expectedX
            val ey = expected[i + 1] + expectedY
            val ax = actual[actualStart + i] + actualX
            val ay = actual[actualStart + i + 1] + actualY
            assertTrue(abs(ex - ax) < 1.0e-5 && abs(ey - ay) < 1.0e-5, "vertex ${i / 5}: ($ex, $ey) vs ($ax, $ay)")
            assertEquals(expected[i + 3], actual[actualStart + i + 3])
            assertEquals(expected[i + 4], actual[actualStart + i + 4])
            i += 5
        }
    }

    @Test
    fun translucentSurfaceShapesAreBatchedWithoutOit() {
        // Surface shapes are composited into the terrain textures in the layer's order, never in the OIT pass.
        val cells = ShapeCells()
        val polygon = surfacePolygon().apply { attributes.interiorColor = Color(1f, 0f, 0f, 0.5f) }
        settle(cells, listOf(polygon))
        val renders = polygon.renders
        assertEquals(2, frame(cells, listOf(polygon)).single().runCount, "fill and outline from the batch")
        assertEquals(renders, polygon.renders)
    }
}
