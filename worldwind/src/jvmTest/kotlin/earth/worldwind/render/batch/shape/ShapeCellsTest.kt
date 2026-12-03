package earth.worldwind.render.batch.shape

import earth.worldwind.draw.DrawableQueue
import earth.worldwind.geom.AltitudeMode
import earth.worldwind.geom.Camera
import earth.worldwind.geom.Position
import earth.worldwind.geom.Sector
import earth.worldwind.globe.Globe
import earth.worldwind.globe.terrain.BasicTerrain
import earth.worldwind.layer.RenderableLayer
import earth.worldwind.render.RenderContext
import earth.worldwind.render.RenderResourceCache
import earth.worldwind.render.batch.BatchSlotStore
import earth.worldwind.shape.AbstractShape
import earth.worldwind.shape.Path
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotSame
import kotlin.test.assertTrue

/**
 * Checks that [ShapeCells] skips the paths of a cell out of view, still renders each of them once per
 * [ShapeCells.CULLED_CHECK_PERIOD] frames, renders them every frame again once the cell is in view, and places a
 * path again when its geometry moves; and that a batching layer groups only its static shapes and lets removed ones go.
 */
class ShapeCellsTest {
    private class CountingPath(positions: List<Position>) : Path(positions) {
        var renders = 0

        override fun doRender(rc: RenderContext) {
            renders++
            super.doRender(rc)
        }
    }

    private lateinit var rc: RenderContext

    @BeforeTest
    fun setUp() {
        val globe = Globe()
        rc = RenderContext()
        // Batching frames always have an OIT pass (see RenderableLayer).
        rc.isOitAvailable = true
        rc.globe = globe
        rc.globeState = globe.state
        rc.camera = Camera()
        rc.viewport.set(0, 0, 1000, 1000)
        rc.terrain = BasicTerrain(emptyList(), Sector(), null)
        rc.renderResourceCache = RenderResourceCache()
        rc.currentLayer = RenderableLayer()
        rc.drawableQueue = DrawableQueue()
    }

    /** A frustum holding the whole globe, or the unit frustum, which holds nothing at globe scale. */
    private fun setView(isGlobeInView: Boolean) {
        rc.frustum.setToUnitFrustum()
        if (isGlobeInView) for (plane in rc.frustum.planes) plane.distance = 1.0e8
    }

    private fun kyivPath() = CountingPath(
        listOf(Position.fromDegrees(50.40, 30.40, 1000.0), Position.fromDegrees(50.50, 30.60, 1000.0))
    ).apply { altitudeMode = AltitudeMode.ABSOLUTE }

    private fun frame(cells: ShapeCells, shapes: List<AbstractShape>) {
        cells.beginFrame(rc)
        for (shape in shapes) cells.render(rc, shape)
        cells.endFrame(rc)
    }

    @Test
    fun culledPathRendersOncePerCheckPeriodAndEveryFrameBackInView() {
        val cells = ShapeCells()
        // Without the depth test no batch takes the path: it renders on its own whenever its cell is visited.
        val path = kyivPath().apply { attributes.isDepthTest = false }
        setView(isGlobeInView = true)
        frame(cells, listOf(path)) // no bounds yet: renders without a cell
        frame(cells, listOf(path)) // placed in its cell, which takes the path's bounds
        val inView = path.renders

        setView(isGlobeInView = false)
        repeat(ShapeCells.CULLED_CHECK_PERIOD * 2) { frame(cells, listOf(path)) }
        assertEquals(2, path.renders - inView, "one check per period while the cell is out of view")

        setView(isGlobeInView = true)
        val beforeReturn = path.renders
        repeat(4) { frame(cells, listOf(path)) }
        assertEquals(4, path.renders - beforeReturn, "rendered every frame once the cell is in view")
    }

    @Test
    fun surfacePathCulledByTheTerrainSector() {
        val cells = ShapeCells()
        val path = kyivPath().apply {
            altitudeMode = AltitudeMode.CLAMP_TO_GROUND
            isFollowTerrain = true
        }
        setView(isGlobeInView = true)
        rc.terrain = BasicTerrain(emptyList(), Sector.fromDegrees(45.0, 25.0, 10.0, 10.0), null)
        frame(cells, listOf(path))
        frame(cells, listOf(path))
        val inView = path.renders

        // Terrain in view elsewhere: the surface path's cell is culled.
        rc.terrain = BasicTerrain(emptyList(), Sector.fromDegrees(-40.0, -70.0, 10.0, 10.0), null)
        repeat(ShapeCells.CULLED_CHECK_PERIOD) { frame(cells, listOf(path)) }
        assertEquals(1, path.renders - inView)
    }

    @Test
    fun pathMovedInPlaceIsPlacedAgain() {
        val cells = ShapeCells()
        val path = kyivPath()
        setView(isGlobeInView = true)
        frame(cells, listOf(path))
        frame(cells, listOf(path))
        val first = cells.slotOf(path)!!.cell

        // Move it in place to the other side of the globe: its next render assembles it there.
        path.positions[0].setDegrees(-33.9, 151.2, 1000.0)
        path.positions[1].setDegrees(-33.8, 151.3, 1000.0)
        frame(cells, listOf(path))
        frame(cells, listOf(path))
        val second = cells.slotOf(path)!!.cell
        assertNotSame(first, second)
        assertTrue(second.memberCount == 1 && first.memberCount == 0, "the old cell let it go")
    }

    @Test
    fun aBatchingLayerGroupsStaticShapesOnly() {
        val static = kyivPath()
        val dynamic = kyivPath().apply { isDynamic = true }
        setView(isGlobeInView = true)
        val layer = RenderableLayer().apply {
            isShapeBatching = true
            addAllRenderables(listOf(static, dynamic))
        }
        rc.currentLayer = layer
        repeat(2) { layer.render(rc) }
        fun slot(path: Path) = BatchSlotStore.first(path.batchSlots) as ShapeCell.Slot?
        assertTrue(slot(static) != null, "a static path joins a cell")
        assertTrue(slot(dynamic) == null, "a dynamic path renders on its own")
        layer.removeRenderable(static)
        layer.render(rc)
        assertTrue(slot(static) == null, "a removed path leaves its cell")
    }
}
