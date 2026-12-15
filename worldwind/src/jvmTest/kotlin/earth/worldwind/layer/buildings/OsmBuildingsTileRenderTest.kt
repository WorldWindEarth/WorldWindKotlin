package earth.worldwind.layer.buildings

import earth.worldwind.WorldWind
import earth.worldwind.draw.Drawable
import earth.worldwind.draw.DrawableShape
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
import io.mockk.mockk
import kotlin.test.*

class OsmBuildingsTileRenderTest {
    private val attributes = ShapeAttributes().apply { interiorColor = Color(1f, 0f, 0f, 1f) }
    private val layer = RenderableLayer("Buildings").apply {
        val corners = listOf(0.0 to 0.0, 0.0 to 0.01, 0.01 to 0.01, 0.01 to 0.0)
        val building = OsmBuilding("1", corners.map { (lat, lon) -> Position.fromDegrees(lat, lon, 0.0) }, height = 100.0)
        addRenderable(OsmBuildingsTile(listOf(building), attributes))
    }
    private val engine = WorldWind(mockk<Kgl>(relaxed = true), RenderResourceCache()).apply {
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
}
