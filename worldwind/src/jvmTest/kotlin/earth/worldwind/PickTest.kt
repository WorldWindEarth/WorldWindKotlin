package earth.worldwind

import earth.worldwind.frame.Frame
import earth.worldwind.geom.AltitudeMode
import earth.worldwind.geom.Angle.Companion.degrees
import earth.worldwind.geom.Line
import earth.worldwind.geom.Matrix4
import earth.worldwind.geom.Position
import earth.worldwind.geom.Vec2
import earth.worldwind.geom.Vec3
import earth.worldwind.layer.RenderableLayer
import earth.worldwind.render.Color
import earth.worldwind.render.RenderResourceCache
import earth.worldwind.shape.Path
import earth.worldwind.shape.Placemark
import earth.worldwind.shape.PlacemarkAttributes
import earth.worldwind.shape.ShapeAttributes
import earth.worldwind.util.kgl.GL_DEPTH_BITS
import earth.worldwind.util.kgl.Kgl
import io.mockk.clearMocks
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlin.math.roundToInt
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class PickTest {
    private val layer = RenderableLayer("Shapes")
    private val gl = mockk<Kgl>(relaxed = true) { every { getParameteri(GL_DEPTH_BITS) } returns 24 }
    private val engine = WorldWind(gl, RenderResourceCache()).apply {
        setupDrawContext()
        setupViewport(800, 800, 1f)
        camera.position.set(0.0.degrees, 0.0.degrees, 4000.0)
        layers.addLayer(layer)
    }

    /** A line through the middle of the window, from left to right. */
    private fun addLine(width: Float) = Path(
        listOf(Position(0.0.degrees, (-0.005).degrees, 100.0), Position(0.0.degrees, 0.005.degrees, 100.0)),
        ShapeAttributes().apply { outlineWidth = width }
    ).apply { altitudeMode = AltitudeMode.ABSOLUTE }.also { layer.addRenderable(it) }

    private fun pickFrame(x: Double, y: Double, side: Double = 0.0, pickCenter: Boolean = true) = Frame().apply {
        val area = assertNotNull(PickArea.of(x, y, side, side, engine.viewport))
        engine.setupPick(this, PickedObjectList(), area, pickCenter)
        engine.renderFrame(this)
    }

    private fun Frame.shapes() = pickedObjects!!.objects.filter { !it.isTerrain }.map { it.userObject }

    private fun shapesInPick(x: Double, y: Double, side: Double = 0.0): List<Any?> {
        engine.renderFrame(Frame()) // the shape gets its bounds
        return pickFrame(x, y, side).shapes()
    }

    @AfterTest
    fun forgetCalls() = clearMocks(gl)

    @Test
    fun thePixelUnderThePointIsReadBack() {
        engine.drawFrame(pickFrame(400.0, 300.0))

        verify { gl.readPixels(400, 499, 1, 1, any(), any(), any<ByteArray>()) }
    }

    @Test
    fun aWideLineTakesPartWhenOnlyItsEdgeIsInThePick() {
        val line = addLine(width = 16f)

        assertEquals(listOf<Any?>(line), shapesInPick(400.0, 406.0))
    }

    @Test
    fun aLineFarFromThePointTakesNoPart() {
        addLine(width = 16f)

        assertEquals(emptyList(), shapesInPick(400.0, 440.0))
    }

    @Test
    fun aWideLineTakesPartByItsEdgeOnAPageZoomedOut() {
        engine.setupViewport(800, 800, 0.5f)
        val line = addLine(width = 16f)

        assertEquals(listOf<Any?>(line), shapesInPick(400.0, 406.0))
    }

    @Test
    fun anIconBesideTheRegionTakesNoPart() {
        val icon = Placemark(
            Position(0.0.degrees, 0.0.degrees, 100.0), PlacemarkAttributes().apply { imageScale = 10.0 }
        ).apply { altitudeMode = AltitudeMode.ABSOLUTE }.also { layer.addRenderable(it) }

        assertEquals(listOf<Any?>(icon), shapesInPick(398.0, 402.0, side = 4.0))
        assertEquals(emptyList(), shapesInPick(398.0, 408.0, side = 4.0))
    }

    @Test
    fun thePickRayGoesThroughTheMiddleOfThePixel() {
        val frame = pickFrame(400.0, 300.0)
        val ray = Line()
        engine.rayThroughScreenPoint(400.5, 300.5, ray)

        assertEquals(Vec2(400.5, 499.5), frame.pickPoint)
        val pickRay = assertNotNull(frame.pickRay)
        assertEquals(0.0, pickRay.origin.distanceTo(ray.origin), 1e-6)
        assertEquals(0.0, pickRay.direction.distanceTo(ray.direction), 1e-9)
    }

    @Test
    fun aShapeInARegionGetsThePointInTheMiddleOfItsFirstPixel() {
        addLine(width = 16f)
        engine.renderFrame(Frame())
        val frame = pickFrame(398.0, 398.0, side = 4.0, pickCenter = false)
        val picked = frame.pickedObjects!!.objects.single { !it.isTerrain }
        val color = PickedObject.identifierToUniqueColor(picked.identifier, Color())
        val pixel = byteArrayOf(
            (color.red * 255).roundToInt().toByte(), (color.green * 255).roundToInt().toByte(),
            (color.blue * 255).roundToInt().toByte(), (color.alpha * 255).roundToInt().toByte()
        )
        // The same bytes are read as the color of the shape and as its depth
        every { gl.readPixels(any(), any(), 4, 4, any(), any(), any<ByteArray>()) } answers {
            val buffer = arg<ByteArray>(6)
            for (i in 0 until 64) buffer[i] = pixel[i % 4]
        }
        engine.drawFrame(frame)

        val depth = pixel[0] / 255.0 + pixel[1] / (255.0 * 255.0) + pixel[2] / (255.0 * 255.0 * 255.0)
        val expected = Vec3()
        Matrix4().setToMultiply(frame.projection, frame.modelview).invert()
            .unProject(398.5, 398.5, depth.toFloat().toDouble(), engine.viewport, expected)
        assertTrue(picked.isOnTop)
        assertEquals(0.0, assertNotNull(picked.cartesianPoint).distanceTo(expected), 1e-6)
    }
}
