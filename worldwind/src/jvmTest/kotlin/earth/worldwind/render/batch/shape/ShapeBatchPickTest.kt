package earth.worldwind.render.batch.shape

import earth.worldwind.PickedObject
import earth.worldwind.PickedObjectList
import earth.worldwind.draw.Drawable
import earth.worldwind.draw.DrawableQueue
import earth.worldwind.draw.DrawableShape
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
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Checks that a picking frame picks the paths and polygons a [ShapeCell]'s batches drew in the last drawn frame from
 * those batches, in pick colors, without rendering them on their own: 3D shapes from opaque pick drawables of the
 * [ShapeBatch3D] buffers, surface shapes from [DrawableSurfaceShapeBatch]es that keep the layer's order. Shapes the
 * batches did not draw, and every shape while the buffers on the GPU do not hold what the drawn frame drew, are picked
 * on their own; shapes outside the pick frustum are not offered, and only the parts their attributes let be picked
 * are drawn.
 */
class ShapeBatchPickTest {
    /** An upload queue whose uploads reach their buffers when [apply] says the frame was drawn, without GL. */
    private class TestUploads : UploadQueue() {
        fun apply() {
            for (i in 0 until size) entries[i]?.let {
                val buffer = it.buffer!!
                if (buffer.version < it.version) buffer.version = it.version
                it.onUploaded?.invoke()
                it.recycle()
            }
            size = 0
        }
    }

    private interface Counting {
        val pickRenders: Int
    }

    private class CountingPath(positions: List<Position>) : Path(positions), Counting {
        override var pickRenders = 0

        override fun doRender(rc: RenderContext) {
            if (rc.isPickMode) pickRenders++
            super.doRender(rc)
        }
    }

    private class CountingPolygon(positions: List<Position>) : Polygon(positions), Counting {
        override var pickRenders = 0

        override fun doRender(rc: RenderContext) {
            if (rc.isPickMode) pickRenders++
            super.doRender(rc)
        }
    }

    private lateinit var rc: RenderContext
    private var savedAssemblyTime = 0L

