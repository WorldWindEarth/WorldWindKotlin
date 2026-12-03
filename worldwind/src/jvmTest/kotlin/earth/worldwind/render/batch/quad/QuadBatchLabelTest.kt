package earth.worldwind.render.batch.quad

import earth.worldwind.draw.DrawableOitPass
import earth.worldwind.draw.DrawableQueue
import earth.worldwind.geom.Angle.Companion.fromDegrees
import earth.worldwind.geom.Camera
import earth.worldwind.geom.AltitudeMode
import earth.worldwind.geom.Offset
import earth.worldwind.geom.Position
import earth.worldwind.geom.Sector
import earth.worldwind.geom.Vec3
import earth.worldwind.globe.Globe
import earth.worldwind.globe.terrain.BasicTerrain
import earth.worldwind.layer.RenderableLayer
import earth.worldwind.render.Color
import earth.worldwind.render.RenderContext
import earth.worldwind.render.RenderResourceCache
import earth.worldwind.render.image.ImageSource
import earth.worldwind.shape.Label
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
 * Checks that a [QuadBatch] draws a placemark's label from the window's label atlas: one quad of its text image at the
 * icon's point, after the icon's run, kept on frames that reuse the placemark's state, written again when the text or
 * its colors change, and, with an order-independent transparency pass, translucent labels batched in it.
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

    private fun imageOf(placemark: Placemark) =
        assertNotNull(rc.labelAtlas.image(rc, placemark.label!!, placemark.attributes.labelAttributes))

    private fun modeOf(placemark: Placemark) = assertNotNull(Label.batchMode(rc, placemark.attributes.labelAttributes))

    /** One frame: the label is shown unless the state is reused; returns the queued opaque batch drawable. */
    private fun frame(cells: QuadCells, batch: QuadBatch, placemark: Placemark): DrawableQuadBatch? {
        queue = DrawableQueue()
        rc.drawableQueue = queue
        cells.beginFrame(rc)
        batch.beginFrame(rc)
        batch.resolvePlacePoint(rc, placemark, Vec3())
        lastFrameReused = batch.reuseFrameState(rc, placemark)
        if (!lastFrameReused) {
            batch.updateLabel(rc, placemark, placemark.attributes, imageOf(placemark), modeOf(placemark))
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
    fun theLabelIsOneQuadAfterTheIcon() {
        val (cells, batch) = setUpBatch()
        val placemark = placemark()
        val drawable = assertNotNull(frame(cells, batch, placemark))
        assertEquals(2, drawable.segmentCount, "an icon segment, then a label segment")
        assertFalse(drawable.isLabelSegment(0))
        assertEquals(1, drawable.segmentSize(0))
        assertTrue(drawable.isLabelSegment(1))
        assertEquals(1, drawable.segmentSize(1), "one quad: the text image")
        val icon = assertNotNull(cells.slotOf(placemark))
        val label = assertNotNull(icon.label)
        assertTrue(label.isVisible)
        assertTrue(label.run!!.order > icon.run!!.order, "labels draw after icons")
        assertSame(imageOf(placemark), label.labelImage)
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
    fun aNewTextTakesANewImage() {
        val (cells, batch) = setUpBatch()
        val placemark = placemark()
        frame(cells, batch, placemark)
        val label = cells.slotOf(placemark)!!.label!!
        val first = assertNotNull(label.labelImage)
        val firstSize = label.record[2]
        placemark.label = "longer label"
        val drawable = assertNotNull(frame(cells, batch, placemark))
        assertNotSame(first, label.labelImage)
        assertNotEquals(firstSize, label.record[2], "the quad takes the new image's size")
        assertEquals(1, drawable.segmentSize(1))
    }

    @Test
    fun colorsAreInTheImage() {
        val (cells, batch) = setUpBatch()
        val placemark = placemark()
        frame(cells, batch, placemark)
        val label = cells.slotOf(placemark)!!.label!!
        val image = label.labelImage
        val tint = label.record[6]
        placemark.attributes.labelAttributes.textColor.set(1f, 0f, 0f, 1f)
        frame(cells, batch, placemark)
        assertNotSame(image, label.labelImage, "another text color is another image")
        assertEquals(tint, label.record[6], "the quad stays untinted")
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
    fun aLabelHiddenForLongLetsGoOfItsQuad() {
        val (cells, batch) = setUpBatch()
        val placemark = placemark()
        frame(cells, batch, placemark)
        val label = cells.slotOf(placemark)!!.label!!
        repeat(QuadBatch.LABEL_RELEASE_FRAMES.toInt()) { hiddenLabelFrame(cells, batch, placemark) }
        assertTrue(label.quad >= 0, "within the release period the quad stays laid out")
        hiddenLabelFrame(cells, batch, placemark)
        assertEquals(null, label.run)
        assertEquals(-1, label.quad, "out of the cell's data")
        assertSame(label, cells.slotOf(placemark)!!.label, "the slot and its image stay")
        // Shown again by the next full evaluation (a reused state keeps it hidden, as it was), which lays it out.
        var drawable = frame(cells, batch, placemark)
        repeat(QuadBatch.LOD_REFRESH_PERIOD) { if (lastFrameReused) drawable = frame(cells, batch, placemark) }
        assertFalse(lastFrameReused)
        assertEquals(2, assertNotNull(drawable).segmentCount, "shown again: laid out again")
        assertTrue(label.isVisible && label.quad >= 0)
    }

    @Test
    fun aCellOutOfViewForLongLetsGoOfItsLabelsAndShowsThemOnReturn() {
        val (cells, batch) = setUpBatch()
        val placemark = placemark()
        repeat(QuadBatch.LOD_REFRESH_PERIOD) { frame(cells, batch, placemark) }
        val icon = cells.slotOf(placemark)!!
        val label = icon.label!!
        repeat(QuadBatch.CULLED_TRIM_FRAMES) { batch.onCulledFrame() }
        assertEquals(-1, label.quad, "the label's quad out of the cell's data")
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
    fun aHiddenLabelKeepsItsImage() {
        val (cells, batch) = setUpBatch()
        val placemark = placemark()
        frame(cells, batch, placemark)
        val label = cells.slotOf(placemark)!!.label!!
        val image = label.labelImage
        queue = DrawableQueue()
        rc.drawableQueue = queue
        cells.beginFrame(rc)
        batch.beginFrame(rc)
        batch.resolvePlacePoint(rc, placemark, Vec3())
        batch.hideLabel(placemark, isPending = false)
        batch.update(rc, placemark, placemark.attributes)
        batch.endFrame(rc)
        assertFalse(label.isVisible)
        assertSame(image, label.labelImage, "showing it again costs no rendering")
    }

    @Test
    fun withOitTheSoftLabelTexelsBlendInTheOitPassAndTheCoresStayOpaque() {
        rc.isOitActive = true
        val (cells, batch) = setUpBatch()
        val placemark = placemark()
        val opaque = assertNotNull(frame(cells, batch, placemark))
        assertTrue(opaque.isLabelSegment(1), "opaque label texels in the opaque pass, with depth writes")
        val oit = (0 until queue.count).firstNotNullOf { queue.getDrawable(it) as? DrawableOitPass }
        val soft = (0 until oit.children.count).map { oit.children.getDrawable(it) as DrawableQuadBatch }.single()
        assertEquals(DrawableQuadBatch.ALPHA_PASS_SOFT, soft.alphaPass)
        assertTrue((0 until soft.segmentCount).any { soft.isLabelSegment(it) }, "soft label texels in the OIT pass")
        assertTrue((0 until queue.count).none { (queue.getDrawable(it) as? DrawableQuadBatch)?.alphaPass ==
            DrawableQuadBatch.ALPHA_PASS_SOFT }, "no soft pass left in the queue")
    }

    @Test
    fun translucentTextIsBatchedOnlyWithOitAndDrawsWhollyInIt() {
        val translucent = placemark().apply { attributes.labelAttributes.textColor = Color(1f, 1f, 1f, 0.5f) }
        assertEquals(null, Label.batchMode(rc, translucent.attributes.labelAttributes), "without OIT: sorted")
        rc.isOitActive = true
        val (cells, batch) = setUpBatch()
        frame(cells, batch, translucent)
        val label = cells.slotOf(translucent)!!.label!!
        assertEquals(QuadBatch.MODE_TRANSLUCENT, label.mode)
        val oit = (0 until queue.count).firstNotNullOf { queue.getDrawable(it) as? DrawableOitPass }
        val all = (0 until oit.children.count).map { oit.children.getDrawable(it) as DrawableQuadBatch }
            .single { it.alphaPass == DrawableQuadBatch.ALPHA_PASS_ALL }
        assertTrue((0 until all.segmentCount).any { all.isLabelSegment(it) }, "the whole label in the OIT pass")
    }

    /** One frame of [placemark] with its label and leader shown; returns its icon slot. */
    private fun frameWithLeader(cells: QuadCells, batch: QuadBatch, placemark: Placemark): QuadBatch.Slot {
        queue = DrawableQueue()
        rc.drawableQueue = queue
        cells.beginFrame(rc)
        batch.beginFrame(rc)
        batch.resolvePlacePoint(rc, placemark, Vec3())
        batch.updateLabel(rc, placemark, placemark.attributes, imageOf(placemark), modeOf(placemark))
        batch.updateLeader(rc, placemark, placemark.attributes)
        batch.update(rc, placemark, placemark.attributes)
        batch.endFrame(rc)
        return assertNotNull(cells.slotOf(placemark))
    }

    private fun raisedPlacemark(billboarding: Boolean) = placemark().apply {
        position.altitude = 1000.0
        altitudeMode = AltitudeMode.ABSOLUTE
        isBillboardingEnabled = billboarding
        isEyeDistanceScaling = true
        eyeDistanceScalingThreshold = 123456.0
        attributes.imageOffset = Offset.center()
        attributes.minimumImageScale = 0.5
        attributes.isDrawLeader = true
    }

    private fun leaderOf(billboarding: Boolean, scaling: Boolean): QuadBatch.Slot {
        val (cells, batch) = setUpBatch()
        val placemark = raisedPlacemark(billboarding).apply { isEyeDistanceScaling = scaling }
        return assertNotNull(frameWithLeader(cells, batch, placemark).leader)
    }

    private fun highShort(v: Int) = v shr 16
    private fun lowShort(v: Int) = (v and 0xFFFF).toShort().toInt()

    @Test
    fun aBillboardedPlacemarksLabelIsRaisedByItsIconsOffset() {
        val (cells, batch) = setUpBatch()
        val icon = frameWithLeader(cells, batch, raisedPlacemark(billboarding = true))
        val label = assertNotNull(icon.label)
        val iconOffsetY = highShort(icon.record[3])
        assertNotEquals(0, iconOffsetY, "a centered icon has an offset to be raised by")
        assertEquals(QuadBatch.LIFT_BY_ICON, (label.record[0] shr 16) and 0xFF, "flagged: raised by the icon's offset")
        assertEquals(icon.record[1], label.record[1], "the icon's normal")
        assertNotEquals(0, label.record[1])
        assertEquals(iconOffsetY, highShort(label.record[4]), "the icon's offset in place of the tilt")
        // The rotation stays where it was; the scaling inputs are the icon's, so both are raised alike.
        assertEquals(icon.record[7], label.record[7], "the icon's eye-distance threshold")
        assertEquals(lowShort(icon.record[5]), lowShort(label.record[5]), "the icon's minimum scale")
    }

    @Test
    fun aBillboardedPlacemarksLeaderEndsAtItsRaisedIcon() {
        val (cells, batch) = setUpBatch()
        val icon = frameWithLeader(cells, batch, raisedPlacemark(billboarding = true))
        val leader = assertNotNull(icon.leader)
        assertTrue(leader.isVisible)
        assertEquals(highShort(icon.record[3]), highShort(leader.record[5]), "the icon's offset y")
        val normal = icon.normal
        assertEquals(normal.x, lowShort(leader.record[4]) / 32767.0, 1.0e-4)
        assertEquals(normal.y, highShort(leader.record[4]) / 32767.0, 1.0e-4)
        assertEquals(normal.z, lowShort(leader.record[5]) / 32767.0, 1.0e-4)
        // The icon's threshold in whole meters, read back as the shader does: high short * 65536 + unsigned low short.
        val low = lowShort(leader.record[3]).let { if (it < 0) it + 65536 else it }
        assertEquals(123456, highShort(leader.record[3]) * 65536 + low)
        val off = leaderOf(billboarding = true, scaling = false).record[3]
        assertEquals(-1, highShort(off) * 65536 + lowShort(off).let { if (it < 0) it + 65536 else it },
            "negative when eye-distance scaling is off")
        assertEquals(0.5, highShort(leader.record[2]) / 32767.0 * 32.0, 1.0e-3, "the icon's minimum scale")
    }

    @Test
    fun withoutBillboardingNothingIsRaised() {
        val (cells, batch) = setUpBatch()
        val icon = frameWithLeader(cells, batch, raisedPlacemark(billboarding = false))
        val label = assertNotNull(icon.label)
        val leader = assertNotNull(icon.leader)
        assertEquals(0, icon.record[1], "no icon normal")
        assertEquals(0, (label.record[0] shr 16) and 0xFF)
        assertEquals(0, label.record[1])
        assertEquals(0, highShort(label.record[4]))
        assertEquals(0, leader.record[4])
        assertEquals(0, leader.record[5])
    }
}
