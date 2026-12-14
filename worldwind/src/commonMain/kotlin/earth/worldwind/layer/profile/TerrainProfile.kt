package earth.worldwind.layer.profile

import earth.worldwind.geom.Angle
import earth.worldwind.geom.Angle.Companion.radians
import earth.worldwind.geom.Location
import earth.worldwind.geom.Position
import earth.worldwind.shape.PathType
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Terrain elevations sampled at [samples] evenly spaced positions along a line, the data of a terrain profile graph.
 * [elevationAt] gives the terrain elevation in meters at a location; the globe's radius, in meters, turns angular
 * distances into lengths.
 */
open class TerrainProfile(
    val samples: Int = DEFAULT_SAMPLES,
    private val elevationAt: (Location) -> Double,
) {
    /** The sampled positions, their altitudes the terrain elevation; valid when [isValid]. */
    val positions = Array(samples) { Position() }
    /** Length of the profile in meters. */
    var length = 0.0
        protected set
    var minElevation = 0.0
        protected set
    var maxElevation = 0.0
        protected set
    /** Whether the last computation produced a profile. */
    var isValid = false
        protected set

    private val scratch = Location()

    init {
        require(samples >= 2) { "A profile needs at least two samples" }
    }

    /** Marks the profile empty, e.g. when its centre is off the globe. */
    fun clear() {
        isValid = false
    }

    /**
     * Samples a great circle of [length] meters centred on [center] and perpendicular to [heading]: the first sample
     * lies to the left of the heading, the last to its right.
     */
    fun computeAcross(center: Location, heading: Angle, length: Double, radius: Double) {
        this.length = length
        val halfRadians = length / radius / 2
        val left = (heading.inRadians - PI / 2).radians
        val right = (heading.inRadians + PI / 2).radians
        val middle = (samples - 1) / 2.0
        beginSampling()
        for (i in 0 until samples) {
            val offset = (i - middle) / middle * halfRadians
            center.greatCircleLocation(if (offset < 0) left else right, abs(offset), scratch)
            setSample(i, scratch)
        }
    }

    /** Samples the great circle from [start] to [end]. */
    fun computeBetween(start: Location, end: Location, radius: Double) {
        length = start.greatCircleDistance(end) * radius
        beginSampling()
        for (i in 0 until samples) {
            start.interpolateAlongPath(end, PathType.GREAT_CIRCLE, i / (samples - 1.0), scratch)
            setSample(i, scratch)
        }
    }

    /** Samples a path through [locations], at least two, with segments of [pathType]. */
    fun computeAlong(locations: List<Location>, pathType: PathType, radius: Double) {
        require(locations.size >= 2) { "A path needs at least two locations" }
        val segments = DoubleArray(locations.size - 1) { distanceRadians(locations[it], locations[it + 1], pathType) }
        val total = segments.sum()
        length = total * radius
        beginSampling()

        var segment = 0
        var segmentStart = 0.0
        for (i in 0 until samples) {
            val along = total * i / (samples - 1)
            while (segment < segments.size - 1 && along > segmentStart + segments[segment]) {
                segmentStart += segments[segment++]
            }
            val fraction = if (segments[segment] > 0) ((along - segmentStart) / segments[segment]).coerceIn(0.0, 1.0) else 0.0
            locations[segment].interpolateAlongPath(locations[segment + 1], pathType, fraction, scratch)
            setSample(i, scratch)
        }
    }

    /**
     * The sample nearest to [location], or -1 when [location] is farther than [maxDistance] meters from every sample
     * and from the line between them.
     */
    fun sampleNear(location: Location, radius: Double, maxDistance: Double = DEFAULT_NEAR_DISTANCE): Int {
        if (!isValid) return -1
        var nearest = -1
        var nearestDistance = Double.MAX_VALUE
        for (i in 0 until samples) {
            val distance = positions[i].greatCircleDistance(location) * radius
            if (distance < nearestDistance) {
                nearest = i
                nearestDistance = distance
            }
        }
        val spacing = length / (samples - 1)
        return if (nearestDistance <= maxOf(maxDistance, spacing)) nearest else -1
    }

    /** The sample at [fraction] of the profile's length, `0` at its start and `1` at its end. */
    fun sampleAt(fraction: Double) = (fraction.coerceIn(0.0, 1.0) * (samples - 1)).roundToInt()

    private fun beginSampling() {
        minElevation = Double.MAX_VALUE
        maxElevation = -Double.MAX_VALUE
        isValid = true
    }

    private fun setSample(index: Int, location: Location) {
        val elevation = elevationAt(location)
        if (elevation < minElevation) minElevation = elevation
        if (elevation > maxElevation) maxElevation = elevation
        positions[index].set(location.latitude, location.longitude, elevation)
    }

    private fun distanceRadians(from: Location, to: Location, pathType: PathType) = when (pathType) {
        PathType.GREAT_CIRCLE -> from.greatCircleDistance(to)
        PathType.RHUMB_LINE -> from.rhumbDistance(to)
        else -> from.linearDistance(to)
    }

    companion object {
        const val DEFAULT_SAMPLES = 250
        /** How far, in meters, an object may lie from the profile and still be shown on it. */
        const val DEFAULT_NEAR_DISTANCE = 1000.0
    }
}
