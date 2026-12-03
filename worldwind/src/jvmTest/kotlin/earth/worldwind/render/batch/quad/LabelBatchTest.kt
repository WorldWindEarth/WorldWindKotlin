package earth.worldwind.render.batch.quad

import earth.worldwind.draw.DrawableQueue
import earth.worldwind.geom.Angle.Companion.degrees
import earth.worldwind.geom.Angle.Companion.fromDegrees
import earth.worldwind.geom.Camera
import earth.worldwind.geom.Offset
import earth.worldwind.geom.Position
import earth.worldwind.geom.Sector
import earth.worldwind.geom.Vec2
import earth.worldwind.geom.Vec3
import earth.worldwind.globe.Globe
import earth.worldwind.globe.terrain.BasicTerrain
import earth.worldwind.layer.RenderableLayer
import earth.worldwind.render.Color
import earth.worldwind.render.RenderContext
import earth.worldwind.render.RenderResourceCache
import earth.worldwind.render.batch.BatchSlotStore
import earth.worldwind.shape.Label
import earth.worldwind.shape.OrientationMode
import kotlin.math.PI
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * Checks that a batching layer draws a standalone [Label] from the window's label atlas, as [Label.makeDrawable] places
 * its text image (offset, scale, rotation in both modes), and draws it individually when the batch cannot.
 */
class LabelBatchTest {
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
        globe.geographicToCartesian(fromDegrees(50.45), fromDegrees(30.52), 1.0e6, rc.cameraPoint)
    }

    private fun label(text: String = "label") = Label(Position.fromDegrees(50.45, 30.52, 0.0), text)

    private fun imageOf(label: Label) = assertNotNull(rc.labelAtlas.image(rc, label.text!!, label.attributes))

    /** One frame of [label] through [batch]; returns the label's slot and the queued opaque batch drawable. */
    private fun frame(cells: QuadCells, batch: QuadBatch, label: Label): DrawableQuadBatch? {
        rc.drawableQueue = DrawableQueue()
        cells.beginFrame(rc)
        batch.beginFrame(rc)
        batch.resolvePlacePoint(rc, label, Vec3())
        batch.updateLabel(rc, label, label.attributes, imageOf(label), Label.batchMode(rc, label.attributes))
        batch.endFrame(rc)
        val queue = rc.drawableQueue!!
        return (0 until queue.count).mapNotNull { queue.getDrawable(it) as? DrawableQuadBatch }
            .firstOrNull { it.alphaPass == DrawableQuadBatch.ALPHA_PASS_OPAQUE }
    }

    @Test
    fun aLabelIsOneQuadAtItsOwnPoint() {
        val cells = QuadCells()
        val batch = QuadBatch(cells, null)
        val label = label()
        val drawable = assertNotNull(frame(cells, batch, label))
        assertEquals(1, drawable.segmentCount)
        assertTrue(drawable.isLabelSegment(0))
        assertEquals(1, drawable.segmentSize(0), "one quad: the text image")
        val slot = assertNotNull(cells.slotOf(label))
        assertTrue(slot.isOwn && !slot.isIcon && slot.isVisible)
        assertSame(imageOf(label), slot.labelImage)
        cells.clear()
    }

    @Test
    fun theRecordPlacesTheTextAsTheTextImage() {
        for (mode in listOf(OrientationMode.RELATIVE_TO_SCREEN, OrientationMode.RELATIVE_TO_GLOBE)) {
            val cells = QuadCells()
            val batch = QuadBatch(cells, null)
            val label = label().apply {
                rotation = 30.0.degrees
                rotationMode = mode
                attributes.scale = 1.5
                attributes.textOffset = Offset.topCenter()
            }
            frame(cells, batch, label)
            val slot = assertNotNull(cells.slotOf(label))
            val image = imageOf(label)
            // makeDrawable offsets the text image by the text offset, then scales it: the record in quarter pixels.
            val offset = label.attributes.textOffset.offsetForSize(image.width.toDouble(), image.height.toDouble(), Vec2())
            fun low(v: Int) = (v and 0xFFFF).toShort() / 4.0
            fun high(v: Int) = (v shr 16).toShort() / 4.0
            assertEquals(image.width * 1.5, low(slot.record[2]), 0.25)
            assertEquals(image.height * 1.5, high(slot.record[2]), 0.25)
            assertEquals(offset.x * 1.5, low(slot.record[3]), 0.25)
            assertEquals(offset.y * 1.5, high(slot.record[3]), 0.25)
            // Rotation about the text offset point, relative to the globe when asked: the shader turns it by the heading.
            assertEquals(mode == OrientationMode.RELATIVE_TO_GLOBE, slot.record[0] and (1 shl 8) != 0, "$mode")
            val rotation = (slot.record[4] and 0xFFFF).toShort() / 32767.0 * PI
            assertEquals(30.0 * PI / 180, rotation, 1.0e-4)
            cells.clear()
        }
    }

    @Test
    fun aBatchingLayerBatchesPlainLabelsAndDrawsTheOthersIndividually() {
        val plain = label()
        val onTop = label().apply { isAlwaysOnTop = true }
        val ownDepthOffset = label().apply { depthOffset = -0.1 }
        val translucent = label().apply { attributes.textColor = Color(1f, 1f, 1f, 0.5f) }
        val untested = label().apply { attributes.isDepthTest = false }
        val shaped = label("مرحبا")
        val optedOut = object : Label(Position.fromDegrees(50.45, 30.52, 0.0), "label") {
            override fun canDrawBatched(rc: RenderContext) = false
        }
        // Rendered ahead, so the batch draws the text although the test frustum does not hold the label's point.
        imageOf(plain)
        imageOf(shaped)
        imageOf(translucent)
        imageOf(untested)
        val layer = RenderableLayer().apply {
            isPlacemarkBatching = true
            addAllRenderables(listOf(plain, onTop, ownDepthOffset, translucent, untested, shaped, optedOut))
        }
        rc.currentLayer = layer
        layer.render(rc)
        fun slot(label: Label) = BatchSlotStore.first(label.batchSlots) as QuadBatch.Slot?
        for (label in listOf(plain, shaped, translucent, untested)) {
            assertTrue(assertNotNull(slot(label)).isVisible, "${label.text}: batched")
        }
        for (label in listOf(onTop, ownDepthOffset, optedOut)) {
            assertFalse(assertNotNull(slot(label)).isVisible, "${label.text}: drawn individually, hidden in the batch")
        }
    }

    @Test
    fun translucentLabelsAndLabelsWithoutTheDepthTestBlendInTheOitPass() {
        val translucent = label().apply { attributes.textColor = Color(1f, 1f, 1f, 0.5f) }
        val untested = label().apply { attributes.isDepthTest = false }
        imageOf(translucent)
        imageOf(untested)
        val layer = RenderableLayer().apply {
            isPlacemarkBatching = true
            addAllRenderables(listOf(translucent, untested))
        }
        rc.currentLayer = layer
        layer.render(rc)
        fun slot(label: Label) = assertNotNull(BatchSlotStore.first(label.batchSlots) as QuadBatch.Slot?)
        assertTrue(slot(translucent).isVisible && slot(translucent).mode == QuadBatch.MODE_TRANSLUCENT)
        assertTrue(slot(untested).isVisible && slot(untested).mode == QuadBatch.MODE_NO_DEPTH_TEST)
    }
}
