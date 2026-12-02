package earth.worldwind.render.batch.quad

import earth.worldwind.draw.DrawContext
import earth.worldwind.draw.Drawable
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
import earth.worldwind.render.Color
import earth.worldwind.render.RenderContext
import earth.worldwind.render.RenderResourceCache
import earth.worldwind.render.image.ImageSource
import earth.worldwind.shape.Placemark
import earth.worldwind.shape.PlacemarkAttributes
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Checks where a [QuadBatch]'s drawables sort among the frame's other shape drawables: after every shape that has
 * a camera distance, however near, and before placemarks drawn on top of everything, whichever icons are visible; and
 * that soft texels and translucent icons go to the order-independent transparency pass when the frame has one.
 */
class QuadBatchOrderTest {
    /** A drawable that only marks a place in the queue. */
    private class Marker(val name: String) : Drawable {
        override fun draw(dc: DrawContext) {}
        override fun recycle() {}
        override fun toString() = name
    }

    private lateinit var rc: RenderContext
    private lateinit var queue: DrawableQueue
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
        queue = DrawableQueue()
        rc.drawableQueue = queue
        // Camera 1000 km above Kyiv; the frustum stays the unit one, so no texture is requested.
        globe.geographicToCartesian(fromDegrees(50.45), fromDegrees(30.52), 1.0e6, rc.cameraPoint)
    }

    private fun placemark(latitude: Double, isDepthTest: Boolean = true, alpha: Float = 1f) =
        Placemark(Position.fromDegrees(latitude, 30.52, 0.0)).apply {
            attributes = PlacemarkAttributes.createWithImage(image).apply {
                this.isDepthTest = isDepthTest
                imageColor = Color(1f, 1f, 1f, alpha)
            }
        }

    private fun distanceSq(placemark: Placemark) =
        rc.globe.geographicToCartesian(placemark.position.latitude, placemark.position.longitude, 0.0, Vec3())
            .distanceToSquared(rc.cameraPoint)

    /** Renders each group of placemarks through its own batch for one frame and returns the sorted queue. */
    private fun drawOrder(groups: List<List<Placemark>>, markers: Map<Marker, Double> = emptyMap()): List<Drawable> {
        queue = DrawableQueue()
        rc.drawableQueue = queue
        val cells = QuadCells()
        cells.beginFrame(rc)
        val batches = groups.map { QuadBatch(cells, null).apply { beginFrame(rc) } }
        val point = Vec3()
        for ((batch, placemarks) in batches.zip(groups)) for (placemark in placemarks) {
            batch.resolvePlacePoint(rc, placemark, point)
            batch.update(rc, placemark, placemark.attributes)
        }
        for ((marker, distanceSq) in markers) rc.offerShapeDrawable(marker, distanceSq)
        for (batch in batches) batch.endFrame(rc)
        queue.sortDrawables()
        val order = (0 until queue.count).mapNotNull { queue.getDrawable(it) }
        for (batch in batches) batch.clear()
        cells.clear()
        return order
    }

    private fun List<Drawable>.passes(pass: Int) =
        withIndex().filter { (it.value as? DrawableQuadBatch)?.alphaPass == pass }.map { it.index }

    /** The batch passes the frame's OIT pass holds. */
    private fun List<Drawable>.oitPasses() = filterIsInstance<DrawableOitPass>().flatMap { pass ->
        (0 until pass.children.count).mapNotNull { pass.children.getDrawable(it) as? DrawableQuadBatch }
    }.map { it.alphaPass }

    @Test
    fun batchDrawsAfterShapesAndBeforeHighlightedPlacemarks() {
        val near = placemark(50.45)
        val far = placemark(46.0)
        val nearSq = distanceSq(near)
        val farSq = distanceSq(far)
        val beyond = Marker("beyond")
        val between = Marker("between")
        val nearer = Marker("nearer")
        val highlighted = Marker("highlighted")
        val order = drawOrder(
            listOf(listOf(near, far)),
            mapOf(beyond to farSq * 1.5, between to (nearSq + farSq) / 2, nearer to nearSq / 2, highlighted to 0.0)
        )
        val opaque = order.passes(DrawableQuadBatch.ALPHA_PASS_OPAQUE).single()
        val soft = order.passes(DrawableQuadBatch.ALPHA_PASS_SOFT).single()
        assertTrue(opaque < soft)
        for (shape in listOf(beyond, between, nearer)) assertTrue(order.indexOf(shape) < opaque, "$shape before the batch")
        assertTrue(order.indexOf(highlighted) > soft, "always-on-top placemarks: drawn over the batch")
    }

    @Test
    fun orderDoesNotDependOnWhichIconsAreVisible() {
        // A line at a fixed distance must stay on the same side of the batch while icons enter and leave the view.
        val near = placemark(50.45)
        val far = placemark(46.0)
        val line = Marker("line")
        val lineSq = (distanceSq(near) + distanceSq(far)) / 2
        for (visible in listOf(listOf(near, far), listOf(near), listOf(far))) {
            val order = drawOrder(listOf(visible), mapOf(line to lineSq))
            assertTrue(order.indexOf(line) < order.passes(DrawableQuadBatch.ALPHA_PASS_OPAQUE).single(), "$visible")
        }
    }

    @Test
    fun everyOpaquePassDrawsBeforeAnySoftPass() {
        // A soft edge must blend over every opaque icon behind it, whichever batch that icon is in; and a soft pass
        // never writes depth, so an opaque icon drawn after it would cover it.
        val highlighted = Marker("highlighted")
        val order = drawOrder(
            listOf(listOf(placemark(50.45)), listOf(placemark(46.0)), listOf(placemark(48.0))),
            mapOf(highlighted to 0.0)
        )
        val opaque = order.passes(DrawableQuadBatch.ALPHA_PASS_OPAQUE)
        val soft = order.passes(DrawableQuadBatch.ALPHA_PASS_SOFT)
        assertEquals(3, opaque.size)
        assertEquals(3, soft.size)
        assertTrue(opaque.max() < soft.min(), "order: $order")
        assertTrue(order.indexOf(highlighted) > soft.max(), "always-on-top placemarks: drawn over both passes")
    }

    @Test
    fun withoutOitTranslucentAndUntestedIconsAreNotDrawnByTheBatch() {
        // Their placemarks are drawn individually (see Placemark.renderBatched): the batch offers none of their runs.
        val order = drawOrder(listOf(listOf(placemark(48.0, alpha = 0.5f), placemark(47.0, isDepthTest = false))))
        assertTrue(order.none { it is DrawableQuadBatch }, "order: $order")
    }

    @Test
    fun withOitSoftTexelsAndTranslucentIconsGoToTheOitPass() {
        rc.isOitActive = true
        val order = drawOrder(
            listOf(listOf(placemark(50.45), placemark(48.0, alpha = 0.5f), placemark(47.0, isDepthTest = false)))
        )
        assertEquals(listOf(DrawableQuadBatch.ALPHA_PASS_OPAQUE), order.filterIsInstance<DrawableQuadBatch>()
            .map { it.alphaPass }, "only the opaque texels stay in the queue")
        assertEquals(
            listOf(DrawableQuadBatch.ALPHA_PASS_SOFT, DrawableQuadBatch.ALPHA_PASS_ALL), order.oitPasses(),
            "soft texels of opaque icons, and every texel of the others, blend in the OIT pass"
        )
        val oitPass = order.indexOfFirst { it is DrawableOitPass }
        assertTrue(order.indexOfFirst { it is DrawableQuadBatch } < oitPass, "opaque texels are drawn first")
    }
}
