/*
 * GLSL adapted from ebruneton/precomputed_atmospheric_scattering (functions.glsl), BSD-3-Clause,
 * Copyright (c) 2017 Eric Bruneton.
 */
package earth.worldwind.layer.atmosphere.scattering

import earth.worldwind.layer.atmosphere.scattering.AtmosphereParameters.Companion.IRRADIANCE_HEIGHT
import earth.worldwind.layer.atmosphere.scattering.AtmosphereParameters.Companion.IRRADIANCE_WIDTH
import earth.worldwind.layer.atmosphere.scattering.AtmosphereParameters.Companion.SCATTERING_MU_SIZE
import earth.worldwind.layer.atmosphere.scattering.AtmosphereParameters.Companion.SCATTERING_MU_S_SIZE
import earth.worldwind.layer.atmosphere.scattering.AtmosphereParameters.Companion.SCATTERING_NU_SIZE
import earth.worldwind.layer.atmosphere.scattering.AtmosphereParameters.Companion.SCATTERING_R_SIZE
import earth.worldwind.layer.atmosphere.scattering.AtmosphereParameters.Companion.TRANSMITTANCE_HEIGHT
import earth.worldwind.layer.atmosphere.scattering.AtmosphereParameters.Companion.TRANSMITTANCE_WIDTH

/**
 * GLSL ES 3.0 source of the scattering model, in three parts: [lookups], the table mappings and lookups every shader
 * needs; [PRECOMPUTE], the integrals that fill the tables; [RUNTIME], what the sky and the ground evaluate per
 * fragment. Shader sources must stay ASCII.
 *
 * Conventions, as in the reference: `r` is the distance to the planet centre, `mu` the cosine of the view zenith
 * angle, `mu_s` of the sun zenith angle, `nu` of the angle between the view ray and the sun.
 */
internal object ScatteringGlsl {
    const val PRECISION = """
        precision highp float;
        precision highp int;
        precision highp sampler2D;
        precision highp sampler3D;
    """

    fun lookups(parameters: AtmosphereParameters) = parameters.glsl() + LOOKUPS

