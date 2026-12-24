package earth.worldwind.render.program

import earth.worldwind.draw.DrawContext
import earth.worldwind.geom.Matrix3
import earth.worldwind.geom.Matrix4
import earth.worldwind.render.Color
import earth.worldwind.util.kgl.KglUniformLocation

/**
 * Draws a texture's silhouette widened by a radius and filled with one color: a halo around an image drawn on top.
 * The unit square is drawn [radius] larger on each side than the image; [radius] is a fraction of the image's size.
 */
class ImageHaloShaderProgram : AbstractShaderProgram() {
    override var programSources = arrayOf(
        """
            uniform mat4 mvpMatrix;
            uniform vec2 radius;

            attribute vec4 vertexPoint;
            attribute vec2 vertexTexCoord;

            varying vec2 unitCoord;
            varying vec2 sampleRadius;

            void main() {
                /* Transform the vertex position by the modelview-projection matrix. */
                gl_Position = mvpMatrix * vertexPoint;

                /* The square is wider than the image by the radius on each side: map its inner part to 0..1. */
                unitCoord = vertexTexCoord * (1.0 + 2.0 * radius) - radius;
                /* A varying, as a uniform shared with the fragment shader must have its precision there too */
                sampleRadius = radius;
            }
        """.trimIndent(),
        """
            #ifdef GL_ES
            precision mediump float;
            #endif

            uniform mat3 texCoordMatrix;
            uniform vec4 color;
            uniform float opacity;
            uniform sampler2D texSampler;

            varying vec2 unitCoord;
            varying vec2 sampleRadius;

            float alphaAt(vec2 coord) {
                /* Outside the image there is nothing, whatever the texture's wrap mode. Sampled without a branch:
                   in a branch the mipmap level is undefined, and the smallest level drew lines along the edges. */
                vec2 inside = step(vec2(0.0), coord) * step(coord, vec2(1.0));
                float alpha = texture2D(texSampler, (texCoordMatrix * vec3(clamp(coord, 0.0, 1.0), 1.0)).st).a;
                return alpha * inside.x * inside.y;
            }

            void main() {
                /* The widest alpha within the radius: the image itself and two rings around it. */
                float alpha = alphaAt(unitCoord);
                for (int i = 0; i < 16; i++) {
                    float angle = float(i) * 0.3926991;
                    vec2 direction = vec2(cos(angle), sin(angle));
                    alpha = max(alpha, alphaAt(unitCoord + direction * sampleRadius));
                    alpha = max(alpha, alphaAt(unitCoord + direction * sampleRadius * 0.5));
                }
                if (alpha < 0.001) discard;
                gl_FragColor = color * alpha * opacity;
            }
        """.trimIndent()
    )
    override val attribBindings = arrayOf("vertexPoint", "vertexTexCoord")

    private val texCoordMatrix = Matrix3()
    private val color = Color()
    private var opacity = 1.0f
    private var radiusX = 0f
    private var radiusY = 0f
    private var mvpMatrixId = KglUniformLocation.NONE
    private var texCoordMatrixId = KglUniformLocation.NONE
    private var radiusId = KglUniformLocation.NONE
    private var colorId = KglUniformLocation.NONE
    private var opacityId = KglUniformLocation.NONE
    private var texSamplerId = KglUniformLocation.NONE
    private val array = FloatArray(16)

    override fun initProgram(dc: DrawContext) {
        super.initProgram(dc)
        mvpMatrixId = gl.getUniformLocation(program, "mvpMatrix")
        Matrix4().transposeToArray(array, 0) // 4 x 4 identity matrix
        gl.uniformMatrix4fv(mvpMatrixId, 1, false, array, 0)
        texCoordMatrixId = gl.getUniformLocation(program, "texCoordMatrix")
        texCoordMatrix.transposeToArray(array, 0) // 3 x 3 identity matrix
        gl.uniformMatrix3fv(texCoordMatrixId, 1, false, array, 0)
        radiusId = gl.getUniformLocation(program, "radius")
        gl.uniform2f(radiusId, radiusX, radiusY)
        colorId = gl.getUniformLocation(program, "color")
        val alpha = color.alpha
        gl.uniform4f(colorId, color.red * alpha, color.green * alpha, color.blue * alpha, alpha)
        opacityId = gl.getUniformLocation(program, "opacity")
        gl.uniform1f(opacityId, opacity)
        texSamplerId = gl.getUniformLocation(program, "texSampler")
        gl.uniform1i(texSamplerId, 0) // GL_TEXTURE0
    }

    fun loadModelviewProjection(matrix: Matrix4) {
        matrix.transposeToArray(array, 0)
        gl.uniformMatrix4fv(mvpMatrixId, 1, false, array, 0)
    }

    fun loadTexCoordMatrix(matrix: Matrix3) {
        if (texCoordMatrix != matrix) {
            texCoordMatrix.copy(matrix)
            matrix.transposeToArray(array, 0)
            gl.uniformMatrix3fv(texCoordMatrixId, 1, false, array, 0)
        }
    }

    fun loadRadius(x: Float, y: Float) {
        if (radiusX != x || radiusY != y) {
            radiusX = x
            radiusY = y
            gl.uniform2f(radiusId, x, y)
        }
    }

    fun loadColor(color: Color) {
        if (this.color != color) {
            this.color.copy(color)
            val alpha = color.alpha
            gl.uniform4f(colorId, color.red * alpha, color.green * alpha, color.blue * alpha, alpha)
        }
    }

    fun loadOpacity(opacity: Float) {
        if (this.opacity != opacity) {
            this.opacity = opacity
            gl.uniform1f(opacityId, opacity)
        }
    }
}
