package earth.worldwind.layer.clouds

import earth.worldwind.draw.DrawContext
import earth.worldwind.geom.Matrix4
import earth.worldwind.render.Framebuffer
import earth.worldwind.render.Texture
import earth.worldwind.render.program.AbstractShaderProgram
import earth.worldwind.util.kgl.*

/**
 * The clouds of a frame, drawn smaller than the viewport, with the depth of the nearest cloud of every pixel. A march
 * costs too much for every pixel of a screen, and clouds have no detail that needs them all.
 */
internal class CloudTarget(val width: Int, val height: Int) {
    val color = Texture(width, height, GL_RGBA, GL_UNSIGNED_BYTE, true, GL_RGBA8)
    // A depth texture without a compare mode can only be sampled unfiltered.
    val depth = createDepth()
    /** The depth of the terrain, where the marches end. The frame's own depth cannot be sampled on every platform. */
    val terrainDepth = createDepth()
    /** The shadows of the clouds on the terrain, made when they are first drawn. */
    val shadow = Texture(width, height, GL_RGBA, GL_UNSIGNED_BYTE, true, GL_RGBA8).apply {
        setTexParameter(GL_TEXTURE_MIN_FILTER, GL_NEAREST)
        setTexParameter(GL_TEXTURE_MAG_FILTER, GL_NEAREST)
    }
    /**
     * The clouds whose terrain depth [terrainDepth] holds from their shadows in this frame, so their march need not draw
     * it again; null when no clouds drew it since, or when other clouds drew into the target after them.
     */
    var terrainDepthOwner: Any? = null
    private val framebuffer = Framebuffer()
    private val shadowFramebuffer = Framebuffer()
    private var isShadowAttached = false
    private val terrainFramebuffer = Framebuffer()
    private var isAttached = false

    fun bindFramebuffer(dc: DrawContext) = attach(dc).let { framebuffer.bindFramebuffer(dc) }

    /** Its color is that of the clouds, which are drawn after: some drivers want a color attachment. */
    fun bindTerrainFramebuffer(dc: DrawContext) = attach(dc).let { terrainFramebuffer.bindFramebuffer(dc) }

    fun bindShadowFramebuffer(dc: DrawContext): Boolean {
        if (!isShadowAttached) isShadowAttached = shadowFramebuffer.attachTexture(dc, shadow, GL_COLOR_ATTACHMENT0)
        return shadowFramebuffer.bindFramebuffer(dc)
    }

    private fun attach(dc: DrawContext) {
        if (isAttached) return
        framebuffer.attachTexture(dc, color, GL_COLOR_ATTACHMENT0)
        framebuffer.attachTexture(dc, depth, GL_DEPTH_ATTACHMENT)
        terrainFramebuffer.attachTexture(dc, color, GL_COLOR_ATTACHMENT0)
        terrainFramebuffer.attachTexture(dc, terrainDepth, GL_DEPTH_ATTACHMENT)
        isAttached = true
    }

    private fun createDepth() = Texture(width, height, GL_DEPTH_COMPONENT, GL_UNSIGNED_INT, true, GL_DEPTH_COMPONENT24).apply {
        setTexParameter(GL_TEXTURE_MIN_FILTER, GL_NEAREST)
        setTexParameter(GL_TEXTURE_MAG_FILTER, GL_NEAREST)
    }

    fun release(dc: DrawContext) {
        color.release(dc)
        depth.release(dc)
        terrainDepth.release(dc)
        shadow.release(dc)
        framebuffer.release(dc)
        terrainFramebuffer.release(dc)
        shadowFramebuffer.release(dc)
    }

    companion object {
        /**
         * The target of this size that [dc] keeps, made anew when its viewport changes. It is kept on the draw
         * context, as its other framebuffers are: each window draws on its own thread and loses its own context.
         */
        fun obtain(dc: DrawContext, width: Int, height: Int): CloudTarget {
            val target = dc.cloudTarget
            if (target != null && target.width == width && target.height == height) return target

            target?.release(dc)
            return CloudTarget(width, height).also { dc.cloudTarget = it }
        }
    }
}

/** Draws the terrain's depth into a [CloudTarget]. */
internal class CloudTerrainProgram : AbstractShaderProgram() {
    override var programSources = arrayOf(VERTEX_SOURCE, FRAGMENT_SOURCE)
    override val attribBindings = arrayOf("vertexPoint")
    private var mvpMatrixId = KglUniformLocation.NONE
    private val matrixArray = FloatArray(16)

    override fun glslVersion(dc: DrawContext) = dc.gl.glslVersion3

    override fun initProgram(dc: DrawContext) {
        super.initProgram(dc)
        mvpMatrixId = gl.getUniformLocation(program, "mvpMatrix")
    }

