package earth.worldwind.layer.clouds

import earth.worldwind.WorldWind
import earth.worldwind.geom.Angle.Companion.degrees
import earth.worldwind.geom.Ellipsoid
import earth.worldwind.geom.Vec3
import earth.worldwind.layer.AbstractLayer
import earth.worldwind.layer.atmosphere.scattering.AtmosphereSpace
import earth.worldwind.layer.atmosphere.scattering.ScatteringTables
import earth.worldwind.render.RenderContext
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/**
 * A layer of volumetric clouds around the globe: cumulus shaped by noise, drawn by marching every view ray through
 * a shell between [bottomAltitude] and [topAltitude]. The sun and sky light on them and the haze in front of them
 * come from the atmosphere's precomputed scattering tables, so they look right from the ground, from the air and
 * from space, and follow the light of [earth.worldwind.WorldWind.time].
 *
 * Add it after the atmosphere layer. With that layer's `isPrecomputedScattering` the sky matches the clouds exactly;
 * with the analytic atmosphere far clouds fade into its sky instead, and their shadows have no haze. The
 * clouds need 3D textures and rendering to half-float textures, as the tables do; without them, on a 2D globe and
 * until the tables are computed, nothing is drawn. Terrain, 3D Tiles, opaque polygons and opaque OSM buildings
 * hide the clouds behind them and are hidden by those in front; other shapes are drawn over all clouds.
 *
 * Only the globe's own terrain ends a cloud: one behind the mesh of a 3D Tiles layer can show in front of it. Layers
 * of different [quality] in one window make each other's render targets anew in every frame: give them the same.
 *
 * The cost is in the fragment shader, one march for every few pixels: lower [quality] on slower devices.
 */
open class CloudLayer : AbstractLayer("Clouds") {
    /**
     * How finely the clouds are drawn, and with it the cost of a frame: a higher quality marches more rays, each
     * in more and shorter steps.
     */
    enum class Quality(
        /** The most steps of a ray's march through the shell, up to half more from inside it. */
        internal val steps: Int,
        /** The length of the shortest step between clouds, kilometers. */
        internal val shortestStep: Float,
        /** The distance from the eye the steps grow from, kilometers: the more, the more even they are. */
        internal val growthDistance: Float,
        /** The size of what shares one ray on the screen, density-independent pixels. */
        internal val raySize: Float
    ) {
        LOW(36, 0.25f, 3.5f, 2f), MEDIUM(56, 0.15f, 3f, 1.5f), HIGH(96, 0.08f, 2.3f, 1f)
    }

    override var isPickEnabled = false
    /** Altitude of the clouds' flat bases, meters. */
    var bottomAltitude = 1500.0
    /**
     * Altitude of the top of the shell the clouds form in, meters. Nothing is drawn unless it is above [bottomAltitude].
     * The tallest clouds end two thirds of the way up the shell: at about 4100 m with the defaults.
     */
    var topAltitude = 5500.0
    /** The share of the sky under clouds, 0 (clear, nothing is drawn) to 1 (overcast). */
    var coverage = 0.5f
    /** How opaque a cloud is: the extinction of its densest part, per kilometer; not negative. */
    var density = 12f
    /** The trade of detail for speed: see [Quality]. */
    var quality = Quality.MEDIUM
    /**
     * Whether the clouds throw shadows on the terrain. Shapes and 3D Tiles get none, and the shade of a mountain that a
     * [earth.worldwind.layer.shadow.ShadowLayer] draws grows darker under a cloud. Turn it off on slower devices.
     */
    var isCastingShadows = true
    /** Exposure of the clouds' light, the atmosphere layer's `scatteringExposure`. */
    var exposure = 4f
    /** The least brightness of the clouds, 0..1: a third of the atmosphere layer's, as imagery is much darker than white. */
    var nightBrightness = 0f
    /**
     * Speed of the wind that carries the clouds and their shadows over the globe, meters per second of real time, not of
     * [earth.worldwind.WorldWind.time]. With any wind the globe is drawn again and again, as often as the motion shows:
     * all the time with the camera near the clouds, hardly ever from space.
     */
    var windSpeed = 0.0
    /**
     * The heading the clouds drift to where the camera is, clockwise from north: 90 degrees for a wind from the west.
     * They drift as one around the whole globe, so far from the camera their heading differs.
     */
    var windHeading = 90.0.degrees
    /** The clock of the wind. */
    internal var clock: TimeSource = TimeSource.Monotonic
    /** By the hash of a window's render context, the window drawn last at the end: a context would keep its resources. */
    private val winds = LinkedHashMap<Int, WindowWind>()
    private var atmosphereSpace: AtmosphereSpace? = null
    private var spaceEllipsoid: Ellipsoid? = null

