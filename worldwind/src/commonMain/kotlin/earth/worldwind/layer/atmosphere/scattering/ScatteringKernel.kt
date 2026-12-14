package earth.worldwind.layer.atmosphere.scattering

import earth.worldwind.draw.DrawContext
import earth.worldwind.render.program.AbstractShaderProgram
import earth.worldwind.util.kgl.KglUniformLocation

/** The tables: the three the sky and the ground read, and the scratch ones of the precomputation. */
internal enum class ScatteringTable(val is3D: Boolean) {
    TRANSMITTANCE(false), IRRADIANCE(false), SCATTERING(true),
    DELTA_IRRADIANCE(false), DELTA_RAYLEIGH(true), DELTA_MIE(true), DELTA_DENSITY(true), DELTA_MULTIPLE(true);

    val isScratch get() = ordinal > SCATTERING.ordinal
}

/**
 * The fragment shaders of the precomputation, each drawing one table (one layer at a time when it is 3D) from the
 * tables in [inputs], bound to texture units in that order.
 */
internal enum class ScatteringKernel(val inputs: List<ScatteringTable>, private val uniforms: String, private val main: String) {
    TRANSMITTANCE(
        emptyList(), "", """
            float r; float mu;
            GetRMuFromTransmittanceTextureUv(gl_FragCoord.xy / vec2(float(TRANSMITTANCE_WIDTH), float(TRANSMITTANCE_HEIGHT)), r, mu);
            fragColor = vec4(ComputeTransmittanceToTopAtmosphereBoundary(r, mu), 1.0);
        """
    ),
    DIRECT_IRRADIANCE(
        listOf(ScatteringTable.TRANSMITTANCE), "uniform sampler2D input0;", """
            float r; float mu_s;
            GetRMuSFromIrradianceTextureUv(gl_FragCoord.xy / vec2(float(IRRADIANCE_WIDTH), float(IRRADIANCE_HEIGHT)), r, mu_s);
            fragColor = vec4(ComputeDirectIrradiance(input0, r, mu_s), 1.0);
        """
    ),
    /** Single Rayleigh scattering in rgb, with the red channel of single Mie scattering in alpha. */
    SINGLE_RAYLEIGH(
        listOf(ScatteringTable.TRANSMITTANCE), "uniform sampler2D input0;", """
            float r; float mu; float mu_s; float nu; bool intersects_ground;
            GetRMuMuSNuFromScatteringTextureFragCoord(vec3(gl_FragCoord.xy, layer + 0.5), r, mu, mu_s, nu, intersects_ground);
            vec3 rayleigh; vec3 mie;
            ComputeSingleScattering(input0, r, mu, mu_s, nu, intersects_ground, rayleigh, mie);
            fragColor = vec4(rayleigh, mie.r);
        """
    ),
    SINGLE_MIE(
        listOf(ScatteringTable.TRANSMITTANCE), "uniform sampler2D input0;", """
            float r; float mu; float mu_s; float nu; bool intersects_ground;
            GetRMuMuSNuFromScatteringTextureFragCoord(vec3(gl_FragCoord.xy, layer + 0.5), r, mu, mu_s, nu, intersects_ground);
            vec3 rayleigh; vec3 mie;
            ComputeSingleScattering(input0, r, mu, mu_s, nu, intersects_ground, rayleigh, mie);
            fragColor = vec4(mie, 1.0);
        """
    ),
    SCATTERING_DENSITY(
        listOf(
            ScatteringTable.TRANSMITTANCE, ScatteringTable.DELTA_RAYLEIGH, ScatteringTable.DELTA_MIE,
            ScatteringTable.DELTA_MULTIPLE, ScatteringTable.DELTA_IRRADIANCE
        ),
        "uniform sampler2D input0; uniform sampler3D input1; uniform sampler3D input2; uniform sampler3D input3; uniform sampler2D input4;",
        """
            float r; float mu; float mu_s; float nu; bool intersects_ground;
            GetRMuMuSNuFromScatteringTextureFragCoord(vec3(gl_FragCoord.xy, layer + 0.5), r, mu, mu_s, nu, intersects_ground);
            fragColor = vec4(ComputeScatteringDensity(input0, input1, input2, input3, input4, r, mu, mu_s, nu, order), 1.0);
        """
    ),
    /** Irradiance from the scattering of [ScatteringPass.order]. */
    INDIRECT_IRRADIANCE(
        listOf(ScatteringTable.DELTA_RAYLEIGH, ScatteringTable.DELTA_MIE, ScatteringTable.DELTA_MULTIPLE),
        "uniform sampler3D input0; uniform sampler3D input1; uniform sampler3D input2;", """
            float r; float mu_s;
            GetRMuSFromIrradianceTextureUv(gl_FragCoord.xy / vec2(float(IRRADIANCE_WIDTH), float(IRRADIANCE_HEIGHT)), r, mu_s);
            fragColor = vec4(ComputeIndirectIrradiance(input0, input1, input2, r, mu_s, order), 1.0);
        """
    ),
    MULTIPLE_SCATTERING(
        listOf(ScatteringTable.TRANSMITTANCE, ScatteringTable.DELTA_DENSITY),
        "uniform sampler2D input0; uniform sampler3D input1;", """
            float r; float mu; float mu_s; float nu; bool intersects_ground;
            GetRMuMuSNuFromScatteringTextureFragCoord(vec3(gl_FragCoord.xy, layer + 0.5), r, mu, mu_s, nu, intersects_ground);
            fragColor = vec4(ComputeMultipleScattering(input0, input1, r, mu, mu_s, nu, intersects_ground), 1.0);
        """
    ),
    /** Copies a 2D table texel for texel; drawn with additive blending it accumulates. */
    COPY_2D(
        listOf(ScatteringTable.DELTA_IRRADIANCE), "uniform sampler2D input0;", """
            fragColor = vec4(texelFetch(input0, ivec2(gl_FragCoord.xy), 0).rgb, 0.0);
        """
    ),
    /** Copies a layer of single scattering, alpha included. */
    COPY_SINGLE(
        listOf(ScatteringTable.DELTA_RAYLEIGH), "uniform sampler3D input0;", """
            fragColor = texelFetch(input0, ivec3(gl_FragCoord.xy, int(layer)), 0);
        """
    ),
    /** A layer of multiple scattering without its Rayleigh phase function, as the sky and the ground expect it. */
    COPY_MULTIPLE(
        listOf(ScatteringTable.DELTA_MULTIPLE), "uniform sampler3D input0;", """
            float r; float mu; float mu_s; float nu; bool intersects_ground;
            GetRMuMuSNuFromScatteringTextureFragCoord(vec3(gl_FragCoord.xy, layer + 0.5), r, mu, mu_s, nu, intersects_ground);
            fragColor = vec4(texelFetch(input0, ivec3(gl_FragCoord.xy, int(layer)), 0).rgb / RayleighPhaseFunction(nu), 0.0);
        """
    );

