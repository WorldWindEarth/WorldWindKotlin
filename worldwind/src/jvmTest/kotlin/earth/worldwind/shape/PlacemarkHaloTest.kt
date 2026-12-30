package earth.worldwind.shape

import earth.worldwind.PickedObjectList
import earth.worldwind.WorldWind
import earth.worldwind.draw.Drawable
import earth.worldwind.draw.DrawableImageHalo
import earth.worldwind.draw.DrawableScreenTexture
import earth.worldwind.frame.Frame
import earth.worldwind.geom.AltitudeMode
import earth.worldwind.geom.Angle.Companion.degrees
import earth.worldwind.geom.Position
import earth.worldwind.geom.Vec2
import earth.worldwind.geom.Viewport
import earth.worldwind.layer.RenderableLayer
import earth.worldwind.render.Color
import earth.worldwind.render.RenderResourceCache
import earth.worldwind.render.image.ImageSource
import earth.worldwind.util.kgl.GL_DEPTH_BITS
import earth.worldwind.util.kgl.Kgl
import io.mockk.clearMocks
import io.mockk.every
import io.mockk.mockk
import java.awt.image.BufferedImage
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotSame
import kotlin.test.assertTrue

class PlacemarkHaloTest {
    private val green = Color(0f, 1f, 0f, 1f)
    private val layer = RenderableLayer("Placemarks")
    private val gl = mockk<Kgl>(relaxed = true) { every { getParameteri(GL_DEPTH_BITS) } returns 24 }
    private val engine = WorldWind(gl, RenderResourceCache()).apply {
        setupDrawContext()
        setupViewport(800, 800, 1f)
        camera.position.set(0.0.degrees, 0.0.degrees, 4000.0)
        layers.addLayer(layer)
    }

    private fun image(width: Int, height: Int) = ImageSource.fromImage(BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB))

    private fun addPlacemark(attributes: PlacemarkAttributes) = Placemark(
        Position(0.0.degrees, 0.0.degrees, 10.0), attributes
    ).apply { altitudeMode = AltitudeMode.ABSOLUTE }.also { layer.addRenderable(it) }

    private fun drawn(frame: Frame = Frame()): List<Drawable> {
        val queue = frame.also { engine.renderFrame(it) }.drawableQueue
        return (0 until queue.count).mapNotNull { queue.getDrawable(it) }
    }

    @AfterTest
    fun forgetCalls() = clearMocks(gl)

    @Test
    fun theHaloIsDrawnBeforeTheImageWiderByItsWidthOnEachSide() {
        addPlacemark(PlacemarkAttributes.createWithImage(image(40, 20)).apply {
            imageScale = 2.0
            haloWidth = 4f
            haloColor = green
        })

        val drawables = drawn().filter { it is DrawableImageHalo || it is DrawableScreenTexture }

        val halo = assertIs<DrawableImageHalo>(drawables[0])
        assertIs<DrawableScreenTexture>(drawables[1])
        assertEquals(green, halo.color)
        assertEquals(4f / 80f, halo.radiusX)
        assertEquals(4f / 40f, halo.radiusY)
    }

    @Test
    fun theHaloFollowsTheImageOfItsHaloImageAttributes() {
        val frame = PlacemarkAttributes.createWithImage(image(10, 10))
        val attributes = PlacemarkAttributes.createWithImage(image(40, 20)).apply { haloWidth = 5f }
        layer.addRenderable(object : Placemark(Position(0.0.degrees, 0.0.degrees, 10.0), attributes) {
            override val haloImageAttributes get() = frame
        }.apply { altitudeMode = AltitudeMode.ABSOLUTE })
        drawn() // The frame's texture is requested on the first frame

        val halo = drawn().filterIsInstance<DrawableImageHalo>().single()

        assertEquals(10, halo.texture?.width)
        assertEquals(0.5f, halo.radiusX)
    }

    @Test
    fun theHaloStaysAboveTheCloudsOnlyWithItsPlacemark() {
        val placemark = addPlacemark(PlacemarkAttributes.createWithImage(image(40, 20)).apply { haloWidth = 4f })

        assertTrue(drawn().filterIsInstance<DrawableImageHalo>().single().isAboveClouds)

        placemark.isAboveClouds = false

        assertFalse(drawn().filterIsInstance<DrawableImageHalo>().single().isAboveClouds)
    }

    @Test
    fun noHaloIsDrawnWhenItHasNoWidth() {
        addPlacemark(PlacemarkAttributes.createWithImage(image(40, 20)))

        assertTrue(drawn().none { it is DrawableImageHalo })
    }

    @Test
    fun noHaloIsDrawnForPicking() {
        addPlacemark(PlacemarkAttributes.createWithImage(image(40, 20)).apply { haloWidth = 4f })
        val frame = Frame().apply {
            isPickMode = true
            pickedObjects = PickedObjectList()
            pickViewport = Viewport(399, 399, 3, 3)
            pickPoint = Vec2(400.0, 400.0)
        }

        assertTrue(drawn(frame).none { it is DrawableImageHalo })
    }

    @Test
    fun aCopyKeepsTheHaloWithItsOwnColor() {
        val attributes = PlacemarkAttributes().apply {
            haloWidth = 3f
            haloColor = green
        }

        val copy = PlacemarkAttributes(attributes)

        assertEquals(attributes, copy)
        assertEquals(3f, copy.haloWidth)
        assertNotSame(attributes.haloColor, copy.haloColor)
    }
}
