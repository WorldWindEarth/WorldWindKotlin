package earth.worldwind.layer.clouds

import earth.worldwind.draw.DrawContext
import earth.worldwind.geom.Matrix4
import earth.worldwind.geom.Vec3
import earth.worldwind.layer.atmosphere.scattering.AtmosphereParameters
import earth.worldwind.layer.atmosphere.scattering.ScatteringProgram
import earth.worldwind.util.kgl.KglUniformLocation

/**
 * Marches every view ray through the cloud shell, a spherical layer in the atmosphere's space, and draws the clouds
 * with premultiplied alpha into a [CloudTarget]. Sun and sky light on the clouds and the haze in front of them come from
 * the atmosphere's scattering tables, so the clouds follow the time of day as the sky does.
 *
 * A march ends at the terrain. The fragment's depth is that of the nearest cloud on its ray, for the sharp edge of the
 * terrain in front of it when the target is drawn over the frame.
 */
internal open class CloudProgram(parameters: AtmosphereParameters, main: String = MARCH) : ScatteringProgram() {
    override var programSources = arrayOf(VERTEX_SOURCE, fragmentSource(parameters, main))
    override val attribBindings = arrayOf("vertexPoint")
    private var inverseMvpMatrixId = KglUniformLocation.NONE
    private var driftId = KglUniformLocation.NONE
    private var turnedDriftId = KglUniformLocation.NONE
    private var noiseAtEyeId = KglUniformLocation.NONE
    private var eyeAltitudeId = KglUniformLocation.NONE
    private var shellId = KglUniformLocation.NONE
    private var shapeId = KglUniformLocation.NONE
    private var marchId = KglUniformLocation.NONE
    private var nightBrightnessId = KglUniformLocation.NONE
    private var hazeId = KglUniformLocation.NONE
    private val matrixArray = FloatArray(16)
    private val driftArray = FloatArray(9)
    private val turnedArray = FloatArray(9)
    private val noiseArray = FloatArray(NoiseScale.entries.size * 3)

    override fun initProgram(dc: DrawContext) {
        super.initProgram(dc)
        inverseMvpMatrixId = gl.getUniformLocation(program, "inverseMvpMatrix")
        driftId = gl.getUniformLocation(program, "drift")
        turnedDriftId = gl.getUniformLocation(program, "turnedDrift")
        noiseAtEyeId = gl.getUniformLocation(program, "noiseAtEye")
        eyeAltitudeId = gl.getUniformLocation(program, "eyeAltitude")
        shellId = gl.getUniformLocation(program, "shell")
        shapeId = gl.getUniformLocation(program, "shape")
        marchId = gl.getUniformLocation(program, "march")
        nightBrightnessId = gl.getUniformLocation(program, "nightBrightness")
        hazeId = gl.getUniformLocation(program, "hazeStrength")
        gl.uniform1i(gl.getUniformLocation(program, "noiseTexture"), NOISE_UNIT)
        gl.uniform1i(gl.getUniformLocation(program, "irradianceTexture"), IRRADIANCE_UNIT)
        gl.uniform1i(gl.getUniformLocation(program, "terrainTexture"), TERRAIN_UNIT)
    }

    /** The inverse of the eye-relative modelview-projection: clip space to meters from the eye. */
    fun loadInverseModelviewProjection(matrix: Matrix4) {
        matrix.transposeToArray(matrixArray, 0)
        gl.uniformMatrix4fv(inverseMvpMatrixId, 1, false, matrixArray, 0)
    }

    /**
     * The rotation that takes the globe to the noise, and the eye in the noise, in kilometers from the globe's centre,
     * whose radius is [bottomRadius].
     */
    fun loadDrift(rotation: Matrix4, eye: Vec3, bottomRadius: Double) {
        val m = rotation.m
        for (column in 0..2) for (row in 0..2) {
            driftArray[column * 3 + row] = m[row * 4 + column].toFloat()
            turnedArray[column * 3 + row] = NoiseScale.turn(row, m[column], m[4 + column], m[8 + column]).toFloat()
        }
        gl.uniformMatrix3fv(driftId, 1, false, driftArray, 0)
        gl.uniformMatrix3fv(turnedDriftId, 1, false, turnedArray, 0)
        for (scale in NoiseScale.entries) scale.lookup(eye, noiseArray, scale.ordinal * 3)
        gl.uniform3fv(noiseAtEyeId, NoiseScale.entries.size, noiseArray, 0)
        gl.uniform1f(eyeAltitudeId, (eye.magnitude - bottomRadius).toFloat())
    }

