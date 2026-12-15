package earth.worldwind.layer.clouds

import earth.worldwind.draw.DrawContext
import earth.worldwind.layer.atmosphere.scattering.ComputingWindow
import earth.worldwind.render.RenderResource
import earth.worldwind.render.program.AbstractShaderProgram
import earth.worldwind.util.kgl.*
import kotlin.concurrent.Volatile

/**
 * The noise that shapes the clouds: a 3D texture that tiles in every direction, drawn on the GPU a few layers a
 * frame. Red is Perlin noise (where clouds are), green, blue and alpha are cell noise of rising frequency (their
 * billows, and the detail that erodes their edges).
 */
internal class CloudNoise : RenderResource {
    /** Written by the draw thread, read by the render thread a frame later. */
    @Volatile
    var isReady = false
        private set
    /** Set when this device cannot make the texture: there is nothing to wait for then. */
    @Volatile
    var isFailed = false
        private set
    var texture = KglTexture.NONE
        private set
    private var program: CloudNoiseProgram? = null
    private var framebuffer = KglFramebuffer.NONE
    private val window = ComputingWindow()
    private var layer = 0

    /**
     * Draws the next layers of the texture and leaves the GL state as WorldWind expects it. Windows that share a
     * resource cache share the texture, and one of them makes it: see [ComputingWindow].
     */
    fun generate(dc: DrawContext) {
        if (isReady || isFailed || !window.claim(dc) { framebuffer = KglFramebuffer.NONE }) return
        val gl = dc.gl
        val program = program ?: CloudNoiseProgram().also { program = it }
        if (!gl.supportsTexture3D || !program.useProgram(dc) || !dc.unitSquareBuffer.bindBuffer(dc)) {
            isFailed = true
            return
        }
        dc.activeTextureUnit(GL_TEXTURE0)
        if (!texture.isValid()) texture = createTexture(dc)
        if (!framebuffer.isValid()) framebuffer = gl.createFramebuffer()

        val savedFramebuffer = dc.currentFramebuffer
        dc.bindFramebuffer(framebuffer)
        gl.viewport(0, 0, SIZE, SIZE)
        gl.disable(GL_DEPTH_TEST)
        gl.depthMask(false)
        gl.disable(GL_BLEND)
        gl.vertexAttribPointer(0 /*vertexPoint*/, 2, GL_FLOAT, false, 0, 0)
        repeat(minOf(LAYERS_PER_FRAME, SIZE - layer)) {
            gl.framebufferTextureLayer(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, texture, 0, layer)
            program.loadLayer(layer++)
            gl.drawArrays(GL_TRIANGLE_STRIP, 0, 4)
        }

        // Restore the default WorldWind OpenGL state.
        gl.framebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, KglTexture.NONE, 0)
        dc.bindFramebuffer(savedFramebuffer)
        gl.viewport(dc.viewport.x, dc.viewport.y, dc.viewport.width, dc.viewport.height)
        gl.enable(GL_BLEND)
        gl.enable(GL_DEPTH_TEST)
        gl.depthMask(true)
        if (layer == SIZE) finish(dc)
    }

    override fun release(dc: DrawContext) {
        if (texture.isValid()) dc.gl.deleteTexture(texture)
        texture = KglTexture.NONE
        releaseScratch(dc)
        isReady = false
        window.clear()
        layer = 0
    }

    /** Binds the texture to [unit]; the 3D target is not in the draw context's cache. */
    fun bind(dc: DrawContext, unit: Int) {
        dc.activeTextureUnit(unit)
        dc.gl.bindTexture(GL_TEXTURE_3D, texture)
    }

    private fun finish(dc: DrawContext) {
        dc.gl.bindTexture(GL_TEXTURE_3D, texture)
        dc.gl.generateMipmap(GL_TEXTURE_3D)
        dc.gl.bindTexture(GL_TEXTURE_3D, KglTexture.NONE)
        releaseScratch(dc)
        isReady = true
    }

    private fun releaseScratch(dc: DrawContext) {
        program?.release(dc)
        program = null
        // In another window's context the name is not this framebuffer, and may be one of that window's own.
        if (framebuffer.isValid() && window.isHeldBy(dc)) dc.gl.deleteFramebuffer(framebuffer)
        framebuffer = KglFramebuffer.NONE
    }

    private fun createTexture(dc: DrawContext): KglTexture {
        val gl = dc.gl
        val texture = gl.createTexture()
        gl.bindTexture(GL_TEXTURE_3D, texture)
        var size = SIZE
        var level = 0
        // Every level is allocated so the texture is complete before its mipmaps are generated.
        while (size >= 1) {
            gl.texImage3D(GL_TEXTURE_3D, level++, GL_RGBA8, size, size, size, 0, GL_RGBA, GL_UNSIGNED_BYTE, null as ByteArray?)
            size /= 2
        }
        gl.texParameteri(GL_TEXTURE_3D, GL_TEXTURE_MIN_FILTER, GL_LINEAR_MIPMAP_LINEAR)
        gl.texParameteri(GL_TEXTURE_3D, GL_TEXTURE_MAG_FILTER, GL_LINEAR)
        gl.texParameteri(GL_TEXTURE_3D, GL_TEXTURE_WRAP_S, GL_REPEAT)
        gl.texParameteri(GL_TEXTURE_3D, GL_TEXTURE_WRAP_T, GL_REPEAT)
        gl.texParameteri(GL_TEXTURE_3D, GL_TEXTURE_WRAP_R, GL_REPEAT)
        gl.bindTexture(GL_TEXTURE_3D, KglTexture.NONE)
        return texture
    }

    companion object {
        val KEY = CloudNoise::class
        const val SIZE = 128
        const val LAYERS_PER_FRAME = 16
        /** With its mipmaps. */
        const val BYTE_COUNT = SIZE * SIZE * SIZE * 4 * 8 / 7
    }
}

