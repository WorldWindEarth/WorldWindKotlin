package earth.worldwind.shape.analytic

import earth.worldwind.PickedObjectList
import earth.worldwind.WorldWind
import earth.worldwind.draw.DrawContext
import earth.worldwind.draw.Drawable
import earth.worldwind.draw.DrawableMesh
import earth.worldwind.draw.DrawableSurfaceTexture
import earth.worldwind.frame.Frame
import earth.worldwind.geom.AltitudeMode
import earth.worldwind.geom.Angle.Companion.degrees
import earth.worldwind.geom.Sector
import earth.worldwind.geom.Vec2
import earth.worldwind.geom.Viewport
import earth.worldwind.layer.RenderableLayer
import earth.worldwind.render.Color
import earth.worldwind.render.RenderResourceCache
import earth.worldwind.util.kgl.GL_TEXTURE_2D
import earth.worldwind.util.kgl.Kgl
import earth.worldwind.util.kgl.KglTexture
import io.mockk.clearMocks
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlin.test.*

/** Renders surfaces through the engine with a stub GL and checks the drawables they queue. */
class AnalyticSurfaceRenderTest {
    private val engine = WorldWind(mockk<Kgl>(relaxed = true), RenderResourceCache()).apply {
        setupViewport(800, 600, 1f)
        camera.position.set(30.0.degrees, (-85.0).degrees, 3e6)
    }
    private val values = AnalyticSurface.createColorGradientValues(
        DoubleArray(40 * 40) { it.toDouble() }, 0.0, 1599.0, 240.0, 0.0
    )
    private val surface = AnalyticSurface(Sector.fromDegrees(25.0, -90.0, 10.0, 10.0), 400e3, 40, 40, values).apply {
        attributes.shadowOpacity = 0.5f
    }

    init {
        engine.layers.addLayer(RenderableLayer().apply { addRenderable(surface) })
    }

    private fun render(pick: Boolean = false) = Frame().also {
        if (pick) {
            it.isPickMode = true
            it.pickPoint = Vec2(400.0, 300.0)
            it.pickViewport = Viewport(397, 297, 6, 6)
            it.pickedObjects = PickedObjectList()
        }
        engine.renderFrame(it)
    }

    private fun Frame.drawables(): List<Drawable> = (0 until drawableQueue.count).mapNotNull { drawableQueue.getDrawable(it) }

    @Test
    fun raisedSurfaceDrawsItsMeshAndItsShadow() {
        val drawables = render().drawables()

        assertEquals(1, drawables.count { it is DrawableMesh })
        val shadow = drawables.filterIsInstance<DrawableSurfaceTexture>().single()
        assertEquals(0.5f, shadow.opacity)
    }

    @Test
    fun seeThroughGridPointsDoNotWriteDepth() {
        assertFalse(render().drawables().filterIsInstance<DrawableMesh>().single().drawState.enableDepthWrite)

        surface.values = values.map { it.copy(color = Color(0f, 1f, 0f, 1f)) }
        assertTrue(render().drawables().filterIsInstance<DrawableMesh>().single().drawState.enableDepthWrite)
    }

    @Test
    fun aLitGridPastTheSignedIndexRangeRenders() {
        surface.setDimensions(200, 200)
        surface.values = List(200 * 200) { GridPointAttributes(it.toDouble(), Color(0f, 1f, 0f, 1f)) }
        surface.verticalScale = 10.0
        surface.attributes.isLightingEnabled = true

        // one mesh of 40 000 points: indices past 32 767 read back negative as signed shorts
        assertEquals(1, render().drawables().count { it is DrawableMesh })
    }

    @Test
    fun clampedSurfaceDrapesItsColoursInstead() {
        surface.altitudeMode = AltitudeMode.CLAMP_TO_GROUND
        surface.attributes.interiorOpacity = 0.8f

        val drawables = render().drawables()

        assertEquals(0, drawables.count { it is DrawableMesh })
        assertEquals(0.8f, drawables.filterIsInstance<DrawableSurfaceTexture>().single().opacity)
    }

    private fun drapedTexture() = render().drawables().filterIsInstance<DrawableSurfaceTexture>().single().texture!!