    /** The shell's bottom and top altitudes in kilometers. */
    fun loadShell(bottom: Float, top: Float) = gl.uniform2f(shellId, bottom, top)

    /** The sky's share under clouds, 0..1, and their extinction per kilometer. */
    fun loadShape(coverage: Float, extinction: Float) = gl.uniform2f(shapeId, coverage, extinction)

    /** A march's most steps, the length of the shortest in kilometers and the distance from the eye they grow from. */
    fun loadMarch(steps: Int, shortestStep: Float, growthDistance: Float) =
        gl.uniform3f(marchId, steps.toFloat(), shortestStep, growthDistance)

    /** The least brightness of the clouds, 0..1. */
    fun loadNightBrightness(brightness: Float) = gl.uniform1f(nightBrightnessId, brightness)

    /** Whether the air in front of the clouds has the light of the scattering tables, or that of the sky behind them. */
    fun loadHaze(isHazy: Boolean) = gl.uniform1f(hazeId, if (isHazy) 1f else 0f)

    companion object {
        const val NOISE_UNIT = 0
        /** The transmittance and scattering tables take units 1 and 2. */
        const val IRRADIANCE_UNIT = 3
        const val TERRAIN_UNIT = 4

        const val VERTEX_SOURCE = """
            precision highp float;
            uniform mat4 inverseMvpMatrix;
            in vec2 vertexPoint;
            out vec3 farPoint;
            void main() {
                vec4 clip = vec4(vertexPoint * 2.0 - 1.0, 1.0, 1.0);
                vec4 point = inverseMvpMatrix * clip;
                farPoint = point.xyz / point.w;
                gl_Position = clip;
            }
        """

        fun fragmentSource(parameters: AtmosphereParameters, main: String = MARCH) = """
            ${header(parameters)}
            uniform sampler3D scatteringTexture;
            uniform sampler2D irradianceTexture;
            uniform sampler3D noiseTexture;
            uniform highp sampler2D terrainTexture;
            uniform mat4 mvpMatrix;
            uniform vec3 atmosphereScale;
            // From the globe to the noise, which the wind turns around it: for lookups that are not turned and for those
            // that are. Only lookups, or the rays themselves would change by a rounding in every frame.
            uniform mat3 drift;
            uniform mat3 turnedDrift;
            // A place is kilometers from the eye, not from the globe's centre: a float holds those to half a meter, and
            // clouds on the horizon would flicker by it as they drift. So the eye's own part of each lookup of the noise
            // and its altitude come from outside, where they are exact.
            uniform vec3 noiseAtEye[${NoiseScale.entries.size}];
            uniform float eyeAltitude;
            uniform vec2 shell;
            uniform vec2 shape;
            uniform vec3 march;
            uniform float nightBrightness;
            uniform float hazeStrength;
            in vec3 farPoint;
            out vec4 fragColor;

            ${NoiseScale.entries.joinToString("\n            ") { "const float ${it.name}_TILE = ${AtmosphereParameters.f(it.tile)}; const int ${it.name} = ${it.ordinal};" }}
            // What CloudDensity gives where the weather allows no cloud at all, for a march to stride over.
            const float CLEAR_SKY = -100.0;
            // A stride through clear sky is this many times the step under a cloud cover.
            const float CLEAR_STRIDE = 2.5;
            // The share of its steps a march plans to cover its way with; the others go to the short ones in clouds.
            const float SEARCH_SHARE = 0.7;
            // The coarsest mip level that shapes the clouds: a coarser one has less cloud in it, and clouds would
            // grow as the eye comes near.
            const float SHAPE_LOD = 1.0;
            // Samples of these sizes, kilometers, go from single clouds to their mean: seen from space, a pixel is
            // larger than a cloud, and one sample of the shapes in it would be noise.
            const float MEAN_FROM = 1.0;
            const float MEAN_AT = 5.0;
            // The density that covers as much of the ground as the single clouds do under a full cover.
            const float MEAN_DENSITY = 0.015;
            // The heights in the shell that CloudShape gives clouds between: a march through the rest is for nothing.
            const float LOWEST_CLOUD = 0.04;
            const float HIGHEST_CLOUD = 0.66;
            // A march never spans more than this, kilometers: beyond, clouds are under the haze.
            const float MAX_MARCH = 400.0;
            // The steps of a march for each pixel's width of its way, and the fewest: from space a pixel is kilometers
            // wide, and more steps find nothing new but read the noise all over, which takes most of a frame.
            const float STEPS_PER_PIXEL = 2.0;
            const float FEWEST_STEPS = 14.0;
            // The octaves of SunScattering stand for a few bounces; a cloud's whiteness comes from hundreds.
            const float SUN_GAIN = 5.0;
            // The coarsest a shadow sample reads the noise, kilometers.
            const float SHADOW_FOOTPRINT = 0.3;
            // The way along a ray between samples of WideWeather, kilometers: its finest cells are 70 across.
            const float WIDE_WEATHER_SPAN = 20.0;
            // How far, kilometers, the cells of the noise are bent out of their grid: over half a cell.
            const float WARP = 1.6;
            // The way along a ray in which clouds thin out before the terrain, kilometers: more where it is seen flat.
            const float MIN_CONTACT = 0.3;
            const float MAX_CONTACT = 3.0;
            // From far off and from among the clouds. There a thin cloud that a step jumps over blinks as the eye moves.
            // The shortest step of the search for a cloud and the longest slice of one, as shares of a step in a cloud.
            const vec2 SHORTEST_SEARCH = vec2(1.5, 0.3);
            const vec2 LONGEST_SLICE = vec2(1.0, 0.5);
            // What the shortest steps of the search and those in a cloud take of the steps of a march: about what they
            // cover, or a ray that grazes a near cloud has none left for the clouds behind and they dissolve.
            const vec2 SEARCH_COST = vec2(1.0, 0.05);
            const vec2 SLICE_COST = vec2(0.5, 0.15);
            // The halvings that find the surface of a cloud, and what CloudShape has there: less is eroded away.
            const int SURFACE_STEPS = 3;
            const float SURFACE = 0.2;
            // The first slice of a cloud as a share of a step in it, and how much longer each next one is.
            const float FIRST_SLICE = 0.8;
            const float SLICE_GROWTH = 2.0;
            // What the air lets through of the light of the farthest clouds that are still drawn, and of those drawn
            // whole. Clouds on the horizon are a few rays each, blotches of the red light the air leaves them: they go
            // into its haze.
            const vec2 HAZE_FADE = vec2(0.05, 0.25);
            const float GAMMA = 2.2;
            const float GROUND_COLOR = 0.35;
            const float NOISE_TEXELS = ${CloudNoise.SIZE}.0;

            // What varies slowly from place to place.
            struct Weather {
                float cover; // where clouds may be, 0..1
                float clump; // how big the clumps they form are, 0..1
                float size;  // from small clouds, 0, to big ones, 1
                vec3 warp;   // the offset of the noise that shapes them, kilometers
            };

            float Remap(float value, float low, float high, float newLow, float newHigh) {
                return newLow + (value - low) / (high - low) * (newHigh - newLow);
            }

            float Altitude(vec3 place) {
                return eyeAltitude + dot(cameraPoint * 2.0 + place, place) / (length(cameraPoint + place) + length(cameraPoint));
            }

            // The height of a place in the shell, 0 at its bottom and 1 at its top.
            float ShellHeight(vec3 place) {
                return (Altitude(place) - shell.x) / (shell.y - shell.x);
            }

            // The place at the bottom of the shell straight below or above.
            vec3 Column(vec3 place) {
                vec3 point = cameraPoint + place;
                return place - point * ((Altitude(place) - shell.x) / length(point));
            }

            // How much of a sample of this size is the mean of the clouds in it and not a single cloud, 0..1.
            float MeanShare(float footprint) {
                return smoothstep(MEAN_FROM, MEAN_AT, footprint);
            }

            // The mip level for a sample of this size of a tile of the noise. A whole one: between two a GPU reads both,
            // and on a phone reading the noise is most of a frame.
            float Lod(float footprint, float tile) {
                float coarsest = SHAPE_LOD + max(log2(footprint / MEAN_FROM), 0.0);
                return ceil(clamp(log2(footprint * NOISE_TEXELS / tile), 0.0, coarsest));
            }

            // The same for the weather, which is smooth: a level coarser from far off, where samples are so far apart
            // in a finer one that each has to be read from memory.
            float WeatherLod(float footprint, float tile) {
                float coarsest = SHAPE_LOD + 1.0 + max(log2(footprint / MEAN_FROM), 0.0);
                return ceil(clamp(log2(footprint * NOISE_TEXELS / tile) + 1.0, 0.0, coarsest));
            }

            // Every lookup names its mip level: in a loop a GPU has no derivatives to pick one by.
            float WideWeather(vec3 place) {
                return textureLod(noiseTexture, noiseAtEye[SYSTEM] + drift * place / SYSTEM_TILE, 0.0).r * 0.25 +
                    textureLod(noiseTexture, noiseAtEye[WEATHER] + turnedDrift * place / WEATHER_TILE, 0.0).r * 0.25;
            }

            // At half coverage, half of the noise is above the threshold.
            Weather WeatherAt(vec3 place, float wide_weather, float footprint) {
                float patch_lod = ceil(max(log2(footprint * NOISE_TEXELS / PATCH_TILE), 0.0));
                vec4 field = textureLod(
                    noiseTexture, noiseAtEye[FIELD] + turnedDrift * place / FIELD_TILE, WeatherLod(footprint, FIELD_TILE));
                float noise = wide_weather + field.r * 0.25 +
                    textureLod(noiseTexture, noiseAtEye[PATCH] + drift * place / PATCH_TILE, patch_lod).r * 0.25;
                float threshold = 0.5 + (0.5 - shape.x) * 0.6;
                Weather weather = Weather(smoothstep(threshold - 0.08, threshold + 0.16, noise), 0.5, 0.5, vec3(0.0));
                if (weather.cover <= 0.0 || footprint >= MEAN_AT) return weather;
                vec4 clump = textureLod(
                    noiseTexture, noiseAtEye[CLUMP] + turnedDrift * place / CLUMP_TILE, WeatherLod(footprint, CLUMP_TILE));
                weather.clump = clump.r;
                weather.size = smoothstep(0.3, 0.7, field.g * 0.6 + clump.r * 0.4);
                weather.warp = (vec3(clump.g, field.b, field.g) - 0.5) * 2.0 * WARP;
                return weather;
            }

            // The mean density of the clouds at height in a place with this cover.
            float MeanDensity(float cover, float height) {
                return smoothstep(0.1, 0.7, cover) * MEAN_DENSITY * (1.0 - smoothstep(0.3, HIGHEST_CLOUD, height));
            }

            // The density of a single cloud before its edges are eroded, up to 1; below 0 outside of it: the less,
            // the farther it is, at most about a kilometer for each 1.
            float CloudShape(vec3 place, Weather weather, float height, float footprint) {
                vec4 noise = textureLod(
                    noiseTexture, noiseAtEye[CLOUD] + (drift * place + weather.warp) / CLOUD_TILE, Lod(footprint, CLOUD_TILE));
                // Cells of 2.7 km make the big clouds, of half and a quarter of it the small ones.
                float billows = noise.r * 0.3 +
                    mix(noise.b * 0.45 + noise.a * 0.25, noise.g * 0.5 + noise.b * 0.2, weather.size);
                // Flat bases and rounded tops, taller where clouds are big, the cover thick and the billows strong.
                float top = mix(0.45, 1.0, weather.cover * billows) * mix(0.7, 1.0, weather.size);
                // Bases hang lower under big clumps than under small ones.
                float base = (1.0 - weather.clump) * 0.12;
                float profile = smoothstep(base, base + 0.07, height) * (1.0 - smoothstep(top * 0.55, top, height));
                // Scattered small clouds under a thin cover, a broken deck under a thick one: never a closed sheet,
                // which from below is one grey smear. Clumps make neighbours differ in size.
                float gap = clamp(max(mix(0.72, 0.3, weather.cover), 0.5) + (0.5 - weather.clump) * 0.4, 0.1, 0.9);
                float density = min((billows * profile - gap) / (1.0 - gap) * 2.5, 1.0);
                // It falls off faster around small clouds, which a march must not jump over.
                return density < 0.0 ? density * mix(0.3, 1.0, weather.size) : density;
            }

            // The density of the clouds at a place, 0..1, or below 0 outside them, as CloudShape has it, and CLEAR_SKY
            // where there are none. footprint is the size of what the sample stands for; weather is that there.
            float CloudDensity(vec3 place, float wide_weather, float footprint, out Weather weather) {
                weather = Weather(0.0, 0.0, 0.0, vec3(0.0));
                float height = ShellHeight(place);
                if (height <= LOWEST_CLOUD || height >= HIGHEST_CLOUD) return CLEAR_SKY;
                // The same all the way up, so clouds stand upright.
                weather = WeatherAt(Column(place), wide_weather, footprint);
                if (weather.cover <= 0.0) return CLEAR_SKY;

                float mean_share = MeanShare(footprint);
                float mean = mean_share * MeanDensity(weather.cover, height);
                if (mean_share >= 1.0) return mean;
                float density = CloudShape(place, weather, height, footprint);
                if (density <= 0.0) return mean > 0.0 ? mean : density;

                float detail_lod = ceil(log2(max(footprint * NOISE_TEXELS / DETAIL_TILE, 1.0)));
                vec3 detail = textureLod(noiseTexture, noiseAtEye[DETAIL] + turnedDrift * place / DETAIL_TILE, detail_lod).gba;
                float erosion = detail.r * 0.625 + detail.g * 0.25 + detail.b * 0.125;
                // Wisps at the base, billows at the top.
                erosion = mix(erosion, 1.0 - erosion, clamp(height * 4.0, 0.0, 1.0));
                return clamp(Remap(density, erosion * 0.7, 1.0, 0.0, 1.0), 0.0, 1.0) * (1.0 - mean_share) + mean;
            }

            float HenyeyGreenstein(float g, float nu) {
                return (1.0 - g * g) / (4.0 * PI * pow(1.0 + g * g - 2.0 * g * nu, 1.5));
            }

            // The optical depth of the clouds from a place towards the sun, in steps that grow with the distance.
            // footprint is the size of what the place stands for: the steps are no finer than it. The weather is that
            // there all the way, a few kilometers: looking it up for every step takes most of a frame.
            float OpticalDepthToSun(vec3 place, Weather weather, float footprint) {
                float mean_share = MeanShare(footprint);
                float depth = 0.0;
                float step_length = max(0.08, min(footprint, MEAN_FROM) * 0.5);
                float distance_to_sample = 0.0;
                for (int i = 0; i < 5; i++) {
                    distance_to_sample += step_length * 0.5;
                    // A long step still reads the noise sharp enough to find clouds in it: blurred to the step, they vanish.
                    float sample_footprint = max(min(step_length, SHADOW_FOOTPRINT), footprint);
                    vec3 towards_sun = place + sunDirection * distance_to_sample;
                    float height = ShellHeight(towards_sun);
                    if (height >= HIGHEST_CLOUD) break;
                    float density = 0.0;
                    if (mean_share < 1.0) density = max(CloudShape(towards_sun, weather, height, sample_footprint), 0.0);
                    depth += mix(density, MeanDensity(weather.cover, height), mean_share) * step_length;
                    distance_to_sample += step_length * 0.5;
                    step_length *= 2.0;
                }
                return depth * shape.y;
            }

            // The same through the mean of the clouds alone, without a lookup: it fills most of the sky before single
            // clouds are gone from it. Half of the way to the top stands for how it thins out there.
            float MeanDepthToSun(Weather weather, float height, float mu_s) {
                float way_up = (HIGHEST_CLOUD - height) * (shell.y - shell.x) * 0.5;
                return MeanDensity(weather.cover, height) * way_up / max(mu_s, 0.2) * shape.y;
            }

            // Sun light scattered towards the eye after any number of bounces: each octave stands for more
            // bounces, with less extinction, less energy and a rounder phase function.
            vec3 SunScattering(vec3 sun_irradiance, float optical_depth, float nu, float mu_s) {
                vec3 scattering = vec3(0.0);
                float attenuation = 1.0;
                float energy = 1.0;
                float eccentricity = 1.0;
                // What bounces around in a cloud deck comes in through its top, which a low sun lights little.
                float diffuse = clamp(0.3 + 1.5 * mu_s, 0.3, 1.0);
                for (int i = 0; i < 4; i++) {
                    float phase = mix(HenyeyGreenstein(-0.3 * eccentricity, nu), HenyeyGreenstein(0.8 * eccentricity, nu), 0.7);
                    scattering += sun_irradiance * (energy * phase * exp(-optical_depth * attenuation));
                    if (i == 0) energy *= diffuse;
                    attenuation *= 0.4;
                    energy *= 0.6;
                    eccentricity *= 0.5;
                }
                return scattering;
            }

            // The part of a ray among the clouds, from a point at this altitude: false when there is none. A ray from
            // above the clouds' bases that dips under them and misses the ground comes up among the clouds again:
            // gap is the way under the bases, from its start to its end, and empty for any other ray.
            bool ShellSegment(vec3 camera, float altitude, vec3 direction, out float start, out float end, out vec2 gap) {
                gap = vec2(0.0);
                float bottom = BOTTOM_RADIUS + mix(shell.x, shell.y, LOWEST_CLOUD);
                float top = BOTTOM_RADIUS + mix(shell.x, shell.y, HIGHEST_CLOUD);
                float r = length(camera);
                float b = dot(camera, direction);
                // Squares of half the ray's way inside of each sphere. Written out, they lose it in rounding, from near by
                // unless heights stand for radii and from afar unless the ray's distance from the centre does.
                vec3 spheres = vec3(BOTTOM_RADIUS, bottom, top);
                vec3 nearest = camera - b * direction;
                vec3 above = vec3(altitude) - vec3(0.0, mix(vec2(shell.x), vec2(shell.y), vec2(LOWEST_CLOUD, HIGHEST_CLOUD)));
                vec3 inside = abs(b) < 1000.0 ? b * b - above * (r + spheres) : spheres * spheres - dot(nearest, nearest);
                float ground = inside.x;
                float inner = inside.y;
                float outer = inside.z;
                if (r < bottom) {
                    // Below the clouds: up through the shell, unless the ground is in the way.
                    if (b < 0.0 && ground >= 0.0) return false;
                    start = -b + sqrt(inner);
                    end = -b + sqrt(outer);
                } else if (r <= top) {
                    start = 0.0;
                    end = -b + sqrt(outer);
                } else {
                    if (b >= 0.0 || outer < 0.0) return false;
                    start = -b - sqrt(outer);
                    end = -b + sqrt(outer);
                }
                if (r >= bottom && b < 0.0 && inner >= 0.0) {
                    if (ground >= 0.0) end = -b - sqrt(inner);
                    else gap = vec2(-b - sqrt(inner), -b + sqrt(inner));
                }
                end = min(end, start + MAX_MARCH);
                return end > start;
            }

            // Meters along ray to the terrain with this depth.
            float DistanceToDepth(vec3 ray, float depth) {
                if (depth >= 1.0) return 1.0e12;
                // The point of the ray with that depth, from its clip coordinates: (along * t + eye).z / .w.
                vec4 along = mvpMatrix * vec4(ray, 0.0);
                vec4 eye = mvpMatrix[3];
                float ndc = depth * 2.0 - 1.0;
                float slope = ndc * along.w - along.z;
                return abs(slope) > 0.0 ? max((eye.z - ndc * eye.w) / slope, 0.0) : 1.0e12;
            }

            // Meters along ray to the nearest and the farthest terrain of the pixels around. A march goes to the
            // farthest: where a ridge ends within this pixel, the clouds behind it are still drawn, and the frame's
            // own depth cuts them at the ridge.
            vec2 TerrainDistance(vec3 ray) {
                ivec2 pixel = ivec2(gl_FragCoord.xy);
                ivec2 last = textureSize(terrainTexture, 0) - 1;
                vec2 depth = vec2(1.0, 0.0);
                for (int x = -1; x <= 1; x++) {
                    for (int y = -1; y <= 1; y++) {
                        float tap = texelFetch(terrainTexture, clamp(pixel + ivec2(x, y), ivec2(0), last), 0).r;
                        depth = vec2(min(depth.x, tap), max(depth.y, tap));
                    }
                }
                return vec2(DistanceToDepth(ray, depth.x), DistanceToDepth(ray, depth.y));
            }

            // What to blend with the frame for a cloud of this color. The frame holds colors for the screen, and light does
            // not add up in those: blended as they are, the ground would show through a bright cloud as a grain. This
            // gives what light does, exactly over GROUND_COLOR and nearly so over others.
            vec4 OverGround(vec3 color, float opacity) {
                vec3 light = pow(color, vec3(GAMMA)) * opacity + pow(GROUND_COLOR, GAMMA) * (1.0 - opacity);
                vec3 mixed = pow(light, vec3(1.0 / GAMMA));
                // An opaque cloud at night is black, and nothing may be divided by that.
                float brightness = max(dot(mixed, vec3(1.0 / 3.0)), 1.0e-3);
                float ground_share = (1.0 - opacity) * pow(GROUND_COLOR / brightness, GAMMA - 1.0);
                ground_share = min(ground_share, 1.0);
                return vec4(max(mixed - GROUND_COLOR * ground_share, 0.0), 1.0 - ground_share);
            }
            $main
        """.trimIndent()

        private const val MARCH = """
            void main() {
                vec3 ray = normalize(farPoint);
                vec3 scaled_ray = ray * atmosphereScale;
                float kilometers_per_meter = length(scaled_ray);
                vec3 direction = scaled_ray / kilometers_per_meter;
                vec3 camera = cameraPoint;
                // Before any discard: after one, derivatives are undefined.
                float pixel_angle = length(fwidth(ray));

                float start = 0.0;
                float end = 0.0;
                vec2 gap;
                if (!ShellSegment(camera, eyeAltitude, direction, start, end, gap)) discard;

                // The steps do not depend on where the terrain is, or clouds in front of a ridge would change at it.
                vec2 terrain = TerrainDistance(ray) * kilometers_per_meter;
                float stop = min(end, terrain.y);
                if (stop <= start) discard;
                // Clouds thin out towards the ground they touch, or the frame's depth would cut ragged holes in them.
                float contact = clamp((terrain.y - terrain.x) * 2.0, MIN_CONTACT, MAX_CONTACT);

                // From among the clouds a ray runs along their layer, and has far more of them to find.
                float among = 1.0 - smoothstep(0.0, 10.0, start);
                float steps = march.x * mix(1.0, 1.5, among);
                float shortest_search = mix(SHORTEST_SEARCH.x, SHORTEST_SEARCH.y, among);
                float longest_slice = mix(LONGEST_SLICE.x, LONGEST_SLICE.y, among);
                float search_cost = mix(SEARCH_COST.x, SEARCH_COST.y, among);
                float slice_cost = mix(SLICE_COST.x, SLICE_COST.y, among);
                // Steps grow with the distance from the eye, so near clouds get the detail, and just as fast as it
                // takes to reach the end with them.
                // The way under the clouds' bases takes no steps: counted in, it would leave the clouds beyond it a few
                // long ones, and they would be one flat sheet.
                float marched = end - start;
                float planned = log((end + march.z) / (start + march.z));
                float beyond_gap = 0.0;
                if (gap.y > gap.x) {
                    marched = gap.x - start + max(end - gap.y, 0.0);
                    beyond_gap = max(log((end + march.z) / (gap.y + march.z)), 0.0);
                    planned = log((gap.x + march.z) / (start + march.z)) + beyond_gap;
                }
                float pixel_width = max(start * pixel_angle, 1.0e-3);
                steps = min(steps, max(marched / pixel_width * STEPS_PER_PIXEL, FEWEST_STEPS));
                float growth = planned / (steps * SEARCH_SHARE);
                float longest_stride = marched / 8.0;
                float t = start;
                float step_length = march.y;
                float nu = dot(direction, sunDirection);
                vec3 radiance = vec3(0.0);
                float transmittance = 1.0;
                float front = -1.0;
                float mean_distance = 0.0;
                bool in_cloud = false;
                float slice = 0.0;
                float sampled = start;
                float wide_from = -1.0e12;
                vec2 wide = vec2(0.0);
                for (float i = 0.0; i < steps && transmittance > 0.02 && t < stop; t += step_length) {
                    // Under the clouds' bases there is nothing to find: on to where the ray comes up among them again.
                    if (t > gap.x && t < gap.y) {
                        t = gap.y;
                        if (t >= stop) break;
                        sampled = t;
                        in_cloud = false;
                    }
                    float distance_grown = t + march.z;
                    float covered_step = max(march.y, distance_grown * growth);
                    float cloud_step = max(covered_step * 0.3, march.y * 0.5);
                    // Short steps put a march behind: what each of those left has to cover, to still reach the end.
                    float left = t < gap.x
                        ? log((gap.x + march.z) / distance_grown) + beyond_gap
                        : log(max((end + march.z) / distance_grown, 1.0));
                    float catch_up = distance_grown * left / max(steps - i, 1.0);
                    covered_step = max(covered_step, catch_up);
                    step_length = covered_step;
                    i += in_cloud ? slice_cost : 1.0;
                    vec3 place = direction * t;
                    // The same detail whatever the step, or a cloud found by a long one is not there for a short.
                    float footprint = max(cloud_step * 0.5, t * pixel_angle);
                    if (t > wide_from + WIDE_WEATHER_SPAN) {
                        wide_from = t;
                        wide = vec2(WideWeather(place), WideWeather(place + direction * WIDE_WEATHER_SPAN));
                    }
                    float wide_weather = mix(wide.x, wide.y, (t - wide_from) / WIDE_WEATHER_SPAN);
                    Weather weather;
                    float density = CloudDensity(place, wide_weather, footprint, weather);
                    if (density <= 0.0) {
                        sampled = t;
                        in_cloud = false;
                        if (density == CLEAR_SKY) {
                            step_length = max(min(covered_step * CLEAR_STRIDE, longest_stride), covered_step);
                        } else {
                            // No farther than to the next cloud: jumped over, a small one would blink as the eye moves.
                            float shortest = max(cloud_step * shortest_search, i < steps * 0.75 ? 0.0 : catch_up);
                            step_length = clamp(-density, shortest, max(covered_step, shortest));
                            i -= (1.0 - search_cost) * (1.0 - min(step_length / covered_step, 1.0));
                        }
                        continue;
                    }
                    if (!in_cloud) {
                        in_cloud = true;
                        // The surface of the cloud is between the last two samples. Clouds are so dense that a march
                        // from anywhere else would show its own steps as a grain. The weather is that of this sample.
                        float outside = -0.2;
                        float inside = 0.2;
                        for (int j = 0; j < SURFACE_STEPS && t > sampled; j++) {
                            float middle = (sampled + t) * 0.5;
                            vec3 there = direction * middle;
                            float excess = CloudShape(there, weather, ShellHeight(there), footprint) - SURFACE;
                            if (excess > 0.0) {
                                t = middle;
                                inside = excess;
                            } else {
                                sampled = middle;
                                outside = excess;
                            }
                        }
                        t = mix(sampled, t, outside / (outside - inside));
                        // Each slice of the cloud is sampled in its middle.
                        slice = max(cloud_step * longest_slice * FIRST_SLICE, march.y * 0.5);
                        step_length = slice * 0.5;
                        continue;
                    }
                    sampled = t;
                    if (front < 0.0) front = t;

                    vec3 point = camera + place;
                    float r = length(point);
                    float mu_s = dot(point, sunDirection) / r;
                    float height = clamp(ShellHeight(place), 0.0, 1.0);
                    vec3 sun_irradiance = SOLAR_IRRADIANCE * GetTransmittanceToSun(transmittanceTexture, r, mu_s);
                    vec3 sky_irradiance = GetIrradiance(irradianceTexture, r, mu_s);
                    // The sky lights a cloud from above and the lit ground from below, both without direction: a
                    // thick white cloud sends back what falls on it, as a matte surface does.
                    vec3 ground_irradiance = (sun_irradiance * max(mu_s, 0.0) + sky_irradiance) * GROUND_ALBEDO;
                    vec3 ambient = (sky_irradiance * mix(0.25, 1.0, height) + ground_irradiance * (1.0 - height) * 0.6) * (0.7 / PI);
                    // Sky light reaches the inside of a cloud as little as sun light does.
                    bool is_mean = density <= MeanShare(footprint) * MeanDensity(weather.cover, height) * 1.001;
                    float depth_to_sun = is_mean
                        ? MeanDepthToSun(weather, height, mu_s) : OpticalDepthToSun(place, weather, footprint);
                    ambient *= mix(0.35, 1.0, exp(-depth_to_sun * 0.25));
                    vec3 source = SunScattering(sun_irradiance, depth_to_sun, nu, mu_s) * SUN_GAIN + ambient;

                    // The light of a step with constant density, integrated along it.
                    float extinction = density * shape.y * clamp((terrain.y - t) / contact, 0.0, 1.0);
                    float step_transmittance = exp(-extinction * min(slice, stop - t + slice * 0.5));
                    float next_slice = min(slice * SLICE_GROWTH, max(cloud_step * longest_slice, slice));
                    step_length = (slice + next_slice) * 0.5;
                    slice = next_slice;
                    float share = transmittance * (1.0 - step_transmittance);
                    radiance += source * share;
                    mean_distance += t * share;
                    transmittance *= step_transmittance;
                }
                float opacity = 1.0 - transmittance;
                if (front < 0.0 || opacity < 0.004) discard;

                // The air between the eye and the clouds dims them and adds its own light: up to the mean of what is
                // seen, or a wisp near the eye would take the haze off the clouds behind it.
                mean_distance /= opacity;
                vec3 air_transmittance;
                vec3 air_radiance = GetSkyRadianceToPoint(
                    transmittanceTexture, scatteringTexture, ClampToAtmosphere(camera), direction, mean_distance, sunDirection,
                    air_transmittance);
                if (hazeStrength > 0.0) {
                    radiance = radiance * air_transmittance + air_radiance * opacity;
                    float clearness = dot(air_transmittance, vec3(1.0 / 3.0));
                    float fade = smoothstep(HAZE_FADE.x, HAZE_FADE.y, clearness);
                    radiance *= fade;
                    opacity *= fade;
                } else {
                    // Another atmosphere's air has another color. In front of the sky, far clouds let that through. The
                    // ground has no haze to let through: there they get one without a color.
                    float clearness = dot(air_transmittance, vec3(1.0 / 3.0));
                    float horizon = HorizonCosine(length(ClampToAtmosphere(camera)));
                    float over_sky = smoothstep(horizon - 0.05, horizon, dot(camera, direction) / length(camera));
                    radiance = radiance * clearness + vec3(dot(air_radiance, vec3(1.0 / 3.0)) * opacity * (1.0 - over_sky));
                    opacity *= mix(1.0, clearness, over_sky);
                }
                vec3 color = max(Gamma(ToneMap(radiance / max(opacity, 1.0e-4), exposure)), vec3(nightBrightness));
                fragColor = OverGround(color, opacity);

                vec4 clip = mvpMatrix * vec4(ray * (front / kilometers_per_meter), 1.0);
                gl_FragDepth = clip.w > 0.0 ? clamp(clip.z / clip.w * 0.5 + 0.5, 0.0, 0.9999999) : 0.0;
            }
        """
    }
}
