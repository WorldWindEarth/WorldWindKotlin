package earth.worldwind.shape.milstd2525

import earth.worldwind.WorldWind
import earth.worldwind.draw.DrawableSurfaceShape
import earth.worldwind.frame.Frame
import earth.worldwind.geom.Angle.Companion.degrees
import earth.worldwind.geom.Location
import earth.worldwind.geom.Position
import earth.worldwind.geom.Sector
import earth.worldwind.layer.RenderableLayer
import earth.worldwind.render.Color
import earth.worldwind.render.RenderContext
import earth.worldwind.render.RenderResourceCache
import earth.worldwind.render.Renderable
import earth.worldwind.shape.AbstractShape
import earth.worldwind.shape.ShapeAttributes
import earth.worldwind.util.kgl.GL_DEPTH_BITS
import earth.worldwind.util.kgl.Kgl
import io.mockk.clearMocks
import io.mockk.every
import io.mockk.mockk
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TacticalGraphicHaloTest {
    /** Builds a red stroke crossing a red area with a blue interior. */
    private class Graphic(sector: Sector) : AbstractMilStd2525TacticalGraphic("", sector, null, null) {
        var builds = 0
        lateinit var stroke: AbstractShape

        override fun makeRenderables(rc: RenderContext, scale: Double): List<Renderable> {
            ++builds
            sector.copy(boundingSector)
            stroke = createShape(
                listOf(Position.fromDegrees(-0.01, 0.0, 0.0), Position.fromDegrees(0.01, 0.0, 0.0)), redStroke(), false
            )
            val cross = createShape(
                listOf(
                    Position.fromDegrees(-0.005, -0.005, 0.0), Position.fromDegrees(0.005, -0.005, 0.0),
                    Position.fromDegrees(0.005, 0.005, 0.0), Position.fromDegrees(-0.005, 0.005, 0.0),
                ),
                redStroke().apply { interiorColor = BLUE }, true
            )
            return listOf(stroke, cross)
        }

        companion object {
            val BLUE = Color(0f, 0f, 1f, 1f)
        }

        private fun redStroke() = ShapeAttributes().apply {
            outlineWidth = 2f
            outlineColor = Color(1f, 0f, 0f, 1f)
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
    )
    private val green = Color(0f, 0.9f, 0.46f, 1f)

    @AfterTest
    fun forgetCalls() = clearMocks(gl)

    @BeforeTest
    fun addGraphic() {
        layer.addRenderable(graphic)
    }

    private fun render() = engine.renderFrame(Frame())

    private fun halo(width: Float, color: Color) = ShapeAttributes().apply {
        haloWidth = width
        haloColor = color
    }

    @Test
    fun highlightingNeverRebuildsTheGraphic() {
        render()
        graphic.isHighlighted = true
        render()
        graphic.isHighlighted = false
        render()

        assertEquals(1, graphic.builds)
    }

    @Test
    fun aHighlightedStrokeTakesTheHaloOfTheGraphicHighlightAttributes() {
        graphic.highlightAttributes = halo(3f, green)
        graphic.isHighlighted = true
        render()

        val attributes = graphic.stroke.highlightAttributes!!
        assertTrue(graphic.stroke.isHighlighted)
        assertEquals(3f, attributes.haloWidth)
        assertEquals(green, attributes.haloColor)
        assertEquals(2f, attributes.outlineWidth)
    }

    @Test
    fun anotherHighlightLookChangesTheHaloWithoutRebuilding() {
        graphic.highlightAttributes = halo(2f, Color(1f, 1f, 1f, 1f))
        graphic.isHighlighted = true
        render()

        graphic.highlightAttributes = halo(3f, green)
        render()

        assertEquals(1, graphic.builds)
        assertEquals(3f, graphic.stroke.highlightAttributes!!.haloWidth)
        assertEquals(green, graphic.stroke.highlightAttributes!!.haloColor)
    }

    @Test
    fun aGraphicWithoutHighlightAttributesTakesTheGraphicsOutlineAsItsHalo() {
        AbstractMilStd2525TacticalGraphic.graphicsOutlineWidth = 2f
        try {
            graphic.isHighlighted = true
            render()

            assertEquals(2f, graphic.stroke.highlightAttributes!!.haloWidth)
        } finally {
            AbstractMilStd2525TacticalGraphic.graphicsOutlineWidth = 0f
        }
    }

    @Test
    fun aGraphicWithoutAHaloGivesItsStrokeNoHighlightBundle() {
        graphic.isHighlighted = true
        render()

        assertNull(graphic.stroke.highlightAttributes)
    }

    @Test
    fun everyHaloOfTheGraphicIsDrawnBeforeAnyOfItsStrokesAndInteriors() {
        graphic.highlightAttributes = halo(3f, green)
        graphic.isHighlighted = true
        val frame = Frame()
        engine.renderFrame(frame)

        val colors = surfacePrimColors(frame)
        val lastHalo = colors.lastIndexOf(green)
        val firstStroke = colors.indexOf(Color(1f, 0f, 0f, 1f))
        assertEquals(2, colors.count { it == green })
        assertTrue(firstStroke > lastHalo, "strokes at $firstStroke, last halo at $lastHalo in $colors")
        assertTrue(colors.indexOf(Graphic.BLUE) > lastHalo, "interior before the last halo in $colors")
    }

    private fun surfacePrimColors(frame: Frame) = buildList {
        var index = 0
        while (true) {
            val drawable = frame.drawableQueue.getDrawable(index++) ?: break
            if (drawable is DrawableSurfaceShape) {
                val state = drawable.drawState
                for (i in 0 until state.primCount) add(Color(state.prims[i].color))
            }
        }
    }
}
