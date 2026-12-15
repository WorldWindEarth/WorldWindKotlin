package earth.worldwind.layer.clouds

import earth.worldwind.geom.Angle
import earth.worldwind.geom.Angle.Companion.radians
import earth.worldwind.geom.Matrix4
import earth.worldwind.geom.Position
import kotlin.math.cos
import kotlin.math.sin
import kotlin.time.DurationUnit
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/**
 * How far the wind has carried the clouds. They turn around the globe's centre as one, so none changes its shape or
 * its altitude, about an axis that gives them the wind's heading where the camera is.
 */
internal class CloudDrift {
    /** Takes a point of the globe to where it is among the clouds. */
    val matrix = Matrix4()
    private var speed = 0.0
    private var heading = Angle.ZERO
    private var last: TimeMark? = null

    /**
     * Moves the clouds for the time since the last call by the wind of that call, so one set after a long time without
     * frames does not throw them forward; [speed] and [heading] blow from now on.
     */
    fun blow(clock: TimeSource, speed: Double, heading: Angle, camera: Position, radius: Double) {
        val distance = this.speed * (last?.elapsedNow()?.toDouble(DurationUnit.SECONDS) ?: 0.0)
        if (distance != 0.0) turn(distance / radius, this.heading, camera)
        last = clock.markNow()
        this.speed = speed
        this.heading = heading
    }

    /** Starts from where the [other] clouds are. */
    fun copy(other: CloudDrift) {
        matrix.copy(other.matrix)
        speed = other.speed
        heading = other.heading
        last = other.last
    }

    private fun turn(angle: Double, heading: Angle, camera: Position) {
        val sinLat = sin(camera.latitude.inRadians)
        val cosLat = cos(camera.latitude.inRadians)
        val sinLon = sin(camera.longitude.inRadians)
        val cosLon = cos(camera.longitude.inRadians)
        val north = cos(heading.inRadians)
        val east = sin(heading.inRadians)
        // Up x (north, east) there: north * up x north + east * up x east, where up x north is west and up x east north.
        val x = -north * cosLon - east * sinLat * sinLon
        val y = east * cosLat
        val z = north * sinLon - east * sinLat * cosLon
        // Backwards: the clouds stand still in their own frame, and the globe turns under them.
        matrix.multiplyByRotation(x, y, z, (-angle).radians)
    }
}
