package earth.worldwind.layer.starfield

import dev.icerock.moko.resources.FileResource
import earth.worldwind.MR
import earth.worldwind.assets.MR as AssetsMR
import earth.worldwind.assets.stars_json
import earth.worldwind.sun_texture
import earth.worldwind.WorldWind
import earth.worldwind.draw.DrawableStarField
import earth.worldwind.geom.Matrix4
import earth.worldwind.layer.AbstractLayer
import earth.worldwind.render.RenderContext
import earth.worldwind.render.buffer.BufferObject
import earth.worldwind.render.image.ImageSource
import earth.worldwind.util.Logger.ERROR
import earth.worldwind.util.Logger.logMessage
import earth.worldwind.util.NumericArray
import earth.worldwind.util.SunPosition
import earth.worldwind.util.kgl.GL_ARRAY_BUFFER
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlin.time.Clock

/**
 * Constructs a layer showing stars and the Sun around the Earth.
 * If used together with the AtmosphereLayer, the StarFieldLayer must be inserted before the AtmosphereLayer.
 *
 * If you want to use your own star data, the file provided must be .json
 * and the fields "ra", "dec" and "vmag" must be present in the metadata.
 * ra and dec must be expressed in degrees.
 *
 * This layer uses J2000.0 as the ref epoch.
 *
 * If the star data .json file is too big, consider enabling gzip compression on your web server.
 * For more info about enabling gzip compression consult the configuration for your web server.
 */
open class StarFieldLayer(starDataSource: FileResource = AssetsMR.files.stars_json): AbstractLayer("StarField") {
    override var isPickEnabled = false // The StarField Layer is not pickable.
    /**
     * Resource for the stars data
     */
    var starDataSource = starDataSource
        set(value) {
            field = value
            invalidateStarData()
        }
    /**
     * Resource for the sun texture image.
     */
    var sunImageSource = ImageSource.fromResource(MR.images.sun_texture)
    /**
     * The size of the Sun in pixels.
     * This can not exceed the maximum allowed pointSize of the GPU.
     * A warning will be given if the size is too big and the allowed max size will be used.
     */
    var sunSize = 128f
    /**
     * Indicates weather to show or hide the Sun
     */
    var isShowSun = true
    protected var startDataVersion = 0
    protected var sunDataVersion = 0
    protected val starsPositionsVboCacheKey = Any() //gpu cache key for the stars vbo.
    protected var numStars = 0
    protected var starData: StarData? = null
    protected var minMagnitude = Float.MAX_VALUE
    protected var maxMagnitude = Float.MIN_VALUE
    protected var sunBufferViewHashCode = 0
    /**
     * A flag to indicate the star data is currently being retrieved.
     */
    protected var loadStarted = false
    /**
     * Fixed scale used to size the celestial sphere. Must be large enough so that the geometry
     * is never clipped by the near plane, yet small enough to avoid floating-point precision loss.
     * The vertex shader forces every star/sun vertex to the far plane (gl_Position.z = gl_Position.w),
     * so only the near-plane constraint matters in practice. 1e8 m (100 000 km) is safe for all
     * camera altitudes supported by WorldWind.
     */
    protected val celestialSphereScale = 1e8
    protected val sunPositionsCacheKey = Any()
    protected val sunBufferView = FloatArray(4)
    private val scratchModelview = Matrix4()

    protected open fun invalidateStarData() {
        starData = null
    }

