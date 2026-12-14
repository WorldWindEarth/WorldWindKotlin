package earth.worldwind.render.batch.quad

import earth.worldwind.draw.DrawableQueue
import earth.worldwind.draw.UploadQueue
import earth.worldwind.geom.Camera
import earth.worldwind.geom.Position
import earth.worldwind.geom.Sector
import earth.worldwind.globe.Globe
import earth.worldwind.globe.terrain.BasicTerrain
import earth.worldwind.layer.RenderableLayer
import earth.worldwind.render.AbstractRenderable
import earth.worldwind.render.RenderContext
import earth.worldwind.render.RenderResourceCache
import earth.worldwind.shape.Placemark
import earth.worldwind.shape.PlacemarkAttributes
import earth.worldwind.render.image.ImageSource
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Runs every [QuadBatchPickTest] case with picking frames that directly follow a drawn frame of their window, which
 * pick cell by cell ([earth.worldwind.render.batch.BatchCells.pickDrawn]), and checks what that path skips and when it
 * falls back to visiting every renderable.
 */
class QuadBatchCellPickTest : QuadBatchPickTest() {
    override val endsDrawnFrames = true

    private val icon = ImageSource.fromUrlString("https://example.invalid/icon.png")

    /** A renderable that counts its renders in picking frames. */
    private class PickCounter : AbstractRenderable() {
        var pickRenders = 0
        override fun doRender(rc: RenderContext) { if (rc.isPickMode) pickRenders++ }
    }

    /** A placemark that counts how often picking reads whether it is enabled: every visit does. */
    private class Visited(latitude: Double, image: ImageSource) : Placemark(Position.fromDegrees(latitude, 31.0, 0.0)) {
        var pickVisits = 0
        var isPicking = false
        init { attributes = PlacemarkAttributes.createWithImage(image) }
        override var isEnabled: Boolean
            get() = super.isEnabled.also { if (isPicking) pickVisits++ }
            set(value) { super.isEnabled = value }
    }

    private fun windowFor(globe: Globe = Globe()) = RenderContext().also {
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

    private fun draw(rc: RenderContext, layer: RenderableLayer, end: Boolean = true) {
        rc.isPickMode = false
        rc.drawableQueue = DrawableQueue()
        rc.uploadQueue = UploadQueue()
        rc.currentLayer = layer
        layer.render(rc)
        if (end) rc.sweepBatchIndexes()
    }

    private fun pick(rc: RenderContext, layer: RenderableLayer) {
        rc.isPickMode = true
        rc.drawableQueue = DrawableQueue()
        rc.uploadQueue = UploadQueue()
        rc.pickedObjects = earth.worldwind.PickedObjectList()
        rc.currentLayer = layer
        layer.render(rc)
    }

    @Test
    fun otherRenderablesAreStillPicked() {
        val rc = windowFor()
        val other = PickCounter()
        val layer = RenderableLayer().apply {
            isPlacemarkBatching = true
            addAllRenderables(listOf(Placemark(Position.fromDegrees(48.5, 31.0, 0.0)), other))
        }
        draw(rc, layer)
        pick(rc, layer)
        assertEquals(1, other.pickRenders)
    }

    @Test
    fun placemarksOfCellsOutOfThePickViewAreNotVisited() {
        val rc = windowFor()
        // Two cells: a north one and a south one, split by enough placemarks.
        val north = List(QuadCells.MAX_CELL_ICONS + 1) { Visited(60.0 + it * 1e-4, icon) }
        val south = Visited(-40.0, icon)
        val layer = RenderableLayer().apply {
            isPlacemarkBatching = true
            addAllRenderables(north + south)
        }
        repeat(2) { draw(rc, layer) }
        // A frustum that holds only the southern hemisphere's cells: the plane z = 0 of the globe faces south.
        rc.frustum.near.set(0.0, -1.0, 0.0, 0.0)
        north.forEach { it.isPicking = true }
        pick(rc, layer)
        assertEquals(0, north.sumOf { it.pickVisits }, "no placemark of a cell outside the pick view is visited")
    }

    @Test
    fun aRenderableRemovedSinceTheDrawnFrameIsNotPicked() {
        val rc = windowFor()
        val removed = PickCounter()
        val layer = RenderableLayer().apply {
            isPlacemarkBatching = true
            addAllRenderables(listOf(Placemark(Position.fromDegrees(48.5, 31.0, 0.0)), removed))
        }
        draw(rc, layer)
        layer.removeRenderable(removed)
        pick(rc, layer)
        assertEquals(0, removed.pickRenders)
    }

    @Test
    fun aPickAfterAFrameThatDidNotRenderTheLayerVisitsEveryRenderable() {
        val rc = windowFor()
        val placemark = Visited(48.5, icon)
        val layer = RenderableLayer().apply {
            isPlacemarkBatching = true
            addRenderable(placemark)
        }
        draw(rc, layer)
        rc.sweepBatchIndexes() // a drawn frame of the window without this layer
        placemark.isPicking = true
        pick(rc, layer)
        assertEquals(true, placemark.pickVisits > 0, "falls back to visiting every renderable")
    }
}