    private val LOOKUPS = """

        const float PI = 3.14159265358979323846;
        const int TRANSMITTANCE_WIDTH = $TRANSMITTANCE_WIDTH;
        const int TRANSMITTANCE_HEIGHT = $TRANSMITTANCE_HEIGHT;
        const int IRRADIANCE_WIDTH = $IRRADIANCE_WIDTH;
        const int IRRADIANCE_HEIGHT = $IRRADIANCE_HEIGHT;
        const int SCATTERING_R_SIZE = $SCATTERING_R_SIZE;
        const int SCATTERING_MU_SIZE = $SCATTERING_MU_SIZE;
        const int SCATTERING_MU_S_SIZE = $SCATTERING_MU_S_SIZE;
        const int SCATTERING_NU_SIZE = $SCATTERING_NU_SIZE;

        float ClampCosine(float mu) { return clamp(mu, -1.0, 1.0); }
        float ClampDistance(float d) { return max(d, 0.0); }
        float ClampRadius(float r) { return clamp(r, BOTTOM_RADIUS, TOP_RADIUS); }
        float SafeSqrt(float a) { return sqrt(max(a, 0.0)); }

        float DistanceToTopAtmosphereBoundary(float r, float mu) {
            float discriminant = r * r * (mu * mu - 1.0) + TOP_RADIUS * TOP_RADIUS;
            return ClampDistance(-r * mu + SafeSqrt(discriminant));
        }

        float DistanceToBottomAtmosphereBoundary(float r, float mu) {
            float discriminant = r * r * (mu * mu - 1.0) + BOTTOM_RADIUS * BOTTOM_RADIUS;
            return ClampDistance(-r * mu - SafeSqrt(discriminant));
        }

        bool RayIntersectsGround(float r, float mu) {
            return mu < 0.0 && r * r * (mu * mu - 1.0) + BOTTOM_RADIUS * BOTTOM_RADIUS >= 0.0;
        }

        float GetTextureCoordFromUnitRange(float x, int texture_size) {
            return 0.5 / float(texture_size) + x * (1.0 - 1.0 / float(texture_size));
        }

        float GetUnitRangeFromTextureCoord(float u, int texture_size) {
            return (u - 0.5 / float(texture_size)) / (1.0 - 1.0 / float(texture_size));
        }

        vec2 GetTransmittanceTextureUvFromRMu(float r, float mu) {
            float H = sqrt(TOP_RADIUS * TOP_RADIUS - BOTTOM_RADIUS * BOTTOM_RADIUS);
            float rho = SafeSqrt(r * r - BOTTOM_RADIUS * BOTTOM_RADIUS);
            float d = DistanceToTopAtmosphereBoundary(r, mu);
            float d_min = TOP_RADIUS - r;
            float d_max = rho + H;
            float x_mu = (d - d_min) / (d_max - d_min);
            float x_r = rho / H;
            return vec2(GetTextureCoordFromUnitRange(x_mu, TRANSMITTANCE_WIDTH),
                        GetTextureCoordFromUnitRange(x_r, TRANSMITTANCE_HEIGHT));
        }

        vec3 GetTransmittanceToTopAtmosphereBoundary(sampler2D transmittance_texture, float r, float mu) {
            return texture(transmittance_texture, GetTransmittanceTextureUvFromRMu(r, mu)).rgb;
        }

        vec3 GetTransmittance(sampler2D transmittance_texture, float r, float mu, float d, bool ray_r_mu_intersects_ground) {
            float r_d = ClampRadius(sqrt(d * d + 2.0 * r * mu * d + r * r));
            float mu_d = ClampCosine((r * mu + d) / r_d);
            if (ray_r_mu_intersects_ground) {
                return min(GetTransmittanceToTopAtmosphereBoundary(transmittance_texture, r_d, -mu_d) /
                           GetTransmittanceToTopAtmosphereBoundary(transmittance_texture, r, -mu), vec3(1.0));
            } else {
                return min(GetTransmittanceToTopAtmosphereBoundary(transmittance_texture, r, mu) /
                           GetTransmittanceToTopAtmosphereBoundary(transmittance_texture, r_d, mu_d), vec3(1.0));
            }
        }

        const float HORIZON_MARGIN = 0.004;

        float HorizonCosine(float r) {
            return -sqrt(max(1.0 - BOTTOM_RADIUS * BOTTOM_RADIUS / (r * r), 0.0));
        }

        vec3 GetTransmittanceToSun(sampler2D transmittance_texture, float r, float mu_s) {
            float sin_theta_h = BOTTOM_RADIUS / r;
            float cos_theta_h = -sqrt(max(1.0 - sin_theta_h * sin_theta_h, 0.0));
            return GetTransmittanceToTopAtmosphereBoundary(transmittance_texture, r, mu_s) *
                smoothstep(-sin_theta_h * SUN_ANGULAR_RADIUS, sin_theta_h * SUN_ANGULAR_RADIUS, mu_s - cos_theta_h);
        }

        float RayleighPhaseFunction(float nu) {
            return 3.0 / (16.0 * PI) * (1.0 + nu * nu);
        }

        float MiePhaseFunction(float g, float nu) {
            float k = 3.0 / (8.0 * PI) * (1.0 - g * g) / (2.0 + g * g);
            return k * (1.0 + nu * nu) / pow(1.0 + g * g - 2.0 * g * nu, 1.5);
        }

        vec4 GetScatteringTextureUvwzFromRMuMuSNu(float r, float mu, float mu_s, float nu, bool ray_r_mu_intersects_ground) {
            float H = sqrt(TOP_RADIUS * TOP_RADIUS - BOTTOM_RADIUS * BOTTOM_RADIUS);
            float rho = SafeSqrt(r * r - BOTTOM_RADIUS * BOTTOM_RADIUS);
            float u_r = GetTextureCoordFromUnitRange(rho / H, SCATTERING_R_SIZE);
            float r_mu = r * mu;
            float discriminant = r_mu * r_mu - r * r + BOTTOM_RADIUS * BOTTOM_RADIUS;
            float u_mu;
            if (ray_r_mu_intersects_ground) {
                float d = -r_mu - SafeSqrt(discriminant);
                float d_min = r - BOTTOM_RADIUS;
                float d_max = rho;
                u_mu = 0.5 - 0.5 * GetTextureCoordFromUnitRange(
                    d_max == d_min ? 0.0 : (d - d_min) / (d_max - d_min), SCATTERING_MU_SIZE / 2);
            } else {
                float d = -r_mu + SafeSqrt(discriminant + H * H);
                float d_min = TOP_RADIUS - r;
                float d_max = rho + H;
                u_mu = 0.5 + 0.5 * GetTextureCoordFromUnitRange((d - d_min) / (d_max - d_min), SCATTERING_MU_SIZE / 2);
            }
            float d = DistanceToTopAtmosphereBoundary(BOTTOM_RADIUS, mu_s);
            float d_min = TOP_RADIUS - BOTTOM_RADIUS;
            float d_max = H;
            float a = (d - d_min) / (d_max - d_min);
            float D = DistanceToTopAtmosphereBoundary(BOTTOM_RADIUS, MU_S_MIN);
            float A = (D - d_min) / (d_max - d_min);
            float u_mu_s = GetTextureCoordFromUnitRange(max(1.0 - a / A, 0.0) / (1.0 + a), SCATTERING_MU_S_SIZE);
            float u_nu = (nu + 1.0) / 2.0;
            return vec4(u_nu, u_mu_s, u_mu, u_r);
        }

        // The four-dimensional table is a 3D texture: nu and mu_s share its width, so nu is interpolated by hand.
        vec4 GetScattering(sampler3D scattering_texture, float r, float mu, float mu_s, float nu, bool ray_r_mu_intersects_ground) {
            vec4 uvwz = GetScatteringTextureUvwzFromRMuMuSNu(r, mu, mu_s, nu, ray_r_mu_intersects_ground);
            float tex_coord_x = uvwz.x * float(SCATTERING_NU_SIZE - 1);
            float tex_x = floor(tex_coord_x);
            float lerp = tex_coord_x - tex_x;
            vec3 uvw0 = vec3((tex_x + uvwz.y) / float(SCATTERING_NU_SIZE), uvwz.z, uvwz.w);
            vec3 uvw1 = vec3((tex_x + 1.0 + uvwz.y) / float(SCATTERING_NU_SIZE), uvwz.z, uvwz.w);
            return texture(scattering_texture, uvw0) * (1.0 - lerp) + texture(scattering_texture, uvw1) * lerp;
        }

        vec2 GetIrradianceTextureUvFromRMuS(float r, float mu_s) {
            float x_r = (r - BOTTOM_RADIUS) / (TOP_RADIUS - BOTTOM_RADIUS);
            float x_mu_s = mu_s * 0.5 + 0.5;
            return vec2(GetTextureCoordFromUnitRange(x_mu_s, IRRADIANCE_WIDTH),
                        GetTextureCoordFromUnitRange(clamp(x_r, 0.0, 1.0), IRRADIANCE_HEIGHT));
        }

        vec3 GetIrradiance(sampler2D irradiance_texture, float r, float mu_s) {
            return texture(irradiance_texture, GetIrradianceTextureUvFromRMuS(r, mu_s)).rgb;
        }
    """.trimIndent()

