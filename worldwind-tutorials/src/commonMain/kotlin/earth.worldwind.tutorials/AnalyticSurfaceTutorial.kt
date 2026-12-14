package earth.worldwind.tutorials

import earth.worldwind.WorldWind
import earth.worldwind.geom.AltitudeMode
import earth.worldwind.geom.Angle.Companion.degrees
import earth.worldwind.geom.LookAt
import earth.worldwind.geom.Offset
import earth.worldwind.geom.OffsetMode
import earth.worldwind.geom.Position
import earth.worldwind.geom.Sector
import earth.worldwind.layer.RenderableLayer
import earth.worldwind.render.AbstractRenderable
import earth.worldwind.render.RenderContext
import earth.worldwind.shape.analytic.AnalyticSurface
import earth.worldwind.shape.analytic.AnalyticSurfaceLegend
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.roundToInt
import kotlin.random.Random
import kotlin.time.TimeSource

/**
 * Two grids of random values that morph into each other every two seconds: one raised 400 km
 * above the ground with its values as heights and a shadow on the terrain, one draped on the
 * terrain. Both are coloured from blue at the lowest value to red at the highest, with the
 * lowest tenth fading out, and a legend shows the raised surface's altitudes.
 */
class AnalyticSurfaceTutorial(engine: WorldWind) : AbstractTutorial(engine) {
    private val layer = RenderableLayer("Analytic Surfaces")
    private val raised = AnalyticSurface(Sector.fromDegrees(25.0, -90.0, 10.0, 10.0), ALTITUDE, SIZE, SIZE).apply {
        attributes.shadowOpacity = 0.5f
    }
    private val draped = AnalyticSurface(Sector.fromDegrees(25.0, -110.0, 10.0, 10.0), 0.0, SIZE, SIZE).apply {
        altitudeMode = AltitudeMode.CLAMP_TO_GROUND
    }
    private val legend = AnalyticSurfaceLegend(
        MIN_VALUE, MAX_VALUE, BLUE, RED,
        labels = AnalyticSurfaceLegend.createDefaultLabels(MIN_VALUE, MAX_VALUE) {
            "${((ALTITUDE + it) / 1000).roundToInt()} km"
        },
        title = AnalyticSurfaceLegend.createDefaultTitle("Random Altitudes"),
    ).apply {
        // Above the navigation controls in the bottom left corner.
        screenOffset = Offset(OffsetMode.PIXELS, 20.0, OffsetMode.PIXELS, 180.0)
    }
    private val first = randomGrid(Random(1), MIN_VALUE, MAX_VALUE)
    private val second = randomGrid(Random(2), MIN_VALUE * 2, MAX_VALUE / 2)
    private var start: TimeSource.Monotonic.ValueTimeMark? = null

    /** Mixes the two grids by the time since the first frame and asks for the next frame. */
    private val animator = object : AbstractRenderable("Analytic Surface Animator") {
        override fun doRender(rc: RenderContext) {
            if (rc.isPickMode) return
            val mark = start ?: TimeSource.Monotonic.markNow().also { start = it }
            val t = mark.elapsedNow().inWholeMilliseconds / MIX_MILLIS
            val cycle = floor(t)
            val amount = if (cycle.toInt() % 2 == 0) 1.0 - (t - cycle) else t - cycle
            val mixed = DoubleArray(first.size) { amount * first[it] + (1 - amount) * second[it] }
            val values = AnalyticSurface.createColorGradientValues(mixed, MIN_VALUE, MAX_VALUE, BLUE, RED)
            raised.values = values
            draped.values = values
            rc.requestRedraw()
        }
    }

    init {
        layer.addRenderable(animator)
        layer.addRenderable(raised)
        layer.addRenderable(draped)
        layer.addRenderable(legend)
    }

    override fun start() {
        super.start()
        start = null
        engine.layers.addLayer(layer)
        engine.cameraFromLookAt(
            LookAt(
                position = Position.fromDegrees(30.0, -95.0, 0.0), altitudeMode = AltitudeMode.ABSOLUTE,
                range = 4e6, heading = 0.0.degrees, tilt = 50.0.degrees, roll = 0.0.degrees
            )
        )
    }

    override fun stop() {
        super.stop()
        engine.layers.removeLayer(layer)
    }

    companion object {
        private const val SIZE = 40
        private const val ALTITUDE = 400e3
        private const val MIN_VALUE = -200e3
        private const val MAX_VALUE = 200e3
        private const val BLUE = 240.0
        private const val RED = 0.0
        private const val MIX_MILLIS = 2000.0

        /** A smooth random field: a sum of Gaussian hills and pits, stretched to [min]..[max]. */
        private fun randomGrid(random: Random, min: Double, max: Double): DoubleArray {
            val hills = List(12) {
                doubleArrayOf(
                    random.nextDouble(SIZE.toDouble()), random.nextDouble(SIZE.toDouble()),
                    random.nextDouble(3.0, 10.0), random.nextDouble(-1.0, 1.0)
                )
            }
            val field = DoubleArray(SIZE * SIZE) { i ->
                val x = (i % SIZE).toDouble()
                val y = (i / SIZE).toDouble()
                hills.sumOf { (cx, cy, radius, height) ->
                    height * exp(-((x - cx) * (x - cx) + (y - cy) * (y - cy)) / (2 * radius * radius))
                }
            }
            val low = field.min()
            val high = field.max()
            return DoubleArray(field.size) { min + (field[it] - low) / (high - low) * (max - min) }
        }
    }
}
