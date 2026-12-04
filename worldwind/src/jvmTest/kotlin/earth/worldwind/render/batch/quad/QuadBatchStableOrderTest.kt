package earth.worldwind.render.batch.quad

import earth.worldwind.draw.DrawableQueue
import earth.worldwind.draw.UploadQueue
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
import earth.worldwind.render.batch.BatchCells
import earth.worldwind.render.image.ImageSource
import earth.worldwind.shape.Placemark
import earth.worldwind.shape.PlacemarkAttributes
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Checks that batched icons keep a fixed draw order (cells, runs and icons within a run) whatever order they are
 * visited and laid out in, and that a layout is uploaded in the frame that draws it.
 */
class QuadBatchStableOrderTest {
    private lateinit var rc: RenderContext
    private val imageA = ImageSource.fromUrlString("https://example.invalid/a.png")
    private val imageB = ImageSource.fromUrlString("https://example.invalid/b.png")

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
        rc.uploadQueue = UploadQueue()
        globe.geographicToCartesian(fromDegrees(50.45), fromDegrees(30.52), 1.0e6, rc.cameraPoint)
    }

    private fun placemark(latitude: Double, image: ImageSource) =
        Placemark(Position.fromDegrees(latitude, 30.52, 0.0)).apply {
            attributes = PlacemarkAttributes.createWithImage(image)
        }

    private fun frame(cells: QuadCells, batch: QuadBatch, placemarks: List<Placemark>) {
        cells.beginFrame(rc)
        batch.beginFrame(rc)
        val point = Vec3()
        for (placemark in placemarks) {
            batch.resolvePlacePoint(rc, placemark, point)
            batch.update(rc, placemark, placemark.attributes)
        }
        batch.endFrame(rc)
    }

    @Test
    fun iconsKeepTheirOrderAcrossLayouts() {
        val cells = QuadCells()
        val batch = QuadBatch(cells, null)
        // Created in this order: their fixed order is p1 < p2 < p3 < p4; image A is seen first.
        val p1 = placemark(50.0, imageA)
        val p2 = placemark(50.1, imageB)
        val p3 = placemark(50.2, imageA)
        val p4 = placemark(50.3, imageB)
        frame(cells, batch, listOf(p1, p2, p3, p4))
        fun quads(vararg placemarks: Placemark) = placemarks.map { cells.slotOf(it)!!.quad }
        val first = quads(p1, p2, p3, p4)
        // Run A (p1, p3) then run B (p2, p4), each by placemark order.
        assertEquals(listOf(0, 2, 1, 3), first)

        // Drop p1 and bring it back in another visiting order: a layout each time.
        frame(cells, batch, listOf(p4, p3, p2))
        frame(cells, batch, listOf(p4, p2, p1, p3))
        assertEquals(first, quads(p1, p2, p3, p4))
        batch.clear()
        cells.clear()
    }

    @Test
    fun runOrderIsSharedByTheCellsOfAnIndex() {
        val cells = QuadCells()
        val a = cells.runOrder(imageA, QuadBatch.MODE_OPAQUE)
        val b = cells.runOrder(imageB, QuadBatch.MODE_OPAQUE)
        assertTrue(a < b)
        assertEquals(a, cells.runOrder(ImageSource.fromUrlString("https://example.invalid/a.png"), QuadBatch.MODE_OPAQUE))
        assertEquals(a + 1, cells.runOrder(imageA, QuadBatch.MODE_TRANSLUCENT))
        assertEquals(a + 2, cells.runOrder(imageA, QuadBatch.MODE_NO_DEPTH_TEST))
    }

    @Test
    fun imagesNoLongerDrawnAreForgotten() {
        val cells = QuadCells()
        val batch = QuadBatch(cells, null)
        val kept = placemark(50.0, imageA)
        val changing = placemark(50.1, imageB)
        // A symbol whose image is made anew on every update, as a MIL-STD-2525 symbol with changing modifiers is.
        repeat(50) {
            changing.attributes = PlacemarkAttributes.createWithImage(
                ImageSource.fromUrlString("https://example.invalid/symbol-$it.png")
            )
            frame(cells, batch, listOf(kept, changing))
        }
        assertEquals(2, cells.runOrderCount, "only the images drawn now keep an order")
        val keptOrder = cells.slotOf(kept)!!.run!!.order
        assertTrue(keptOrder < cells.slotOf(changing)!!.run!!.order, "an image in use keeps its place")
        batch.clear()
        assertEquals(0, cells.runOrderCount)
        cells.clear()
    }

    @Test
    fun splitChildrenTakeTheirParentsPlace() {
        val parent = BatchCells.orderKeyOf(3, 5, 9)
        val span = 1L shl (2 * (BatchCells.MAX_LEVEL - 3))
        val children = listOf(
            BatchCells.orderKeyOf(4, 10, 18), BatchCells.orderKeyOf(4, 10, 19),
            BatchCells.orderKeyOf(4, 11, 18), BatchCells.orderKeyOf(4, 11, 19)
        )
        assertEquals(parent, children.min())
        for (child in children) assertTrue(child >= parent && child < parent + span)
        assertEquals(4, children.toSet().size)
        // Neighbours of the parent stay outside its range.
        for (neighbour in listOf(BatchCells.orderKeyOf(3, 5, 8), BatchCells.orderKeyOf(3, 5, 10),
            BatchCells.orderKeyOf(3, 4, 9), BatchCells.orderKeyOf(3, 6, 9))) {
            assertTrue(neighbour < parent || neighbour >= parent + span)
        }
    }

    @Test
    fun layoutUploadsWhileAnEarlierUploadIsInFlight() {
        val cells = QuadCells()
        val batch = QuadBatch(cells, null)
        val queue = rc.uploadQueue!!
        val p1 = placemark(50.0, imageA)
        val p2 = placemark(50.1, imageB)
        frame(cells, batch, listOf(p1))
        val afterFirst = queue.count // the first layout's upload, not yet done: nothing runs the queue here
        assertTrue(afterFirst > 0)
        // A new member lays the chunk out again while that upload is still in flight.
        frame(cells, batch, listOf(p1, p2))
        assertTrue(queue.count > afterFirst, "the new layout must upload in the frame that draws it")
        batch.clear()
        cells.clear()
    }
}