    fun loadModelviewProjection(matrix: Matrix4) {
        matrix.transposeToArray(matrixArray, 0)
        gl.uniformMatrix4fv(mvpMatrixId, 1, false, matrixArray, 0)
    }

    companion object {
        const val VERTEX_SOURCE = """
            precision highp float;
            uniform mat4 mvpMatrix;
            in vec3 vertexPoint;
            void main() {
                gl_Position = mvpMatrix * vec4(vertexPoint, 1.0);
            }
        """

        const val FRAGMENT_SOURCE = """
            precision mediump float;
            out vec4 fragColor;
            void main() {
                fragColor = vec4(0.0);
            }
        """
    }
}

/**
 * Draws a [CloudTarget] over the frame. Nine taps spread a texel of it over its neighbours, which also evens out
 * the jitter of the march; the depth is that of the clouds around, so terrain in front still hides them.
 */
internal class CloudCompositeProgram : AbstractShaderProgram() {
    override var programSources = arrayOf(VERTEX_SOURCE, FRAGMENT_SOURCE)
    override val attribBindings = arrayOf("vertexPoint")
    private var texelId = KglUniformLocation.NONE

    override fun glslVersion(dc: DrawContext) = dc.gl.glslVersion3

    override fun initProgram(dc: DrawContext) {
        super.initProgram(dc)
        texelId = gl.getUniformLocation(program, "texel")
        gl.uniform1i(gl.getUniformLocation(program, "colorTexture"), COLOR_UNIT)
        gl.uniform1i(gl.getUniformLocation(program, "depthTexture"), DEPTH_UNIT)
    }

    /** The size of a texel of the target in texture coordinates. */
    fun loadTexel(width: Int, height: Int) = gl.uniform2f(texelId, 1f / width, 1f / height)

    companion object {
        const val COLOR_UNIT = 0
        const val DEPTH_UNIT = 1

        const val VERTEX_SOURCE = """
            precision highp float;
            in vec2 vertexPoint;
            out vec2 texCoord;
            void main() {
                texCoord = vertexPoint;
                gl_Position = vec4(vertexPoint * 2.0 - 1.0, 0.0, 1.0);
            }
        """

        const val FRAGMENT_SOURCE = """
            precision highp float;
            // Depths near 1 need all the bits: a sampler's default precision is low.
            precision highp sampler2D;
            uniform sampler2D colorTexture;
            uniform sampler2D depthTexture;
            uniform vec2 texel;
            in vec2 texCoord;
            out vec4 fragColor;

            // The depth of the clouds between four texels, of those that have a cloud: where terrain cuts through
            // a cloud, the cut is then a line and not the texels' steps. Negative when none of the four has one.
            float CloudDepth() {
                vec2 point = texCoord / texel - 0.5;
                ivec2 corner = ivec2(floor(point));
                vec2 share = fract(point);
                ivec2 last = textureSize(depthTexture, 0) - 1;
                float depth = 0.0;
                float total = 0.0;
                float front = 1.0;
                float back = 0.0;
                for (int x = 0; x <= 1; x++) {
                    for (int y = 0; y <= 1; y++) {
                        float tap = texelFetch(depthTexture, clamp(corner + ivec2(x, y), ivec2(0), last), 0).r;
                        float weight = (x == 0 ? 1.0 - share.x : share.x) * (y == 0 ? 1.0 - share.y : share.y);
                        if (tap < 1.0) {
                            depth += tap * weight;
                            total += weight;
                            front = min(front, tap);
                            back = max(back, tap);
                        }
                    }
                }
                if (total <= 0.0) return -1.0;
                // Between two clouds far apart there may be a ridge, and a depth behind it would hide the near one.
                // What a depth lacks to 1 is about inverse to the distance.
                return (1.0 - front) > (1.0 - back) * 1.05 ? front : depth / total;
            }

            void main() {
                vec4 color = vec4(0.0);
                float nearest = 1.0;
                for (int x = -1; x <= 1; x++) {
                    for (int y = -1; y <= 1; y++) {
                        vec2 tap = texCoord + vec2(float(x), float(y)) * texel;
                        float weight = (2.0 - abs(float(x))) * (2.0 - abs(float(y))) / 16.0;
                        color += texture(colorTexture, tap) * weight;
                        nearest = min(nearest, texture(depthTexture, tap).r);
                    }
                }
                if (color.a < 0.004) discard;
                fragColor = color;
                // Past the edge of a cloud, where only the taps around reach it, the nearest of them stands in.
                float depth = CloudDepth();
                gl_FragDepth = depth >= 0.0 ? depth : nearest;
            }
        """
    }
}
