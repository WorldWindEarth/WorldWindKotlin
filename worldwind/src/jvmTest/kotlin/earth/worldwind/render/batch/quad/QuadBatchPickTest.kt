package earth.worldwind.render.batch.quad

import earth.worldwind.PickedObjectList
import earth.worldwind.draw.Drawable
import earth.worldwind.draw.DrawableQueue
import earth.worldwind.draw.UploadQueue
import earth.worldwind.geom.Angle.Companion.degrees
import earth.worldwind.geom.Angle.Companion.fromDegrees
import earth.worldwind.geom.Camera
import earth.worldwind.geom.Matrix4
import earth.worldwind.geom.Position
import earth.worldwind.geom.Sector
import earth.worldwind.geom.Viewport
import earth.worldwind.globe.Globe
import earth.worldwind.globe.terrain.BasicTerrain
import earth.worldwind.layer.RenderableLayer
import earth.worldwind.render.RenderContext
import earth.worldwind.render.RenderResourceCache
import earth.worldwind.render.image.ImageSource
import earth.worldwind.shape.Label
import earth.worldwind.shape.Placemark
import earth.worldwind.shape.PlacemarkAttributes
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Checks that a picking frame picks the placemarks a batch drew in the last drawn frame from the batch, in one pick
 * pass, without rendering them individually (no textures or drawables of their own), and renders individually only
 * those the batch did not draw, or that its buffers do not hold yet.
 */
open class QuadBatchPickTest {
    /**
     * Whether a drawn frame ends as a window ends it ([RenderContext.sweepBatchIndexes]): a picking frame then directly
     * follows it and picks cell by cell (see [QuadBatchCellPickTest]); otherwise it visits every placemark.
     */
    protected open val endsDrawnFrames = false
    private val image = ImageSource.fromUrlString("https://example.invalid/icon.png")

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

    /** A placemark that counts its individual renders in picking frames. */
    private class Counting(latitude: Double, image: ImageSource) : Placemark(Position.fromDegrees(latitude, 31.0, 0.0)) {
        var pickRenders = 0

        init {
            attributes = PlacemarkAttributes.createWithImage(image)
        }

        override fun doRender(rc: RenderContext) {
            if (rc.isPickMode) pickRenders++
            super.doRender(rc)
        }
    }