    override fun doRender(rc: RenderContext) {
        // The globe raises the terrain, the shapes and the camera by its exaggeration.
        val bottom = bottomAltitude * rc.globe.verticalExaggeration
        val top = topAltitude * rc.globe.verticalExaggeration
        if (rc.globe.is2D || rc.isPickMode || !(top > bottom) || !(coverage > 0f) || !(density > 0f)) return
        val tables = ScatteringTables.ready(rc) ?: return
        val cache = rc.renderResourceCache
        val noise = cache[CloudNoise.KEY] as? CloudNoise ?: CloudNoise().also { cache.put(CloudNoise.KEY, it, CloudNoise.BYTE_COUNT) }
        if (noise.isFailed) return
        if (!noise.isReady) rc.requestRedraw() // the texture is drawn only while frames are

        val wind = if (windSpeed.isFinite()) windSpeed else 0.0
        val window = windowWind(rc)
        window.drift.blow(clock, wind, windHeading, rc.camera.position, rc.globe.equatorialRadius + bottom)
        if (wind != 0.0) redrawInWind(rc, window, abs(wind))

        val drawable = DrawableClouds.obtain(rc.getDrawablePool(DrawableClouds.KEY))
        drawable.program = rc.getShaderProgram { CloudProgram(tables.parameters) }
        drawable.terrainProgram = rc.getShaderProgram { CloudTerrainProgram() }
        drawable.compositeProgram = rc.getShaderProgram { CloudCompositeProgram() }
        if (isCastingShadows) {
            drawable.shadowProgram = rc.getShaderProgram { CloudShadowProgram(tables.parameters) }
            drawable.shadowCompositeProgram = rc.getShaderProgram { CloudShadowCompositeProgram() }
        }
        drawable.tables = tables
        drawable.noise = noise
        drawable.view.space = atmosphereSpace(rc, tables)
        drawable.view.lightDirection.copy(rc.lightDirection)
        if (rc.time == null) raiseLight(rc, drawable.view.lightDirection)
        drawable.view.exposure = if (rc.isAnalyticAtmosphere) exposure * analyticLight(rc) else exposure
        drawable.nightBrightness = nightBrightness.coerceIn(0f, 1f)
        drawable.isHazy = !rc.isAnalyticAtmosphere
        drawable.drift.copy(window.drift.matrix)
        drawable.bottom = (bottom / 1000).toFloat()
        drawable.top = (top / 1000).toFloat()
        drawable.coverage = coverage.coerceIn(0f, 1f)
        drawable.extinction = density.coerceAtLeast(0f)
        drawable.quality = quality
        drawable.downscale = (quality.raySize * rc.densityFactor).roundToInt().coerceAtLeast(1)
        // The shadows after the terrain and the sky, before the shapes; the march and the composite after the shapes and the
        // transparency pass, so the clouds cover what lies behind them except what keeps them off by stencil, such as
        // placemarks and labels.
        rc.offerSurfaceDrawable(drawable, Double.POSITIVE_INFINITY)
        val composite = DrawableCloudsComposite.obtain(rc.getDrawablePool(DrawableCloudsComposite.KEY))
        composite.clouds = drawable
        rc.offerDrawableAfterTranslucency(composite)
    }