    override fun doRender(rc: RenderContext) {
        if (rc.globe.is2D) return // Star Field layer is not applicable for 2D globe

        loadStarData(rc)

        val starData = starData ?: return // Star data is not loaded yet
        // Follow the engine's scene time ([earth.worldwind.WorldWind.time]) so stars and sun
        // match the world light; fall back to the current time when no scene time is set.
        val time = rc.time ?: Clock.System.now()
        val pool = rc.getDrawablePool(DrawableStarField.KEY)
        val drawable = DrawableStarField.obtain(pool)

        // Render Star Field
        drawable.starsPositionsBuffer = rc.getBufferObject(starsPositionsVboCacheKey) {
            BufferObject(GL_ARRAY_BUFFER, 0)
        }
        rc.offerGLBufferUpload(starsPositionsVboCacheKey, startDataVersion) { NumericArray.Floats(createStarsGeometry(starData, rc)) }
        // Number of days since Greenwich noon, Terrestrial Time, on 1 January 2000 (J2000.0)
        drawable.julianDate = SunPosition.computeJulianDate(time)
        drawable.minMagnitude = minMagnitude
        drawable.maxMagnitude = maxMagnitude
        drawable.numStars = numStars
        // Build a MVP matrix that has no camera translation, so the celestial sphere is always
        // centred on the eye point regardless of where the camera is in world space.
        // This is the standard skybox technique: use only the rotation part of the modelview matrix.
        scratchModelview.copy(rc.modelview).setTranslation(0.0, 0.0, 0.0)
        drawable.matrix.setToMultiply(rc.projection, scratchModelview)
        drawable.matrix.multiplyByScale(celestialSphereScale, celestialSphereScale, celestialSphereScale)

        // Render The Sun
        drawable.isShowSun = isShowSun
        if (drawable.isShowSun) {
            drawable.sunTexture = rc.getTexture(sunImageSource, null)
            if (drawable.sunTexture != null) {
                val scaledSunSize = sunSize * rc.densityFactor
                drawable.sunSize = scaledSunSize

                val sunCelestialLocation = SunPosition.getAsCelestialLocation(time)

                //.x = declination
                //.y = right ascension
                //.z = point size
                //.w = magnitude
                sunBufferView[0] = sunCelestialLocation.declination.inDegrees.toFloat()
                sunBufferView[1] = sunCelestialLocation.rightAscension.inDegrees.toFloat()
                sunBufferView[2] = scaledSunSize
                // Sentinel above maxMagnitude so the shader's clamped weight = 1.0 makes
                // mix(2.0, 1.0, weight) collapse to 1.0 -> sunSize is rendered unscaled.
                sunBufferView[3] = maxMagnitude + 1f

                drawable.sunPositionsBuffer = rc.getBufferObject(sunPositionsCacheKey) {
                    BufferObject(GL_ARRAY_BUFFER, 0)
                }
                val hashCode = sunBufferView.contentHashCode()
                if (sunBufferViewHashCode != hashCode) {
                    sunBufferViewHashCode = hashCode
                    rc.offerGLBufferUpload(sunPositionsCacheKey, ++sunDataVersion) { NumericArray.Floats(sunBufferView) }
                }
            }
        }

        drawable.program = rc.getShaderProgram { StarFieldProgram() }
        rc.offerBackgroundDrawable(drawable)
    }

    protected open fun loadStarData(rc: RenderContext) {
        if (starData == null && !loadStarted) {
            loadStarted = true
            rc.renderResourceCache.retrieveTextFile(starDataSource) {
                starData = Json.decodeFromString(it)
                ++startDataVersion
                loadStarted = false
                WorldWind.requestRedraw()
            }
        }
    }

    protected open fun createStarsGeometry(starData: StarData, rc: RenderContext): FloatArray {
        val indexes = parseStarsMetadata(starData.metadata)
        require(indexes[0] != -1) {
            logMessage(ERROR, "StarFieldLayer", "createStarsGeometry", "Missing ra field in star data.")
        }
        require(indexes[1] != -1) {
            logMessage(ERROR, "StarFieldLayer", "createStarsGeometry", "Missing dec field in star data.")
        }
        require(indexes[2] != -1) {
            logMessage(ERROR, "StarFieldLayer", "createStarsGeometry", "Missing vmag field in star data.")
        }

        numStars = starData.data.size
        minMagnitude = Float.MAX_VALUE
        maxMagnitude = Float.MIN_VALUE

        val positions = FloatArray(numStars * 4)
        var positionIndex = 0
        for (i in starData.data.indices) {
            val starInfo = starData.data[i]
            val rightAscension = starInfo[indexes[0]] //for longitude
            val declination = starInfo[indexes[1]] //for latitude
            val magnitude = starInfo[indexes[2]]
            // Base size is the glow radius; the shader's Gaussian falloff keeps the bright core small.
            val pointSize = if (magnitude < 2) 4f else 3f

            positions[positionIndex++] = declination
            positions[positionIndex++] = rightAscension
            positions[positionIndex++] = pointSize * rc.densityFactor
            positions[positionIndex++] = magnitude

            minMagnitude = minMagnitude.coerceAtMost(magnitude)
            maxMagnitude = maxMagnitude.coerceAtLeast(magnitude)
        }

        return positions
    }

    protected open fun parseStarsMetadata(metadata: List<StarMetadata>): Array<Int> {
        var raIndex = -1
        var decIndex = -1
        var magIndex = -1
        for (i in metadata.indices) {
            val starMetaInfo = metadata[i]
            if (starMetaInfo.name == "ra") raIndex = i
            if (starMetaInfo.name == "dec") decIndex = i
            if (starMetaInfo.name == "vmag") magIndex = i
        }
        return arrayOf(raIndex, decIndex, magIndex)
    }

    @Serializable
    data class  StarMetadata(
        val name: String, val description: String, val datatype: String,
        val arraysize: Int, val unit: String, val ucd: String
    )

    @Serializable
    data class StarData(val metadata: List<StarMetadata>, val data: List<List<Float>>)
}
