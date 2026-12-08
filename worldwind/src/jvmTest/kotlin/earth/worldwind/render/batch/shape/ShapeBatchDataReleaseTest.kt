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
import earth.worldwind.render.RenderContext
import earth.worldwind.render.RenderResourceCache
import earth.worldwind.shape.AbstractShape
import earth.worldwind.shape.Path
import earth.worldwind.shape.Polygon
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Checks that a shape batch hands its buffers' data over to the uploads and keeps none, that a buffer gone since
 * (evicted, or the GL context lost) is built again and drawn from in the same frame, that a shape seen for the first
 * time is drawn from the batch at once, never on its own, and that a shape in a build lets go of its own GPU buffers.
 */
class ShapeBatchDataReleaseTest {
    private class CountingPolygon(positions: List<Position>) : Polygon(positions) {
        var renders = 0

        override fun doRender(rc: RenderContext) {
            renders++
            super.doRender(rc)
        }

        /** The keys of this polygon's own GPU buffers, for every globe state it assembled for. */
        fun bufferKeys() = data.values.flatMap {
            listOf(it.vertexBufferKey, it.elementBufferKey, it.vertexLinesBufferKey, it.elementLinesBufferKey)
        }
    }

    /** An upload queue whose uploads complete as the GL thread completes them, without a GL context. */
    private class CompletingUploads : UploadQueue() {
        fun complete() {
            for (i in 0 until size) entries[i]?.run {
                buffer?.version = version
                onUploaded?.invoke()
                recycle()
            }
            size = 0
        }
    }

    private lateinit var rc: RenderContext
    private val uploads = CompletingUploads()
    private var savedAssemblyTime = 0L

    @BeforeTest
    fun setUp() {
        // See SurfaceShapeBatchTest: frames here skip the reset of the per-frame assembly budget.
        savedAssemblyTime = RenderContext.maxAssemblyTimeMillis
        RenderContext.maxAssemblyTimeMillis = 1_000_000L
        val globe = Globe()
        rc = RenderContext()
        rc.isOitAvailable = true
        rc.globe = globe
        rc.globeState = globe.state
        rc.camera = Camera()
        rc.viewport.set(0, 0, 1000, 1000)
        rc.terrain = BasicTerrain(emptyList(), Sector.fromDegrees(45.0, 25.0, 10.0, 10.0), null)
        rc.renderResourceCache = RenderResourceCache()
        rc.currentLayer = RenderableLayer()
        rc.uploadQueue = uploads
        rc.frustum.setToUnitFrustum()
        for (plane in rc.frustum.planes) plane.distance = 1.0e8
    }

    @AfterTest
    fun tearDown() {
        RenderContext.maxAssemblyTimeMillis = savedAssemblyTime
    }

    private fun polygon() = CountingPolygon(
        listOf(
            Position.fromDegrees(50.30, 30.30, 0.0), Position.fromDegrees(50.30, 30.50, 0.0),
            Position.fromDegrees(50.45, 30.50, 0.0)
        )
    ).apply {
        altitudeMode = AltitudeMode.CLAMP_TO_GROUND
        isFollowTerrain = true
    }

    private fun path() = Path(
        listOf(Position.fromDegrees(50.40, 30.40, 0.0), Position.fromDegrees(50.50, 30.60, 0.0))
    ).apply {
        altitudeMode = AltitudeMode.CLAMP_TO_GROUND
        isFollowTerrain = true
    }

    /**
     * One frame, its uploads then done by the "GL thread", or dropped when it is not drawn; returns the batch drawables
     * with runs that it offered.
     */
    private fun frame(cells: ShapeCells, shapes: List<AbstractShape>, isDrawn: Boolean = true): Int {
        val queue = DrawableQueue()
        rc.drawableQueue = queue
        rc.globeState = rc.globe.state
        cells.beginFrame(rc)
        for (shape in shapes) cells.render(rc, shape)
        cells.endFrame(rc)
        if (isDrawn) uploads.complete() else uploads.clearUploads()
        return (0 until queue.count).count { ((queue.getDrawable(it) as? DrawableSurfaceShapeBatch)?.runCount ?: 0) > 0 }
    }

    private fun batchOf(cells: ShapeCells, shape: AbstractShape) = cells.slotOf(shape)!!.cell.surfaceBatch

    @Test
    fun shapesSeenForTheFirstTimeAreDrawnFromTheBatchAtOnce() {
        val cells = ShapeCells()
        val polygon = polygon()
        val shapes = listOf(polygon, path())
        assertEquals(1, frame(cells, shapes), "the first frame draws from a build made at its end")
        assertEquals(0, polygon.renders, "never rendered on its own")
        assertEquals(1, frame(cells, shapes))
        assertEquals(0, polygon.renders)
    }

    @Test
    fun dataIsHandedOverToTheUploads() {
        val cells = ShapeCells()
        val shapes = listOf(polygon(), path())
        frame(cells, shapes)
        val batch = batchOf(cells, shapes[0])
        assertEquals(0, batch.retainedDataInts, "the build's data went with its uploads")
        assertEquals(1, frame(cells, shapes), "still drawn from the batch")
        assertEquals(1, batch.buildCount, "from the same build")
    }

    @Test
    fun goneBufferIsBuiltAgainAndDrawnFromInTheSameFrame() {
        val cells = ShapeCells()
        val polygon = polygon()
        val shapes = listOf(polygon, path())
        repeat(3) { frame(cells, shapes) }
        val batch = batchOf(cells, polygon)
        val builds = batch.buildCount

        rc.renderResourceCache.clear() // evicted, or the GL context lost
        assertEquals(1, frame(cells, shapes), "drawn from the build made again at the end of the frame")
        assertEquals(0, polygon.renders, "nothing rendered on its own")
        assertEquals(1, batch.lostBuildCount)
        assertEquals(builds + 1, batch.buildCount, "built again without waiting for the rebuild interval")

        assertEquals(1, frame(cells, shapes))
        assertEquals(1, batch.lostBuildCount, "no loss after that")
        assertEquals(builds + 1, batch.buildCount)
    }

    @Test
    fun droppedFrameIsBuiltAgainInTheNextOne() {
        val cells = ShapeCells()
        val shapes = listOf(polygon(), path())
        repeat(3) { frame(cells, shapes) }
        val batch = batchOf(cells, shapes[0])
        rc.renderResourceCache.clear() // a loss, then the frame that builds again is not drawn
        frame(cells, shapes, isDrawn = false)
        val builds = batch.buildCount
        assertEquals(1, frame(cells, shapes), "its uploads were dropped: built again and drawn")
        assertEquals(builds + 1, batch.buildCount)
    }

    @Test
    fun shapeInABuildLetsGoOfItsOwnBuffers() {
        val cells = ShapeCells()
        val polygon = polygon()
        val shapes = listOf(polygon, path())
        // Drawn on its own first, as without the index: it makes and uploads buffers of its own.
        rc.drawableQueue = DrawableQueue()
        polygon.render(rc)
        uploads.complete()
        assertTrue(polygon.bufferKeys().any { rc.renderResourceCache.containsKey(it) }, "it has buffers of its own")
        frame(cells, shapes)
        assertTrue(polygon.bufferKeys().none { rc.renderResourceCache.containsKey(it) }, "let go once in a build")
    }
}

