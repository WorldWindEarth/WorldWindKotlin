package earth.worldwind.layer.atmosphere.scattering

import earth.worldwind.draw.DrawContext
import earth.worldwind.geom.Matrix3
import earth.worldwind.geom.Matrix4
import earth.worldwind.geom.Vec3
import earth.worldwind.render.program.AbstractShaderProgram
import earth.worldwind.util.kgl.KglUniformLocation

/** What the sky and ground programs share: the atmosphere-space uniforms and the table samplers. */
internal abstract class ScatteringProgram : AbstractShaderProgram() {
    private var mvpMatrixId = KglUniformLocation.NONE
    private var atmosphereScaleId = KglUniformLocation.NONE
    private var cameraPointId = KglUniformLocation.NONE
    private var sunDirectionId = KglUniformLocation.NONE
    private var exposureId = KglUniformLocation.NONE
    private val matrixArray = FloatArray(16)

    override fun glslVersion(dc: DrawContext) = dc.gl.glslVersion3

    override fun initProgram(dc: DrawContext) {
        super.initProgram(dc)
        mvpMatrixId = gl.getUniformLocation(program, "mvpMatrix")
        atmosphereScaleId = gl.getUniformLocation(program, "atmosphereScale")
        cameraPointId = gl.getUniformLocation(program, "cameraPoint")
        sunDirectionId = gl.getUniformLocation(program, "sunDirection")
        exposureId = gl.getUniformLocation(program, "exposure")
        gl.uniform1i(gl.getUniformLocation(program, "transmittanceTexture"), TRANSMITTANCE_UNIT)
        gl.uniform1i(gl.getUniformLocation(program, "irradianceTexture"), TABLE_UNIT)
        gl.uniform1i(gl.getUniformLocation(program, "scatteringTexture"), TABLE_UNIT)
    }

    fun loadModelviewProjection(matrix: Matrix4) {
        matrix.transposeToArray(matrixArray, 0)
        gl.uniformMatrix4fv(mvpMatrixId, 1, false, matrixArray, 0)
    }

    /** Meters of the globe's Cartesian X, Y and Z to the atmosphere's kilometers. */
    fun loadAtmosphereScale(space: AtmosphereSpace) = gl.uniform3f(
        atmosphereScaleId, space.equatorialScale.toFloat(), space.polarScale.toFloat(), space.equatorialScale.toFloat()
    )

    /** The eye point and the direction to the sun, both in atmosphere space. */
    fun loadCamera(cameraPoint: Vec3, sunDirection: Vec3) {
        gl.uniform3f(cameraPointId, cameraPoint.x.toFloat(), cameraPoint.y.toFloat(), cameraPoint.z.toFloat())
        gl.uniform3f(sunDirectionId, sunDirection.x.toFloat(), sunDirection.y.toFloat(), sunDirection.z.toFloat())
    }

    fun loadExposure(exposure: Float) = gl.uniform1f(exposureId, exposure)

    companion object {
        /** Unit 0 is the night image's; the tables follow it. */
        const val TRANSMITTANCE_UNIT = 1
        /** The second table a program reads: the 2D irradiance or the 3D scattering. */
        const val TABLE_UNIT = 2

        fun header(parameters: AtmosphereParameters) = """
            ${ScatteringGlsl.PRECISION}
            ${ScatteringGlsl.lookups(parameters)}
            ${ScatteringGlsl.RUNTIME}
            uniform sampler2D transmittanceTexture;
            uniform vec3 cameraPoint;
            uniform vec3 sunDirection;
            uniform float exposure;
        """.trimIndent()
    }
}

/**
 * Draws the sky dome. Its colour is premultiplied by an alpha that is the light the atmosphere takes from what lies
 * behind, or the sky's own brightness when that is more, so stars show at night and not by day.
 */
internal class ScatteringSkyProgram(parameters: AtmosphereParameters) : ScatteringProgram() {
    override var programSources = arrayOf(VERTEX_SOURCE, fragmentSource(parameters))
    override val attribBindings = arrayOf("vertexPoint")
    private var eyePointId = KglUniformLocation.NONE

    override fun initProgram(dc: DrawContext) {
        super.initProgram(dc)
        eyePointId = gl.getUniformLocation(program, "eyePoint")
    }

    fun loadEyePoint(eyePoint: Vec3) = gl.uniform3f(eyePointId, eyePoint.x.toFloat(), eyePoint.y.toFloat(), eyePoint.z.toFloat())

