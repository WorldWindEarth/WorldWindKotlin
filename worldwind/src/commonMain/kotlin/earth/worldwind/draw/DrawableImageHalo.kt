package earth.worldwind.draw

import earth.worldwind.geom.Matrix4
import earth.worldwind.render.Color
import earth.worldwind.render.Texture
import earth.worldwind.render.program.ImageHaloShaderProgram
import earth.worldwind.util.Pool
import earth.worldwind.util.kgl.GL_DEPTH_TEST
import earth.worldwind.util.kgl.GL_FLOAT
import earth.worldwind.util.kgl.GL_TEXTURE0
import earth.worldwind.util.kgl.GL_TRIANGLE_STRIP
import kotlin.jvm.JvmStatic

/**
 * Draws the halo of a screen image with [ImageHaloShaderProgram]. [unitSquareTransform] places the square that
 * holds the image and the halo around it; [radiusX] and [radiusY] are the halo width as fractions of the image.
 */
open class DrawableImageHalo protected constructor(): Drawable {
    val unitSquareTransform = Matrix4()
    val color = Color()
    var opacity = 1.0f
    var radiusX = 0f
    var radiusY = 0f
    var enableDepthTest = true
    /** Whether the clouds leave this halo visible over them (see [CloudStencil.MARK]). */
    var isAboveClouds = false
    var program: ImageHaloShaderProgram? = null
    var texture: Texture? = null
    private var pool: Pool<DrawableImageHalo>? = null
    private val mvpMatrix = Matrix4()

    companion object {
        val KEY = DrawableImageHalo::class

        @JvmStatic
        fun obtain(pool: Pool<DrawableImageHalo>): DrawableImageHalo {
            val instance = pool.acquire() ?: DrawableImageHalo()
            instance.pool = pool
            return instance
        }
    }

    /** The halo writes no depth, so under the clouds it leaves the mark of what it is drawn over alone. */
    override val cloudStencil get() = if (isAboveClouds) CloudStencil.MARK else CloudStencil.KEEP

    override fun recycle() {
        isAboveClouds = false
        program = null
        texture = null
        pool?.release(this)
        pool = null
    }

    override fun draw(dc: DrawContext) {
        val program = program ?: return // program unspecified
        val texture = texture ?: return // nothing to draw a halo around
        if (!program.useProgram(dc)) return // program failed to build
        if (!dc.unitSquareBuffer.bindBuffer(dc)) return // vertex buffer failed to bind
        dc.activeTextureUnit(GL_TEXTURE0)
        if (!texture.bindTexture(dc)) return // texture failed to bind

        program.loadColor(color)
        program.loadOpacity(opacity)
        program.loadRadius(radiusX, radiusY)
        program.loadTexCoordMatrix(texture.coordTransform)
        mvpMatrix.setToMultiply(dc.screenProjection, unitSquareTransform)
        program.loadModelviewProjection(mvpMatrix)

        // The image drawn next covers the halo's middle; the halo writes no depth of its own.
        dc.gl.depthMask(false)
        if (!enableDepthTest) dc.gl.disable(GL_DEPTH_TEST)
        dc.gl.enableVertexAttribArray(1 /*vertexTexCoord*/) // only vertexPoint is enabled by default
        dc.gl.vertexAttribPointer(0 /*vertexPoint*/, 2, GL_FLOAT, false, 0, 0)
        dc.gl.vertexAttribPointer(1 /*vertexTexCoord*/, 2, GL_FLOAT, false, 0, 0)
        dc.gl.drawArrays(GL_TRIANGLE_STRIP, 0, 4)

        // Restore the default WorldWind OpenGL state.
        dc.gl.disableVertexAttribArray(1 /*vertexTexCoord*/)
        if (!enableDepthTest) dc.gl.enable(GL_DEPTH_TEST)
        dc.gl.depthMask(true)
    }
}