    private fun window(globe: Globe = Globe()) = RenderContext().also {
        it.isOitAvailable = true
        it.globe = globe
        it.globeState = globe.state
        it.camera = Camera()
        it.viewport.set(0, 0, 1000, 1000)
        it.terrain = BasicTerrain(emptyList(), Sector(), null)
        it.renderResourceCache = RenderResourceCache()
        it.drawableQueue = DrawableQueue()
        // A camera 1000 km above 50.45°N 30.52°E that sees the test placemarks, which a batch culls when far off
        // screen as the individual path does. The frustum stays the tests' own.
        globe.geographicToCartesianTransform(fromDegrees(50.45), fromDegrees(30.52), 1.0e6, it.modelview)
        it.modelview.invertOrthonormal()
        it.projection.setToPerspectiveProjection(1000, 1000, 45.0.degrees, 1.0e4, 2.0e6)
        it.modelviewProjection.setToMultiply(it.projection, it.modelview)
        globe.geographicToCartesian(fromDegrees(50.45), fromDegrees(30.52), 1.0e6, it.cameraPoint)
        // A frustum around the whole globe: the default one culls a cell once its first frame gave it bounds.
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

    /**
     * Renders a frame of [layer]; its uploads reach their buffers unless [isDrawn] is false: then the returned queue
     * applies them once the frame is drawn.
     */
    /**
     * Gives [rc] a real view: a camera 1000 km straight above 50.45°N 30.52°E, so a point there projects to the middle
     * of the 1000 × 1000 viewport, with the frustum of [region] when it is given (a picking frame).
     */
    private fun lookDown(rc: RenderContext, region: Viewport? = null) {
        rc.globe.geographicToCartesianTransform(fromDegrees(50.45), fromDegrees(30.52), 1.0e6, rc.modelview)
        rc.modelview.invertOrthonormal()
        rc.projection.setToPerspectiveProjection(1000, 1000, 45.0.degrees, 1.0e4, 2.0e6)
        rc.modelviewProjection.setToMultiply(rc.projection, rc.modelview)
        if (region == null) rc.frustum.setToModelviewProjection(rc.projection, rc.modelview, rc.viewport)
        else rc.frustum.setToModelviewProjection(rc.projection, rc.modelview, rc.viewport, region)
    }

    private fun drawFrame(rc: RenderContext, layer: RenderableLayer, isDrawn: Boolean = true): TestUploads {
        val uploads = TestUploads()
        rc.isPickMode = false
        rc.drawableQueue = DrawableQueue()
        rc.uploadQueue = uploads
        rc.currentLayer = layer
        layer.render(rc)
        if (endsDrawnFrames) rc.sweepBatchIndexes()
        if (isDrawn) uploads.apply()
        return uploads
    }

    /** Renders a picking frame of [layer]; returns its queue's drawables and its picked objects. */
    private fun pickFrame(rc: RenderContext, layer: RenderableLayer, region: Viewport? = null): Pair<List<Drawable>, PickedObjectList> {
        val queue = DrawableQueue()
        val picked = PickedObjectList()
        rc.isPickMode = true
        rc.drawableQueue = queue
        rc.uploadQueue = TestUploads()
        rc.pickedObjects = picked
        rc.pickViewport = region
        rc.currentLayer = layer
        layer.render(rc)
        return (0 until queue.count).mapNotNull { queue.getDrawable(it) } to picked
    }

    private fun PickedObjectList.userObjects() = objects.map { it.userObject }.toSet()

    private fun List<Drawable>.pickPasses() =
        filterIsInstance<DrawableQuadBatch>().filter { it.alphaPass == DrawableQuadBatch.ALPHA_PASS_PICK }

    @Test
    fun batchedPlacemarksArePickedFromTheBatch() {
        val rc = window()
        val plain = Counting(48.5, image)
        // A label not drawn leaves the placemark to the batch.
        val labelHidden = Counting(48.6, image).apply {
            label = "label"
            attributes.isDrawLabel = false
        }
        val layer = RenderableLayer().apply {
            isPlacemarkBatching = true
            addAllRenderables(listOf(plain, labelHidden))
        }
        drawFrame(rc, layer)
        val (drawables, picked) = pickFrame(rc, layer)
        assertEquals(setOf<Any>(plain, labelHidden), picked.userObjects())
        assertEquals(1, drawables.pickPasses().size, "one pick pass for the cell")
        assertEquals(0, drawables.size - drawables.pickPasses().size, "no drawable of their own")
        assertEquals(0, plain.pickRenders + labelHidden.pickRenders, "not rendered individually")
    }

    @Test
    fun aPlacemarkWhoseLabelIsDrawnIndividuallyIsPickedIndividually() {
        val rc = window()
        val batched = Counting(48.5, image)
        // Its label is drawn individually, its icon from the batch.
        val labelled = Counting(48.6, image).apply { label = "label" }
        val layer = RenderableLayer().apply {
            isPlacemarkBatching = true
            addAllRenderables(listOf(batched, labelled))
        }
        drawFrame(rc, layer)
        val (_, picked) = pickFrame(rc, layer)
        assertEquals(0, batched.pickRenders)
        assertEquals(1, labelled.pickRenders, "picked individually, so its label can be picked too")
        // (The test icon never loads, so the individual path offers nothing here; the batched one is offered.)
        assertTrue(batched in picked.userObjects())
    }

    @Test
    fun placemarksTheBatchDidNotDrawArePickedIndividually() {
        val rc = window()
        val batched = Counting(48.5, image)
        val onTop = Counting(48.6, image).apply { isAlwaysOnTop = true }
        val hidden = Counting(48.7, image).apply { levelOfDetailSelector = object : Placemark.LevelOfDetailSelector {
                override fun selectLevelOfDetail(rc: RenderContext, placemark: Placemark, cameraDistance: Double) = false
            }
        }
        val layer = RenderableLayer().apply {
            isPlacemarkBatching = true
            addAllRenderables(listOf(batched, onTop, hidden))
        }
        drawFrame(rc, layer)
        val (_, picked) = pickFrame(rc, layer)
        assertEquals(0, batched.pickRenders)
        assertEquals(1, onTop.pickRenders, "drawn individually, picked individually")
        assertEquals(1, hidden.pickRenders, "hidden in the batch: its selector decides again")
        assertTrue(batched in picked.userObjects())
    }

    @Test
    fun aPlacemarkMovedSinceTheLastDrawnFrameIsPickedIndividually() {
        val rc = window()
        val moved = Counting(48.5, image)
        val layer = RenderableLayer().apply {
            isPlacemarkBatching = true
            addRenderable(moved)
        }
        drawFrame(rc, layer)
        moved.position = Position.fromDegrees(48.55, 31.0, 0.0)
        pickFrame(rc, layer)
        assertEquals(1, moved.pickRenders, "the batch holds its old place")
    }

    @Test
    fun placemarksThatCannotReachThePickRegionAreNotOffered() {
        val rc = window()
        val placemark = Counting(48.5, image)
        val layer = RenderableLayer().apply {
            isPlacemarkBatching = true
            addRenderable(placemark)
        }
        drawFrame(rc, layer)
        // The test's modelview-projection is the identity: the placemark's point projects outside the clip volume,
        // so its icon cannot reach any pick region.
        val (drawables, picked) = pickFrame(rc, layer, Viewport(500, 500, 3, 3))
        assertTrue(picked.objects.isEmpty())
        assertTrue(drawables.pickPasses().isEmpty())
        assertEquals(0, placemark.pickRenders, "handled by the batch: not rendered individually either")
    }

    @Test
    fun aPickDrawnBeforeTheLastFrameIsPickedIndividually() {
        val rc = window()
        val placemark = Counting(48.5, image)
        val layer = RenderableLayer().apply {
            isPlacemarkBatching = true
            addRenderable(placemark)
        }
        // The pick is drawn before the frame rendered ahead of it: the GPU does not hold that frame's layout yet.
        val frame = drawFrame(rc, layer, isDrawn = false)
        val (drawables, _) = pickFrame(rc, layer)
        assertEquals(1, placemark.pickRenders)
        assertTrue(drawables.pickPasses().isEmpty())
        // Once that frame is drawn, the batch picks it.
        frame.apply()
        val (later, _) = pickFrame(rc, layer)
        assertEquals(1, placemark.pickRenders)
        assertEquals(1, later.pickPasses().size)
    }

    @Test
    fun aStandaloneLabelIsNotBatchedAndIsPickedIndividuallyOnItsText() {
        val rc = window()
        var pickRenders = 0
        val label = object : Label(Position.fromDegrees(50.45, 30.52, 0.0), "a label long enough to pick on its text") {
            override fun doRender(rc: RenderContext) {
                if (rc.isPickMode) pickRenders++
                super.doRender(rc)
            }
        }
        val layer = RenderableLayer().apply {
            isPlacemarkBatching = true
            addRenderable(label)
        }
        lookDown(rc)
        drawFrame(rc, layer)
        // The point is at the viewport's middle and the text centred above it: pick its text 30 pixels to the right.
        val region = Viewport(530, 503, 3, 3)
        lookDown(rc, region)
        assertEquals(null, label.batchSlots, "never batched")
        val (drawables, picked) = pickFrame(rc, layer, region)
        assertEquals(setOf<Any>(label), picked.userObjects(), "offered: its text reaches the pick region")
        assertTrue(drawables.pickPasses().isEmpty())
        assertEquals(1, pickRenders, "picked individually")
    }

    @Test
    fun aDifferentGlobeStatePicksIndividually() {
        val rc = window()
        val placemark = Counting(48.5, image)
        val layer = RenderableLayer().apply {
            isPlacemarkBatching = true
            addRenderable(placemark)
        }
        drawFrame(rc, layer)
        rc.globeState = Globe(projection = earth.worldwind.globe.projection.MercatorProjection()).state
        pickFrame(rc, layer)
        assertEquals(1, placemark.pickRenders, "the batch holds points of another globe state")
    }

}