/** Draws one layer of [CloudNoise]. Integer hashes keep the noise the same on every GPU. */
internal class CloudNoiseProgram : AbstractShaderProgram() {
    override var programSources = arrayOf(VERTEX_SOURCE, FRAGMENT_SOURCE)
    override val attribBindings = arrayOf("vertexPoint")
    private var layerId = KglUniformLocation.NONE

    override fun glslVersion(dc: DrawContext) = dc.gl.glslVersion3

    override fun initProgram(dc: DrawContext) {
        super.initProgram(dc)
        layerId = gl.getUniformLocation(program, "layer")
    }

    fun loadLayer(layer: Int) = gl.uniform1f(layerId, layer.toFloat())

    companion object {
        const val VERTEX_SOURCE = """
            precision highp float;
            in vec2 vertexPoint;
            void main() {
                gl_Position = vec4(vertexPoint * 2.0 - 1.0, 0.0, 1.0);
            }
        """

        val FRAGMENT_SOURCE = """
            precision highp float;
            precision highp int;
            uniform float layer;
            out vec4 fragColor;

            // A random vector in [0, 1] for a lattice point, the lattice repeating every period points.
            vec3 Hash(vec3 point, float period) {
                uvec3 q = uvec3(ivec3(mod(point, period))) * uvec3(1597334673u, 3812015801u, 2798796415u);
                q = (q.x ^ q.y ^ q.z) * uvec3(1597334673u, 3812015801u, 2798796415u);
                return vec3(q) * (1.0 / 4294967295.0);
            }

            // Gradient noise in [0, 1] with frequency cells along the texture.
            float Perlin(vec3 uvw, float frequency) {
                vec3 p = uvw * frequency;
                vec3 cell = floor(p);
                vec3 f = p - cell;
                vec3 fade = f * f * f * (f * (f * 6.0 - 15.0) + 10.0);
                float corners[8];
                for (int i = 0; i < 8; i++) {
                    vec3 offset = vec3(float(i & 1), float((i >> 1) & 1), float((i >> 2) & 1));
                    vec3 gradient = Hash(cell + offset, frequency) * 2.0 - 1.0;
                    corners[i] = dot(gradient, f - offset);
                }
                float x00 = mix(corners[0], corners[1], fade.x);
                float x10 = mix(corners[2], corners[3], fade.x);
                float x01 = mix(corners[4], corners[5], fade.x);
                float x11 = mix(corners[6], corners[7], fade.x);
                return mix(mix(x00, x10, fade.y), mix(x01, x11, fade.y), fade.z) * 0.5 + 0.5;
            }

            // Cell noise: 1 at a cell's feature point, falling to 0 away from every one.
            float Worley(vec3 uvw, float frequency) {
                vec3 p = uvw * frequency;
                vec3 cell = floor(p);
                vec3 f = p - cell;
                float nearest = 1.0;
                for (int x = -1; x <= 1; x++) {
                    for (int y = -1; y <= 1; y++) {
                        for (int z = -1; z <= 1; z++) {
                            vec3 offset = vec3(float(x), float(y), float(z));
                            vec3 d = offset + Hash(cell + offset, frequency) - f;
                            nearest = min(nearest, dot(d, d));
                        }
                    }
                }
                return 1.0 - sqrt(nearest);
            }

            float WorleyFbm(vec3 uvw, float frequency) {
                return Worley(uvw, frequency) * 0.625 + Worley(uvw, frequency * 2.0) * 0.25 +
                    Worley(uvw, frequency * 4.0) * 0.125;
            }

            void main() {
                vec3 uvw = vec3(gl_FragCoord.xy, layer + 0.5) / ${CloudNoise.SIZE}.0;
                // Three octaves stay within the middle of [0, 1]: stretched to fill it, half the texture is above 0.5.
                float perlin = Perlin(uvw, 4.0) * 0.5 + Perlin(uvw, 8.0) * 0.3 + Perlin(uvw, 16.0) * 0.2;
                perlin = clamp((perlin - 0.5) * 2.4 + 0.5, 0.0, 1.0);
                // The finest octave stops at 32 cells: four texels a cell is what the texture resolves well.
                float fine = Worley(uvw, 16.0) * 0.6 + Worley(uvw, 32.0) * 0.4;
                fragColor = vec4(perlin, WorleyFbm(uvw, 4.0), WorleyFbm(uvw, 8.0), fine);
            }
        """.trimIndent()
    }
}
