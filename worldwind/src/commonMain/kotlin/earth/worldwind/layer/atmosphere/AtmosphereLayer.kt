package earth.worldwind.layer.atmosphere

import earth.worldwind.assets.MR as AssetsMR
import earth.worldwind.assets.black_marble_2016
import earth.worldwind.geom.Ellipsoid
import earth.worldwind.geom.Sector
import earth.worldwind.geom.Vec3
import earth.worldwind.layer.AbstractLayer
import earth.worldwind.layer.atmosphere.scattering.AtmosphereSpace
import earth.worldwind.layer.atmosphere.scattering.DrawableScatteringGround
import earth.worldwind.layer.atmosphere.scattering.DrawableScatteringPrecompute
import earth.worldwind.layer.atmosphere.scattering.DrawableScatteringSky
import earth.worldwind.layer.atmosphere.scattering.ScatteringHazeProgram
import earth.worldwind.layer.atmosphere.scattering.ScatteringLightProgram
import earth.worldwind.layer.atmosphere.scattering.ScatteringSkyProgram
import earth.worldwind.layer.atmosphere.scattering.ScatteringTables
import earth.worldwind.render.RenderContext
import earth.worldwind.render.buffer.BufferObject
import earth.worldwind.render.image.ImageConfig
import earth.worldwind.render.image.ImageOptions
import earth.worldwind.render.image.ImageSource.Companion.fromResource
import earth.worldwind.util.NumericArray
import earth.worldwind.util.kgl.GL_ARRAY_BUFFER
import earth.worldwind.util.kgl.GL_ELEMENT_ARRAY_BUFFER

open class AtmosphereLayer: AbstractLayer("Atmosphere") {
    override var isPickEnabled = false
    var nightImageSource = fromResource(AssetsMR.images.black_marble_2016)
    var nightImageOptions = ImageOptions(ImageConfig.RGB_565)
    /**
     * Eye altitude (metres) below which the ground-atmosphere scattering is fully faded out, and
     * above [groundFadeFarAltitude] fully applied, with a smoothstep in between. Near the surface
     * the atmospheric path is negligible and the single-scatter model would over-redden the
     * terrain ("Mars" tint); from space the full effect is preserved. Set both equal-or-inverted
     * to disable the fade (always-full, legacy behaviour); set [groundFadeFarAltitude] to 0 to
     * force the ground atmosphere off entirely.
     */
    var groundFadeNearAltitude: Double = 15_000.0
    var groundFadeFarAltitude: Double = 400_000.0
    /**
     * Draws the sky and the ground's haze from precomputed scattering tables (Bruneton's model: Rayleigh, Mie and
     * ozone, with multiple scattering) in place of the analytic atmosphere. The tables take about a second of
     * frames to compute, a share each frame; until they are ready, and on devices without 3D textures or rendering
     * to half-float textures, the analytic atmosphere is drawn. The ground fade altitudes do not apply.
     */
    var isPrecomputedScattering = false
    /** Exposure of the precomputed atmosphere: its radiance is tone mapped as `1 - exp(-radiance * exposure)`. */
    var scatteringExposure = 10f
    protected val activeLightDirection = Vec3()
    private val fullSphereSector = Sector().setFullSphere()
    private var atmosphereSpace: AtmosphereSpace? = null
    private var spaceEllipsoid: Ellipsoid? = null

    companion object {
        private val VERTEX_POINTS_KEY = AtmosphereLayer::class.simpleName + ".points"
        private val TRI_STRIP_ELEMENTS_KEY = AtmosphereLayer::class.simpleName + ".triStripElements"
    }

    override fun doRender(rc: RenderContext) {
        if (rc.globe.is2D) return // Atmosphere layer is not applicable for 2D globe

        // The world light is resolved by WorldWind before any layer renders; snapshot it for this frame's drawables.
        activeLightDirection.copy(rc.lightDirection)

        val tables = if (isPrecomputedScattering) readyScatteringTables(rc) else null
        if (tables != null) {
            renderScatteringSky(rc, tables)
            renderScatteringGround(rc, tables)
            return
        }

        // Render the sky portion of the atmosphere.
        renderSky(rc)

        // Render the ground portion of the atmosphere.
        renderGround(rc)
    }

