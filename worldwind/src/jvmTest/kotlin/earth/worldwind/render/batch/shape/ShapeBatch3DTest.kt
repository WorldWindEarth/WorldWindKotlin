package earth.worldwind.render.batch.shape

import earth.worldwind.draw.Drawable
import earth.worldwind.draw.DrawableOitPass
import earth.worldwind.draw.DrawableQueue
import earth.worldwind.draw.DrawableShape
import earth.worldwind.draw.UploadQueue
import earth.worldwind.geom.AltitudeMode
import earth.worldwind.geom.Angle.Companion.degrees
import earth.worldwind.geom.Vec3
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
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Checks that a batching [ShapeCells] index draws static 3D paths and polygons from a [ShapeBatch3D] once their
 * geometry is assembled: a few drawables per cell with merged runs, translucent parts only through the
 * order-independent transparency pass, and shapes far from the batch origin on their own.
 */
class ShapeBatch3DTest {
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

    private lateinit var rc: RenderContext
    private val uploads = UploadQueue()
    private var savedAssemblyTime = 0L

    @BeforeTest
    fun setUp() {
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

    @AfterTest
    fun tearDown() {
        RenderContext.maxAssemblyTimeMillis = savedAssemblyTime
    }

    private fun path(latitude: Double, longitude: Double) = CountingPath(
        listOf(
            Position.fromDegrees(latitude, longitude, 1000.0),
            Position.fromDegrees(latitude + 0.1, longitude + 0.2, 1000.0)
        )
    ).apply { altitudeMode = AltitudeMode.ABSOLUTE }

    private fun polygon() = CountingPolygon(
        listOf(
            Position.fromDegrees(50.30, 30.30, 1500.0), Position.fromDegrees(50.30, 30.50, 1500.0),
            Position.fromDegrees(50.45, 30.50, 1500.0)
        )
    ).apply { altitudeMode = AltitudeMode.ABSOLUTE }

    /** Renders one frame into a fresh queue and returns every drawable it holds. */
    private fun frame(cells: ShapeCells, shapes: List<AbstractShape>): List<Drawable> {
        val queue = DrawableQueue()
        rc.drawableQueue = queue
        rc.oitPass = null
        rc.globeState = rc.globe.state
        rc.uploadQueue = uploads
        cells.beginFrame(rc)
        for (shape in shapes) cells.render(rc, shape)
        cells.endFrame(rc)
        return (0 until queue.count).mapNotNull { queue.getDrawable(it) }
    }

    /** Frames until the shapes are assembled, placed and built into their cell's batch. */
    private fun settle(cells: ShapeCells, shapes: List<AbstractShape>) = repeat(3) { frame(cells, shapes) }

    @Test
    fun static3DShapesDrawFromMergedBatchDrawables() {
        val cells = ShapeCells()
        val first = path(50.40, 30.40)
        val second = path(50.42, 30.42)
        val polygon = polygon()
        val shapes = listOf(first, second, polygon)
        settle(cells, shapes)
        val renders = shapes.map { (it as? CountingPath)?.renders ?: (it as CountingPolygon).renders }

        val drawables = frame(cells, shapes).filterIsInstance<DrawableShape>()
        assertEquals(renders[0], first.renders, "the first path made no drawable of its own")
        assertEquals(renders[1], second.renders, "the second path made no drawable of its own")
        assertEquals(renders[2], polygon.renders, "the polygon made no drawable of its own")
        val lines = drawables.single { it.drawState.isLine }
        val fills = drawables.single { !it.drawState.isLine }
        // Equal default styles and contiguous element ranges: every outline draws in one call.
        assertEquals(1, lines.drawState.primCount, "outlines merged into one draw")
        assertEquals(1, fills.drawState.primCount, "the polygon's interior")
        assertTrue(lines.drawState.enableDepthWrite && fills.drawState.enableDepthWrite, "opaque drawables write depth")
    }

    @Test
    fun terrainChangeWaitsForAShapeOutOfViewInACellInView() {
        val cells = ShapeCells()
        val near = path(50.40, 30.40).apply { altitudeMode = AltitudeMode.RELATIVE_TO_GROUND }
        val far = path(50.40, 31.60).apply { altitudeMode = AltitudeMode.RELATIVE_TO_GROUND }
        val shapes = listOf(near, far)
        settle(cells, shapes)

        // A plane between the two paths takes the far one out of view; their cell, around both, stays in view.
        val nearPoint = rc.globe.geographicToCartesian(50.45.degrees, 30.50.degrees, 1000.0, Vec3())
        val farPoint = rc.globe.geographicToCartesian(50.45.degrees, 31.70.degrees, 1000.0, Vec3())
        val normal = Vec3(nearPoint).subtract(farPoint).normalize()
        val middle = Vec3(nearPoint).add(farPoint).multiply(0.5)
        rc.frustum.planes[2].set(normal.x, normal.y, normal.z, -normal.dot(middle))
        frame(cells, shapes)
        val nearRenders = near.renders
        val farRenders = far.renders
        val farVersion = far.geometryVersion

        // New elevations: the path in view assembles again, the one out of view keeps its geometry, as it would
        // rendering on its own.
        rc.elevationModelTimestamp++
        frame(cells, shapes)
        assertTrue(near.renders > nearRenders, "the path in view assembled again")
        assertEquals(farRenders, far.renders, "the path out of view did not render")
        assertEquals(farVersion, far.geometryVersion, "nor assemble")

        // Back in view, it catches up with the terrain before drawing.
        rc.frustum.planes[2].distance = 1.0e8
        frame(cells, shapes)
        assertTrue(far.geometryVersion != farVersion, "assembled for the new elevations once in view")
    }

    @Test
    fun differentStylesDrawAsSeparateRuns() {
        val cells = ShapeCells()
        val first = path(50.40, 30.40)
        val second = path(50.42, 30.42).apply { attributes.outlineColor = Color(0f, 0f, 1f, 1f) }
        settle(cells, listOf(first, second))
        val firstRenders = first.renders
        val secondRenders = second.renders

        val lines = frame(cells, listOf(first, second)).filterIsInstance<DrawableShape>().filter { it.drawState.isLine }
        assertEquals(firstRenders, first.renders, "the first path is batched")
        assertEquals(secondRenders, second.renders, "the second path is batched")
        assertEquals(1, lines.size, "one line drawable")
        assertEquals(2, lines[0].drawState.primCount)
    }

    @Test
    fun translucentPartGoesToTheOitPass() {
        val cells = ShapeCells()
        val polygon = polygon().apply { attributes.interiorColor = Color(1f, 1f, 1f, 0.5f) }
        settle(cells, listOf(polygon))
        val renders = polygon.renders

        val drawables = frame(cells, listOf(polygon))
        assertEquals(renders, polygon.renders, "drawn from the batch")
        val pass = assertNotNull(drawables.filterIsInstance<DrawableOitPass>().singleOrNull(), "one OIT pass")
        assertEquals(1, pass.children.count, "the translucent interior")
        val opaque = drawables.filterIsInstance<DrawableShape>()
        assertEquals(1, opaque.size, "the opaque outline stays in the shape group")
        assertTrue(opaque[0].drawState.isLine)
    }

    @Test
    fun shapeOutOfReachRendersAlone() {
        val cells = ShapeCells()
        val near = path(50.40, 30.40)
        // Same cell at the top levels, far beyond the batch's reach from the mean origin.
        val far = path(52.40, 33.40)
        settle(cells, listOf(near, far))
        val nearRenders = near.renders
        val farRenders = far.renders

        frame(cells, listOf(near, far))
        // The mean of two origins far apart leaves both out of reach, or the cell split them apart; either way no
        // vertex is drawn from offsets of hundreds of kilometers.
        val batchedBoth = near.renders == nearRenders && far.renders == farRenders
        if (batchedBoth) {
            val nearSlot = cells.slotOf(near)!!
            val farSlot = cells.slotOf(far)!!
            assertTrue(nearSlot.cell !== farSlot.cell, "batched together only in different cells")
        }
    }

    @Test
    fun shapesSeenByShadowsOrDrawnWithoutTheDepthTestRenderAlone() {
        val cells = ShapeCells()
        val untested = path(50.40, 30.40).apply { attributes.isDepthTest = false }
        settle(cells, listOf(untested))
        val renders = untested.renders
        frame(cells, listOf(untested))
        assertEquals(renders + 1, untested.renders, "without the depth test: drawn in distance order on its own")

        val shadowed = path(50.42, 30.42)
        rc.hasShadowLayer = true
        settle(cells, listOf(shadowed))
        val shadowedRenders = shadowed.renders
        frame(cells, listOf(shadowed))
        assertEquals(shadowedRenders + 1, shadowed.renders, "a shadow pass needs the shape's own drawables")
    }
}