    fun fragmentSource(parameters: AtmosphereParameters) = """
        ${ScatteringGlsl.PRECISION}
        ${ScatteringGlsl.lookups(parameters)}
        ${ScatteringGlsl.PRECOMPUTE}
        uniform float layer;
        uniform int order;
        $uniforms
        out vec4 fragColor;
        void main() {
            $main
        }
    """.trimIndent()
}

/** The GLSL program of one [ScatteringKernel]: draws the unit square over the whole target. */
internal class ScatteringKernelProgram(kernel: ScatteringKernel, parameters: AtmosphereParameters) : AbstractShaderProgram() {
    override var programSources = arrayOf(VERTEX_SOURCE, kernel.fragmentSource(parameters))
    override val attribBindings = arrayOf("vertexPoint")
    private val inputCount = kernel.inputs.size
    private var layerId = KglUniformLocation.NONE
    private var orderId = KglUniformLocation.NONE

    override fun glslVersion(dc: DrawContext) = dc.gl.glslVersion3

    override fun initProgram(dc: DrawContext) {
        super.initProgram(dc)
        layerId = gl.getUniformLocation(program, "layer")
        orderId = gl.getUniformLocation(program, "order")
        for (i in 0 until inputCount) gl.uniform1i(gl.getUniformLocation(program, "input$i"), i)
    }

    fun loadLayer(layer: Int) = gl.uniform1f(layerId, layer.toFloat())

    fun loadOrder(order: Int) = gl.uniform1i(orderId, order)

    private companion object {
        const val VERTEX_SOURCE = """
            precision highp float;
            in vec2 vertexPoint;
            void main() {
                gl_Position = vec4(vertexPoint * 2.0 - 1.0, 0.0, 1.0);
            }
        """
    }
}
