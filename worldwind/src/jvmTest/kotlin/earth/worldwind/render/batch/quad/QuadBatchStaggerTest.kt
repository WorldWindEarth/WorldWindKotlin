package earth.worldwind.render.batch.quad

import earth.worldwind.draw.DrawableQueue
import earth.worldwind.geom.AltitudeMode
import earth.worldwind.geom.Angle
import earth.worldwind.geom.Angle.Companion.fromDegrees
import earth.worldwind.geom.Camera
import earth.worldwind.geom.Line
import earth.worldwind.geom.Position
import earth.worldwind.geom.Sector
import earth.worldwind.geom.Vec3
import earth.worldwind.globe.Globe
import earth.worldwind.globe.terrain.Terrain
import earth.worldwind.layer.RenderableLayer
import earth.worldwind.render.RenderContext
import earth.worldwind.render.RenderResourceCache
import earth.worldwind.render.image.ImageSource
import earth.worldwind.shape.Placemark
import earth.worldwind.shape.PlacemarkAttributes
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Checks the staggering of [QuadBatch]'s per-frame work while the camera moves: a zoom does not evaluate every
 * placemark in every frame ([QuadBatch.reuseFrameState]), and a terrain-dependent point is resolved again every
 * [QuadBatch.LOD_REFRESH_PERIOD]th frame, and at once when its cell comes back into view or the vertical exaggeration
 * changes ([QuadBatch.resolvePlacePoint]).
 */
class QuadBatchStaggerTest {
    /** A terrain without tiles that counts the surface point lookups made of it. */
    private class CountingTerrain : Terrain {
        var lookups = 0
        override val sector = Sector()
        override fun intersect(line: Line, result: Vec3) = false
        override fun surfacePoint(latitude: Angle, longitude: Angle, result: Vec3): Boolean {
            lookups++
            return false
        }
        override fun heightLimits(levelNumberDepth: Int, result: FloatArray) {}
    }

    private lateinit var rc: RenderContext
    private lateinit var globe: Globe
    private val terrain = CountingTerrain()
    private val image = ImageSource.fromUrlString("https://example.invalid/icon.png")
    private val cells = QuadCells()
    private val batch = QuadBatch(cells, null)

    @BeforeTest
    fun setUp() {
        globe = Globe()
        rc = RenderContext()
        rc.isOitAvailable = true
        rc.globe = globe
        rc.globeState = globe.state
        rc.camera = Camera()
        rc.viewport.set(0, 0, 1000, 1000)
        rc.terrain = terrain
        rc.renderResourceCache = RenderResourceCache()
        rc.currentLayer = RenderableLayer()
        rc.drawableQueue = DrawableQueue()
        cameraAt(1.0e6)
    }

    private fun cameraAt(altitude: Double) {
        globe.geographicToCartesian(fromDegrees(50.45), fromDegrees(30.52), altitude, rc.cameraPoint)
    }

    private fun placemark(altitudeMode: AltitudeMode = AltitudeMode.ABSOLUTE) =
        Placemark(Position.fromDegrees(50.45, 30.52, 0.0)).apply {
            attributes = PlacemarkAttributes.createWithImage(image)
            this.altitudeMode = altitudeMode
        }

    /** One frame of the batch: whether it reused the placemark's recorded state. */
    private fun frame(placemark: Placemark): Boolean {
        cells.beginFrame(rc)
        batch.beginFrame(rc)
        batch.resolvePlacePoint(rc, placemark, Vec3())
        val reused = batch.reuseFrameState(rc, placemark)
        if (!reused) {
            batch.update(rc, placemark, placemark.attributes)
            batch.recordFrameState(rc, placemark, QuadBatch.LOD_BATCHED)
        }
        batch.endFrame(rc)
        return reused
    }

    private fun settle(placemark: Placemark) = repeat(QuadBatch.LOD_REFRESH_PERIOD * 2) { frame(placemark) }

    private fun assertOncePerPeriod(evaluated: List<Boolean>) {
        val period = QuadBatch.LOD_REFRESH_PERIOD
        assertTrue(evaluated.windowed(period).all { window -> window.any { it } }, "once every $period frames: $evaluated")
        assertTrue(evaluated.count { it } <= evaluated.size / period + 1, "not more often: $evaluated")
    }

    @Test
    fun zoomEvaluatesOncePerPeriod() {
        val placemark = placemark()
        settle(placemark)
        var altitude = 1.0e6
        // 6% closer every frame: well beyond any per-frame tolerance, within the tolerance over a refresh period.
        val evaluated = List(QuadBatch.LOD_REFRESH_PERIOD * 4) {
            altitude *= 0.94
            cameraAt(altitude)
            !frame(placemark)
        }
        assertOncePerPeriod(evaluated)
    }

    @Test
    fun fastZoomEvaluatesInTheNextFrame() {
        val placemark = placemark()
        settle(placemark)
        // The next frame is not a forced one, so only the distance can decide.
        while (frame(placemark).not()) Unit
        cameraAt(1.0e6 * (1 - QuadBatch.LOD_DISTANCE_TOLERANCE * 1.5))
        assertFalse(frame(placemark), "a jump beyond the tolerance is evaluated at once")
    }

    @Test
    fun terrainPointIsResolvedOncePerPeriod() {
        val placemark = placemark(AltitudeMode.CLAMP_TO_GROUND)
        settle(placemark)
        val resolved = List(QuadBatch.LOD_REFRESH_PERIOD * 4) {
            val before = terrain.lookups
            frame(placemark)
            terrain.lookups > before
        }
        assertOncePerPeriod(resolved)
    }

    @Test
    fun terrainPointIsResolvedWhenTheCellReturns() {
        val placemark = placemark(AltitudeMode.CLAMP_TO_GROUND)
        settle(placemark)
        // Up to a frame in which it is not due.
        while (true) {
            val before = terrain.lookups
            frame(placemark)
            if (terrain.lookups > before) break
        }
        cells.beginFrame(rc)
        batch.onCulledFrame()
        val before = terrain.lookups
        frame(placemark)
        assertEquals(before + 1, terrain.lookups, "resolved in the first frame back in view")
    }

    @Test
    fun terrainPointIsResolvedWhenTheExaggerationChanges() {
        val placemark = placemark(AltitudeMode.CLAMP_TO_GROUND)
        settle(placemark)
        while (true) {
            val before = terrain.lookups
            frame(placemark)
            if (terrain.lookups > before) break
        }
        globe.verticalExaggeration = 2.0
        val before = terrain.lookups
        frame(placemark)
        assertEquals(before + 1, terrain.lookups, "resolved in the frame of the change")
    }

    @Test
    fun absolutePointIsNotResolvedAgain() {
        val placemark = placemark()
        settle(placemark)
        val before = terrain.lookups
        repeat(QuadBatch.LOD_REFRESH_PERIOD * 2) { frame(placemark) }
        assertEquals(before, terrain.lookups)
    }
}
