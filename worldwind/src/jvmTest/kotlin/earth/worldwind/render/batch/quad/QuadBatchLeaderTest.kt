package earth.worldwind.render.batch.quad

import earth.worldwind.draw.DrawableOitPass
import earth.worldwind.draw.DrawableQueue
import earth.worldwind.geom.AltitudeMode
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
import kotlin.math.abs
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Checks that a [QuadBatch] draws a placemark's leader as one quad from its ground point to its place point: drawn
 * before every icon, inside the cell's bounds, blended in the OIT pass when translucent, hidden when the placemark sits on
 * the ground, and kept on frames that reuse the placemark's state.
 */
class QuadBatchLeaderTest {
    private lateinit var rc: RenderContext
    private lateinit var queue: DrawableQueue
    private val image = ImageSource.fromUrlString("https://example.invalid/icon.png")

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
        globe.geographicToCartesian(fromDegrees(50.45), fromDegrees(30.52), 1.0e6, rc.cameraPoint)
    }

    private fun placemark(altitude: Double = 5000.0, alpha: Float = 1f) =
        Placemark(Position.fromDegrees(50.45, 30.52, altitude)).apply {
            attributes = PlacemarkAttributes.createWithImage(image).apply {
                isDrawLeader = true
                leaderAttributes.outlineColor.alpha = alpha
            }
        }

    private fun setUpBatch(): Pair<QuadCells, QuadBatch> {
        val cells = QuadCells()
        return cells to QuadBatch(cells, null)
    }

    /** One evaluated frame of [placemark] with its leader; returns the queued opaque batch drawable. */
    private fun frame(cells: QuadCells, batch: QuadBatch, placemark: Placemark): DrawableQuadBatch? {
        queue = DrawableQueue()
        rc.drawableQueue = queue
        cells.beginFrame(rc)
        batch.beginFrame(rc)
        batch.resolvePlacePoint(rc, placemark, Vec3())
        if (!batch.reuseFrameState(rc, placemark)) {
            batch.updateLeader(rc, placemark, placemark.attributes)
            batch.update(rc, placemark, placemark.attributes)
            batch.recordFrameState(rc, placemark, QuadBatch.LOD_BATCHED)
        }
        batch.endFrame(rc)
        return (0 until queue.count).mapNotNull { queue.getDrawable(it) as? DrawableQuadBatch }
            .firstOrNull { it.alphaPass == DrawableQuadBatch.ALPHA_PASS_OPAQUE }
    }

    @Test
    fun theLeaderIsAQuadDrawnBeforeTheIcon() {
        val (cells, batch) = setUpBatch()
        val placemark = placemark()
        val drawable = assertNotNull(frame(cells, batch, placemark))
        assertEquals(2, drawable.segmentCount, "a leader segment, then an icon segment")
        val icon = assertNotNull(cells.slotOf(placemark))
        val leader = assertNotNull(icon.leader)
        assertTrue(leader.isVisible)
        assertTrue(leader.run!!.order < icon.run!!.order, "leaders draw before icons")
        assertTrue(icon.hasGroundPoint)
        assertTrue(abs(icon.point.distanceTo(icon.groundPoint) - 5000.0) < 1.0, "from the ground up to the place point")
        assertEquals(5000f, Float.fromBits(leader.record[7]), 1f, "the length in the record")
    }

    @Test
    fun theCellBoundsHoldTheGroundPoint() {
        val (cells, batch) = setUpBatch()
        val placemark = placemark(altitude = 200_000.0)
        frame(cells, batch, placemark)
        val icon = cells.slotOf(placemark)!!
        assertTrue(batch.hasBounds)
        assertTrue(batch.center.distanceTo(icon.groundPoint) <= batch.radius + 1e-6, "the ground point")
        assertTrue(batch.center.distanceTo(icon.point) <= batch.radius + 1e-6, "the place point")
    }

    @Test
    fun aTranslucentLeaderBlendsInTheOitPass() {
        val (cells, batch) = setUpBatch()
        val placemark = placemark(alpha = 0.5f)
        val drawable = assertNotNull(frame(cells, batch, placemark))
        assertEquals(1, drawable.segmentCount, "only the icon in the opaque pass")
        val oit = (0 until queue.count).firstNotNullOf { queue.getDrawable(it) as? DrawableOitPass }
        val translucent = (0 until oit.children.count).map { oit.children.getDrawable(it) as DrawableQuadBatch }
            .single { it.alphaPass == DrawableQuadBatch.ALPHA_PASS_ALL }
        assertEquals(1, translucent.segmentCount, "the leader")
    }

    @Test
    fun aPlacemarkOnTheGroundDrawsNoLeader() {
        val (cells, batch) = setUpBatch()
        val placemark = placemark(altitude = 0.0)
        frame(cells, batch, placemark)
        val leader = cells.slotOf(placemark)!!.leader
        assertTrue(leader == null || !leader.isVisible)
    }

    @Test
    fun theLeaderStaysOnFramesThatReuseThePlacemarksState() {
        val (cells, batch) = setUpBatch()
        val placemark = placemark().apply { altitudeMode = AltitudeMode.ABSOLUTE }
        repeat(QuadBatch.LOD_REFRESH_PERIOD * 3) {
            val drawable = assertNotNull(frame(cells, batch, placemark))
            assertEquals(2, drawable.segmentCount, "frame $it: leader and icon drawn")
        }
    }

    @Test
    fun aHiddenLeaderIsNotDrawn() {
        val (cells, batch) = setUpBatch()
        val placemark = placemark()
        frame(cells, batch, placemark)
        queue = DrawableQueue()
        rc.drawableQueue = queue
        cells.beginFrame(rc)
        batch.beginFrame(rc)
        batch.resolvePlacePoint(rc, placemark, Vec3())
        batch.hideLeader(placemark)
        batch.update(rc, placemark, placemark.attributes)
        batch.endFrame(rc)
        assertFalse(cells.slotOf(placemark)!!.leader!!.isVisible)
    }
}