    /** The integrals of the precomputation. Each kernel's `main` is in [ScatteringKernel]. */
    val PRECOMPUTE = """

        float ComputeOpticalLengthToTopAtmosphereBoundary(int profile, float r, float mu) {
            const int SAMPLE_COUNT = 500;
            float dx = DistanceToTopAtmosphereBoundary(r, mu) / float(SAMPLE_COUNT);
            float result = 0.0;
            for (int i = 0; i <= SAMPLE_COUNT; ++i) {
                float d_i = float(i) * dx;
                float altitude = sqrt(d_i * d_i + 2.0 * r * mu * d_i + r * r) - BOTTOM_RADIUS;
                float y_i = profile == 0 ? RayleighDensity(altitude) : (profile == 1 ? MieDensity(altitude) : AbsorptionDensity(altitude));
                float weight_i = i == 0 || i == SAMPLE_COUNT ? 0.5 : 1.0;
                result += y_i * weight_i * dx;
            }
            return result;
        }

        vec3 ComputeTransmittanceToTopAtmosphereBoundary(float r, float mu) {
            return exp(-(
                RAYLEIGH_SCATTERING * ComputeOpticalLengthToTopAtmosphereBoundary(0, r, mu) +
                vec3(MIE_EXTINCTION) * ComputeOpticalLengthToTopAtmosphereBoundary(1, r, mu) +
                ABSORPTION_EXTINCTION * ComputeOpticalLengthToTopAtmosphereBoundary(2, r, mu)));
        }

        void GetRMuFromTransmittanceTextureUv(vec2 uv, out float r, out float mu) {
            float x_mu = GetUnitRangeFromTextureCoord(uv.x, TRANSMITTANCE_WIDTH);
            float x_r = GetUnitRangeFromTextureCoord(uv.y, TRANSMITTANCE_HEIGHT);
            float H = sqrt(TOP_RADIUS * TOP_RADIUS - BOTTOM_RADIUS * BOTTOM_RADIUS);
            float rho = H * x_r;
            r = sqrt(rho * rho + BOTTOM_RADIUS * BOTTOM_RADIUS);
            float d_min = TOP_RADIUS - r;
            float d_max = rho + H;
            float d = d_min + x_mu * (d_max - d_min);
            mu = d == 0.0 ? 1.0 : (H * H - rho * rho - d * d) / (2.0 * r * d);
            mu = ClampCosine(mu);
        }

        void GetRMuSFromIrradianceTextureUv(vec2 uv, out float r, out float mu_s) {
            float x_mu_s = GetUnitRangeFromTextureCoord(uv.x, IRRADIANCE_WIDTH);
            float x_r = GetUnitRangeFromTextureCoord(uv.y, IRRADIANCE_HEIGHT);
            r = BOTTOM_RADIUS + x_r * (TOP_RADIUS - BOTTOM_RADIUS);
            mu_s = ClampCosine(2.0 * x_mu_s - 1.0);
        }

        vec3 ComputeDirectIrradiance(sampler2D transmittance_texture, float r, float mu_s) {
            float alpha_s = SUN_ANGULAR_RADIUS;
            float average_cosine_factor = mu_s < -alpha_s ? 0.0 :
                (mu_s > alpha_s ? mu_s : (mu_s + alpha_s) * (mu_s + alpha_s) / (4.0 * alpha_s));
            return SOLAR_IRRADIANCE * GetTransmittanceToTopAtmosphereBoundary(transmittance_texture, r, mu_s) * average_cosine_factor;
        }

        float DistanceToNearestAtmosphereBoundary(float r, float mu, bool ray_r_mu_intersects_ground) {
            return ray_r_mu_intersects_ground ? DistanceToBottomAtmosphereBoundary(r, mu) : DistanceToTopAtmosphereBoundary(r, mu);
        }

        void ComputeSingleScattering(
            sampler2D transmittance_texture, float r, float mu, float mu_s, float nu, bool ray_r_mu_intersects_ground,
            out vec3 rayleigh, out vec3 mie
        ) {
            const int SAMPLE_COUNT = 50;
            float dx = DistanceToNearestAtmosphereBoundary(r, mu, ray_r_mu_intersects_ground) / float(SAMPLE_COUNT);
            vec3 rayleigh_sum = vec3(0.0);
            vec3 mie_sum = vec3(0.0);
            for (int i = 0; i <= SAMPLE_COUNT; ++i) {
                float d_i = float(i) * dx;
                float r_d = ClampRadius(sqrt(d_i * d_i + 2.0 * r * mu * d_i + r * r));
                float mu_s_d = ClampCosine((r * mu_s + d_i * nu) / r_d);
                vec3 transmittance = GetTransmittance(transmittance_texture, r, mu, d_i, ray_r_mu_intersects_ground) *
                    GetTransmittanceToSun(transmittance_texture, r_d, mu_s_d);
                float weight_i = i == 0 || i == SAMPLE_COUNT ? 0.5 : 1.0;
                rayleigh_sum += transmittance * RayleighDensity(r_d - BOTTOM_RADIUS) * weight_i;
                mie_sum += transmittance * MieDensity(r_d - BOTTOM_RADIUS) * weight_i;
            }
            rayleigh = rayleigh_sum * dx * SOLAR_IRRADIANCE * RAYLEIGH_SCATTERING;
            mie = mie_sum * dx * SOLAR_IRRADIANCE * MIE_SCATTERING;
        }

        void GetRMuMuSNuFromScatteringTextureUvwz(
            vec4 uvwz, out float r, out float mu, out float mu_s, out float nu, out bool ray_r_mu_intersects_ground
        ) {
            float H = sqrt(TOP_RADIUS * TOP_RADIUS - BOTTOM_RADIUS * BOTTOM_RADIUS);
            float rho = H * GetUnitRangeFromTextureCoord(uvwz.w, SCATTERING_R_SIZE);
            r = sqrt(rho * rho + BOTTOM_RADIUS * BOTTOM_RADIUS);
            if (uvwz.z < 0.5) {
                float d_min = r - BOTTOM_RADIUS;
                float d_max = rho;
                float d = d_min + (d_max - d_min) * GetUnitRangeFromTextureCoord(1.0 - 2.0 * uvwz.z, SCATTERING_MU_SIZE / 2);
                mu = d == 0.0 ? -1.0 : ClampCosine(-(rho * rho + d * d) / (2.0 * r * d));
                ray_r_mu_intersects_ground = true;
            } else {
                float d_min = TOP_RADIUS - r;
                float d_max = rho + H;
                float d = d_min + (d_max - d_min) * GetUnitRangeFromTextureCoord(2.0 * uvwz.z - 1.0, SCATTERING_MU_SIZE / 2);
                mu = d == 0.0 ? 1.0 : ClampCosine((H * H - rho * rho - d * d) / (2.0 * r * d));
                ray_r_mu_intersects_ground = false;
            }
            float x_mu_s = GetUnitRangeFromTextureCoord(uvwz.y, SCATTERING_MU_S_SIZE);
            float d_min = TOP_RADIUS - BOTTOM_RADIUS;
            float d_max = H;
            float D = DistanceToTopAtmosphereBoundary(BOTTOM_RADIUS, MU_S_MIN);
            float A = (D - d_min) / (d_max - d_min);
            float a = (A - x_mu_s * A) / (1.0 + x_mu_s * A);
            float d = d_min + min(a, A) * (d_max - d_min);
            mu_s = d == 0.0 ? 1.0 : ClampCosine((H * H - d * d) / (2.0 * BOTTOM_RADIUS * d));
            nu = ClampCosine(uvwz.x * 2.0 - 1.0);
        }

        // frag_coord.z is the layer of the 3D table being drawn, plus one half.
        void GetRMuMuSNuFromScatteringTextureFragCoord(
            vec3 frag_coord, out float r, out float mu, out float mu_s, out float nu, out bool ray_r_mu_intersects_ground
        ) {
            const vec4 SCATTERING_TEXTURE_SIZE = vec4(
                float(SCATTERING_NU_SIZE - 1), float(SCATTERING_MU_S_SIZE), float(SCATTERING_MU_SIZE), float(SCATTERING_R_SIZE));
            float frag_coord_nu = floor(frag_coord.x / float(SCATTERING_MU_S_SIZE));
            float frag_coord_mu_s = mod(frag_coord.x, float(SCATTERING_MU_S_SIZE));
            vec4 uvwz = vec4(frag_coord_nu, frag_coord_mu_s, frag_coord.y, frag_coord.z) / SCATTERING_TEXTURE_SIZE;
            GetRMuMuSNuFromScatteringTextureUvwz(uvwz, r, mu, mu_s, nu, ray_r_mu_intersects_ground);
            nu = clamp(nu, mu * mu_s - sqrt((1.0 - mu * mu) * (1.0 - mu_s * mu_s)),
                           mu * mu_s + sqrt((1.0 - mu * mu) * (1.0 - mu_s * mu_s)));
        }

        // Radiance of one scattering order: the single-scattering tables carry no phase function, later orders do.
        vec3 GetScatteringOfOrder(
            sampler3D single_rayleigh_texture, sampler3D single_mie_texture, sampler3D multiple_scattering_texture,
            float r, float mu, float mu_s, float nu, bool ray_r_mu_intersects_ground, int scattering_order
        ) {
            if (scattering_order == 1) {
                vec3 rayleigh = GetScattering(single_rayleigh_texture, r, mu, mu_s, nu, ray_r_mu_intersects_ground).rgb;
                vec3 mie = GetScattering(single_mie_texture, r, mu, mu_s, nu, ray_r_mu_intersects_ground).rgb;
                return rayleigh * RayleighPhaseFunction(nu) + mie * MiePhaseFunction(MIE_PHASE_G, nu);
            } else {
                return GetScattering(multiple_scattering_texture, r, mu, mu_s, nu, ray_r_mu_intersects_ground).rgb;
            }
        }

        vec3 ComputeScatteringDensity(
            sampler2D transmittance_texture, sampler3D single_rayleigh_texture, sampler3D single_mie_texture,
            sampler3D multiple_scattering_texture, sampler2D irradiance_texture,
            float r, float mu, float mu_s, float nu, int scattering_order
        ) {
            vec3 zenith_direction = vec3(0.0, 0.0, 1.0);
            vec3 omega = vec3(sqrt(1.0 - mu * mu), 0.0, mu);
            float sun_dir_x = omega.x == 0.0 ? 0.0 : (nu - mu * mu_s) / omega.x;
            float sun_dir_y = sqrt(max(1.0 - sun_dir_x * sun_dir_x - mu_s * mu_s, 0.0));
            vec3 omega_s = vec3(sun_dir_x, sun_dir_y, mu_s);

            // The reference takes 32 azimuths: 12 change the sky by 0.2% by day, fewer zenith angles by over 1%.
            const int ZENITH_COUNT = 16;
            const int AZIMUTH_COUNT = 12;
            const float dphi = 2.0 * PI / float(AZIMUTH_COUNT);
            const float dtheta = PI / float(ZENITH_COUNT);
            vec3 rayleigh_mie = vec3(0.0);
            float rayleigh_density = RayleighDensity(r - BOTTOM_RADIUS);
            float mie_density = MieDensity(r - BOTTOM_RADIUS);

            for (int l = 0; l < ZENITH_COUNT; ++l) {
                float theta = (float(l) + 0.5) * dtheta;
                float cos_theta = cos(theta);
                float sin_theta = sin(theta);
                bool ray_r_theta_intersects_ground = RayIntersectsGround(r, cos_theta);

                float distance_to_ground = 0.0;
                vec3 transmittance_to_ground = vec3(0.0);
                if (ray_r_theta_intersects_ground) {
                    distance_to_ground = DistanceToBottomAtmosphereBoundary(r, cos_theta);
                    transmittance_to_ground = GetTransmittance(transmittance_texture, r, cos_theta, distance_to_ground, true);
                }

                for (int m = 0; m < AZIMUTH_COUNT; ++m) {
                    float phi = (float(m) + 0.5) * dphi;
                    vec3 omega_i = vec3(cos(phi) * sin_theta, sin(phi) * sin_theta, cos_theta);
                    float domega_i = dtheta * dphi * sin_theta;

                    float nu1 = dot(omega_s, omega_i);
                    vec3 incident_radiance = GetScatteringOfOrder(
                        single_rayleigh_texture, single_mie_texture, multiple_scattering_texture,
                        r, omega_i.z, mu_s, nu1, ray_r_theta_intersects_ground, scattering_order - 1);

                    if (ray_r_theta_intersects_ground) {
                        vec3 ground_normal = normalize(zenith_direction * r + omega_i * distance_to_ground);
                        vec3 ground_irradiance = GetIrradiance(irradiance_texture, BOTTOM_RADIUS, dot(ground_normal, omega_s));
                        incident_radiance += transmittance_to_ground * GROUND_ALBEDO * (1.0 / PI) * ground_irradiance;
                    }

                    float nu2 = dot(omega, omega_i);
                    rayleigh_mie += incident_radiance * (
                        RAYLEIGH_SCATTERING * rayleigh_density * RayleighPhaseFunction(nu2) +
                        vec3(MIE_SCATTERING) * mie_density * MiePhaseFunction(MIE_PHASE_G, nu2)) * domega_i;
                }
            }
            return rayleigh_mie;
        }

        vec3 ComputeMultipleScattering(
            sampler2D transmittance_texture, sampler3D scattering_density_texture,
            float r, float mu, float mu_s, float nu, bool ray_r_mu_intersects_ground
        ) {
            const int SAMPLE_COUNT = 50;
            float dx = DistanceToNearestAtmosphereBoundary(r, mu, ray_r_mu_intersects_ground) / float(SAMPLE_COUNT);
            vec3 rayleigh_mie_sum = vec3(0.0);
            for (int i = 0; i <= SAMPLE_COUNT; ++i) {
                float d_i = float(i) * dx;
                float r_i = ClampRadius(sqrt(d_i * d_i + 2.0 * r * mu * d_i + r * r));
                float mu_i = ClampCosine((r * mu + d_i) / r_i);
                float mu_s_i = ClampCosine((r * mu_s + d_i * nu) / r_i);
                vec3 rayleigh_mie_i =
                    GetScattering(scattering_density_texture, r_i, mu_i, mu_s_i, nu, ray_r_mu_intersects_ground).rgb *
                    GetTransmittance(transmittance_texture, r, mu, d_i, ray_r_mu_intersects_ground) * dx;
                float weight_i = i == 0 || i == SAMPLE_COUNT ? 0.5 : 1.0;
                rayleigh_mie_sum += rayleigh_mie_i * weight_i;
            }
            return rayleigh_mie_sum;
        }

        vec3 ComputeIndirectIrradiance(
            sampler3D single_rayleigh_texture, sampler3D single_mie_texture, sampler3D multiple_scattering_texture,
            float r, float mu_s, int scattering_order
        ) {
            const int SAMPLE_COUNT = 32;
            const float dphi = PI / float(SAMPLE_COUNT);
            const float dtheta = PI / float(SAMPLE_COUNT);
            vec3 result = vec3(0.0);
            vec3 omega_s = vec3(sqrt(1.0 - mu_s * mu_s), 0.0, mu_s);
            for (int j = 0; j < SAMPLE_COUNT / 2; ++j) {
                float theta = (float(j) + 0.5) * dtheta;
                for (int i = 0; i < 2 * SAMPLE_COUNT; ++i) {
                    float phi = (float(i) + 0.5) * dphi;
                    vec3 omega = vec3(cos(phi) * sin(theta), sin(phi) * sin(theta), cos(theta));
                    float domega = dtheta * dphi * sin(theta);
                    float nu = dot(omega, omega_s);
                    result += GetScatteringOfOrder(
                        single_rayleigh_texture, single_mie_texture, multiple_scattering_texture,
                        r, omega.z, mu_s, nu, false, scattering_order) * omega.z * domega;
                }
            }
            return result;
        }
    """.trimIndent()

