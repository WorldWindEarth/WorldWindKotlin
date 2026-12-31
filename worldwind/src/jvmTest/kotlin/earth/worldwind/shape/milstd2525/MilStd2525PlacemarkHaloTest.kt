package earth.worldwind.shape.milstd2525

import earth.worldwind.WorldWind
import earth.worldwind.draw.DrawableImageHalo
import earth.worldwind.frame.Frame
import earth.worldwind.geom.AltitudeMode
import earth.worldwind.geom.Angle.Companion.degrees
import earth.worldwind.geom.Position
import earth.worldwind.layer.RenderableLayer
import earth.worldwind.render.Color
import earth.worldwind.render.RenderResourceCache
import earth.worldwind.shape.PlacemarkAttributes
import earth.worldwind.util.kgl.GL_DEPTH_BITS
import earth.worldwind.util.kgl.Kgl
import io.mockk.clearMocks
import io.mockk.every
import io.mockk.mockk
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class MilStd2525PlacemarkHaloTest {
    private val green = Color(0f, 0.9f, 0.46f, 1f)
    private val layer = RenderableLayer("Symbols")
    private val gl = mockk<Kgl>(relaxed = true) { every { getParameteri(GL_DEPTH_BITS) } returns 24 }
    private val engine = WorldWind(gl, RenderResourceCache()).apply {
        setupDrawContext()
        setupViewport(800, 800, 1f)
        camera.position.set(0.0.degrees, 0.0.degrees, 4000.0)
        layers.addLayer(layer)
    }
    private val placemark = MilStd2525Placemark(
        "130310000012110000000000000000", Position(0.0.degrees, 0.0.degrees, 10.0)
    ).apply {
        altitudeMode = AltitudeMode.ABSOLUTE
        highlightAttributes = PlacemarkAttributes().apply {
            haloWidth = 3f
            haloColor = green
        }
    }.also { layer.addRenderable(it) }

    private fun haloCount(): Int {
        engine.renderFrame(Frame()) // The symbol's textures are requested on the first frame
        val queue = Frame().also { engine.renderFrame(it) }.drawableQueue
        return (0 until queue.count).count { queue.getDrawable(it) is DrawableImageHalo }
    }

    @AfterTest
    fun forgetCalls() = clearMocks(gl)

    @Test
    fun aHighlightedSymbolKeepsItsSizeAndTakesTheHaloOfItsHighlightAttributes() {
        placemark.isHighlighted = true

        assertEquals(1, haloCount())
        assertEquals(1.0, placemark.attributes.imageScale)
        assertEquals(1.0, placemark.attributes.labelAttributes.scale)
        assertEquals(3f, placemark.attributes.haloWidth)
        assertEquals(green, placemark.attributes.haloColor)
    }

    @Test
    fun aSymbolWithoutHighlightAttributesTakesTheDefaultHaloWhileHighlighted() {
        placemark.highlightAttributes = null
        placemark.isHighlighted = true

        assertEquals(1, haloCount())
        assertEquals(1.5f, placemark.attributes.haloWidth)
        assertEquals(Color(1f, 1f, 1f, 1f), placemark.attributes.haloColor)
    }

    @Test
    fun aSymbolAtRestHasNoHalo() {
        assertEquals(0, haloCount())
        assertEquals(0f, placemark.attributes.haloWidth)
        assertTrue(placemark.attributes.imageSource != null)
    }
}
