package earth.worldwind.render.batch.quad

import earth.worldwind.draw.DrawableOitPass
import earth.worldwind.draw.DrawableQueue
import earth.worldwind.geom.Angle.Companion.fromDegrees
import earth.worldwind.geom.Camera
import earth.worldwind.geom.Position
import earth.worldwind.geom.Sector
import earth.worldwind.geom.Vec3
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
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNotSame
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * Checks that a [QuadBatch] draws a placemark's label from the window's glyph atlas: a quad per glyph at the
 * icon's point, after the icon's run, kept on frames that reuse the placemark's state, laid out again when the text
 * changes, colored from vertex data.
 */
class QuadBatchLabelTest {
    private lateinit var rc: RenderContext
    private lateinit var queue: DrawableQueue
    /** Whether the last [frame] reused the placemark's state instead of evaluating it. */
    private var lastFrameReused = false
    private val image = ImageSource.fromUrlString("https://example.invalid/icon.png")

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
        globe.geographicToCartesian(fromDegrees(50.45), fromDegrees(30.52), 1.0e6, rc.cameraPoint)
    }

    private fun placemark() = Placemark(Position.fromDegrees(50.45, 30.52, 0.0)).apply {
        attributes = PlacemarkAttributes.createWithImage(image)
        label = "label"
    }

    private fun layoutOf(placemark: Placemark) =
        assertNotNull(rc.glyphAtlas.layout(rc, placemark.label!!, placemark.attributes.labelAttributes))

    /** One frame: the label is shown unless the state is reused; returns the queued opaque batch drawable. */
    private fun frame(cells: QuadCells, batch: QuadBatch, placemark: Placemark): DrawableQuadBatch? {
        queue = DrawableQueue()
        rc.drawableQueue = queue
        cells.beginFrame(rc)
        batch.beginFrame(rc)
        batch.resolvePlacePoint(rc, placemark, Vec3())
        lastFrameReused = batch.reuseFrameState(rc, placemark)
        if (!lastFrameReused) {
            assertTrue(batch.updateLabel(rc, placemark, placemark.attributes, layoutOf(placemark)))
            batch.update(rc, placemark, placemark.attributes)
            batch.recordFrameState(rc, placemark, QuadBatch.LOD_BATCHED)
        }
        batch.endFrame(rc)
        return (0 until queue.count).mapNotNull { queue.getDrawable(it) as? DrawableQuadBatch }
            .firstOrNull { it.alphaPass == DrawableQuadBatch.ALPHA_PASS_OPAQUE }
    }

    private fun setUpBatch(): Pair<QuadCells, QuadBatch> {
        val cells = QuadCells()
        return cells to QuadBatch(cells, null)
    }

    @Test
    fun theLabelIsAQuadPerGlyphAfterTheIcon() {
        val (cells, batch) = setUpBatch()
        val placemark = placemark()
        val drawable = assertNotNull(frame(cells, batch, placemark))
        assertEquals(2, drawable.segmentCount, "an icon segment, then a glyph segment")
        assertFalse(drawable.isGlyphSegment(0))
        assertEquals(1, drawable.segmentSize(0))
        assertTrue(drawable.isGlyphSegment(1))
        assertEquals(5, drawable.segmentSize(1), "one quad per glyph of 'label'")
        val icon = assertNotNull(cells.slotOf(placemark))
        val label = assertNotNull(icon.label)
        assertTrue(label.isVisible)
        assertEquals(5, label.quadCount)
        assertTrue(label.run!!.order > icon.run!!.order, "labels draw after icons")
        assertSame(layoutOf(placemark), label.textLayout)
    }

    @Test
    fun theLabelStaysOnFramesThatReuseThePlacemarksState() {
        val (cells, batch) = setUpBatch()
        val placemark = placemark()
        var reusedFrames = 0
        repeat(QuadBatch.LOD_REFRESH_PERIOD * 3) {
            val drawable = assertNotNull(frame(cells, batch, placemark))
            assertEquals(2, drawable.segmentCount, "frame $it: icon and label drawn")
            assertTrue(cells.slotOf(placemark)!!.label!!.isVisible)
            if (lastFrameReused) reusedFrames++
        }
        assertTrue(reusedFrames > 0)
    }

    @Test
    fun aNewTextIsLaidOutAgain() {
        val (cells, batch) = setUpBatch()
        val placemark = placemark()
        frame(cells, batch, placemark)
        val first = cells.slotOf(placemark)!!.label!!.textLayout
        placemark.label = "longer label"
        val drawable = assertNotNull(frame(cells, batch, placemark))
        val label = cells.slotOf(placemark)!!.label!!
        assertNotSame(first, label.textLayout)
        assertEquals(11, label.quadCount, "the blank takes no quad")
        assertEquals(11, drawable.segmentSize(1))
    }

    @Test
    fun colorsAreVertexDataNotGlyphs() {
        val (cells, batch) = setUpBatch()
        val placemark = placemark()
        frame(cells, batch, placemark)
        val label = cells.slotOf(placemark)!!.label!!
        val layout = label.textLayout
        val textColor = label.record[6]
        placemark.attributes.labelAttributes.textColor.set(1f, 0f, 0f, 1f)
        frame(cells, batch, placemark)
        assertSame(layout, label.textLayout, "the same glyphs")
        assertNotEquals(textColor, label.record[6], "a new text color in the record")
    }


    /** One frame in which the placemark's label is out of range: hidden, the icon shown. */
    private fun hiddenLabelFrame(cells: QuadCells, batch: QuadBatch, placemark: Placemark) {
        queue = DrawableQueue()
        rc.drawableQueue = queue
        cells.beginFrame(rc)
        batch.beginFrame(rc)
        batch.resolvePlacePoint(rc, placemark, Vec3())
        batch.hideLabel(placemark, isPending = false)
        batch.update(rc, placemark, placemark.attributes)
        batch.recordFrameState(rc, placemark, QuadBatch.LOD_BATCHED)
        batch.endFrame(rc)
    }

    @Test
    fun aLabelHiddenForLongLetsGoOfItsGlyphQuads() {
        val (cells, batch) = setUpBatch()
        val placemark = placemark()
        frame(cells, batch, placemark)
        val label = cells.slotOf(placemark)!!.label!!
        repeat(QuadBatch.GLYPH_RELEASE_FRAMES.toInt()) { hiddenLabelFrame(cells, batch, placemark) }
        assertTrue(label.quad >= 0, "within the release period the glyph quads stay laid out")
        hiddenLabelFrame(cells, batch, placemark)
        assertEquals(null, label.run)
        assertEquals(-1, label.quad, "out of the cell's data")
        assertSame(label, cells.slotOf(placemark)!!.label, "the slot and its layout stay")
        // Shown again by the next full evaluation (a reused state keeps it hidden, as it was), which lays it out.
        var drawable = frame(cells, batch, placemark)
        repeat(QuadBatch.LOD_REFRESH_PERIOD) { if (lastFrameReused) drawable = frame(cells, batch, placemark) }
        assertFalse(lastFrameReused)
        assertEquals(2, assertNotNull(drawable).segmentCount, "shown again: laid out again")
        assertTrue(label.isVisible && label.quad >= 0)
    }

    @Test
    fun aCellOutOfViewForLongLetsGoOfItsGlyphsAndShowsThemOnReturn() {
        val (cells, batch) = setUpBatch()
        val placemark = placemark()
        repeat(QuadBatch.LOD_REFRESH_PERIOD) { frame(cells, batch, placemark) }
        val icon = cells.slotOf(placemark)!!
        val label = icon.label!!
        repeat(QuadBatch.CULLED_TRIM_FRAMES) { batch.onCulledFrame() }
        assertEquals(-1, label.quad, "glyph quads out of the cell's data")
        assertTrue(icon.quad >= 0, "the icon stays")
        assertEquals(QuadBatch.LOD_NONE, icon.lodState, "its placemark is evaluated in full on return")
        val drawable = assertNotNull(frame(cells, batch, placemark))
        assertFalse(lastFrameReused)
        assertEquals(2, drawable.segmentCount, "icon and label drawn again")
    }

    @Test
    fun aDisabledPlacemarkKeepsItsSlotForAWhile() {
        val (cells, batch) = setUpBatch()
        val placemark = placemark()
        frame(cells, batch, placemark)
        val icon = cells.slotOf(placemark)!!
        fun skippedFrame() {
            rc.drawableQueue = DrawableQueue()
            cells.beginFrame(rc)
            batch.beginFrame(rc)
            batch.keepSkipped(rc, placemark)
            batch.endFrame(rc)
        }
        repeat(QuadBatch.SKIPPED_RELEASE_FRAMES.toInt()) { skippedFrame() }
        assertSame(icon, cells.slotOf(placemark), "kept while disabled for a short while")
        assertFalse(icon.isVisible, "hidden")
        val drawable = assertNotNull(frame(cells, batch, placemark))
        assertFalse(lastFrameReused, "enabled again, it is evaluated in full")
        assertEquals(2, drawable.segmentCount, "and shown")
        repeat(QuadBatch.SKIPPED_RELEASE_FRAMES.toInt() + 2) { skippedFrame() }
        assertEquals(null, cells.slotOf(placemark), "disabled for long, it leaves the cell")
        assertEquals(0, batch.slotCount)
    }

    @Test
    fun aHiddenLabelKeepsItsLayout() {
        val (cells, batch) = setUpBatch()
        val placemark = placemark()
        frame(cells, batch, placemark)
        val label = cells.slotOf(placemark)!!.label!!
        val layout = label.textLayout
        queue = DrawableQueue()
        rc.drawableQueue = queue
        cells.beginFrame(rc)
        batch.beginFrame(rc)
        batch.resolvePlacePoint(rc, placemark, Vec3())
        batch.hideLabel(placemark, isPending = false)
        batch.update(rc, placemark, placemark.attributes)
        batch.endFrame(rc)
        assertFalse(label.isVisible)
        assertSame(layout, label.textLayout, "showing it again costs no layout")
    }

    @Test
    fun withOitTheSoftGlyphTexelsBlendInTheOitPassAndTheCoresStayOpaque() {
        rc.isOitActive = true
        val (cells, batch) = setUpBatch()
        val placemark = placemark()
        val opaque = assertNotNull(frame(cells, batch, placemark))
        assertTrue(opaque.isGlyphSegment(1), "glyph cores in the opaque pass, with depth writes")
        val oit = (0 until queue.count).firstNotNullOf { queue.getDrawable(it) as? DrawableOitPass }
        val soft = (0 until oit.children.count).map { oit.children.getDrawable(it) as DrawableQuadBatch }.single()
        assertEquals(DrawableQuadBatch.ALPHA_PASS_SOFT, soft.alphaPass)
        assertTrue((0 until soft.segmentCount).any { soft.isGlyphSegment(it) }, "soft glyph texels in the OIT pass")
        assertTrue((0 until queue.count).none { (queue.getDrawable(it) as? DrawableQuadBatch)?.alphaPass ==
            DrawableQuadBatch.ALPHA_PASS_SOFT }, "no soft pass left in the queue")
    }
}
