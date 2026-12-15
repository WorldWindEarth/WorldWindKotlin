package earth.worldwind.layer.clouds

import earth.worldwind.geom.Vec3
import kotlin.math.floor

/**
 * The scales the noise texture is looked up at, from weather systems over single clouds to the detail of their edges.
 * Every other one is [turned], so the tiles of the texture do not line up and no pattern of it repeats in sight.
 */
internal enum class NoiseScale(
    /** Kilometers a tile of the noise spans. */
    val tile: Double,
    private val turned: Boolean,
    private val shift: Double = 0.0
) {
    SYSTEM(6000.0, false, 0.71), WEATHER(1100.0, true), PATCH(260.0, false, 0.37), FIELD(70.0, true, 0.13),
    CLUMP(29.0, true, 0.53), CLOUD(11.0, false), DETAIL(3.5, true);

    /** Writes where in its tile the noise at [point] is, 0..1 on each axis; [point] is in kilometers. */
    fun lookup(point: Vec3, result: FloatArray, offset: Int) {
        for (row in 0..2) {
            val along = if (turned) turn(row, point.x, point.y, point.z)
            else when (row) { 0 -> point.x; 1 -> point.y; else -> point.z }
            val tiles = along / tile + shift
            result[offset + row] = (tiles - floor(tiles)).toFloat()
        }
    }

    companion object {
        /** A rotation, column by column. */
        private val TURN = doubleArrayOf(0.36, 0.48, -0.8, -0.8, 0.6, 0.0, 0.48, 0.64, 0.6)

        /** One coordinate of a vector after the turn. */
        fun turn(row: Int, x: Double, y: Double, z: Double) = TURN[row] * x + TURN[row + 3] * y + TURN[row + 6] * z
    }
}
