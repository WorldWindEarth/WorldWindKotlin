package earth.worldwind.shape

import earth.worldwind.WorldWind
import earth.worldwind.draw.DrawableScreenTexture
import earth.worldwind.frame.Frame
import earth.worldwind.geom.AltitudeMode
import earth.worldwind.geom.Angle.Companion.degrees
import earth.worldwind.geom.Position
import earth.worldwind.layer.RenderableLayer
import earth.worldwind.render.Color
import earth.worldwind.render.RenderResourceCache
import earth.worldwind.util.kgl.GL_DEPTH_BITS
import earth.worldwind.util.kgl.Kgl
import io.mockk.clearMocks
import io.mockk.every
import io.mockk.mockk
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PlacemarkOrderTest {
    private val near = Color(0f, 1f, 0f, 0.5f)
    private val far = Color(1f, 0f, 0f, 0.5f)
    private val layer = RenderableLayer("Placemarks")
    private val gl = mockk<Kgl>(relaxed = true) { every { getParameteri(GL_DEPTH_BITS) } returns 24 }
    private val engine = WorldWind(gl, RenderResourceCache()).apply {
        setupDrawContext()
        setupViewport(800, 800, 1f)
        camera.position.set(0.0.degrees, 0.0.degrees, 4000.0)
        layers.addLayer(layer)
    }

    private fun addPlacemark(latitude: Double, altitude: Double, color: Color) = layer.addRenderable(
        Placemark(Position(latitude.degrees, 0.0.degrees, altitude), PlacemarkAttributes().apply { imageColor = color })
            .apply { altitudeMode = AltitudeMode.ABSOLUTE }
    )

    private fun drawn(): List<DrawableScreenTexture> {
        val queue = Frame().also { engine.renderFrame(it) }.drawableQueue
        return (0 until queue.count).mapNotNull { queue.getDrawable(it) as? DrawableScreenTexture }
    }

    @AfterTest
    fun forgetCalls() = clearMocks(gl)

    @Test
    fun theOneNearerInDepthIsDrawnLastThoughItIsFartherAwayForTheOtherToShowThroughIt() {
        // Looking straight down, the higher one is the nearer in depth, and farther off as it is to the side.
        addPlacemark(0.0108, 60.0, near)
        addPlacemark(0.0094, 40.0, far)

        assertEquals(listOf(far, near), drawn().map { it.color })
    }

    @Test
    fun theOneAlwaysOnTopIsDrawnLastWithoutADepthTestForANearerOneNotToHideIt() {
        addPlacemark(0.0, 10.0, far)
        (layer.getRenderable(0) as Placemark).isAlwaysOnTop = true
        addPlacemark(0.0, 1000.0, near)

        val drawables = drawn()

        assertEquals(listOf(near, far), drawables.map { it.color })
        assertTrue(drawables.first().enableDepthTest)
        assertFalse(drawables.last().enableDepthTest)
    }

    @Test
    fun theOneAlwaysOnTopPastTheHorizonIsLeftForTheGlobeToHide() {
        engine.camera.tilt = 85.0.degrees
        addPlacemark(3.0, 10.0, far)
        (layer.getRenderable(0) as Placemark).isAlwaysOnTop = true

        assertTrue(drawn().single().enableDepthTest)
    }

    @Test
    fun theOneAlwaysOnTopStaysSoForACameraJustOverTheSea() {
        // Its horizon is 3.6 km away, the placemark 5 km.
        engine.camera.position.altitude = 1.0
        engine.camera.tilt = 90.0.degrees
        addPlacemark(0.045, 10.0, far)
        (layer.getRenderable(0) as Placemark).isAlwaysOnTop = true

        assertFalse(drawn().single().enableDepthTest)
    }

    private fun addLabel(latitude: Double, altitude: Double, text: String) =
        Label(Position(latitude.degrees, 0.0.degrees, altitude), text)
            .apply { altitudeMode = AltitudeMode.ABSOLUTE }.also { layer.addRenderable(it) }

    @Test
    fun labelsAreDrawnInTheOrderOfTheirDepth() {
        addLabel(0.0108, 60.0, "a nearer one, long")
        addLabel(0.0094, 40.0, "far")

        val (first, last) = drawn().map { checkNotNull(it.texture).width }

        assertTrue(first < last)
    }

    @Test
    fun theLabelAlwaysOnTopIsDrawnLastWithoutADepthTest() {
        addLabel(0.0, 10.0, "on top, long").isAlwaysOnTop = true
        addLabel(0.0, 1000.0, "near")

        val (first, last) = drawn()

        assertTrue(checkNotNull(first.texture).width < checkNotNull(last.texture).width)
        assertTrue(first.enableDepthTest)
        assertFalse(last.enableDepthTest)
    }
}
