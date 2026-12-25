package earth.worldwind.layer.profile

import earth.worldwind.WorldWind
import earth.worldwind.draw.Drawable
import earth.worldwind.draw.DrawableScreenTexture
import earth.worldwind.frame.Frame
import earth.worldwind.geom.Angle.Companion.degrees
import earth.worldwind.geom.Location
import earth.worldwind.geom.Position
import earth.worldwind.render.RenderResourceCache
import earth.worldwind.util.kgl.Kgl
import io.mockk.clearMocks
import io.mockk.mockk
import kotlin.test.*

/** Renders the layer through the engine with a stub GL and checks what it draws and how it takes clicks. */
class TerrainProfileLayerRenderTest {
    private val gl = mockk<Kgl>(relaxed = true)
    private val engine = WorldWind(gl, RenderResourceCache()).apply {
        setupViewport(800, 600, 1f)
        camera.position.set(30.0.degrees, (-85.0).degrees, 3e5)
    }
    private val layer = TerrainProfileLayer()

    init {
        engine.layers.addLayer(layer)
    }

    private fun render() = Frame().also { engine.renderFrame(it) }

    private fun Frame.drawables(): List<Drawable> = (0 until drawableQueue.count).mapNotNull { drawableQueue.getDrawable(it) }

    /** A click on a point given from the bottom left, as the graph is laid out. */
    private fun click(x: Double, y: Double) = layer.handleClick(x, 600 - y, 600)

    @AfterTest
    fun forgetCalls() = clearMocks(gl)

    @Test
    fun aProfileAcrossTheViewDrawsItsGraphAndItsGroundLine() {
        val drawables = render().drawables()

        assertTrue(layer.profile.isValid)
        assertEquals(1, drawables.count { it is DrawableScreenTriangles })
        assertTrue(drawables.any { it is DrawableScreenTexture }, "min and max label")
        assertTrue(drawables.size > 2, "ground line")
    }

    @Test
    fun theProfileIsAsLongAsMostOfTheViewingDistance() {
        render()

        assertTrue(layer.profile.length in 2e5..3e5, "length ${layer.profile.length}")
    }

    @Test
    fun withNoEndsTheFixedProfileDrawsNothing() {
        layer.follow = TerrainProfileLayer.Follow.NONE

        assertTrue(render().drawables().none { it is DrawableScreenTriangles })
        assertFalse(click(100.0, 60.0))
    }

    @Test
    fun aFixedProfileRunsBetweenItsEnds() {
        layer.follow = TerrainProfileLayer.Follow.NONE
        layer.start = Location.fromDegrees(30.0, -86.0)
        layer.end = Location.fromDegrees(30.0, -84.0)
        render()

        assertEquals(-86.0, layer.profile.positions.first().longitude.inDegrees, 1e-9)
        assertEquals(-84.0, layer.profile.positions.last().longitude.inDegrees, 1e-9)
    }

    @Test
    fun aClickOnTheGraphPicksTheSampleUnderIt() {
        render()

        // The graph spans x 20..270 in the bottom left corner: its middle picks the middle sample.
        assertTrue(click(145.0, 60.0))
        assertEquals(layer.profile.samples / 2, layer.pickedSample)
        assertFalse(click(400.0, 300.0))
    }

    @Test
    fun theMinimizeButtonShrinksTheGraphAndAClickOnTheIconRestoresIt() {
        render()

        assertTrue(click(238.0, 108.0))
        assertTrue(layer.isMinimized)
        assertTrue(render().drawables().none { it is DrawableScreenTexture }, "no labels while minimized")

        assertTrue(click(36.0, 36.0))
        assertFalse(layer.isMinimized)
    }

    @Test
    fun theMaximizeButtonWidensTheGraphAndMinimizeRestoresIt() {
        render()

        assertTrue(click(258.0, 108.0))
        assertTrue(layer.isMaximized)
        render()
        // Maximized, the graph reaches the right margin and its only button sits there.
        assertTrue(click(770.0, 300.0))
        assertTrue(click(768.0, 368.0))
        assertFalse(layer.isMaximized)
        assertFalse(layer.isMinimized)
    }

    @Test
    fun hoveringTheGraphPicksAndLeavingItClears() {
        render()

        assertTrue(layer.handleHover(145.0, 540.0, 600, engine))
        assertEquals(layer.profile.samples / 2, layer.pickedSample)
        assertTrue(layer.handleHover(400.0, 300.0, 600, engine))
        assertEquals(-1, layer.pickedSample)
    }

    @Test
    fun aGraphOutsideItsActiveAltitudesTakesNoClicks() {
        render()
        assertTrue(click(145.0, 60.0))

        layer.maxActiveAltitude = 1e5
        render()

        assertFalse(click(145.0, 60.0))
        assertFalse(click(238.0, 108.0))
    }

    @Test
    fun anObjectOnTheGroundGetsAProfileAsLongAsTheView() {
        layer.follow = TerrainProfileLayer.Follow.OBJECT
        layer.objectPosition = Position.fromDegrees(30.0, -85.0, 0.0)
        layer.objectHeading = 90.0.degrees
        render()

        assertTrue(layer.profile.isValid)
        assertTrue(layer.profile.length in 2e5..3e5, "length ${layer.profile.length}")
    }

    @Test
    fun followingTheCursorProfilesTheGroundUnderIt() {
        layer.follow = TerrainProfileLayer.Follow.CURSOR
        assertTrue(render().drawables().none { it is DrawableScreenTriangles })

        layer.handleHover(400.0, 300.0, 600, engine)
        render()

        assertTrue(layer.profile.isValid)
        val middle = layer.profile.positions[layer.profile.samples / 2]
        assertEquals(30.0, middle.latitude.inDegrees, 0.1)
        assertEquals(-85.0, middle.longitude.inDegrees, 0.1)
    }
}
