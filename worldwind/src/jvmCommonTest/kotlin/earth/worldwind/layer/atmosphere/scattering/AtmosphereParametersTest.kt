package earth.worldwind.layer.atmosphere.scattering

import earth.worldwind.geom.Ellipsoid
import kotlin.math.sqrt
import kotlin.test.*

class AtmosphereParametersTest {
    private val parameters = AtmosphereParameters()

    @Test
    fun ozoneIsATentBetweenTenAndFortyKilometers() {
        val ozone = parameters.absorptionDensity

        assertEquals(0.0, ozone.density(0.0), 1e-9)
        assertEquals(0.0, ozone.density(10.0), 1e-9)
        assertEquals(0.5, ozone.density(17.5), 1e-9)
        assertEquals(1.0, ozone.density(25.0), 1e-9)
        assertEquals(0.5, ozone.density(32.5), 1e-9)
        assertEquals(0.0, ozone.density(40.0), 1e-9)
        assertEquals(0.0, ozone.density(60.0), 1e-9)
    }

    @Test
    fun airAndAerosolsThinByTheirScaleHeights() {
        assertEquals(1.0, parameters.rayleighDensity.density(0.0), 1e-9)
        assertEquals(1 / Math.E, parameters.rayleighDensity.density(8.0), 1e-9)
        assertEquals(1 / Math.E, parameters.mieDensity.density(1.2), 1e-9)
    }

    @Test
    fun aerosolsAbsorbATenthOfWhatTheyTakeFromTheBeam() {
        assertEquals(0.9, parameters.mieScattering / parameters.mieExtinction, 1e-3)
    }

    @Test
    fun atmosphereSpaceMapsTheEllipsoidOntoTheBottomSphere() {
        val ellipsoid = Ellipsoid.WGS84
        val space = AtmosphereSpace(parameters, ellipsoid.semiMajorAxis, ellipsoid.semiMinorAxis)

        // A point of the ellipsoid at 45 degrees of parametric latitude, Y being the polar axis.
        val x = ellipsoid.semiMajorAxis * sqrt(0.5)
        val y = ellipsoid.semiMinorAxis * sqrt(0.5)
        val radius = sqrt(x * space.equatorialScale * (x * space.equatorialScale) + y * space.polarScale * (y * space.polarScale))

        assertEquals(parameters.bottomRadius, ellipsoid.semiMajorAxis * space.equatorialScale, 1e-9)
        assertEquals(parameters.bottomRadius, ellipsoid.semiMinorAxis * space.polarScale, 1e-9)
        assertEquals(parameters.bottomRadius, radius, 1e-9)
    }

    @Test
    fun shaderSourcesAreAsciiAndCarryTheConstants() {
        val sources = ScatteringKernel.entries.map { it.fragmentSource(parameters) } + ScatteringProgram.header(parameters)

        for (source in sources) {
            assertTrue(source.all { it.code < 128 }, "ASCII only")
            assertContains(source, "const float BOTTOM_RADIUS = 6360.0;")
            assertContains(source, "const float TOP_RADIUS = 6420.0;")
        }
    }

    @Test
    fun aNegativeConstantIsParenthesised() {
        assertEquals("(-0.5)", AtmosphereParameters.f(-0.5))
        assertEquals("8.0", AtmosphereParameters.f(8.0))
    }
}
