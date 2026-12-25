package earth.worldwind.render.oit

import earth.worldwind.WorldWind
import earth.worldwind.draw.DrawContext
import earth.worldwind.draw.Drawable
import earth.worldwind.draw.DrawableCollada
import earth.worldwind.draw.DrawableColladaTranslucent
import earth.worldwind.draw.DrawableOitPass
import earth.worldwind.draw.DrawableQueue
import earth.worldwind.draw.DrawableShape
import earth.worldwind.draw.GlCapabilities
import earth.worldwind.frame.Frame
import earth.worldwind.geom.Angle.Companion.degrees
import earth.worldwind.geom.Position
import earth.worldwind.layer.RenderableLayer
import earth.worldwind.layer.buildings.OsmBuilding
import earth.worldwind.layer.buildings.OsmBuildingsTile
import earth.worldwind.render.Color
import earth.worldwind.render.RenderContext
import earth.worldwind.render.RenderResourceCache
import earth.worldwind.render.program.BasicTextureProgram
import earth.worldwind.shape.ShapeAttributes
import earth.worldwind.util.kgl.*
import io.mockk.clearMocks
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlin.test.*

/** Checks that models and OSM buildings draw their translucent parts in the order-independent transparency pass. */
class OitRenderablesTest {
    private val gl = mockk<Kgl>(relaxed = true) {
        every { createShader(any()) } returns KglShader(1)
        every { createProgram() } returns KglProgram(1)
        every { createBuffer() } returns KglBuffer(1)
        every { getShaderParameteri(any(), any()) } returns GL_TRUE
        every { getProgramParameteri(any(), any()) } returns GL_TRUE
    }

    private fun entity(alpha: Float, vertexCount: Int) = DrawableCollada.EntityDrawState().apply {
        opacity = alpha
        this.vertexCount = vertexCount
    }

    private fun model() = DrawableCollada().apply {
        program = BasicTextureProgram()
        vertexBuffer = mockk(relaxed = true) { every { bindBuffer(any()) } returns true }
        entities += entity(1f, 3)
        entities += entity(0.5f, 6)
    }

    private fun offer(model: DrawableCollada, isOitAvailable: Boolean): List<Drawable> {
        val rc = RenderContext()
        val queue = DrawableQueue()
        rc.drawableQueue = queue
        rc.isOitAvailable = isOitAvailable
        model.offer(rc, 1.0)
        return (0 until queue.count).mapNotNull { queue.getDrawable(it) }
    }

    @AfterTest
    fun forgetCalls() = clearMocks(gl)

    @Test
    fun aModelDrawsItsTranslucentEntitiesInThePassAndTheRestInTheQueue() {
        val model = model()

        val drawables = offer(model, isOitAvailable = true)

        assertSame(model, drawables[0])
        val pass = drawables[1] as DrawableOitPass
        assertTrue(pass.children.getDrawable(0) is DrawableColladaTranslucent)
        val dc = DrawContext(gl)
        model.draw(dc)
        verify(exactly = 1) { gl.drawArrays(GL_TRIANGLES, 0, 3) }
        verify(exactly = 0) { gl.drawArrays(GL_TRIANGLES, 0, 6) }
        pass.children.getDrawable(0)!!.draw(dc)
        verify(exactly = 1) { gl.drawArrays(GL_TRIANGLES, 0, 6) }
    }

    @Test
    fun withoutThePassAModelDrawsEveryEntityItself() {
        val model = model()

        assertEquals(listOf<Drawable>(model), offer(model, isOitAvailable = false))
        model.draw(DrawContext(gl))
        verify(exactly = 1) { gl.drawArrays(GL_TRIANGLES, 0, 3) }
        verify(exactly = 1) { gl.drawArrays(GL_TRIANGLES, 0, 6) }
    }

    @Test
    fun anOpaqueModelOffersNothingToThePass() {
        val model = model().apply { entities.removeAt(1) }

        assertEquals(listOf<Drawable>(model), offer(model, isOitAvailable = true))
    }

    private fun buildingDrawables(isOitEnabled: Boolean): List<Drawable> {
        fun building(id: String, lon: Double, tags: Map<String, String>) = OsmBuilding(
            id, listOf(0.0 to lon, 0.01 to lon, 0.01 to lon + 0.01, 0.0 to lon + 0.01).map { (lat, lon) ->
                Position.fromDegrees(lat, lon, 0.0)
            }, height = 100.0, tags = tags
        )
        val attributes = ShapeAttributes().apply { interiorColor = Color(1f, 0f, 0f, 1f) }
        val tile = OsmBuildingsTile(
            listOf(building("1", 0.0, emptyMap()), building("2", 0.02, mapOf("building:colour" to "#00ff0080"))),
            attributes, useOsmColors = true
        )
        val engine = WorldWind(gl, RenderResourceCache()).apply {
            setupViewport(800, 600, 2f)
            camera.position.set(0.0.degrees, 0.0.degrees, 1e4)
            layers.addLayer(RenderableLayer("Buildings").apply { addRenderable(tile) })
            this.isOitEnabled = isOitEnabled
            applyCapabilities(GlCapabilities(isOitSupported = true))
        }
        val queue = checkNotNull(Frame().also { engine.renderFrame(it) }.drawableQueue)
        return (0 until queue.count).mapNotNull { queue.getDrawable(it) }
    }

    @Test
    fun opaqueBuildingsWriteDepthInTheQueueAndTranslucentOnesBlendInThePass() {
        val drawables = buildingDrawables(isOitEnabled = true)

        val shape = drawables.filterIsInstance<DrawableShape>().single()
        assertTrue(shape.drawState.enableDepthWrite)
        assertEquals(1, shape.drawState.primCount)
        val pass = drawables.filterIsInstance<DrawableOitPass>().single()
        val translucent = pass.children.getDrawable(0) as DrawableShape
        assertFalse(translucent.drawState.enableDepthWrite)
        assertEquals(1, translucent.drawState.primCount)
    }

    @Test
    fun withoutThePassATileDrawsAllItsBuildingsInOneDrawable() {
        val drawables = buildingDrawables(isOitEnabled = false)

        val shape = drawables.filterIsInstance<DrawableShape>().single()
        assertEquals(2, shape.drawState.primCount)
        assertTrue(drawables.none { it is DrawableOitPass })
    }
}
