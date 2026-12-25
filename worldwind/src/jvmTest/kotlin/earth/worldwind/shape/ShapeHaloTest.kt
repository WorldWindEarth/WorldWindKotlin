package earth.worldwind.shape

import earth.worldwind.PickedObjectList
import earth.worldwind.WorldWind
import earth.worldwind.draw.DrawableShape
import earth.worldwind.frame.Frame
import earth.worldwind.geom.AltitudeMode
import earth.worldwind.geom.Angle.Companion.degrees
import earth.worldwind.geom.Position
import earth.worldwind.geom.Vec2
import earth.worldwind.geom.Viewport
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
import kotlin.test.assertNotSame

class ShapeHaloTest {
    private val halo = Color(1f, 1f, 1f, 1f)
    private val line = Color(1f, 0f, 0f, 1f)
    private val layer = RenderableLayer("Shapes")
    private val gl = mockk<Kgl>(relaxed = true) { every { getParameteri(GL_DEPTH_BITS) } returns 24 }
    private val engine = WorldWind(gl, RenderResourceCache()).apply {
        setupDrawContext()
        setupViewport(800, 800, 1f)
        camera.position.set(0.0.degrees, 0.0.degrees, 4000.0)
        layers.addLayer(layer)
    }

    private fun addPath(haloWidthPx: Float) = layer.addRenderable(
        Path(
            listOf(Position((-0.005).degrees, 0.0.degrees, 100.0), Position(0.005.degrees, 0.0.degrees, 100.0)),
            ShapeAttributes().apply {
                outlineColor = line
                outlineWidth = 2f
                haloWidth = haloWidthPx
                haloColor = halo
            }
        ).apply { altitudeMode = AltitudeMode.ABSOLUTE }
    )

    private fun drawnLines(frame: Frame = Frame()): DrawableShape {
        val queue = frame.also { engine.renderFrame(it) }.drawableQueue
        // A polygon also offers its interior drawable, empty when the interior is off
        return (0 until queue.count).mapNotNull { queue.getDrawable(it) as? DrawableShape }
            .single { it.drawState.primCount > 0 }
    }

    @AfterTest
    fun forgetCalls() = clearMocks(gl)

    @Test
    fun theHaloIsDrawnBeforeTheOutlineOverTheSameElementsWiderByItsWidthOnEachSide() {
        addPath(haloWidthPx = 3f)

        val state = drawnLines().drawState

        assertEquals(2, state.primCount)
        assertEquals(halo, state.prims[0].color)
        assertEquals(8f, state.prims[0].lineWidth)
        assertEquals(line, state.prims[1].color)
        assertEquals(2f, state.prims[1].lineWidth)
        assertEquals(state.prims[1].count, state.prims[0].count)
        assertEquals(state.prims[1].offset, state.prims[0].offset)
    }

    @Test
    fun aPolygonDrawsItsHaloBeforeItsOutline() {
        layer.addRenderable(
            Polygon(
                listOf(
                    Position((-0.005).degrees, (-0.005).degrees, 100.0), Position(0.005.degrees, (-0.005).degrees, 100.0),
                    Position(0.0.degrees, 0.005.degrees, 100.0),
                ),
                ShapeAttributes().apply {
                    isDrawInterior = false
                    outlineColor = line
                    outlineWidth = 2f
                    haloWidth = 3f
                    haloColor = halo
                }
            ).apply { altitudeMode = AltitudeMode.ABSOLUTE }
        )

        val state = drawnLines().drawState

        assertEquals(listOf(halo, line), (0 until state.primCount).map { state.prims[it].color })
        assertEquals(8f, state.prims[0].lineWidth)
    }

    @Test
    fun noHaloIsDrawnWhenItHasNoWidth() {
        addPath(haloWidthPx = 0f)

        assertEquals(1, drawnLines().drawState.primCount)
    }

    @Test
    fun noHaloIsDrawnForPicking() {
        addPath(haloWidthPx = 3f)
        val frame = Frame().apply {
            isPickMode = true
            pickedObjects = PickedObjectList()
            pickViewport = Viewport(399, 399, 3, 3)
            pickPoint = Vec2(400.0, 400.0)
        }

        assertEquals(1, drawnLines(frame).drawState.primCount)
    }

    @Test
    fun aCopyKeepsTheHaloWithItsOwnColor() {
        val attributes = ShapeAttributes().apply {
            haloWidth = 3f
            haloColor = halo
        }

        val copy = ShapeAttributes(attributes)

        assertEquals(attributes, copy)
        assertEquals(3f, copy.haloWidth)
        assertNotSame(attributes.haloColor, copy.haloColor)
    }
}
