package earth.worldwind.tutorials

import earth.worldwind.WorldWind
import earth.worldwind.geom.AltitudeMode
import earth.worldwind.geom.Angle.Companion.degrees
import earth.worldwind.geom.LookAt
import earth.worldwind.geom.Position
import earth.worldwind.layer.atmosphere.AtmosphereLayer
import earth.worldwind.layer.clouds.CloudLayer
import kotlin.time.Instant

/**
 * A layer of volumetric clouds over the globe, lit by the precomputed atmosphere: seen from above the peaks, from
 * under the clouds, from above them at sunset and from space. The clouds appear once the atmosphere's tables are computed, about a
 * second after the tutorial starts.
 */
class VolumetricCloudsTutorial(engine: WorldWind) : AbstractTutorial(engine) {
    override val actions = ArrayList(views.keys)
    private val clouds = CloudLayer().apply {
        coverage = 0.55f
        windSpeed = 30.0
        windHeading = 110.0.degrees
    }
    private val atmospheres get() = engine.layers.filterIsInstance<AtmosphereLayer>()

    override fun start() {
        super.start()
        // The sun of a time of day lights the clouds and the sky alike.
        engine.lightDirectionProvider = null
        atmospheres.forEach { it.isPrecomputedScattering = true }
        // After the atmosphere, so the clouds are drawn over the sky.
        engine.layers.addLayer(clouds)
        runAction(DAY)
    }

    override fun stop() {
        super.stop()
        engine.time = null
        engine.layers.removeLayer(clouds)
        atmospheres.forEach { it.isPrecomputedScattering = false }
    }

    override fun runAction(actionName: String) {
        val view = views[actionName] ?: return
        engine.time = Instant.parse(view.time)
        engine.cameraFromLookAt(view.lookAt)
    }

    private class View(val time: String, val lookAt: LookAt)

    companion object {
        private const val DAY = "Above the peaks"
        private val montBlanc get() = Position.fromDegrees(45.83, 6.86, 4800.0)
        private val views = linkedMapOf(
            DAY to View(
                "2026-06-21T09:00:00Z", LookAt(
                    position = montBlanc, altitudeMode = AltitudeMode.ABSOLUTE,
                    range = 26e3, heading = 60.0.degrees, tilt = 72.0.degrees, roll = 0.0.degrees
                )
            ),
            "Under the clouds" to View(
                "2026-06-21T10:00:00Z", LookAt(
                    position = Position.fromDegrees(49.2, 32.0, 400.0), altitudeMode = AltitudeMode.ABSOLUTE,
                    range = 3e3, heading = 200.0.degrees, tilt = 90.0.degrees, roll = 0.0.degrees
                )
            ),
            "Above at sunset" to View(
                "2026-06-21T19:00:00Z", LookAt(
                    position = Position.fromDegrees(45.83, 6.86, 9000.0), altitudeMode = AltitudeMode.ABSOLUTE,
                    range = 40e3, heading = 300.0.degrees, tilt = 86.0.degrees, roll = 0.0.degrees
                )
            ),
            "From space" to View(
                "2026-06-21T07:00:00Z", LookAt(
                    position = Position.fromDegrees(35.0, -15.0, 0.0), altitudeMode = AltitudeMode.ABSOLUTE,
                    range = 1.2e7, heading = 0.0.degrees, tilt = 0.0.degrees, roll = 0.0.degrees
                )
            ),
        )
    }
}
