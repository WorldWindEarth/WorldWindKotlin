package earth.worldwind.layer.clouds

import earth.worldwind.geom.Ellipsoid
import earth.worldwind.geom.Vec3
import earth.worldwind.layer.AbstractLayer
import earth.worldwind.layer.atmosphere.scattering.AtmosphereSpace
import earth.worldwind.layer.atmosphere.scattering.ScatteringTables
import earth.worldwind.render.RenderContext
import kotlin.math.PI
import kotlin.math.acos
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * A layer of volumetric clouds around the globe: cumulus shaped by noise, drawn by marching every view ray through
 * a shell between [bottomAltitude] and [topAltitude]. The sun and sky light on them and the haze in front of them
 * come from the atmosphere's precomputed scattering tables, so they look right from the ground, from the air and
 * from space, and follow the light of [earth.worldwind.WorldWind.time].
 *
 * Add it after the atmosphere layer, and turn on that layer's `isPrecomputedScattering` so the sky matches. The
 * clouds need 3D textures and rendering to half-float textures, as the tables do; without them, on a 2D globe and
 * until the tables are computed, nothing is drawn. Terrain hides the clouds behind it; shapes are drawn over the
 * clouds, also those behind them.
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
        drawable.view.exposure = exposure
        drawable.bottom = (bottom / 1000).toFloat()
        drawable.top = (top / 1000).toFloat()
        drawable.coverage = coverage.coerceIn(0f, 1f)
        drawable.extinction = density.coerceAtLeast(0f)
        drawable.quality = quality
        drawable.downscale = (quality.raySize * rc.densityFactor).roundToInt().coerceAtLeast(1)
        // After the terrain and the sky, before the shapes.
        rc.offerSurfaceDrawable(drawable, Double.POSITIVE_INFINITY)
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

    private fun atmosphereSpace(rc: RenderContext, tables: ScatteringTables) = rc.globe.ellipsoid.let {
        val space = atmosphereSpace
        if (space != null && spaceEllipsoid == it) space
        else AtmosphereSpace(tables.parameters, it.semiMajorAxis, it.semiMinorAxis).also { new ->
            atmosphereSpace = new
            spaceEllipsoid = it
        }
    }

    companion object {
        /** The least height of the light above that horizon, radians: 20 degrees. */
        private const val LOWEST_LIGHT = PI / 9
    }
}
