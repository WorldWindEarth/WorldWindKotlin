package earth.worldwind.render.program

import earth.worldwind.draw.DrawContext
import earth.worldwind.util.kgl.KglUniformLocation

/**
 * Full-screen passes of the order-independent transparency pipeline, drawn on `DrawContext.unitSquareBuffer`:
 *
 * - [MODE_COMPOSITE] resolves the accumulation (unit 0) and revealage (unit 1) targets over the scene. It
 *   writes the premultiplied `(average * (1 - r), 1 - r)`, where `r = Π(1 - a)` is the revealage, so the
 *   engine's global `ONE, ONE_MINUS_SRC_ALPHA` blend yields `average * (1 - r) + scene * r` for colour and
 *   the correct coverage in alpha (the window may be translucent).
 * - [MODE_COPY] copies the scene colour (unit 0) to the window as is; the caller turns blending off.
 *
 * The targets grow with the viewport and never shrink, so [loadTexScale] maps the quad onto the drawn region.
 */
internal class OitCompositeProgram : AbstractShaderProgram() {
    override var programSources: Array<String> = arrayOf(VERTEX_SHADER, FRAGMENT_SHADER)
    override val attribBindings: Array<String> = arrayOf("vertexPoint")

    private var texScaleId = KglUniformLocation.NONE
    private var modeId = KglUniformLocation.NONE
    private var texScaleX = 1f
    private var texScaleY = 1f
    private var mode = MODE_COMPOSITE

    override fun glslVersion(dc: DrawContext) = dc.gl.glslVersion3

    override fun initProgram(dc: DrawContext) {
        super.initProgram(dc)
        gl.uniform1i(gl.getUniformLocation(program, "colorSampler"), 0)
        gl.uniform1i(gl.getUniformLocation(program, "revealSampler"), 1)
        texScaleId = gl.getUniformLocation(program, "texScale")
        gl.uniform2f(texScaleId, texScaleX, texScaleY)
        modeId = gl.getUniformLocation(program, "mode")
        gl.uniform1i(modeId, mode)
    }

    fun loadTexScale(x: Float, y: Float) {
        if (texScaleX != x || texScaleY != y) {
            texScaleX = x
            texScaleY = y
            gl.uniform2f(texScaleId, x, y)
        }
    }

    fun loadMode(mode: Int) {
        if (this.mode != mode) {
            this.mode = mode
            gl.uniform1i(modeId, mode)
        }
    }

    companion object {
        const val MODE_COMPOSITE = 0
        const val MODE_COPY = 1

        private val VERTEX_SHADER = """
            uniform vec2 texScale;

            attribute vec2 vertexPoint;

            varying vec2 texCoord;

            void main() {
                gl_Position = vec4(vertexPoint * 2.0 - 1.0, 0.0, 1.0);
                texCoord = vertexPoint * texScale;
            }
        """.trimIndent()

        private val FRAGMENT_SHADER = """
            precision highp float;

            uniform sampler2D colorSampler;
            uniform sampler2D revealSampler;
            uniform int mode;

            varying vec2 texCoord;

            void main() {
                vec4 color = texture2D(colorSampler, texCoord);
                if (mode == 1) {
                    gl_FragColor = color;
                    return;
                }
                float coverage = 1.0 - color.a;
                if (coverage < 0.001) discard;
                float weights = texture2D(revealSampler, texCoord).r;
                vec3 average = color.rgb / clamp(weights, 1e-4, 5e4);
                gl_FragColor = vec4(average * coverage, coverage);
            }
        """.trimIndent()
    }
}