    @Test
    fun newValuesUpdateTheColourTextureInPlace() {
        surface.altitudeMode = AltitudeMode.CLAMP_TO_GROUND
        surface.attributes.isDrawOutline = false
        val gl = mockk<Kgl>(relaxed = true) { every { createTexture() } returns KglTexture(1) }
        val dc = DrawContext(gl)
        val before = drapedTexture()
        assertTrue(before.bindTexture(dc))
        clearMocks(gl, answers = false)

        surface.values = values.reversed()
        val after = drapedTexture()
        // A frame drawn late still holds a live texture: the same one, with the new colours.
        assertSame(before, after)
        assertTrue(after.bindTexture(dc))
        assertTrue(after.bindTexture(dc))

        verify(exactly = 0) { gl.createTexture() }
        verify(exactly = 1) { gl.texSubImage2D(GL_TEXTURE_2D, 0, 0, 0, 40, 40, any(), any(), any<ByteArray>()) }
    }

    @Test
    fun aTextureTheCacheReleasedIsMadeAgainWithItsColours() {
        surface.altitudeMode = AltitudeMode.CLAMP_TO_GROUND
        surface.attributes.isDrawOutline = false
        val gl = mockk<Kgl>(relaxed = true) { every { createTexture() } returns KglTexture(1) }
        val dc = DrawContext(gl)
        val released = drapedTexture()
        assertTrue(released.bindTexture(dc))

        released.release(dc)
        clearMocks(gl, answers = false)

        // A frame queued before the release still draws the colours, not white or nothing.
        assertTrue(released.bindTexture(dc))
        verify(exactly = 1) { gl.createTexture() }
        verify(exactly = 1) { gl.texImage2D(GL_TEXTURE_2D, 0, any(), 40, 40, 0, any(), any(), isNull<ByteArray>(inverse = true)) }
        verify(exactly = 0) { gl.texSubImage2D(any(), any(), any(), any(), any(), any(), any(), any(), any<ByteArray>()) }
    }

    @Test
    fun aTextureTheCacheLetGoIsPutBackSoTheCacheOwnsItAgain() {
        surface.altitudeMode = AltitudeMode.CLAMP_TO_GROUND
        surface.attributes.isDrawOutline = false
        val before = drapedTexture()

        engine.renderResourceCache.clear()

        // Only the texture put back comes out the same: a missed one would be new.
        assertSame(before, drapedTexture())
    }

    @Test
    fun newDimensionsLeaveTheOldTextureInTheCache() {
        surface.altitudeMode = AltitudeMode.CLAMP_TO_GROUND
        surface.attributes.isDrawOutline = false
        val before = drapedTexture()

        surface.setDimensions(20, 20)
        surface.values = values.take(20 * 20)
        drapedTexture()
        surface.setDimensions(40, 40)
        surface.values = values

        // Not replaced under one key, so not released under a frame that still holds it.
        assertSame(before, drapedTexture())
    }

    @Test
    fun aFailedUploadIsLoggedAndSkipsTheTextureInsteadOfFailingTheFrame() {
        surface.altitudeMode = AltitudeMode.CLAMP_TO_GROUND
        surface.attributes.isDrawOutline = false
        val gl = mockk<Kgl>(relaxed = true) {
            every { createTexture() } returns KglTexture(1)
            every { texImage2D(any(), any(), any(), any(), any(), any(), any(), any(), any<ByteArray>()) } throws
                IllegalStateException("too big")
        }
        val texture = drapedTexture()

        assertFalse(texture.bindTexture(DrawContext(gl)))
        assertTrue(texture.isUploadFailed)
    }

    @Test
    fun newDimensionsMakeANewColourTexture() {
        surface.altitudeMode = AltitudeMode.CLAMP_TO_GROUND
        surface.attributes.isDrawOutline = false
        val before = drapedTexture()

        surface.setDimensions(20, 20)
        surface.values = values.take(20 * 20)
        val after = drapedTexture()

        assertNotSame(before, after)
        assertEquals(20, after.width)
    }

    @Test
    fun pickingFindsTheSurfaceInEachMode() {
        for (mode in listOf(AltitudeMode.ABSOLUTE, AltitudeMode.CLAMP_TO_GROUND)) {
            surface.altitudeMode = mode

            val picked = render(pick = true).pickedObjects!!.objects.map { it.userObject }

            assertTrue(picked.isNotEmpty(), "$mode")
            assertTrue(picked.all { it === surface }, "$mode picked $picked")
        }
    }

    @Test
    fun pickDelegateStandsInForTheSurface() {
        val delegate = Any()
        surface.pickDelegate = delegate

        val picked = render(pick = true).pickedObjects!!.objects.map { it.userObject }

        assertTrue(picked.isNotEmpty() && picked.all { it === delegate })
    }
}
