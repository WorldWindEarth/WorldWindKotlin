package earth.worldwind.layer.atmosphere.scattering

import earth.worldwind.WorldWind
import earth.worldwind.draw.DrawContext
import earth.worldwind.draw.Drawable
import earth.worldwind.frame.Frame
import earth.worldwind.geom.Angle.Companion.degrees
import earth.worldwind.layer.atmosphere.AtmosphereLayer
import earth.worldwind.layer.atmosphere.DrawableGroundAtmosphere
import earth.worldwind.layer.atmosphere.DrawableSkyAtmosphere
import earth.worldwind.render.RenderResourceCache
import earth.worldwind.util.kgl.*
import io.mockk.clearMocks
import io.mockk.every
import io.mockk.mockk
import kotlin.test.*
import kotlin.time.Instant

/** Renders the atmosphere layer through the engine with a stub GL and checks which atmosphere it queues. */
class PrecomputedAtmosphereRenderTest {
    private val gl = mockk<Kgl>(relaxed = true) {
        every { createShader(any()) } returns KglShader(1)
        every { createProgram() } returns KglProgram(1)
        every { createBuffer() } returns KglBuffer(1)
        every { createFramebuffer() } returns KglFramebuffer(1)
        every { createTexture() } returns KglTexture(1)
        every { getShaderParameteri(any(), any()) } returns GL_TRUE
        every { getProgramParameteri(any(), any()) } returns GL_TRUE
        every { checkFramebufferStatus(any()) } returns GL_FRAMEBUFFER_COMPLETE
        every { supportsTexture3D } returns true
    }
    private val engine = WorldWind(gl, RenderResourceCache()).apply {
        setupViewport(800, 600, 1f)
        camera.position.set(30.0.degrees, (-85.0).degrees, 3e5)
    }
    private val layer = AtmosphereLayer()

    init {
        engine.layers.addLayer(layer)
    }

    private fun render(): List<Drawable> {
        val frame = Frame().also { engine.renderFrame(it) }
        return (0 until frame.drawableQueue.count).mapNotNull { frame.drawableQueue.getDrawable(it) }
    }

    private fun tables() = engine.renderResourceCache[ScatteringTables.KEY] as ScatteringTables

    @AfterTest
    fun forgetCalls() = clearMocks(gl)

    @Test
    fun theAnalyticAtmosphereIsTheDefault() {
        val drawables = render()

        assertTrue(drawables.any { it is DrawableSkyAtmosphere })
        assertTrue(drawables.none { it is DrawableScatteringPrecompute || it is DrawableScatteringSky })
        assertNull(engine.renderResourceCache[ScatteringTables.KEY])
    }

    @Test
    fun whileTheTablesAreComputedTheAnalyticAtmosphereIsDrawnAfterTheirShare() {
        layer.isPrecomputedScattering = true

        val drawables = render()

        assertTrue(drawables.first() is DrawableScatteringPrecompute, "ahead of everything")
        assertTrue(drawables.any { it is DrawableSkyAtmosphere })
        assertTrue(drawables.none { it is DrawableScatteringSky })
    }

    @Test
    fun readyTablesReplaceTheAnalyticAtmosphere() {
        layer.isPrecomputedScattering = true
        render()
        val dc = DrawContext(gl)
        while (tables().state == ScatteringTables.State.PENDING) tables().precompute(dc)

        val drawables = render()

        assertEquals(1, drawables.count { it is DrawableScatteringSky })
        assertEquals(1, drawables.count { it is DrawableScatteringGround })
        assertTrue(drawables.none { it is DrawableSkyAtmosphere || it is DrawableScatteringPrecompute })
    }

    @Test
    fun theSkyAndTheGroundDrawFromReadyTablesAndLeaveTheDefaultBlending() {
        layer.isPrecomputedScattering = true
        render()
        val dc = DrawContext(gl)
        while (tables().state == ScatteringTables.State.PENDING) tables().precompute(dc)
        val blends = mutableListOf<Pair<Int, Int>>()
        every { gl.blendFunc(any(), any()) } answers { blends += firstArg<Int>() to secondArg<Int>() }

        render().filter { it is DrawableScatteringSky || it is DrawableScatteringGround }.forEach { it.draw(dc) }

        assertEquals(
            listOf(GL_DST_COLOR to GL_ZERO, GL_ONE to GL_ONE_MINUS_SRC_COLOR, GL_ONE to GL_ONE_MINUS_SRC_ALPHA), blends
        )
    }

    @Test
    fun anUnsupportedDeviceKeepsTheAnalyticAtmosphere() {
        every { gl.supportsTexture3D } returns false
        layer.isPrecomputedScattering = true
        render()
        tables().precompute(DrawContext(gl))

        val drawables = render()

        assertEquals(ScatteringTables.State.UNSUPPORTED, tables().state)
        assertTrue(drawables.any { it is DrawableSkyAtmosphere })
        assertTrue(drawables.none { it is DrawableScatteringPrecompute || it is DrawableScatteringSky })
    }

    @Test
    fun theNightIsDimmedWithoutItsImage() {
        engine.time = Instant.parse("2026-12-15T21:00:00Z")
        layer.nightImageSource = null
        layer.nightBrightness = 0.3f

        val analytic = render().filterIsInstance<DrawableGroundAtmosphere>().single()
        layer.isPrecomputedScattering = true
        render()
        val dc = DrawContext(gl)
        while (tables().state == ScatteringTables.State.PENDING) tables().precompute(dc)
        val scattering = render().filterIsInstance<DrawableScatteringGround>().single()

        assertNull(analytic.nightTexture)
        assertEquals(1f, analytic.dayNightStrength)
        assertEquals(0.3f, analytic.nightBrightness)
        assertNull(scattering.nightTexture)
        assertEquals(1f, scattering.lightStrength)
        assertEquals(0.3f, scattering.nightBrightness)
    }
}
