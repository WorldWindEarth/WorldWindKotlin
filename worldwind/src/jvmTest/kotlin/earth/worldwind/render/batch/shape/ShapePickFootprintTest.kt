package earth.worldwind.render.batch.shape

import earth.worldwind.PickedObjectList
import earth.worldwind.draw.DrawableQueue
import earth.worldwind.draw.UploadQueue
import earth.worldwind.geom.AltitudeMode
import earth.worldwind.geom.Angle.Companion.degrees
import earth.worldwind.geom.Angle.Companion.fromDegrees
import earth.worldwind.geom.Camera
import earth.worldwind.geom.Line
import earth.worldwind.geom.Position
import earth.worldwind.geom.Sector
import earth.worldwind.geom.Vec3
import earth.worldwind.geom.Viewport
import earth.worldwind.globe.Globe
import earth.worldwind.globe.terrain.Terrain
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
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Checks that a picking frame offers only the surface shapes that can show in the pick region: those whose sector,
 * widened by their outline, meets the terrain the region shows ([ShapeCells.isInPickFootprint]); and offers every shape
 * the terrain test lets through when it cannot tell what the region shows.
 */
class ShapePickFootprintTest {
    /** An upload queue whose uploads reach their buffers at once, without GL. */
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

    /** Terrain on the globe's ellipsoid over a sector around the test shapes: rays hit it where they meet the globe. */
    private class EllipsoidTerrain(private val globe: Globe) : Terrain {
        override val sector = Sector.fromDegrees(45.0, 25.0, 10.0, 10.0)
        var isHit = true
        override fun intersect(line: Line, result: Vec3) = isHit && globe.intersect(line, result)
        override fun surfacePoint(latitude: earth.worldwind.geom.Angle, longitude: earth.worldwind.geom.Angle, result: Vec3) =
            false
        override fun heightLimits(levelNumberDepth: Int, result: FloatArray) {}
    }

    private lateinit var rc: RenderContext
    private lateinit var terrain: EllipsoidTerrain
    private var savedAssemblyTime = 0L

    @BeforeTest
    fun setUp() {
        savedAssemblyTime = RenderContext.maxAssemblyTimeMillis
        RenderContext.maxAssemblyTimeMillis = 1_000_000L
        val globe = Globe()
        rc = RenderContext()
        rc.isOitAvailable = true
        rc.globe = globe
        rc.globeState = globe.state
        rc.camera = Camera()
        rc.viewport.set(0, 0, 1000, 1000)
        terrain = EllipsoidTerrain(globe)
        rc.terrain = terrain
        rc.renderResourceCache = RenderResourceCache()
        rc.currentLayer = RenderableLayer()
        rc.frustum.setToUnitFrustum()
        for (plane in rc.frustum.planes) plane.distance = 1.0e8
    }

    @AfterTest
    fun tearDown() {
        RenderContext.maxAssemblyTimeMillis = savedAssemblyTime
    }

    private fun polygon(lat: Double, lon: Double, size: Double) = Polygon(
        listOf(
            Position.fromDegrees(lat, lon, 0.0), Position.fromDegrees(lat, lon + size, 0.0),
            Position.fromDegrees(lat + size, lon + size, 0.0), Position.fromDegrees(lat + size, lon, 0.0)
        )
    ).apply {
        altitudeMode = AltitudeMode.CLAMP_TO_GROUND
        isFollowTerrain = true
    }

    private fun path(lat: Double, lon: Double, width: Float) = Path(
        listOf(Position.fromDegrees(lat, lon, 0.0), Position.fromDegrees(lat + 0.01, lon, 0.0))
    ).apply {
        altitudeMode = AltitudeMode.CLAMP_TO_GROUND
        isFollowTerrain = true
        attributes.outlineWidth = width
    }

    private fun drawFrame(cells: ShapeCells, shapes: List<AbstractShape>) {
        val uploads = TestUploads()
        rc.isPickMode = false
        rc.drawableQueue = DrawableQueue()
        rc.oitPass = null
        rc.uploadQueue = uploads
        cells.beginFrame(rc)
        for (shape in shapes) cells.render(rc, shape)
        cells.endFrame(rc)
        uploads.apply()
    }

    /**
     * A picking frame of a 9 × 9 pixel region at the middle of the viewport, with a camera 100 km straight above
     * 50.45°N 30.52°E, which the middle of the viewport shows; returns the picked shapes.
     */
    private fun pickFrame(cells: ShapeCells, shapes: List<AbstractShape>): Set<Any?> {
        val region = Viewport(496, 496, 9, 9)
        rc.globe.geographicToCartesianTransform(fromDegrees(50.45), fromDegrees(30.52), 1.0e5, rc.modelview)
        rc.modelview.invertOrthonormal()
        rc.projection.setToPerspectiveProjection(1000, 1000, 45.0.degrees, 1.0e3, 2.0e5)
        rc.modelviewProjection.setToMultiply(rc.projection, rc.modelview)
        rc.frustum.setToModelviewProjection(rc.projection, rc.modelview, rc.viewport, region)
        rc.globe.geographicToCartesian(fromDegrees(50.45), fromDegrees(30.52), 1.0e5, rc.cameraPoint)
        val picked = PickedObjectList()
        rc.isPickMode = true
        rc.drawableQueue = DrawableQueue()
        rc.oitPass = null
        rc.uploadQueue = TestUploads()
        rc.pickedObjects = picked
        rc.pickViewport = region
        cells.beginPick(rc)
        for (shape in shapes) cells.pick(rc, shape)
        cells.endPick(rc)
        rc.isPickMode = false
        return picked.objects.map { it.userObject }.toSet()
    }

    private fun settle(cells: ShapeCells, shapes: List<AbstractShape>) = repeat(12) { drawFrame(cells, shapes) }

    @Test
    fun surfaceShapesAwayFromThePickRegionAreNotOffered() {
        val cells = ShapeCells()
        val under = polygon(50.44, 30.51, 0.02)
        // About 30 km away: in the terrain's sector, far outside the few hundred metres the region shows.
        val away = polygon(50.20, 30.70, 0.02)
        val shapes = listOf(under, away)
        settle(cells, shapes)
        val picked = pickFrame(cells, shapes)
        assertTrue(under in picked)
        assertFalse(away in picked)
    }

    @Test
    fun anOutlineWideEnoughToReachTheRegionIsOffered() {
        val cells = ShapeCells()
        val under = polygon(50.44, 30.51, 0.02)
        // About 2.5 km east of the region's middle: some 30 pixels, a 100 pixel wide outline reaches it.
        val thin = path(50.445, 30.555, 1f)
        val wide = path(50.445, 30.555, 100f)
        val shapes = listOf(under, thin, wide)
        settle(cells, shapes)
        val picked = pickFrame(cells, shapes)
        assertFalse(thin in picked)
        assertTrue(wide in picked)
    }

    @Test
    fun withoutAFootprintTheTerrainTestDecides() {
        val cells = ShapeCells()
        val under = polygon(50.44, 30.51, 0.02)
        val away = polygon(50.20, 30.70, 0.02)
        val shapes = listOf(under, away)
        settle(cells, shapes)
        // The rays miss the terrain (above the horizon, say): every shape in the terrain's sector is offered.
        terrain.isHit = false
        val picked = pickFrame(cells, shapes)
        assertEquals(setOf<Any?>(under, away), picked)
    }
}
