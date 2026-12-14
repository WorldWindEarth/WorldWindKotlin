package earth.worldwind.shape.analytic

import kotlin.math.floor
import kotlin.math.roundToInt

/** Where [value] lies between [min] and [max], clamped to `0..1`; `0` when the range is empty or not finite. */
internal fun interpolationFactor(value: Double, min: Double, max: Double): Double {
    val factor = (value - min) / (max - min)
    return if (factor.isNaN()) 0.0 else factor.coerceIn(0.0, 1.0)
}

/** Hue in degrees at [factor] along the ramp, eased at both ends like WorldWind Java's `mixSmooth`. */
internal fun gradientHue(factor: Double, minHue: Double, maxHue: Double): Double {
    val t = factor.coerceIn(0.0, 1.0)
    val smooth = t * t * (3.0 - 2.0 * t)
    return minHue + smooth * (maxHue - minHue)
}

/** Packed `0xAARRGGBB` colour of [hueDegrees] at full saturation and value, with [alpha] in `0..1`. */
internal fun hueToArgb(hueDegrees: Double, alpha: Double): Int {
    val h = ((hueDegrees % 360.0 + 360.0) % 360.0) / 60.0
    val sector = floor(h).toInt()
    val rise = h - sector
    val fall = 1.0 - rise
    val (r, g, b) = when (sector) {
        0 -> Triple(1.0, rise, 0.0)
        1 -> Triple(fall, 1.0, 0.0)
        2 -> Triple(0.0, 1.0, rise)
        3 -> Triple(0.0, fall, 1.0)
        4 -> Triple(rise, 0.0, 1.0)
        else -> Triple(1.0, 0.0, fall)
    }
    return (alpha.coerceIn(0.0, 1.0) * 255).roundToInt() shl 24 or
        ((r * 255).roundToInt() shl 16) or ((g * 255).roundToInt() shl 8) or (b * 255).roundToInt()
}
