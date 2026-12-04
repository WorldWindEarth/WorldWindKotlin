package earth.worldwind.render.batch.quad

import earth.worldwind.draw.DrawableQueue
import earth.worldwind.geom.Angle.Companion.degrees
import earth.worldwind.geom.Angle.Companion.fromDegrees
import earth.worldwind.geom.Camera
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
import earth.worldwind.shape.Placemark
import earth.worldwind.shape.PlacemarkAttributes
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Checks that [QuadBatch.reuseFrameState] never keeps a state after the placemark or its attributes were changed
 * in place: a map that only redraws on request may draw a single frame after such a change, so it must show in that
 * frame, not after the periodic re-evaluation; and that an unchanged placemark is evaluated again at least every
 * [QuadBatch.LOD_REFRESH_PERIOD] frames, which picks up changes the checks cannot see.
 */
class QuadBatchReuseTest {
    private lateinit var rc: RenderContext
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
        rc.drawableQueue = DrawableQueue()
        globe.geographicToCartesian(fromDegrees(50.45), fromDegrees(30.52), 1.0e6, rc.cameraPoint)
    }

    /** Runs frames that evaluate the placemark fully and record it as batched, until a frame reuses that state. */
    private fun settled(placemark: Placemark): Pair<QuadCells, QuadBatch> {
        val cells = QuadCells()
        val batch = QuadBatch(cells, null)
        val point = Vec3()
        repeat(QuadBatch.LOD_REFRESH_PERIOD * 2) {
            cells.beginFrame(rc)
            batch.beginFrame(rc)
            batch.resolvePlacePoint(rc, placemark, point)
            if (!batch.reuseFrameState(rc, placemark)) {
                batch.update(rc, placemark, placemark.attributes)
                batch.recordFrameState(rc, placemark, QuadBatch.LOD_BATCHED)
            }
            batch.endFrame(rc)
        }
        return cells to batch
    }

    /** One more frame: whether it reuses the recorded state. */
    private fun reusesNextFrame(cells: QuadCells, batch: QuadBatch, placemark: Placemark): Boolean {
        cells.beginFrame(rc)
        batch.beginFrame(rc)
        batch.resolvePlacePoint(rc, placemark, Vec3())
        val reused = batch.reuseFrameState(rc, placemark)
        if (!reused) {
            batch.update(rc, placemark, placemark.attributes)
            batch.recordFrameState(rc, placemark, QuadBatch.LOD_BATCHED)
        }
        batch.endFrame(rc)
        return reused
    }

    private fun placemark() = Placemark(Position.fromDegrees(50.45, 30.52, 0.0)).apply {
        attributes = PlacemarkAttributes.createWithImage(image)
    }

    private fun assertChangeSeen(change: (Placemark) -> Unit) {
        val placemark = placemark()
        val (cells, batch) = settled(placemark)
        // Reused while nothing changes (within one refresh period, at least one frame reuses).
        assertTrue((1..QuadBatch.LOD_REFRESH_PERIOD).any { reusesNextFrame(cells, batch, placemark) })
        change(placemark)
        assertFalse(reusesNextFrame(cells, batch, placemark), "a change in place is evaluated in the next frame")
    }

    @Test
    fun imageColorChangedInPlace() = assertChangeSeen { it.attributes.imageColor = Color(1f, 0f, 0f, 1f) }

    @Test
    fun imageScaleChangedInPlace() = assertChangeSeen { it.attributes.imageScale = 2.0 }

    @Test
    fun imageOffsetChangedInPlace() = assertChangeSeen { it.attributes.imageOffset = Offset.bottomCenter() }

    @Test
    fun rotationChanged() = assertChangeSeen { it.imageRotation = 45.0.degrees }

    @Test
    fun labelAdded() = assertChangeSeen { it.label = "label" }

    @Test
    fun drawnOnTop() = assertChangeSeen { it.isAlwaysOnTop = true }

    @Test
    fun highlightAttributesChangedInPlace() {
        val placemark = placemark().apply {
            highlightAttributes = PlacemarkAttributes.createWithImage(image)
            isHighlighted = true
        }
        val (cells, batch) = settled(placemark)
        assertTrue((1..QuadBatch.LOD_REFRESH_PERIOD).any { reusesNextFrame(cells, batch, placemark) })
        placemark.highlightAttributes!!.imageScale = 3.0
        assertFalse(reusesNextFrame(cells, batch, placemark))
    }

    @Test
    fun unchangedPlacemarkIsEvaluatedAgainEveryPeriod() {
        val placemark = placemark()
        val (cells, batch) = settled(placemark)
        val reused = List(QuadBatch.LOD_REFRESH_PERIOD * 3) { reusesNextFrame(cells, batch, placemark) }
        assertTrue(reused.count { it } >= QuadBatch.LOD_REFRESH_PERIOD * 2, "most frames reuse: $reused")
        assertTrue(reused.windowed(QuadBatch.LOD_REFRESH_PERIOD).all { window -> !window.all { it } },
            "every run of ${QuadBatch.LOD_REFRESH_PERIOD} frames evaluates once: $reused")
    }
}