    /** The scattering tables once computed; while they are not, queues the next share of their computation. */
    private fun readyScatteringTables(rc: RenderContext): ScatteringTables? {
        val cache = rc.renderResourceCache
        val tables = cache[ScatteringTables.KEY] as? ScatteringTables
            ?: ScatteringTables().also { cache.put(ScatteringTables.KEY, it, ScatteringTables.BYTE_COUNT) }
        if (tables.state == ScatteringTables.State.PENDING && !rc.isPickMode) {
            val drawable = DrawableScatteringPrecompute.obtain(rc.getDrawablePool(DrawableScatteringPrecompute.KEY))
            drawable.tables = tables
            rc.offerSurfaceDrawable(drawable, Double.NEGATIVE_INFINITY)
            rc.requestRedraw() // the computation goes on only while frames are drawn
        }
        return tables.takeIf { it.state == ScatteringTables.State.READY }
    }

    private fun renderScatteringSky(rc: RenderContext, tables: ScatteringTables) {
        val drawable = DrawableScatteringSky.obtain(rc.getDrawablePool(DrawableScatteringSky.KEY))
        val size = 128
        drawable.program = rc.getShaderProgram { ScatteringSkyProgram(tables.parameters) }
        drawable.tables = tables
        drawable.vertexPoints = rc.getBufferObject(VERTEX_POINTS_KEY) { BufferObject(GL_ARRAY_BUFFER, 0) }
        rc.offerGLBufferUpload(VERTEX_POINTS_KEY, 1) { NumericArray.Floats(assembleVertexPoints(rc, size, size, rc.atmosphereAltitude.toFloat())) }
        drawable.triStripElements = rc.getBufferObject(TRI_STRIP_ELEMENTS_KEY) { BufferObject(GL_ELEMENT_ARRAY_BUFFER, 0) }
        rc.offerGLBufferUpload(TRI_STRIP_ELEMENTS_KEY, 1) { NumericArray.Shorts(assembleTriStripElements(size, size)) }
        drawable.view.space = atmosphereSpace(rc, tables)
        drawable.view.lightDirection.copy(activeLightDirection)
        drawable.view.exposure = scatteringExposure
        rc.offerSurfaceDrawable(drawable, Double.POSITIVE_INFINITY)
    }

    private fun renderScatteringGround(rc: RenderContext, tables: ScatteringTables) {
        if (rc.terrain.sector.isEmpty) return  // no terrain surface to render on
        val drawable = DrawableScatteringGround.obtain(rc.getDrawablePool(DrawableScatteringGround.KEY))
        drawable.lightProgram = rc.getShaderProgram { ScatteringLightProgram(tables.parameters) }
        drawable.hazeProgram = rc.getShaderProgram { ScatteringHazeProgram(tables.parameters) }
        drawable.tables = tables
        drawable.view.space = atmosphereSpace(rc, tables)
        drawable.view.lightDirection.copy(activeLightDirection)
        drawable.view.exposure = scatteringExposure
        // No time-of-day sun means no terminator to carry and no night side to light.
        drawable.lightStrength = if (rc.time != null) 1f else 0f
        drawable.nightTexture = rc.time?.run { rc.getTexture(nightImageSource, nightImageOptions) }
        rc.offerSurfaceDrawable(drawable, Double.POSITIVE_INFINITY)
    }

    private fun atmosphereSpace(rc: RenderContext, tables: ScatteringTables) = rc.globe.ellipsoid.let {
        val space = atmosphereSpace
        if (space != null && spaceEllipsoid == it) space
        else AtmosphereSpace(tables.parameters, it.semiMajorAxis, it.semiMinorAxis).also { new ->
            atmosphereSpace = new
            spaceEllipsoid = it
        }
    }

