package earth.worldwind.layer.clouds

import earth.worldwind.draw.DrawContext
import earth.worldwind.geom.Matrix4
import earth.worldwind.layer.atmosphere.scattering.AtmosphereParameters
import earth.worldwind.render.program.AbstractShaderProgram
import earth.worldwind.util.kgl.KglUniformLocation

/**
 * Finds the shadows of the clouds on the terrain: marches from every terrain point of a [CloudTarget] towards the sun.
 * The result is premultiplied, to blend over ground that already has its light and haze: a shadow takes the sun's light
 * from the ground, and neither the sky's light on it nor the haze in front of it.
 */
internal class CloudShadowProgram(parameters: AtmosphereParameters) : CloudProgram(parameters, MAIN) {
    companion object {
        const val MAIN = """
            // The way between two lookups of the weather, kilometers: its finest cells are 7 across.
            const float WEATHER_SPAN = 4.0;
            const float MAX_SPANS = 8.0;
            const int SPAN_STEPS = 6;
            const float LONGEST_STEP = 0.7;
            // An optical depth behind which more makes no difference.
            const float OPAQUE = 30.0;
            // What the detail of their edges takes from the density of clouds, about: a shadow is too soft to show it.
            const float EROSION = 0.25;
            // What gets through a cloud after many bounces, as a share of the sun's light and of its extinction.
            const float DIFFUSE_SHARE = 0.3;
            const float DIFFUSE_EXTINCTION = 0.1;
            const float MID_GREY = 0.2176; // As in the haze pass of the ground, whose haze is repeated here.
            const vec3 LUMINANCE = vec3(0.2126, 0.7152, 0.0722);

            Weather WeatherBelow(vec3 place, float footprint) {
                return WeatherAt(Column(place), WideWeather(place), footprint);
            }

            // The sum of the densities of the steps through a span towards the sun with this weather at its ends.
            float SpanDensity(vec3 from, float span, Weather near, Weather far, float footprint, float mean_share) {
                float sum = 0.0;
                for (int i = 0; i < SPAN_STEPS; i++) {
                    float share = (float(i) + 0.5) / float(SPAN_STEPS);
                    vec3 there = from + sunDirection * (span * share);
                    float height = ShellHeight(there);
                    Weather weather = Weather(
                        mix(near.cover, far.cover, share), mix(near.clump, far.clump, share),
                        mix(near.size, far.size, share), mix(near.warp, far.warp, share));
                    float density = 0.0;
                    if (mean_share < 1.0) {
                        density = max((CloudShape(there, weather, height, footprint) - EROSION) / (1.0 - EROSION), 0.0);
                    }
                    sum += mix(density, MeanDensity(weather.cover, height), mean_share);
                }
                return sum;
            }

            void main() {
                vec3 ray = normalize(farPoint);
                vec3 scaled_ray = ray * atmosphereScale;
                float kilometers_per_meter = length(scaled_ray);
                vec3 direction = scaled_ray / kilometers_per_meter;
                // Before any discard: after one, derivatives are undefined.
                float pixel_angle = length(fwidth(ray));
                float depth = texelFetch(terrainTexture, ivec2(gl_FragCoord.xy), 0).r;
                if (depth >= 1.0) discard;

                float point_distance = DistanceToDepth(ray, depth) * kilometers_per_meter;
                vec3 place = direction * point_distance;
                vec3 point = cameraPoint + place;
                float start = 0.0;
                float end = 0.0;
                vec2 gap;
                if (!ShellSegment(point, Altitude(place), sunDirection, start, end, gap)) discard;
                // From a mountain among the clouds, only those before the sun's ray dips under their bases.
                if (gap.y > gap.x) end = gap.x;

                // A low sun shines a long way through the shell, which takes more steps and more of the weather.
                float spans = clamp(ceil((end - start) / WEATHER_SPAN), 1.0, MAX_SPANS);
                float span = (end - start) / spans;
                float step_length = span / float(SPAN_STEPS);
                float footprint = max(min(step_length * 0.5, SHADOW_FOOTPRINT), point_distance * pixel_angle);
                // Steps that would jump over clouds take their mean.
                footprint = max(footprint, (step_length - LONGEST_STEP) * 2.0);
                float mean_share = MeanShare(footprint);
                float optical_depth = 0.0;
                // The weather varies slowly: looked up for every step, it would take most of the pass.
                Weather near = WeatherBelow(place + sunDirection * start, footprint);
                for (float i = 0.0; i < spans && optical_depth * step_length * shape.y < OPAQUE; i++) {
                    vec3 from = place + sunDirection * (start + i * span);
                    Weather far = WeatherBelow(from + sunDirection * span, footprint);
                    if (near.cover + far.cover > 0.0) {
                        optical_depth += SpanDensity(from, span, near, far, footprint, mean_share);
                    }
                    near = far;
                }
                optical_depth *= step_length * shape.y;
                if (optical_depth < 0.01) discard;

                float sunlit = mix(exp(-optical_depth), exp(-optical_depth * DIFFUSE_EXTINCTION), DIFFUSE_SHARE);
                point = ClampToAtmosphere(point);
                vec3 sky_light;
                vec3 sun_light = GetSunAndSkyIrradiance(
                    transmittanceTexture, irradianceTexture, point, normalize(point), sunDirection, sky_light);
                float sun = dot(sun_light, LUMINANCE);
                float sky = dot(sky_light, LUMINANCE);
                // The share of the light that is lost, not the share that is left: at night both lights are zero.
                float lost = sun * (1.0 - sunlit) / max(sun + sky, 1.0e-6);
                float shade = 1.0 - pow(1.0 - lost, 1.0 / GAMMA);

                vec3 air_transmittance;
                vec3 air_radiance = GetSkyRadianceToPoint(
                    transmittanceTexture, scatteringTexture, ClampToAtmosphere(cameraPoint), direction, point_distance,
                    sunDirection, air_transmittance);
                vec3 haze = clamp(Gamma(vec3(MID_GREY) + ToneMap(air_radiance, exposure)) * 2.0 - 1.0, 0.0, 1.0);
                fragColor = vec4(haze * shade * hazeStrength, shade);
            }
"""
    }
}

