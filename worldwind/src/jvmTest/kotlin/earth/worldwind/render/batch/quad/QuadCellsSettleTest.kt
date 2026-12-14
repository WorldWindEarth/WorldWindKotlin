package earth.worldwind.render.batch.quad

import earth.worldwind.draw.DrawableQueue
import earth.worldwind.draw.UploadQueue
import earth.worldwind.geom.Camera
import earth.worldwind.geom.Position
import earth.worldwind.geom.Sector
import earth.worldwind.globe.Globe
import earth.worldwind.globe.terrain.BasicTerrain
import earth.worldwind.layer.RenderableLayer
import earth.worldwind.render.RenderContext
import earth.worldwind.render.RenderResourceCache
import earth.worldwind.render.image.ImageSource
import earth.worldwind.shape.Placemark
import earth.worldwind.shape.PlacemarkAttributes
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Checks that a batched layer asks for the frames its staggered refreshes need after the view, the elevations or the
 * vertical exaggeration change, so a map that draws on demand does not stop on deferred state, and for no more.
 */
class QuadCellsSettleTest {
    /** A window whose redraw request the test clears before each frame, as a frame's reset does. */
    private class Window : RenderContext() {
        fun clearRedrawRequest() { isRedrawRequested = false }
    }

    private lateinit var rc: Window
    private lateinit var globe: Globe
    private lateinit var layer: RenderableLayer

    @BeforeTest
    fun setUp() {
        globe = Globe()
        rc = Window().also {
            it.isOitAvailable = true
            it.globe = globe
            it.globeState = globe.state
            it.camera = Camera()
            it.viewport.set(0, 0, 1000, 1000)
            it.terrain = BasicTerrain(emptyList(), Sector(), null)
            it.renderResourceCache = RenderResourceCache()
            with(it.frustum) {
                val size = 1.0e8
                left.set(1.0, 0.0, 0.0, size)
                right.set(-1.0, 0.0, 0.0, size)
                bottom.set(0.0, 1.0, 0.0, size)
                top.set(0.0, -1.0, 0.0, size)
                near.set(0.0, 0.0, 1.0, size)
                far.set(0.0, 0.0, -1.0, size)
            }
        }
        val icon = ImageSource.fromUrlString("https://example.invalid/icon.png")
        layer = RenderableLayer().apply {
            isPlacemarkBatching = true
            addRenderable(Placemark(Position.fromDegrees(48.5, 31.0, 0.0)).apply {
                attributes = PlacemarkAttributes.createWithImage(icon)
            })
        }
    }

    /** Draws one frame and returns whether it asked for another. */
    private fun draw(): Boolean {
        rc.isPickMode = false
        rc.clearRedrawRequest()
        rc.drawableQueue = DrawableQueue()
        rc.uploadQueue = UploadQueue()
        rc.currentLayer = layer
        layer.render(rc)
        rc.sweepBatchIndexes()
        return rc.isRedrawRequested
    }

    /** Draws frames while they ask for more, up to a bound, and returns how many asked. */
    private fun requestedFrames(): Int {
        var count = 0
        while (count < 20 && draw()) count++
        return count
    }

    private fun settle() { requestedFrames(); assertEquals(false, draw(), "settled") }

    @Test
    fun viewChangeRequestsTheRefreshPeriod() {
        settle()
        rc.modelview.multiplyByTranslation(10.0, 0.0, 0.0)
        // The frame of the change and the next ones until every staggered refresh frame was drawn.
        assertEquals(QuadBatch.LOD_REFRESH_PERIOD - 1, requestedFrames())
    }

    @Test
    fun elevationChangeRequestsTheRefreshPeriod() {
        settle()
        rc.elevationModelTimestamp++
        assertEquals(QuadBatch.LOD_REFRESH_PERIOD - 1, requestedFrames())
    }

    @Test
    fun exaggerationChangeRequestsTheRefreshPeriod() {
        settle()
        globe.verticalExaggeration = 2.0
        assertEquals(QuadBatch.LOD_REFRESH_PERIOD - 1, requestedFrames())
    }

    @Test
    fun stillFramesRequestNothing() {
        settle()
        repeat(QuadBatch.LOD_REFRESH_PERIOD * 2) { assertEquals(false, draw()) }
    }

    @Test
    fun layerWithoutPlacemarksInViewRequestsNothing() {
        settle()
        // Every cell out of view: nothing deferred to catch up on.
        rc.frustum.near.set(0.0, 0.0, 1.0, -1.0e9)
        rc.modelview.multiplyByTranslation(10.0, 0.0, 0.0)
        assertEquals(0, requestedFrames())
    }
}