    protected open fun renderSky(rc: RenderContext) {
        val pool = rc.getDrawablePool(DrawableSkyAtmosphere.KEY)
        val drawable = DrawableSkyAtmosphere.obtain(pool)
        val size = 128
        drawable.program = rc.getShaderProgram { SkyProgram() }
        drawable.vertexPoints = rc.getBufferObject(VERTEX_POINTS_KEY) { BufferObject(GL_ARRAY_BUFFER, 0) }
        rc.offerGLBufferUpload(VERTEX_POINTS_KEY, 1) { NumericArray.Floats(assembleVertexPoints(rc, size, size, rc.atmosphereAltitude.toFloat())) }
        drawable.triStripElements = rc.getBufferObject(TRI_STRIP_ELEMENTS_KEY) { BufferObject(GL_ELEMENT_ARRAY_BUFFER, 0) }
        rc.offerGLBufferUpload(TRI_STRIP_ELEMENTS_KEY, 1) { NumericArray.Shorts(assembleTriStripElements(size, size)) }
        drawable.lightDirection.copy(activeLightDirection)
        drawable.globeRadius = rc.globe.equatorialRadius
        drawable.atmosphereAltitude = rc.atmosphereAltitude
        rc.offerSurfaceDrawable(drawable, Double.POSITIVE_INFINITY)
    }

    protected open fun renderGround(rc: RenderContext) {
        if (rc.terrain.sector.isEmpty) return  // no terrain surface to render on
        val pool = rc.getDrawablePool(DrawableGroundAtmosphere.KEY)
        val drawable = DrawableGroundAtmosphere.obtain(pool)
        drawable.program = rc.getShaderProgram { GroundProgram() }
        drawable.lightDirection.copy(activeLightDirection)
        drawable.globeRadius = rc.globe.equatorialRadius
        drawable.atmosphereAltitude = rc.atmosphereAltitude
        drawable.fadeNearAltitude = groundFadeNearAltitude
        drawable.fadeFarAltitude = groundFadeFarAltitude
        // No time-of-day sun means no terminator to carry: drop the residual daylight dimming.
        drawable.dayNightStrength = if (rc.time != null) 1f else 0f

        // Use this layer's night image when the light location is different from the eye location.
        drawable.nightTexture = rc.time?.run { rc.getTexture(nightImageSource, nightImageOptions) }
        rc.offerSurfaceDrawable(drawable, Double.POSITIVE_INFINITY)
    }

    protected open fun assembleVertexPoints(rc: RenderContext, numLat: Int, numLon: Int, altitude: Float): FloatArray {
        val count = numLat * numLon
        val altitudes = FloatArray(count)
        altitudes.fill(altitude)
        val points = FloatArray(count * 3)
        // Ignore vertical exaggeration for atmosphere
        rc.globe.projection.geographicToCartesianGrid(rc.globe.ellipsoid, fullSphereSector, numLat, numLon, altitudes, 1.0, null, 0.0, points, 0, 0)
        return points
    }

    // TODO move this into a basic tessellator implementation in WorldWind
    // TODO tessellator and atmosphere needs the TriStripIndices - could we add these to BasicGlobe (needs to be on a static context)
    // TODO may need to switch the tessellation method anyway - geographic grid may produce artifacts at the poles
    protected open fun assembleTriStripElements(numLat: Int, numLon: Int): ShortArray {
        // Allocate a buffer to hold the indices.
        val count = ((numLat - 1) * numLon + (numLat - 2)) * 2
        val elements = ShortArray(count)
        var pos = 0
        var vertex = 0
        for (latIndex in 0 until numLat - 1) {
            // Create a triangle strip joining each adjacent column of vertices, starting in the bottom left corner and
            // proceeding to the right. The first vertex starts with the left row of vertices and moves right to create
            // a counterclockwise winding order.
            for (lonIndex in 0 until numLon) {
                vertex = lonIndex + latIndex * numLon
                elements[pos++] = (vertex + numLon).toShort()
                elements[pos++] = vertex.toShort()
            }

            // Insert indices to create 2 degenerate triangles:
            // - one for the end of the current row, and
            // - one for the beginning of the next row
            if (latIndex < numLat - 2) {
                elements[pos++] = vertex.toShort()
                elements[pos++] = ((latIndex + 2) * numLon).toShort()
            }
        }
        return elements
    }
}