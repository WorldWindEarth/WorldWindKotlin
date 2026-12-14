package earth.worldwind.tutorials

import earth.worldwind.WorldWind
import earth.worldwind.geom.AltitudeMode
import earth.worldwind.geom.Angle.Companion.degrees
import earth.worldwind.geom.LookAt
import earth.worldwind.geom.Position
import earth.worldwind.layer.atmosphere.AtmosphereLayer
import kotlin.time.Instant

/**
 * The atmosphere drawn from precomputed scattering tables: Rayleigh, Mie and ozone scattering with multiple
 * scattering, in the sky and in the haze over the terrain. The actions show a morning and a sunset over the Alps and
 * the day and night sides from space. The tables take about a second to compute after the tutorial starts; the
 * analytic atmosphere is drawn until then.
 */
class PrecomputedAtmosphereTutorial(engine: WorldWind) : AbstractTutorial(engine) {
    override val actions = ArrayList(views.keys)
    private val layers get() = engine.layers.filterIsInstance<AtmosphereLayer>()

    override fun start() {
        super.start()
        // The sun of a time of day: the atmosphere then carries the day and night sides.
        engine.lightDirectionProvider = null
        layers.forEach { it.isPrecomputedScattering = true }
        runAction(MORNING)
    }

    override fun stop() {
        super.stop()
        engine.time = null
        layers.forEach { it.isPrecomputedScattering = false }
    }

    override fun runAction(actionName: String) {
        val view = views[actionName] ?: return
        engine.time = Instant.parse(view.time)
        engine.cameraFromLookAt(view.lookAt)
    }

    private class View(val time: String, val lookAt: LookAt)

    companion object {
        private const val MORNING = "Morning"
        private val montBlanc get() = Position.fromDegrees(45.83, 6.86, 4800.0)
        private val views = linkedMapOf(
            MORNING to View(
                "2026-06-21T07:00:00Z", LookAt(
                    position = montBlanc, altitudeMode = AltitudeMode.ABSOLUTE,
                    range = 30e3, heading = 60.0.degrees, tilt = 82.0.degrees, roll = 0.0.degrees
                )
            ),
            "Sunset" to View(
                "2026-06-21T19:15:00Z", LookAt(
                    position = montBlanc, altitudeMode = AltitudeMode.ABSOLUTE,
                    range = 20e3, heading = 300.0.degrees, tilt = 86.0.degrees, roll = 0.0.degrees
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