    private companion object {
        const val VERTEX_SOURCE = """
            precision highp float;
            uniform mat4 mvpMatrix;
            uniform vec3 eyePoint;
            uniform vec3 atmosphereScale;
            in vec3 vertexPoint;
            out vec3 viewRay;
            void main() {
                viewRay = (vertexPoint - eyePoint) * atmosphereScale;
                gl_Position = mvpMatrix * vec4(vertexPoint, 1.0);
            }
        """

        fun fragmentSource(parameters: AtmosphereParameters) = """
            ${header(parameters)}
            uniform sampler3D scatteringTexture;
            in vec3 viewRay;
            out vec4 fragColor;
            // Sky shows under the model's horizon where the terrain ends short of it: the horizon's colour goes there,
            // as the tables hold the light in front of a ground that is not drawn.
            vec3 LiftToHorizon(vec3 camera, vec3 ray) {
                float r = length(camera);
                vec3 up = camera / r;
                float mu = dot(up, ray);
                // From above the atmosphere the margin stays as many kilometers high as it is from its top: as the same
                // angle it grows with the distance until it lifts every ray over the atmosphere.
                float margin = HORIZON_MARGIN;
                if (r > TOP_RADIUS) {
                    margin *= TOP_RADIUS * TOP_RADIUS * HorizonCosine(TOP_RADIUS) / (r * r * HorizonCosine(r));
                }
                float horizon = HorizonCosine(r) + margin;
                vec3 side = ray - up * mu;
                if (mu >= horizon || dot(side, side) < 1.0e-12) return ray;
                return up * horizon + normalize(side) * sqrt(1.0 - horizon * horizon);
            }
            // The glare at the disc's edge, as a part of the sun's light.
            const float SUN_GLOW = 0.5;
            void main() {
                vec3 transmittance;
                vec3 camera = ClampToAtmosphere(cameraPoint);
                vec3 ray = normalize(viewRay);
                // The sine of the angle to the sun's centre: its cosine is too close to one to tell the disc's edge.
                float sun_sine = length(cross(ray, sunDirection));
                float sun_edge = fwidth(sun_sine);
                vec3 radiance = GetSkyRadiance(
                    transmittanceTexture, scatteringTexture, camera, LiftToHorizon(camera, ray), sunDirection,
                    transmittance);
                // The sun's disc, as bright as its light spread over it, where the ground does not hide it.
                if (dot(ray, sunDirection) > 0.0 && dot(camera, ray) >= HorizonCosine(length(camera)) * length(camera)) {
                    float disc = 1.0 - smoothstep(SUN_ANGULAR_RADIUS - sun_edge, SUN_ANGULAR_RADIUS + sun_edge, sun_sine);
                    // The glare an eye or a lens adds around it, which the tables do not hold: it fades with the angle.
                    float glow = SUN_GLOW * pow(SUN_ANGULAR_RADIUS / max(sun_sine, SUN_ANGULAR_RADIUS), 1.5);
                    // None at a right angle, where this half of the sky ends, nor from a sun that has set.
                    float above = dot(camera, sunDirection) / length(camera) - HorizonCosine(length(camera));
                    glow *= dot(ray, sunDirection) * smoothstep(-SUN_ANGULAR_RADIUS, SUN_ANGULAR_RADIUS, above);
                    radiance += transmittance * SOLAR_IRRADIANCE *
                        (disc / (PI * SUN_ANGULAR_RADIUS * SUN_ANGULAR_RADIUS) + glow);
                }
                vec3 color = Gamma(ToneMap(radiance, exposure));
                // A smooth sky steps one colour level every few rows, which shows as bands: noise under a level
                // breaks them up.
                float dither = fract(52.9829189 * fract(dot(gl_FragCoord.xy, vec2(0.06711056, 0.00583715))));
                color += (dither - 0.5) / 255.0;
                float opacity = 1.0 - (transmittance.r + transmittance.g + transmittance.b) / 3.0;
                // A sky a third as bright as white already hides what is behind it, as daylight hides the stars.
                float brightness = max(color.r, max(color.g, color.b));
                fragColor = vec4(color, max(opacity, max(brightness, smoothstep(0.0, 0.3, brightness))));
            }
        """.trimIndent()
    }
}

/**
 * Draws the terrain once more to put the atmosphere over the imagery already in the framebuffer. Points reach the
 * fragment shader relative to the eye, differenced in doubles: an absolute position in floats is half a meter coarse.
 */
internal abstract class ScatteringGroundProgram(parameters: AtmosphereParameters, uniforms: String, main: String) : ScatteringProgram() {
    override var programSources = arrayOf(VERTEX_SOURCE, """
        ${header(parameters)}
        $uniforms
        in vec3 relativePoint;
        in vec2 texCoord;
        out vec4 fragColor;
        void main() {
            vec3 camera = ClampToAtmosphere(cameraPoint);
            vec3 point = ClampToAtmosphere(cameraPoint + relativePoint);
            float pointDistance = length(relativePoint);
            vec3 viewRay = relativePoint / max(pointDistance, 1.0e-6);
            $main
        }
    """.trimIndent())
    override val attribBindings = arrayOf("vertexPoint", "vertexTexCoord")
    private var texCoordMatrixId = KglUniformLocation.NONE
    private var eyeRelativeOriginId = KglUniformLocation.NONE
    private val matrixArray = FloatArray(9)

    override fun initProgram(dc: DrawContext) {
        super.initProgram(dc)
        texCoordMatrixId = gl.getUniformLocation(program, "texCoordMatrix")
        eyeRelativeOriginId = gl.getUniformLocation(program, "eyeRelativeOrigin")
    }

