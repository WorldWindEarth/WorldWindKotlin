package earth.worldwind.render.batch.quad

import earth.worldwind.draw.DrawableQueue
import earth.worldwind.geom.Angle.Companion.degrees
import earth.worldwind.geom.Angle.Companion.fromDegrees
import earth.worldwind.geom.Camera
import earth.worldwind.geom.Position
import earth.worldwind.geom.Sector
import earth.worldwind.geom.Vec3
import earth.worldwind.globe.Globe
import earth.worldwind.globe.projection.MercatorProjection
import earth.worldwind.globe.terrain.BasicTerrain
import earth.worldwind.layer.RenderableLayer
import earth.worldwind.render.Color
import earth.worldwind.render.RenderContext
import earth.worldwind.render.RenderResourceCache
import earth.worldwind.render.batch.BatchSlotStore
import earth.worldwind.render.image.ImageSource
import earth.worldwind.shape.Placemark
import earth.worldwind.shape.PlacemarkAttributes
import kotlin.math.PI
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * Checks that each window and map copy keeps its own placemark points, which placemarks a batching layer draws
 * batched and which individually, and that removing a placemark lets its batch go of it.
 */
class QuadCellsTest {
    private val image = ImageSource.fromUrlString("https://example.invalid/icon.png")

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
    }

    private fun placemark(latitude: Double = 48.5, longitude: Double = 31.0) =
        Placemark(Position.fromDegrees(latitude, longitude, 0.0)).apply {
            attributes = PlacemarkAttributes.createWithImage(image)
        }

    /** Renders [layer] for one frame of [rc]. */
    private fun frame(rc: RenderContext, layer: RenderableLayer) {
        rc.currentLayer = layer
        layer.render(rc)
    }

    /** The slot [placemark] has in the one index of a test layer. */
    private fun slot(placemark: Placemark) = BatchSlotStore.first(placemark.batchSlots) as QuadBatch.Slot?

    @Test
    fun windowsKeepTheirOwnPointsForTheSamePlacemark() {
        val main = window()
        val second = window(Globe(projection = MercatorProjection()))
        val mainCells = QuadCells()
        val secondCells = QuadCells()
        val mainBatch = QuadBatch(mainCells, null)
        val secondBatch = QuadBatch(secondCells, null)
        val placemark = placemark()
        val mainPoint = Vec3()
        val secondPoint = Vec3()
        // Both windows draw the same placemark every frame, one after the other.
        repeat(3) {
            mainCells.beginFrame(main)
            mainBatch.resolvePlacePoint(main, placemark, mainPoint)
            secondCells.beginFrame(second)
            secondBatch.resolvePlacePoint(second, placemark, secondPoint)
        }
        assertNotEquals(mainPoint, secondPoint) // 3D and Mercator: different Cartesian systems
        assertSame(mainBatch, mainCells.slotOf(placemark)?.batch)
        assertSame(secondBatch, secondCells.slotOf(placemark)?.batch)
        // Clearing one window's batch detaches only that window's slot.
        mainBatch.clear()
        assertNull(mainCells.slotOf(placemark))
        assertSame(secondBatch, secondCells.slotOf(placemark)?.batch)
        secondBatch.clear()
        mainCells.clear()
        secondCells.clear()
    }

    @Test
    fun mapCopiesKeepTheirOwnPointsAcrossPasses() {
        val globe = Globe(projection = MercatorProjection())
        val rc = window(globe)
        val placemark = placemark(longitude = 179.5)
        val centerCells = QuadCells(Globe.Offset.Center)
        val rightCells = QuadCells(Globe.Offset.Right)
        val centerBatch = QuadBatch(centerCells, null)
        val rightBatch = QuadBatch(rightCells, null)
        val centerPoint = Vec3()
        val rightPoint = Vec3()
        // Three frames of a wrapped view: center pass, then right pass.
        repeat(3) {
            globe.offset = Globe.Offset.Center
            centerCells.beginFrame(rc)
            centerBatch.resolvePlacePoint(rc, placemark, centerPoint)
            globe.offset = Globe.Offset.Right
            rightCells.beginFrame(rc)
            rightBatch.resolvePlacePoint(rc, placemark, rightPoint)
        }
        assertEquals(2.0 * PI * globe.ellipsoid.semiMajorAxis, rightPoint.x - centerPoint.x, 1.0e-3)
        assertEquals(centerPoint.y, rightPoint.y, 1.0e-6)
        // One slot per copy, kept across passes instead of being replaced on every pass.
        assertEquals(1, centerBatch.slotCount)
        assertEquals(1, rightBatch.slotCount)
        centerCells.clear()
        rightCells.clear()
    }

    @Test
    fun withoutAnOitPassNothingIsBatched() {
        // Batches blend what is translucent in the OIT pass: a window without one draws every placemark individually.
        val rc = window().apply { isOitAvailable = false }
        val placemark = placemark()
        frame(rc, RenderableLayer().apply {
            isPlacemarkBatching = true
            addRenderable(placemark)
        })
        assertNull(slot(placemark), "no index, no slot")
    }

    @Test
    fun plainIconsAreBatchedAndOthersDrawnIndividually() {
        val rc = window()
        val plain = placemark()
        val labelled = placemark().apply { label = "label" }
        val billboardedLabel = placemark().apply { label = "label"; isBillboardingEnabled = true }
        val translucentLabel = placemark().apply {
            label = "label"
            attributes.labelAttributes.textColor = Color(1f, 1f, 1f, 0.5f)
        }
        val onTop = placemark().apply { isAlwaysOnTop = true }
        val translucent = placemark().apply { attributes.imageColor = Color(1f, 1f, 1f, 0.5f) }
        val optedOut = object : Placemark(Position.fromDegrees(48.5, 31.0, 0.0)) {
            init { attributes = PlacemarkAttributes.createWithImage(image) }
            override fun canDrawBatched(rc: RenderContext) = false
        }
        val layer = RenderableLayer().apply {
            isPlacemarkBatching = true
            addAllRenderables(listOf(plain, labelled, billboardedLabel, translucentLabel, onTop, translucent, optedOut))
        }
        frame(rc, layer)
        assertTrue(assertNotNull(slot(plain)).isVisible)
        // A labelled placemark's icon is batched whatever its label, which it draws individually.
        assertTrue(assertNotNull(slot(labelled)).isVisible)
        assertTrue(assertNotNull(slot(billboardedLabel)).isVisible)
        assertTrue(assertNotNull(slot(translucentLabel)).isVisible)
        assertTrue(assertNotNull(slot(translucent)).isVisible)
        for (placemark in listOf(onTop, optedOut)) {
            assertFalse(assertNotNull(slot(placemark)).isVisible, "drawn individually, hidden in the batch")
        }

    }

    @Test
    fun translucentIconsAreBatchedOnFramesWithAnOitPass() {
        // A new window: the test frustum culls a cell once its first frame gave it bounds.
        val rc = window()
        val translucent = placemark().apply { attributes.imageColor = Color(1f, 1f, 1f, 0.5f) }
        val untested = placemark().apply { attributes.isDepthTest = false }
        frame(rc, RenderableLayer().apply {
            isPlacemarkBatching = true
            addAllRenderables(listOf(translucent, untested))
        })
        assertTrue(slot(translucent)!!.isVisible)
        assertTrue(slot(untested)!!.isVisible)
    }

    /** Sets [rc]'s frustum to an axis-aligned box of [halfSize] meters around [center]. */
    private fun boxFrustum(rc: RenderContext, center: Vec3, halfSize: Double) = with(rc.frustum) {
        left.set(1.0, 0.0, 0.0, halfSize - center.x)
        right.set(-1.0, 0.0, 0.0, halfSize + center.x)
        bottom.set(0.0, 1.0, 0.0, halfSize - center.y)
        top.set(0.0, -1.0, 0.0, halfSize + center.y)
        near.set(0.0, 0.0, 1.0, halfSize - center.z)
        far.set(0.0, 0.0, -1.0, halfSize + center.z)
    }

    @Test
    fun aPlacemarkNewToACulledCellIsDrawnOnItsOwnThatFrame() {
        val rc = window()
        // Both in the top-level cell of latitudes 0 to 90 and longitudes 0 to 90, far apart.
        val offScreen = placemark(latitude = 10.0, longitude = 10.0)
        var renders = 0
        val added = object : Placemark(Position.fromDegrees(48.5, 31.0, 0.0)) {
            init { attributes = PlacemarkAttributes.createWithImage(image) }
            override fun doRender(rc: RenderContext) {
                renders++
                super.doRender(rc)
            }
        }
        val layer = RenderableLayer().apply {
            isPlacemarkBatching = true
            addRenderable(offScreen)
        }
        // Frame 1 sees the first placemark: its cell's bounds are a sphere around it.
        boxFrustum(rc, Vec3(), 1.0e8)
        frame(rc, layer)
        // Frame 2 looks only at the new placemark: the cell is culled by bounds that do not include it.
        val addedPoint = rc.globe.geographicToCartesian(fromDegrees(48.5), fromDegrees(31.0), 0.0, Vec3())
        boxFrustum(rc, addedPoint, 1.0e5)
        layer.addRenderable(added)
        frame(rc, layer)
        assertEquals(1, renders, "drawn on its own in the frame it joined the culled cell")
        // Frame 3 visits the cell again, which now draws it from the batch.
        frame(rc, layer)
        assertEquals(1, renders)
        assertTrue(assertNotNull(slot(added)).isVisible)
    }

    @Test
    fun removingAPlacemarkLetsItsBatchGoOfIt() {
        val rc = window()
        val kept = placemark()
        val removed = placemark()
        val layer = RenderableLayer().apply {
            isPlacemarkBatching = true
            addAllRenderables(listOf(kept, removed))
        }
        frame(rc, layer)
        val batch = assertNotNull(slot(removed)).batch
        assertEquals(2, batch.slotCount)
        layer.removeRenderable(removed)
        assertNull(slot(removed), "detached at once: keeping it does not keep its cell")
        frame(rc, layer)
        assertNull(slot(removed))
        assertEquals(1, batch.slotCount)
    }

    @Test
    fun aPlacemarkStillInTheLayerKeepsItsSlot() {
        val rc = window()
        val placemark = placemark()
        val twice = placemark()
        val layer = RenderableLayer().apply {
            isPlacemarkBatching = true
            addAllRenderables(listOf(placemark, twice, twice))
        }
        frame(rc, layer)
        val slot = assertNotNull(slot(placemark))
        val twiceSlot = assertNotNull(slot(twice))
        // Set over itself: still in the layer, so its batch keeps it rather than laying its cell out again.
        layer.setRenderable(0, placemark)
        assertSame(slot, slot(placemark))
        // Listed twice, removed once: still in the layer.
        assertTrue(layer.removeRenderable(twice))
        assertSame(twiceSlot, slot(twice))
        // Removed again: gone from the layer, so its batch lets go of it at once.
        assertTrue(layer.removeRenderable(twice))
        assertNull(slot(twice))
    }

    @Test
    fun switchingBatchingOffDetachesEveryPlacemark() {
        val rc = window()
        val placemark = placemark()
        val layer = RenderableLayer().apply {
            isPlacemarkBatching = true
            addRenderable(placemark)
        }
        frame(rc, layer)
        assertNotNull(slot(placemark))
        layer.isPlacemarkBatching = false
        assertNull(slot(placemark))
    }
}
