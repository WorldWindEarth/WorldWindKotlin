package earth.worldwind.render.batch.quad

import earth.worldwind.draw.DrawableQueue
import earth.worldwind.draw.UploadQueue
import earth.worldwind.geom.Angle.Companion.degrees
import earth.worldwind.geom.Angle.Companion.fromDegrees
import earth.worldwind.geom.Camera
import earth.worldwind.geom.Position
import earth.worldwind.geom.Sector
import earth.worldwind.globe.Globe
import earth.worldwind.globe.terrain.BasicTerrain
import earth.worldwind.layer.RenderableLayer
import earth.worldwind.render.RenderContext
import earth.worldwind.render.RenderResourceCache
import earth.worldwind.render.batch.BatchSlotStore
import earth.worldwind.render.image.ImageSource
import earth.worldwind.shape.Placemark
import earth.worldwind.shape.PlacemarkAttributes
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * Checks that a batching layer skips the placemarks of a cell in view that are far off screen, as the individual path
 * does: hidden in the batch without being evaluated, and evaluated and shown again once the view reaches them.
 */
class QuadBatchOffScreenTest {
    private val image = ImageSource.fromUrlString("https://example.invalid/icon.png")

    /** A placemark that counts its evaluations: the attribute selection that follows the off-screen test. */
    private class Counting(latitude: Double, longitude: Double, image: ImageSource) :
        Placemark(Position.fromDegrees(latitude, longitude, 0.0)) {
        var evaluations = 0

        init {
            attributes = PlacemarkAttributes.createWithImage(image)
        }

        override fun determineActiveAttributes(rc: RenderContext) {
            evaluations++
            super.determineActiveAttributes(rc)
        }
    }

    private fun window() = RenderContext().also {
        val globe = Globe()
        it.isOitAvailable = true
        it.globe = globe
        it.globeState = globe.state
        it.camera = Camera()
        it.viewport.set(0, 0, 1000, 1000)
        it.terrain = BasicTerrain(emptyList(), Sector(), null)
        it.renderResourceCache = RenderResourceCache()
    }

    /** Points [rc] straight down at [latitude], [longitude] from 1000 km: about 4 degrees of ground either way. */
    private fun lookDown(rc: RenderContext, latitude: Double, longitude: Double) {
        rc.globe.geographicToCartesian(fromDegrees(latitude), fromDegrees(longitude), 1.0e6, rc.cameraPoint)
        rc.globe.geographicToCartesianTransform(fromDegrees(latitude), fromDegrees(longitude), 1.0e6, rc.modelview)
        rc.modelview.invertOrthonormal()
        rc.projection.setToPerspectiveProjection(1000, 1000, 45.0.degrees, 1.0e4, 2.0e6)
        rc.modelviewProjection.setToMultiply(rc.projection, rc.modelview)
        rc.frustum.setToModelviewProjection(rc.projection, rc.modelview, rc.viewport)
    }

    private fun frame(rc: RenderContext, layer: RenderableLayer) {
        rc.drawableQueue = DrawableQueue()
        rc.uploadQueue = UploadQueue()
        rc.currentLayer = layer
        layer.render(rc)
    }

    private fun slot(placemark: Placemark) = assertNotNull(BatchSlotStore.first(placemark.batchSlots) as QuadBatch.Slot?)

    @Test
    fun aPlacemarkFarOffScreenInACellInViewIsHiddenWithoutEvaluation() {
        val rc = window()
        val near = Counting(50.45, 30.52, image)
        // 20 degrees east: well beyond the view and the off-screen margin, in the same cell.
        val far = Counting(50.45, 50.52, image)
        val layer = RenderableLayer().apply {
            isPlacemarkBatching = true
            addAllRenderables(listOf(near, far))
        }
        lookDown(rc, 50.45, 30.52)
        repeat(3) { frame(rc, layer) }
        assertSame(slot(near).batch, slot(far).batch, "one cell, in view")
        assertTrue(slot(near).isVisible, "the placemark in view is batched")
        assertFalse(slot(far).isVisible, "the one far off screen draws nothing")
        assertEquals(0, far.evaluations, "and is not evaluated")
        assertEquals(QuadBatch.LOD_NONE, slot(far).lodState, "nor keeps a state to reuse")

        // The view moves to it: evaluated and drawn at once; the other one is now far off screen.
        lookDown(rc, 50.45, 50.52)
        frame(rc, layer)
        assertTrue(far.evaluations > 0, "evaluated once in view")
        assertTrue(slot(far).isVisible, "and batched")
        assertFalse(slot(near).isVisible, "the first one hidden in turn")
    }
}