    fun loadTexCoordMatrix(matrix: Matrix3) {
        matrix.transposeToArray(matrixArray, 0)
        gl.uniformMatrix3fv(texCoordMatrixId, 1, false, matrixArray, 0)
    }

    /** The terrain tile's vertex origin minus the eye point, in meters. */
    fun loadEyeRelativeOrigin(x: Double, y: Double, z: Double) = gl.uniform3f(eyeRelativeOriginId, x.toFloat(), y.toFloat(), z.toFloat())

    private companion object {
        const val VERTEX_SOURCE = """
            precision highp float;
            uniform mat4 mvpMatrix;
            uniform mat3 texCoordMatrix;
            uniform vec3 eyeRelativeOrigin;
            uniform vec3 atmosphereScale;
            in vec4 vertexPoint;
            in vec2 vertexTexCoord;
            out vec3 relativePoint;
            out vec2 texCoord;
            void main() {
                relativePoint = (vertexPoint.xyz + eyeRelativeOrigin) * atmosphereScale;
                texCoord = (texCoordMatrix * vec3(vertexTexCoord, 1.0)).st;
                gl_Position = mvpMatrix * vertexPoint;
            }
        """
    }
}

/**
 * The first ground pass, multiplied into the imagery: the light lost between the ground and the eye, and the sun's and
 * the sky's light on the ground relative to a noon sun, so imagery under a high sun keeps its look.
 */
internal class ScatteringLightProgram(parameters: AtmosphereParameters) : ScatteringGroundProgram(
    parameters, "uniform sampler2D irradianceTexture; uniform float lightStrength; uniform float nightBrightness;", """
        vec3 sky;
        vec3 sun = GetSunAndSkyIrradiance(transmittanceTexture, irradianceTexture, point, normalize(point), sunDirection, sky);
        vec3 noon = SOLAR_IRRADIANCE * GetTransmittanceToTopAtmosphereBoundary(transmittanceTexture, BOTTOM_RADIUS, 1.0) +
            GetIrradiance(irradianceTexture, BOTTOM_RADIUS, 1.0);
        vec3 light = mix(vec3(1.0), (sun + sky) / noon, lightStrength);
        vec3 transmittance = GetTransmittanceToPoint(transmittanceTexture, camera, viewRay, pointDistance);
        fragColor = vec4(max(Gamma(min(transmittance * light, vec3(1.0))), vec3(nightBrightness)), 1.0);
    """
) {
    private var lightStrengthId = KglUniformLocation.NONE
    private var nightBrightnessId = KglUniformLocation.NONE

    override fun initProgram(dc: DrawContext) {
        super.initProgram(dc)
        lightStrengthId = gl.getUniformLocation(program, "lightStrength")
        nightBrightnessId = gl.getUniformLocation(program, "nightBrightness")
    }

    /** 1 dims the ground by the sun's height, 0 leaves it lit: for a light that is not the sun at a time of day. */
    fun loadLightStrength(strength: Float) = gl.uniform1f(lightStrengthId, strength)

    /** The least brightness of the imagery, 0..1. */
    fun loadNightBrightness(brightness: Float) = gl.uniform1f(nightBrightnessId, brightness)
}

/**
 * The second ground pass, screened over the imagery (`haze + imagery * (1 - haze)`): the light scattered towards the
 * eye on the way from the ground. The imagery is gamma encoded and the haze is light to add before the encoding, which
 * blending cannot do: the screened amount is the one that makes the sum exact over mid-grey imagery. The encoded haze
 * itself is exact over black only and washes everything else out. The night image is screened in on the dark side.
 */
internal class ScatteringHazeProgram(parameters: AtmosphereParameters) : ScatteringGroundProgram(
    parameters, """
        uniform sampler3D scatteringTexture; uniform sampler2D nightTexture; uniform float nightStrength;
        const float MID_GREY = 0.2176; // 0.5 decoded: pow(0.5, 2.2)
    """, """
        vec3 transmittance;
        vec3 radiance = GetSkyRadianceToPoint(
            transmittanceTexture, scatteringTexture, camera, viewRay, pointDistance, sunDirection, transmittance);
        vec3 haze = clamp(Gamma(vec3(MID_GREY) + ToneMap(radiance, exposure)) * 2.0 - 1.0, 0.0, 1.0);
        float night = nightStrength * (1.0 - smoothstep(-0.05, 0.05, dot(normalize(point), sunDirection)));
        vec3 lights = texture(nightTexture, texCoord).rgb * transmittance * night;
        fragColor = vec4(vec3(1.0) - (vec3(1.0) - haze) * (vec3(1.0) - lights), 1.0);
    """
) {
    private var nightStrengthId = KglUniformLocation.NONE

    override fun initProgram(dc: DrawContext) {
        super.initProgram(dc)
        nightStrengthId = gl.getUniformLocation(program, "nightStrength")
        gl.uniform1i(gl.getUniformLocation(program, "nightTexture"), 0)
    }

    /** 0 when there is no night image to show. */
    fun loadNightStrength(strength: Float) = gl.uniform1f(nightStrengthId, strength)
}