    /**
     * What the sky and the ground evaluate. The one scattering table holds Rayleigh and multiple scattering in rgb and
     * the red channel of single Mie scattering in alpha, the reference's combined layout; the other Mie channels are
     * extrapolated from it. Points are in atmosphere space, see [AtmosphereSpace].
     */
    val RUNTIME = """

        vec3 GetExtrapolatedSingleMieScattering(vec4 scattering) {
            if (scattering.r <= 0.0) return vec3(0.0);
            return scattering.rgb * scattering.a / scattering.r *
                (RAYLEIGH_SCATTERING.r / MIE_SCATTERING) * (vec3(MIE_SCATTERING) / RAYLEIGH_SCATTERING);
        }

        vec3 GetCombinedScattering(
            sampler3D scattering_texture, float r, float mu, float mu_s, float nu, bool ray_r_mu_intersects_ground,
            out vec3 single_mie_scattering
        ) {
            vec4 combined = GetScattering(scattering_texture, r, mu, mu_s, nu, ray_r_mu_intersects_ground);
            single_mie_scattering = GetExtrapolatedSingleMieScattering(combined);
            return combined.rgb;
        }


        // Distance from a point at r, outside the atmosphere, to where its ray enters it; negative when it does not
        // or the point is inside. The root of a negative number is undefined: some GPUs give a number, not a NaN.
        float DistanceToAtmosphere(float r, float rmu) {
            float discriminant = rmu * rmu - r * r + TOP_RADIUS * TOP_RADIUS;
            return discriminant >= 0.0 ? -rmu - sqrt(discriminant) : -1.0;
        }

        // Radiance of the sky seen from camera along view_ray, and the transmittance to the top of the atmosphere.
        vec3 GetSkyRadiance(
            sampler2D transmittance_texture, sampler3D scattering_texture,
            vec3 camera, vec3 view_ray, vec3 sun_direction, out vec3 transmittance
        ) {
            float r = length(camera);
            float rmu = dot(camera, view_ray);
            float distance_to_top_atmosphere_boundary = DistanceToAtmosphere(r, rmu);
            if (distance_to_top_atmosphere_boundary > 0.0) {
                camera = camera + view_ray * distance_to_top_atmosphere_boundary;
                r = TOP_RADIUS;
                rmu += distance_to_top_atmosphere_boundary;
            } else if (r > TOP_RADIUS) {
                transmittance = vec3(1.0);
                return vec3(0.0);
            }
            float mu = rmu / r;
            float mu_s = dot(camera, sun_direction) / r;
            float nu = dot(view_ray, sun_direction);
            bool ray_r_mu_intersects_ground = RayIntersectsGround(r, mu);

            transmittance = ray_r_mu_intersects_ground ? vec3(0.0) :
                GetTransmittanceToTopAtmosphereBoundary(transmittance_texture, r, mu);
            vec3 single_mie_scattering;
            vec3 scattering = GetCombinedScattering(
                scattering_texture, r, mu, mu_s, nu, ray_r_mu_intersects_ground, single_mie_scattering);
            return scattering * RayleighPhaseFunction(nu) + single_mie_scattering * MiePhaseFunction(MIE_PHASE_G, nu);
        }

        // Radiance scattered towards camera on the way from a point point_distance along view_ray, and the transmittance
        // between the two: the aerial perspective of the ground.
        // The light scattered towards a viewer at r along the first d of a ray, without the phase functions.
        vec3 GetScatteringToPoint(
            sampler2D transmittance_texture, sampler3D scattering_texture,
            float r, float mu, float mu_s, float nu, float d, out vec3 single_mie_scattering
        ) {
            bool ray_r_mu_intersects_ground = RayIntersectsGround(r, mu);
            vec3 transmittance = GetTransmittance(transmittance_texture, r, mu, d, ray_r_mu_intersects_ground);
            vec3 scattering = GetCombinedScattering(
                scattering_texture, r, mu, mu_s, nu, ray_r_mu_intersects_ground, single_mie_scattering);

            float r_p = ClampRadius(sqrt(d * d + 2.0 * r * mu * d + r * r));
            float mu_p = (r * mu + d) / r_p;
            float mu_s_p = (r * mu_s + d * nu) / r_p;
            vec3 single_mie_scattering_p;
            vec3 scattering_p = GetCombinedScattering(
                scattering_texture, r_p, mu_p, mu_s_p, nu, ray_r_mu_intersects_ground, single_mie_scattering_p);

            single_mie_scattering = max(single_mie_scattering - transmittance * single_mie_scattering_p, vec3(0.0));
            return max(scattering - transmittance * scattering_p, vec3(0.0));
        }

        vec3 GetSkyRadianceToPoint(
            sampler2D transmittance_texture, sampler3D scattering_texture,
            vec3 camera, vec3 view_ray, float point_distance, vec3 sun_direction, out vec3 transmittance
        ) {
            float r = length(camera);
            float rmu = dot(camera, view_ray);
            float distance_to_top_atmosphere_boundary = DistanceToAtmosphere(r, rmu);
            if (distance_to_top_atmosphere_boundary > 0.0) {
                camera = camera + view_ray * distance_to_top_atmosphere_boundary;
                r = TOP_RADIUS;
                rmu += distance_to_top_atmosphere_boundary;
                point_distance -= distance_to_top_atmosphere_boundary;
            }
            float mu = rmu / r;
            float mu_s = dot(camera, sun_direction) / r;
            float nu = dot(view_ray, sun_direction);
            float d = max(point_distance, 0.0);
            transmittance = GetTransmittance(transmittance_texture, r, mu, d, RayIntersectsGround(r, mu));

            vec3 single_mie_scattering;
            vec3 scattering;
            // The tables are too coarse for a ray that grazes the ground: the reference's fix takes one ray under
            // the horizon and one over it, and goes from one to the other across the horizon. So does the
            // transmittance, or what is seen along that ray is a line brighter than what is over and under it.
            float mu_horizon = HorizonCosine(r);
            if (abs(mu - mu_horizon) < HORIZON_MARGIN) {
                vec3 single_mie_scattering_above;
                vec3 scattering_above = GetScatteringToPoint(
                    transmittance_texture, scattering_texture, r, mu_horizon + HORIZON_MARGIN, mu_s, nu, d,
                    single_mie_scattering_above);
                scattering = GetScatteringToPoint(
                    transmittance_texture, scattering_texture, r, mu_horizon - HORIZON_MARGIN, mu_s, nu, d,
                    single_mie_scattering);
                float above = (mu - mu_horizon + HORIZON_MARGIN) / (2.0 * HORIZON_MARGIN);
                transmittance = mix(
                    GetTransmittance(transmittance_texture, r, mu_horizon - HORIZON_MARGIN, d, true),
                    GetTransmittance(transmittance_texture, r, mu_horizon + HORIZON_MARGIN, d, false), above);
                scattering = mix(scattering, scattering_above, above);
                single_mie_scattering = mix(single_mie_scattering, single_mie_scattering_above, above);
            } else {
                scattering = GetScatteringToPoint(
                    transmittance_texture, scattering_texture, r, mu, mu_s, nu, d, single_mie_scattering);
            }
            // Hack of the reference: no Mie artifacts when the sun is below the horizon.
            single_mie_scattering = single_mie_scattering * smoothstep(0.0, 0.01, mu_s);
            return scattering * RayleighPhaseFunction(nu) + single_mie_scattering * MiePhaseFunction(MIE_PHASE_G, nu);
        }

        // Transmittance between camera and a point point_distance along view_ray.
        vec3 GetTransmittanceToPoint(sampler2D transmittance_texture, vec3 camera, vec3 view_ray, float point_distance) {
            float r = length(camera);
            float rmu = dot(camera, view_ray);
            float distance_to_top_atmosphere_boundary = DistanceToAtmosphere(r, rmu);
            if (distance_to_top_atmosphere_boundary > 0.0) {
                r = TOP_RADIUS;
                rmu += distance_to_top_atmosphere_boundary;
                point_distance -= distance_to_top_atmosphere_boundary;
            }
            float mu = rmu / r;
            return GetTransmittance(transmittance_texture, r, mu, max(point_distance, 0.0), RayIntersectsGround(r, mu));
        }

        // Irradiance of the sun on a surface at point with the given normal, and of the sky through sky_irradiance.
        vec3 GetSunAndSkyIrradiance(
            sampler2D transmittance_texture, sampler2D irradiance_texture,
            vec3 point, vec3 normal, vec3 sun_direction, out vec3 sky_irradiance
        ) {
            float r = length(point);
            float mu_s = dot(point, sun_direction) / r;
            sky_irradiance = GetIrradiance(irradiance_texture, r, mu_s) * (1.0 + dot(normal, point) / r) * 0.5;
            return SOLAR_IRRADIANCE * GetTransmittanceToSun(transmittance_texture, r, mu_s) * max(dot(normal, sun_direction), 0.0);
        }

        // The reference's tone map without its gamma: radiance to a linear display value in 0..1.
        vec3 ToneMap(vec3 radiance, float exposure) {
            return vec3(1.0) - exp(-radiance * exposure);
        }

        vec3 Gamma(vec3 linear) {
            return pow(linear, vec3(1.0 / 2.2));
        }

        // A point below the bottom sphere, such as sea floor terrain, is lifted onto it: the tables start there.
        vec3 ClampToAtmosphere(vec3 point) {
            return point * max(1.0, (BOTTOM_RADIUS + 0.001) / length(point));
        }
    """.trimIndent()
}
