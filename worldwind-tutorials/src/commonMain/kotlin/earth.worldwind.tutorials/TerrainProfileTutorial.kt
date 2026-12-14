package earth.worldwind.tutorials

import earth.worldwind.WorldWind
import earth.worldwind.geom.AltitudeMode
import earth.worldwind.geom.Angle.Companion.degrees
import earth.worldwind.geom.LookAt
import earth.worldwind.geom.Position
import earth.worldwind.layer.profile.TerrainProfileLayer

/**
 * A terrain profile across the view over Mount Rainier: the graph in the top left corner shows the terrain along the
 * line drawn on the ground, and follows the view as it moves. Hover or tap the graph to pick a point of the profile.
 */
class TerrainProfileTutorial(engine: WorldWind) : AbstractTutorial(engine) {
    private val layer = TerrainProfileLayer().apply {
        corner = TerrainProfileLayer.Corner.TOP_LEFT
        graphWidthDp = 300.0
        graphHeightDp = 120.0
    }

    override fun start() {
        super.start()
        engine.layers.addLayer(layer)
        engine.cameraFromLookAt(
            LookAt(
                position = Position.fromDegrees(46.852, -121.760, 4392.0), altitudeMode = AltitudeMode.ABSOLUTE,
                range = 25e3, heading = 30.0.degrees, tilt = 55.0.degrees, roll = 0.0.degrees
            )
        )
    }

    override fun stop() {
        super.stop()
        engine.layers.removeLayer(layer)
    }
}
