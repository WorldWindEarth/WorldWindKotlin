package earth.worldwind.layer.profile

import earth.worldwind.geom.Angle.Companion.degrees
import earth.worldwind.geom.Location
import earth.worldwind.shape.PathType
import kotlin.math.PI
import kotlin.test.*

class TerrainProfileTest {
    private val radius = 6378137.0
    /** Terrain rising one meter per thousandth of a degree east, below sea level west of the meridian. */
    private val profile = TerrainProfile(101) { it.longitude.inDegrees * 1000 }

    @Test
    fun aProfileAcrossANorthHeadingRunsWestToEastThroughItsCentre() {
        profile.computeAcross(Location.fromDegrees(0.0, 0.0), 0.0.degrees, 2 * PI * radius / 360, radius)

        assertTrue(profile.isValid)
        assertEquals(-0.5, profile.positions.first().longitude.inDegrees, 1e-9)
        assertEquals(0.0, profile.positions[50].longitude.inDegrees, 1e-9)
        assertEquals(0.5, profile.positions.last().longitude.inDegrees, 1e-9)
        assertTrue(profile.positions.all { abs(it.latitude.inDegrees) < 1e-9 })
    }

    @Test
    fun samplesCarryTheTerrainElevationAndItsExtremes() {
        profile.computeAcross(Location.fromDegrees(0.0, 0.0), 0.0.degrees, 2 * PI * radius / 360, radius)

        assertEquals(250.0, profile.positions[75].altitude, 1e-6)
        assertEquals(-500.0, profile.minElevation, 1e-6)
        assertEquals(500.0, profile.maxElevation, 1e-6)
    }

    @Test
    fun aProfileBetweenTwoLocationsStartsAndEndsAtThem() {
        val start = Location.fromDegrees(10.0, 1.0)
        val end = Location.fromDegrees(11.0, 2.0)
        profile.computeBetween(start, end, radius)

        assertEquals(start.latitude.inDegrees, profile.positions.first().latitude.inDegrees, 1e-9)
        assertEquals(end.longitude.inDegrees, profile.positions.last().longitude.inDegrees, 1e-9)
        assertEquals(start.greatCircleDistance(end) * radius, profile.length, 1e-6)
    }

    @Test
    fun aPathIsSampledEvenlyAcrossItsSegments() {
        // Two legs of one and three degrees along the equator: a quarter of the samples on the first.
        val path = listOf(Location.fromDegrees(0.0, 0.0), Location.fromDegrees(0.0, 1.0), Location.fromDegrees(0.0, 4.0))
        profile.computeAlong(path, PathType.RHUMB_LINE, radius)

        assertEquals(1.0, profile.positions[25].longitude.inDegrees, 1e-9)
        assertEquals(2.5, profile.positions[62].longitude.inDegrees, 0.03)
        assertEquals(4.0, profile.positions.last().longitude.inDegrees, 1e-9)
        assertEquals(4 * PI / 180 * radius, profile.length, 1e-3)
    }

    @Test
    fun aPathWithARepeatedLocationStillReachesItsEnd() {
        val path = listOf(Location.fromDegrees(0.0, 0.0), Location.fromDegrees(0.0, 0.0), Location.fromDegrees(0.0, 2.0))
        profile.computeAlong(path, PathType.GREAT_CIRCLE, radius)

        assertEquals(0.0, profile.positions.first().longitude.inDegrees, 1e-9)
        assertEquals(2.0, profile.positions.last().longitude.inDegrees, 1e-9)
    }

    @Test
    fun theSampleNearALocationOnTheProfileIsFoundAndOneFarAwayIsNot() {
        profile.computeBetween(Location.fromDegrees(0.0, 0.0), Location.fromDegrees(0.0, 1.0), radius)

        assertEquals(30, profile.sampleNear(Location.fromDegrees(0.0, 0.3), radius))
        assertEquals(-1, profile.sampleNear(Location.fromDegrees(1.0, 0.3), radius))
    }

    @Test
    fun aFractionOfTheLengthPicksTheNearestSample() {
        assertEquals(0, profile.sampleAt(-1.0))
        assertEquals(50, profile.sampleAt(0.5))
        assertEquals(100, profile.sampleAt(2.0))
    }

    @Test
    fun aClearedProfileHasNoSampleNearAnything() {
        profile.computeBetween(Location.fromDegrees(0.0, 0.0), Location.fromDegrees(0.0, 1.0), radius)
        profile.clear()

        assertFalse(profile.isValid)
        assertEquals(-1, profile.sampleNear(Location.fromDegrees(0.0, 0.3), radius))
    }

    private fun abs(value: Double) = kotlin.math.abs(value)
}
