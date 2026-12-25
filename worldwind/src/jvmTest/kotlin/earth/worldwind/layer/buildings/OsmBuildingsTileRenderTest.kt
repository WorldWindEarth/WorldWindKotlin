package earth.worldwind.layer.buildings

import earth.worldwind.WorldWind
import earth.worldwind.draw.Drawable
import earth.worldwind.draw.DrawableOitPass
import earth.worldwind.draw.DrawableShape
import earth.worldwind.draw.GlCapabilities
import earth.worldwind.frame.Frame
import earth.worldwind.geom.Angle.Companion.degrees
import earth.worldwind.geom.Position
import earth.worldwind.layer.RenderableLayer
import earth.worldwind.layer.atmosphere.AtmosphereLayer
import earth.worldwind.layer.atmosphere.DrawableSkyAtmosphere
import earth.worldwind.render.Color
import earth.worldwind.render.RenderResourceCache
import earth.worldwind.shape.ShapeAttributes
import earth.worldwind.util.kgl.Kgl
import io.mockk.clearMocks
import io.mockk.mockk
import kotlin.test.*

class OsmBuildingsTileRenderTest {
    private val attributes = ShapeAttributes().apply { interiorColor = Color(1f, 0f, 0f, 1f) }
    private val layer = RenderableLayer("Buildings").apply {
        val corners = listOf(0.0 to 0.0, 0.0 to 0.01, 0.01 to 0.01, 0.01 to 0.0)
        val building = OsmBuilding("1", corners.map { (lat, lon) -> Position.fromDegrees(lat, lon, 0.0) }, height = 100.0)
        addRenderable(OsmBuildingsTile(listOf(building), attributes))
    }
    private val gl = mockk<Kgl>(relaxed = true)
    private val engine = WorldWind(gl, RenderResourceCache()).apply {
        setupViewport(800, 600, 2f)
        camera.position.set(0.0.degrees, 0.0.degrees, 1e4)
        layers.addLayer(AtmosphereLayer())
        layers.addLayer(layer)
    }

    private fun isDrawnBeforeTheSky(): Boolean {
        val queue = checkNotNull(Frame().also { engine.renderFrame(it) }.drawableQueue)
        val drawables = generateSequence<Drawable> { queue.pollDrawable() }.toList()
        val building = drawables.indexOfFirst { it is DrawableShape }
        assertTrue(building >= 0)
        return building < drawables.indexOfFirst { it is DrawableSkyAtmosphere }
    }

    @AfterTest
    fun forgetCalls() = clearMocks(gl)

    @Test
    fun opaqueBuildingsAreDrawnBeforeTheSkyForItsCloudsToCoverThem() = assertTrue(isDrawnBeforeTheSky())

    @Test
    fun buildingsOfALayerThatIsSeenThroughAreDrawnOverTheSky() {
        layer.opacity = 0.5f

        assertFalse(isDrawnBeforeTheSky())
    }

    @Test
    fun buildingsWithoutADepthTestAreDrawnOverTheSky() {
        attributes.isDepthTest = false

        assertFalse(isDrawnBeforeTheSky())
    }

    @Test
    fun withTheTransparencyPassTheOpaqueBuildingsOfAMixedTileAreStillDrawnBeforeTheSky() {
        val corners = listOf(0.0 to 0.02, 0.0 to 0.03, 0.01 to 0.03, 0.01 to 0.02)
        val translucent = OsmBuilding(
            "2", corners.map { (lat, lon) -> Position.fromDegrees(lat, lon, 0.0) }, height = 100.0,
            tags = mapOf("building:colour" to "#00ff0080")
        )
        layer.clearRenderables()
        layer.addRenderable(OsmBuildingsTile(listOf(OsmBuilding("1", listOf(
            Position.fromDegrees(0.0, 0.0, 0.0), Position.fromDegrees(0.0, 0.01, 0.0),
            Position.fromDegrees(0.01, 0.01, 0.0), Position.fromDegrees(0.01, 0.0, 0.0)
        ), height = 100.0), translucent), attributes, useOsmColors = true))
        engine.isOitEnabled = true
        engine.applyCapabilities(GlCapabilities(isOitSupported = true))

        val queue = checkNotNull(Frame().also { engine.renderFrame(it) }.drawableQueue)
        val drawables = generateSequence<Drawable> { queue.pollDrawable() }.toList()
        val opaque = drawables.indexOfFirst { it is DrawableShape }
        assertTrue(opaque >= 0)
        assertTrue(opaque < drawables.indexOfFirst { it is DrawableSkyAtmosphere })
        assertEquals(1, drawables.filterIsInstance<DrawableOitPass>().single().children.count)
    }
}
