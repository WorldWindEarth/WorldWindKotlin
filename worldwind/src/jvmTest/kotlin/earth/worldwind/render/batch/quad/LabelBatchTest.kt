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
 * Checks that a batching layer draws a standalone [Label] from the window's glyph atlas, as [Label.makeDrawable] places
 * its text image (offset, scale, rotation in both modes), and draws it individually when the batch cannot.
 */
class LabelBatchTest {
    private lateinit var rc: RenderContext

    @BeforeTest
    fun setUp() {
        val globe = Globe()
        rc = RenderContext()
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

    private fun layoutOf(label: Label) = assertNotNull(rc.glyphAtlas.layout(rc, label.text!!, label.attributes))

    /** One frame of [label] through [batch]; returns the label's slot and the queued opaque batch drawable. */
    private fun frame(cells: QuadCells, batch: QuadBatch, label: Label): DrawableQuadBatch? {
        rc.drawableQueue = DrawableQueue()
        cells.beginFrame(rc)
        batch.beginFrame(rc)
        batch.resolvePlacePoint(rc, label, Vec3())
        assertTrue(batch.updateLabel(rc, label, label.attributes, layoutOf(label)))
        batch.endFrame(rc)
        val queue = rc.drawableQueue!!
        return (0 until queue.count).mapNotNull { queue.getDrawable(it) as? DrawableQuadBatch }
            .firstOrNull { it.alphaPass == DrawableQuadBatch.ALPHA_PASS_OPAQUE }
    }

    @Test
    fun aLabelIsAQuadPerGlyphAtItsOwnPoint() {
        val cells = QuadCells()
        val batch = QuadBatch(cells, null)
        val label = label()
        val drawable = assertNotNull(frame(cells, batch, label))
        assertEquals(1, drawable.segmentCount)
        assertTrue(drawable.isGlyphSegment(0))
        assertEquals(5, drawable.segmentSize(0), "one quad per glyph of 'label'")
        val slot = assertNotNull(cells.slotOf(label))
        assertTrue(slot.isOwn && !slot.isIcon && slot.isVisible)
        assertSame(layoutOf(label), slot.textLayout)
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
            val layout = layoutOf(label)
            // makeDrawable offsets the text image of the layout's size by the text offset, then scales it.
            val offset = label.attributes.textOffset.offsetForSize(layout.width.toDouble(), layout.height.toDouble(), Vec2())
            assertEquals(offset.x, slot.labelOffsetX)
            assertEquals(offset.y, slot.labelOffsetY)
            assertEquals(1.5, slot.labelScale)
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
        // Laid out ahead, so the batch draws the text although the test frustum does not hold the label's point.
        layoutOf(plain)
        val layer = RenderableLayer().apply {
            isPlacemarkBatching = true
            addAllRenderables(listOf(plain, onTop, ownDepthOffset, translucent, untested, shaped, optedOut))
        }
        rc.currentLayer = layer
        layer.render(rc)
        fun slot(label: Label) = BatchSlotStore.first(label.batchSlots) as QuadBatch.Slot?
        assertTrue(assertNotNull(slot(plain)).isVisible, "batched")
        for (label in listOf(onTop, ownDepthOffset, translucent, untested, shaped, optedOut)) {
            assertFalse(assertNotNull(slot(label)).isVisible, "${label.text}: drawn individually, hidden in the batch")
        }
    }
}