    /**
     * Without a time of day the ground is in full light everywhere, so no cloud in sight may be on a night side:
     * raises [light] at the camera until it is well above the horizon of all that the camera sees.
     */
    private fun raiseLight(rc: RenderContext, light: Vec3) {
        val camera = rc.camera.position
        val up = rc.globe.geographicToCartesianNormal(camera.latitude, camera.longitude, Vec3())
        val radius = rc.globe.equatorialRadius
        val visibleAngle = acos(radius / (radius + camera.altitude.coerceAtLeast(0.0)))
        val lowest = (visibleAngle + LOWEST_LIGHT).coerceAtMost(PI / 2)
        val height = light.dot(up)
        if (height >= sin(lowest)) return
        light.set(light.x - up.x * height, light.y - up.y * height, light.z - up.z * height)
        // A light straight below has no side to raise it on.
        if (light.magnitude < 1e-6) light.copy(up)
        else light.normalize().multiply(cos(lowest)).add(up.multiply(sin(lowest)))
    }

    /** The analytic atmosphere brightens the ground with the altitude of the camera: clouds would be grey stains on it. */
    private fun analyticLight(rc: RenderContext): Float {
        val share = ((cameraAltitude(rc) - BRIGHT_FROM) / (BRIGHT_TO - BRIGHT_FROM)).coerceIn(0.0, 1.0)
        return (1 + (SPACE_LIGHT - 1) * share * share * (3 - 2 * share)).toFloat()
    }

    /** The wind in the window of [rc]. A new window starts with the clouds of the one drawn last. */
    private fun windowWind(rc: RenderContext): WindowWind {
        val key = rc.hashCode()
        val wind = winds.remove(key) ?: WindowWind().also { new -> winds.values.lastOrNull()?.let { new.drift.copy(it.drift) } }
        winds[key] = wind
        if (winds.size > MAX_WINDOWS) winds.remove(winds.keys.first())
        return wind
    }

    /**
     * Asks for the next frame when the clouds nearest to the camera have moved by half a pixel. Their shadows may be
     * nearer, but have no edge sharp enough to show a step that small.
     */
    private fun redrawInWind(rc: RenderContext, window: WindowWind, speed: Double) {
        val altitude = cameraAltitude(rc)
        val distance = maxOf(bottomAltitude - altitude, altitude - topAltitude, 0.0) * rc.globe.verticalExaggeration
        val wait = (rc.pixelSizeAtDistance(distance) * 0.5 / speed).seconds
        if (wait < SHORTEST_WAIT) return rc.requestRedraw()
        // Before the camera moved, the window may have asked for an earlier frame.
        val pending = window.redrawTime
        if (window.redraw?.isActive == true && pending != null && -pending.elapsedNow() <= wait) return
        window.redraw?.cancel()
        window.redrawTime = clock.markNow() + wait
        window.redraw = rc.renderResourceCache.mainScope.launch {
            delay(wait)
            WorldWind.requestRedraw()
        }
    }

    private fun cameraAltitude(rc: RenderContext) =
        rc.globe.getAbsolutePosition(rc.camera.position, rc.camera.altitudeMode).altitude

    private fun atmosphereSpace(rc: RenderContext, tables: ScatteringTables) = rc.globe.ellipsoid.let {
        val space = atmosphereSpace
        if (space != null && spaceEllipsoid == it) space
        else AtmosphereSpace(tables.parameters, it.semiMajorAxis, it.semiMinorAxis).also { new ->
            atmosphereSpace = new
            spaceEllipsoid = it
        }
    }

    /** What the wind does in one window: its heading is that at the window's camera, and its frames are its own. */
    private class WindowWind {
        val drift = CloudDrift()
        var redraw: Job? = null
        var redrawTime: TimeMark? = null
    }

    companion object {
        /** Windows whose clouds are remembered: there is no telling when one is closed. */
        private const val MAX_WINDOWS = 16
        /** The least height of the light above that horizon, radians: 20 degrees. */
        private const val LOWEST_LIGHT = PI / 9
        /** Where the ground's light grows from and to, meters: the atmosphere layer's own fade altitudes by default. */
        private const val BRIGHT_FROM = 15e3
        private const val BRIGHT_TO = 400e3
        /** How much more light clouds have from above that. */
        private const val SPACE_LIGHT = 1.6
        /** Frames closer than this are drawn one after another: timed, they would come unevenly. */
        private val SHORTEST_WAIT = 30.milliseconds
    }
}