    @BeforeTest
    fun setUp() {
        savedAssemblyTime = RenderContext.maxAssemblyTimeMillis
        RenderContext.maxAssemblyTimeMillis = 1_000_000L
        val globe = Globe()
        rc = RenderContext()
        // Batching frames always have an OIT pass (see RenderableLayer); picking frames never do.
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

    private fun path3D(latitude: Double) = CountingPath(
        listOf(Position.fromDegrees(latitude, 30.40, 1000.0), Position.fromDegrees(latitude + 0.1, 30.60, 1000.0))
    ).apply { altitudeMode = AltitudeMode.ABSOLUTE }

    private fun polygon3D() = CountingPolygon(
        listOf(
            Position.fromDegrees(50.30, 30.30, 1500.0), Position.fromDegrees(50.30, 30.50, 1500.0),
            Position.fromDegrees(50.45, 30.50, 1500.0)
        )
    ).apply { altitudeMode = AltitudeMode.ABSOLUTE }

    private fun surfacePath(latitude: Double) = CountingPath(
        listOf(Position.fromDegrees(latitude, 30.40, 0.0), Position.fromDegrees(latitude + 0.1, 30.60, 0.0))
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

    /** One drawn frame; its uploads reach the GPU unless [isDrawn] is false. */
    private fun drawFrame(cells: ShapeCells, shapes: List<AbstractShape>, isDrawn: Boolean = true): TestUploads {
        val uploads = TestUploads()
        rc.isPickMode = false
        rc.drawableQueue = DrawableQueue()
        rc.oitPass = null
        rc.globeState = rc.globe.state
        rc.uploadQueue = uploads
        cells.beginFrame(rc)
        for (shape in shapes) cells.render(rc, shape)
        cells.endFrame(rc)
        if (isDrawn) uploads.apply()
        return uploads
    }

    /** Frames until the shapes are assembled, placed and drawn from their cell's batches, then one more. */
    private fun settle(cells: ShapeCells, shapes: List<AbstractShape>) = repeat(12) { drawFrame(cells, shapes) }

    /** One picking frame; returns its drawables and picked objects. */
    private fun pickFrame(cells: ShapeCells, shapes: List<AbstractShape>): Pair<List<Drawable>, PickedObjectList> {
        val queue = DrawableQueue()
        val picked = PickedObjectList()
        rc.isPickMode = true
        rc.drawableQueue = queue
        rc.oitPass = null
        rc.globeState = rc.globe.state
        rc.uploadQueue = TestUploads()
        rc.pickedObjects = picked
        cells.beginPick(rc)
        for (shape in shapes) cells.pick(rc, shape)
        cells.endPick(rc)
        rc.isPickMode = false
        return (0 until queue.count).mapNotNull { queue.getDrawable(it) } to picked
    }

    private fun pickColorOf(picked: PickedObjectList, shape: AbstractShape): Color {
        val id = picked.objects.single { it.userObject === shape }.identifier
        return PickedObject.identifierToUniqueColor(id, Color())
    }

    private fun DrawableShape.primColors() = (0 until drawState.primCount).map { Color(drawState.prims[it].color) }

    private fun pickRenders(shapes: List<AbstractShape>) = shapes.sumOf { (it as Counting).pickRenders }

    @Test
    fun batchedShapesArePickedFromTheirBatches() {
        val cells = ShapeCells()
        val path = path3D(50.40)
        val polygon = polygon3D()
        val surface = surfacePath(50.35)
        val area = surfacePolygon()
        val shapes = listOf(path, polygon, surface, area)
        settle(cells, shapes)
        val (drawables, picked) = pickFrame(cells, shapes)
        assertEquals(shapes.toSet<Any>(), picked.objects.map { it.userObject }.toSet())
        assertEquals(0, pickRenders(shapes), "none rendered on its own")

        val shapeDrawables = drawables.filterIsInstance<DrawableShape>()
        val lines = shapeDrawables.single { it.drawState.isLine }
        val fills = shapeDrawables.single { !it.drawState.isLine }
        assertEquals(listOf(pickColorOf(picked, path), pickColorOf(picked, polygon)), lines.primColors())
        assertEquals(listOf(pickColorOf(picked, polygon)), fills.primColors(), "the polygon's interior")
        for (drawable in shapeDrawables) {
            assertTrue(drawable.drawState.enableDepthWrite, "picking draws every part opaque, with depth writes")
            assertTrue(drawable.drawState.prims.take(drawable.drawState.primCount).all { it.opacity == 1f })
        }
        val surfaces = drawables.filterIsInstance<DrawableSurfaceShapeBatch>()
        assertEquals(1, surfaces.size, "the two surface shapes, adjacent in the layer, share one pick drawable")
        assertEquals(3, surfaces.single().runCount, "the path's outline, the polygon's interior and outline")
    }

    @Test
    fun onlyThePartsTheAttributesLetBePickedAreDrawn() {
        val cells = ShapeCells()
        val polygon = polygon3D().apply { attributes.isPickInterior = false }
        val unpickable = path3D(50.40).apply { attributes.isPickOutline = false }
        val shapes = listOf(polygon, unpickable)
        settle(cells, shapes)
        val (drawables, picked) = pickFrame(cells, shapes)
        assertEquals(listOf<Any>(polygon), picked.objects.map { it.userObject }, "nothing of the path can be picked")
        val shapeDrawables = drawables.filterIsInstance<DrawableShape>()
        assertTrue(shapeDrawables.all { it.drawState.isLine }, "no interior drawn")
        assertEquals(0, pickRenders(shapes))
    }

    @Test
    fun shapesTheBatchesDidNotDrawArePickedOnTheirOwn() {
        val cells = ShapeCells()
        val batched = path3D(50.40)
        // A 3D path without the depth test renders on its own.
        val own = path3D(50.42).apply { attributes.isDepthTest = false }
        val shapes = listOf(batched, own)
        settle(cells, shapes)
        val (_, picked) = pickFrame(cells, shapes)
        assertEquals(0, batched.pickRenders)
        assertEquals(1, own.pickRenders)
        assertTrue(picked.objects.any { it.userObject === batched })
    }

    @Test
    fun aShapeChangedSinceTheDrawnFrameIsPickedOnItsOwn() {
        val cells = ShapeCells()
        val moved = path3D(50.40)
        val shapes = listOf(moved)
        settle(cells, shapes)
        moved.positions = listOf(Position.fromDegrees(50.41, 30.40, 1000.0), Position.fromDegrees(50.51, 30.60, 1000.0))
        pickFrame(cells, shapes)
        assertEquals(1, moved.pickRenders, "the batch holds its old geometry")
    }

    @Test
    fun aRebuildOrAnUploadNotOnTheGpuYetPicksOnItsOwn() {
        val cells = ShapeCells()
        val path = path3D(50.40)
        val surface = surfacePath(50.35)
        val shapes = listOf(path, surface)
        settle(cells, shapes)
        // A 3D shape seen for the first time joins a build made at the end of the frame, which that frame draws from:
        // its upload is queued with the frame. A pick drawn before that frame is drawn finds the GPU buffers behind.
        val joined = shapes + path3D(50.44)
        val cell = cells.slotOf(path)!!.cell
        val before = cell.buildCount
        val pending = drawFrame(cells, joined, isDrawn = false)
        assertEquals(before + 1, cell.buildCount, "the shape seen for the first time made the build at once")
        pickFrame(cells, joined)
        assertEquals(1, path.pickRenders, "the new build's upload has not reached the GPU: on its own")
        assertEquals(0, surface.pickRenders, "the surface batch was not rebuilt: picked from it")
        pending.apply()
        pickFrame(cells, joined)
        assertEquals(1, path.pickRenders, "picked from the batch once that frame is drawn")
        assertEquals(0, surface.pickRenders)
    }

    @Test
    fun shapesOfACellInViewThatMissThePickFrustumAreNotOffered() {
        val cells = ShapeCells()
        val path = path3D(50.40)
        val farPath = path3D(51.40)
        val surface = surfacePath(50.35)
        val farSurface = surfacePath(51.35)
        val shapes = listOf(path, farPath, surface, farSurface)
        settle(cells, shapes)
        assertTrue(shapes.all { cells.slotOf(it)?.cell === cells.slotOf(path)?.cell }, "one cell")
        // Pick around the far shapes only: a plane between the 3D paths, and terrain around the far surface path. The
        // cell's bounds hold both of each, so the cell is in the pick view.
        val near = path.boundsFor(rc.globeState)!!.boundingBox.center
        val far = farPath.boundsFor(rc.globeState)!!.boundingBox.center
        val normal = earth.worldwind.geom.Vec3(far).subtract(near).normalize()
        val middle = earth.worldwind.geom.Vec3(far).add(near).multiply(0.5)
        val plane = rc.frustum.planes.first()
        val saved = earth.worldwind.geom.Plane(plane.normal.x, plane.normal.y, plane.normal.z, plane.distance)
        val drawnTerrain = rc.terrain
        plane.set(normal.x, normal.y, normal.z, -normal.dot(middle))
        rc.terrain = BasicTerrain(emptyList(), Sector.fromDegrees(51.0, 30.0, 1.0, 1.0), null)
        try {
            val (_, picked) = pickFrame(cells, shapes)
            assertEquals(setOf<Any>(farPath, farSurface), picked.objects.map { it.userObject }.toSet())
            assertEquals(0, pickRenders(shapes), "handled by the batches, not rendered on their own either")
        } finally {
            plane.set(saved.normal.x, saved.normal.y, saved.normal.z, saved.distance)
            rc.terrain = drawnTerrain
        }
    }

    @Test
    fun surfaceShapesOfCellsThatCannotOverlapShareTheirCellsPickDrawables() {
        val cells = ShapeCells()
        // Two clusters on either side of the 45th parallel, interleaved in the layer's order as a layer's shapes in no
        // spatial order are. Together they exceed a cell, which splits, and the clusters land in disjoint cells.
        val count = ShapeCells.MAX_CELL_SHAPES / 2 + 8
        val south = List(count) { surfacePath(44.0 + it * 0.001) }
        val north = List(count) { surfacePath(45.5 + it * 0.001) }
        val shapes = south.zip(north).flatMap { listOf(it.first, it.second) }
        rc.terrain = BasicTerrain(emptyList(), Sector.fromDegrees(43.0, 25.0, 4.0, 10.0), null)
        settle(cells, shapes)
        val southCell = cells.slotOf(south[0])!!.cell
        val northCell = cells.slotOf(north[0])!!.cell
        assertTrue(south.all { cells.slotOf(it)!!.cell === southCell } && north.all { cells.slotOf(it)!!.cell === northCell })
        assertTrue(southCell !== northCell, "two cells")
        val (drawables, picked) = pickFrame(cells, shapes)
        assertEquals(shapes.toSet<Any>(), picked.objects.map { it.userObject }.toSet())
        assertEquals(0, pickRenders(shapes))
        val surfaces = drawables.filterIsInstance<DrawableSurfaceShapeBatch>()
        assertEquals(2, surfaces.size, "one pick drawable per cell, not one per shape: ${surfaces.size}")
        assertEquals(listOf(count, count), surfaces.map { it.runCount })
    }

    @Test
    fun aShapeOnItsOwnBetweenSurfaceShapesKeepsTheirPickOrder() {
        val cells = ShapeCells()
        val first = surfacePath(50.35)
        val between = path3D(50.40).apply { attributes.isDepthTest = false }
        val last = surfacePath(50.37)
        val shapes = listOf(first, between, last)
        settle(cells, shapes)
        val (drawables, picked) = pickFrame(cells, shapes)
        assertEquals(1, between.pickRenders)
        assertEquals(0, first.pickRenders + last.pickRenders)
        assertEquals(3, picked.objects.size)
        val batches = drawables.withIndex().filter { it.value is DrawableSurfaceShapeBatch }.map { it.index }
        val own = drawables.withIndex().filter { it.value !is DrawableSurfaceShapeBatch }.map { it.index }
        assertEquals(2, batches.size, "split around the shape picked on its own: $drawables")
        assertTrue(own.isNotEmpty() && own.all { it > batches[0] && it < batches[1] })
        assertFalse(batches.isEmpty())
    }
}