/**
 * Draws the shadows in a [CloudTarget] over the terrain. The terrain is drawn once more for its exact depth: of the
 * texels around a fragment those at its own depth count, so no shadow spills over a ridge onto the ground behind it.
 */
internal class CloudShadowCompositeProgram : AbstractShaderProgram() {
    override var programSources = arrayOf(CloudTerrainProgram.VERTEX_SOURCE, FRAGMENT_SOURCE)
    override val attribBindings = arrayOf("vertexPoint")
    private var mvpMatrixId = KglUniformLocation.NONE
    private var viewportId = KglUniformLocation.NONE
    private val matrixArray = FloatArray(16)

    override fun glslVersion(dc: DrawContext) = dc.gl.glslVersion3

    override fun initProgram(dc: DrawContext) {
        super.initProgram(dc)
        mvpMatrixId = gl.getUniformLocation(program, "mvpMatrix")
        viewportId = gl.getUniformLocation(program, "viewport")
        gl.uniform1i(gl.getUniformLocation(program, "shadowTexture"), SHADOW_UNIT)
        gl.uniform1i(gl.getUniformLocation(program, "depthTexture"), DEPTH_UNIT)
    }

    fun loadModelviewProjection(matrix: Matrix4) {
        matrix.transposeToArray(matrixArray, 0)
        gl.uniformMatrix4fv(mvpMatrixId, 1, false, matrixArray, 0)
    }

    /** The viewport the target is drawn over, in pixels. */
    fun loadViewport(x: Int, y: Int, width: Int, height: Int) =
        gl.uniform4f(viewportId, x.toFloat(), y.toFloat(), width.toFloat(), height.toFloat())

    companion object {
        const val SHADOW_UNIT = 0
        const val DEPTH_UNIT = 1

        const val FRAGMENT_SOURCE = """
            precision highp float;
            precision highp int;
            uniform sampler2D shadowTexture;
            uniform highp sampler2D depthTexture;
            uniform vec4 viewport;
            out vec4 fragColor;
            void main() {
                ivec2 last = textureSize(shadowTexture, 0) - 1;
                vec2 texel = (gl_FragCoord.xy - viewport.xy) / viewport.zw * vec2(last + 1) - 0.5;
                ivec2 corner = ivec2(floor(texel));
                vec2 part = texel - floor(texel);
                float tolerance = (1.0 - gl_FragCoord.z) * 0.01 + 1.0e-7;
                vec4 sum = vec4(0.0);
                float weights = 0.0;
                for (int i = 0; i < 4; i++) {
                    ivec2 side = ivec2(i & 1, i >> 1);
                    ivec2 at = clamp(corner + side, ivec2(0), last);
                    vec2 share = mix(1.0 - part, part, vec2(side));
                    float off = abs(texelFetch(depthTexture, at, 0).r - gl_FragCoord.z);
                    float weight = (share.x * share.y + 1.0e-4) * tolerance / (tolerance + off);
                    sum += texelFetch(shadowTexture, at, 0) * weight;
                    weights += weight;
                }
                fragColor = sum / weights;
            }
        """
    }
}
