package earth.worldwind.shape.analytic

import earth.worldwind.PickedObjectList
import earth.worldwind.WorldWind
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
import earth.worldwind.util.kgl.Kgl
import io.mockk.mockk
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

    @Test
    fun newValuesReplaceTheColourTexture() {
        surface.altitudeMode = AltitudeMode.CLAMP_TO_GROUND
        surface.attributes.isDrawOutline = false
        val before = render().drawables().filterIsInstance<DrawableSurfaceTexture>().single().texture

        val same = render().drawables().filterIsInstance<DrawableSurfaceTexture>().single().texture
        surface.values = values.reversed()
        val after = render().drawables().filterIsInstance<DrawableSurfaceTexture>().single().texture

        assertSame(before, same)
        assertNotSame(before, after)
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
