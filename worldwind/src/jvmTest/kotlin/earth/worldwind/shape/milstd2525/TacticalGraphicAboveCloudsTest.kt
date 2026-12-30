package earth.worldwind.shape.milstd2525

import earth.worldwind.WorldWind
import earth.worldwind.frame.Frame
import earth.worldwind.geom.Angle.Companion.ZERO
import earth.worldwind.geom.Angle.Companion.degrees
import earth.worldwind.geom.Location
import earth.worldwind.geom.Position
import earth.worldwind.geom.Sector
import earth.worldwind.layer.RenderableLayer
import earth.worldwind.render.RenderContext
import earth.worldwind.render.RenderResourceCache
import earth.worldwind.render.Renderable
import earth.worldwind.render.image.ImageSource
import earth.worldwind.shape.Label
import earth.worldwind.shape.Placemark
import earth.worldwind.shape.TextAttributes
import earth.worldwind.util.kgl.GL_DEPTH_BITS
import earth.worldwind.util.kgl.Kgl
import io.mockk.every
import io.mockk.mockk
import java.awt.image.BufferedImage
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class TacticalGraphicAboveCloudsTest {
    /** Builds a text and an image at the middle of its sector. */
    private class Graphic(sector: Sector) : AbstractMilStd2525TacticalGraphic("", sector, null, null) {
        lateinit var label: Label
        lateinit var image: Placemark

        override fun makeRenderables(rc: RenderContext, scale: Double): List<Renderable> {
            sector.copy(boundingSector)
            label = createLabel(Position(), TextAttributes(), "A", ZERO)
            image = createPlacemark(
                Position(), ImageSource.fromImage(BufferedImage(8, 8, BufferedImage.TYPE_INT_ARGB)), null, ZERO
            )
            return listOf(label, image)
        }
    }

    private val layer = RenderableLayer("Graphics")
    private val gl = mockk<Kgl>(relaxed = true) { every { getParameteri(GL_DEPTH_BITS) } returns 24 }
    private val engine = WorldWind(gl, RenderResourceCache()).apply {
        setupDrawContext()
        setupViewport(800, 800, 1f)
        camera.position.set(0.0.degrees, 0.0.degrees, 4000.0)
        layers.addLayer(layer)
    }
    private val graphic = Graphic(
        Sector().apply {
            union(Location((-0.01).degrees, (-0.01).degrees))
            union(Location(0.01.degrees, 0.01.degrees))
        }
    ).also { layer.addRenderable(it) }

    private fun render() = engine.renderFrame(Frame())

    @Test
    fun theTextAndImagesStayAboveTheCloudsByDefault() {
        render()

        assertTrue(graphic.label.isAboveClouds)
        assertTrue(graphic.image.isAboveClouds)
    }

    @Test
    fun theTextAndImagesAlreadyBuiltFollowTheGraphicUnderTheClouds() {
        render()

        graphic.isAboveClouds = false
        render()

        assertFalse(graphic.label.isAboveClouds)
        assertFalse(graphic.image.isAboveClouds)
    }
}
