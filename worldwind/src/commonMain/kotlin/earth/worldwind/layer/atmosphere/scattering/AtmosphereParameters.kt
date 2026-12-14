/*
 * Atmosphere model and default values from ebruneton/precomputed_atmospheric_scattering,
 * BSD-3-Clause, Copyright (c) 2017 Eric Bruneton.
 */
package earth.worldwind.layer.atmosphere.scattering

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.exp

/**
 * One layer of a density profile: `expTerm * exp(expScale * h) + linearTerm * h + constantTerm`, clamped to 0..1,
 * for altitudes `h` in kilometers. A layer [width] kilometers thick lies under the next one; the last layer of a
 * profile has no upper limit and its width is ignored.
 */
data class DensityLayer(
    val width: Double, val expTerm: Double, val expScale: Double, val linearTerm: Double, val constantTerm: Double
) {
    fun density(altitude: Double) =
        (expTerm * exp(expScale * altitude) + linearTerm * altitude + constantTerm).coerceIn(0.0, 1.0)
}

/** A density profile of one or two layers, from the ground up. */
data class DensityProfile(val lower: DensityLayer?, val upper: DensityLayer) {
    fun density(altitude: Double) =
        if (lower != null && altitude < lower.width) lower.density(altitude) else upper.density(altitude)

    companion object {
        /** A density falling by `e` every [scaleHeight] kilometers. */
        fun exponential(scaleHeight: Double) = DensityProfile(null, DensityLayer(0.0, 1.0, -1.0 / scaleHeight, 0.0, 0.0))
    }
}

/**
 * The atmosphere the scattering tables are computed for. Lengths are kilometers, coefficients are per kilometer at
 * 680, 550 and 440 nm. The defaults are the Earth of the reference implementation.
 *
 * The atmosphere is a spherical shell between [bottomRadius] and [topRadius]; [AtmosphereSpace] maps the globe's
 * ellipsoid onto its bottom sphere.
 */
data class AtmosphereParameters(
    val bottomRadius: Double = 6360.0,
    val topRadius: Double = 6420.0,
    val rayleighDensity: DensityProfile = DensityProfile.exponential(8.0),
    val rayleighScattering: List<Double> = listOf(5.802e-3, 13.558e-3, 33.1e-3),
    val mieDensity: DensityProfile = DensityProfile.exponential(1.2),
    val mieScattering: Double = 3.996e-3,
    val mieExtinction: Double = 4.44e-3,
    val miePhaseG: Double = 0.8,
    /** Ozone: nothing below 10 km, densest at 25 km, nothing above 40 km. */
    val absorptionDensity: DensityProfile = DensityProfile(
        DensityLayer(25.0, 0.0, 0.0, 1.0 / 15.0, -2.0 / 3.0),
        DensityLayer(0.0, 0.0, 0.0, -1.0 / 15.0, 8.0 / 3.0)
    ),
    val absorptionExtinction: List<Double> = listOf(0.650e-3, 1.881e-3, 0.085e-3),
    val solarIrradiance: List<Double> = listOf(1.474, 1.8504, 1.91198),
    val sunAngularRadius: Double = 0.00935 / 2,
    val groundAlbedo: Double = 0.1,
    /** Sun zenith angle past which the tables hold no light; 102 degrees suits half-float tables. */
    val maxSunZenithAngle: Double = 102.0 / 180.0 * PI,
    /** Orders of scattering computed, single scattering being the first. */
    val scatteringOrders: Int = 4,
) {
    init {
        require(topRadius > bottomRadius) { "The atmosphere must have a thickness" }
        require(scatteringOrders >= 1) { "At least single scattering is computed" }
    }

    /** GLSL constants and density functions of this atmosphere. */
    internal fun glsl() = """
        const float BOTTOM_RADIUS = ${f(bottomRadius)};
        const float TOP_RADIUS = ${f(topRadius)};
        const vec3 RAYLEIGH_SCATTERING = ${vec3(rayleighScattering)};
        const float MIE_SCATTERING = ${f(mieScattering)};
        const float MIE_EXTINCTION = ${f(mieExtinction)};
        const float MIE_PHASE_G = ${f(miePhaseG)};
        const vec3 ABSORPTION_EXTINCTION = ${vec3(absorptionExtinction)};
        const vec3 SOLAR_IRRADIANCE = ${vec3(solarIrradiance)};
        const float SUN_ANGULAR_RADIUS = ${f(sunAngularRadius)};
        const float GROUND_ALBEDO = ${f(groundAlbedo)};
        const float MU_S_MIN = ${f(cos(maxSunZenithAngle))};
        float RayleighDensity(float altitude) { ${glsl(rayleighDensity)} }
        float MieDensity(float altitude) { ${glsl(mieDensity)} }
        float AbsorptionDensity(float altitude) { ${glsl(absorptionDensity)} }
    """.trimIndent()

    private fun glsl(profile: DensityProfile) = profile.lower?.let {
        "return altitude < ${f(it.width)} ? ${glsl(it)} : ${glsl(profile.upper)};"
    } ?: "return ${glsl(profile.upper)};"

    private fun glsl(layer: DensityLayer) = layer.run {
        "clamp(${f(expTerm)} * exp(${f(expScale)} * altitude) + ${f(linearTerm)} * altitude + ${f(constantTerm)}, 0.0, 1.0)"
    }

    private fun vec3(values: List<Double>) = "vec3(${f(values[0])}, ${f(values[1])}, ${f(values[2])})"

    companion object {
        const val TRANSMITTANCE_WIDTH = 256
        const val TRANSMITTANCE_HEIGHT = 64
        const val IRRADIANCE_WIDTH = 64
        const val IRRADIANCE_HEIGHT = 16
        const val SCATTERING_R_SIZE = 32
        const val SCATTERING_MU_SIZE = 128
        const val SCATTERING_MU_S_SIZE = 32
        const val SCATTERING_NU_SIZE = 8
        const val SCATTERING_WIDTH = SCATTERING_NU_SIZE * SCATTERING_MU_S_SIZE
        const val SCATTERING_HEIGHT = SCATTERING_MU_SIZE
        const val SCATTERING_DEPTH = SCATTERING_R_SIZE

        /** A GLSL float literal: always with a decimal point or an exponent, parenthesised when negative. */
        internal fun f(value: Double): String {
            val text = value.toString()
            val literal = if ('.' in text || 'e' in text || 'E' in text) text else "$text.0"
            return if (value < 0) "($literal)" else literal
        }
    }
}

/**
 * Maps the globe's Cartesian coordinates, meters around an ellipsoid whose polar axis is Y, into the atmosphere's
 * space: kilometers around a sphere of the atmosphere's bottom radius. The scattering tables assume a spherical
 * planet, so every lookup goes through this scale; on the unscaled ellipsoid the poles lie 21 km under the
 * bottom sphere.
 */
class AtmosphereSpace(parameters: AtmosphereParameters, semiMajorAxis: Double, semiMinorAxis: Double) {
    /** Scale of X and Z, kilometers per meter. */
    val equatorialScale = parameters.bottomRadius / semiMajorAxis
    /** Scale of Y, kilometers per meter. */
    val polarScale = parameters.bottomRadius / semiMinorAxis
}
