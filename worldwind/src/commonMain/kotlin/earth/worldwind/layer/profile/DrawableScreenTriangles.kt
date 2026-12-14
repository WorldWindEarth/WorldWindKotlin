package earth.worldwind.layer.profile

import earth.worldwind.draw.DrawContext
import earth.worldwind.draw.Drawable
import earth.worldwind.render.Color
import earth.worldwind.render.buffer.BufferPool
import earth.worldwind.render.program.BasicShaderProgram
import earth.worldwind.util.Pool
import earth.worldwind.util.kgl.GL_DEPTH_TEST
import earth.worldwind.util.kgl.GL_FLOAT
import earth.worldwind.util.kgl.GL_TEXTURE0
import earth.worldwind.util.kgl.GL_TRIANGLES

/**
 * Flat-coloured triangles in screen pixels (origin at the bottom left), drawn over the scene: the parts of a HUD
 * graph. The drawable owns copies of its data, as it is drawn on the GL thread after the frame that made it.
 */
internal class DrawableScreenTriangles private constructor() : Drawable {
    var program: BasicShaderProgram? = null
    var opacity = 1f
    /** x, y pairs; every three pairs make a triangle. */
    private var vertices = FloatArray(0)
    /** Per part: its first vertex, its vertex count and its colour as four floats. */
    private var parts = FloatArray(0)
    private var partCount = 0
    private val color = Color()
    private var pool: Pool<DrawableScreenTriangles>? = null

    fun set(builder: ScreenTriangles) = apply {
        vertices = builder.vertices.copyOf(builder.vertexFloats)
        parts = builder.parts.copyOf(builder.partCount * PART_FLOATS)
        partCount = builder.partCount
    }

    override fun recycle() {
        program = null
        pool?.release(this)
        pool = null
    }

    override fun draw(dc: DrawContext) {
        val program = program ?: return
        if (partCount == 0 || !program.useProgram(dc)) return

        program.enablePickMode(false)
        program.enableTexture(false)
        dc.activeTextureUnit(GL_TEXTURE0)
        dc.defaultTexture.bindTexture(dc) // no texture bound to unit 0 otherwise warns on WebGL
        program.loadModelviewProjection(dc.screenProjection)
        program.loadOpacity(opacity)
        dc.gl.disable(GL_DEPTH_TEST)
        dc.gl.depthMask(false)
        if (vertices.size <= MAX_CHUNK_FLOATS) drawWhole(dc, program) else drawInChunks(dc, program)
        dc.gl.depthMask(true)
        dc.gl.enable(GL_DEPTH_TEST)
    }

    private fun drawWhole(dc: DrawContext, program: BasicShaderProgram) {
        val offset = dc.bindBufferPool(vertices)
        if (offset < 0) return
        dc.gl.vertexAttribPointer(0 /*vertexPoint*/, 2, GL_FLOAT, false, 0, offset)
        for (p in 0 until partCount) {
            loadPartColor(program, p)
            dc.gl.drawArrays(GL_TRIANGLES, parts[p * PART_FLOATS].toInt(), parts[p * PART_FLOATS + 1].toInt())
        }
    }

    /** Vertices past one buffer pool block go up a chunk of whole triangles at a time. */
    private fun drawInChunks(dc: DrawContext, program: BasicShaderProgram) {
        for (p in 0 until partCount) {
            loadPartColor(program, p)
            val first = parts[p * PART_FLOATS].toInt()
            val end = first + parts[p * PART_FLOATS + 1].toInt()
            var start = first
            while (start < end) {
                val count = minOf(end - start, MAX_CHUNK_FLOATS / 2)
                val offset = dc.bindBufferPool(vertices.copyOfRange(start * 2, (start + count) * 2))
                if (offset < 0) return
                dc.gl.vertexAttribPointer(0 /*vertexPoint*/, 2, GL_FLOAT, false, 0, offset)
                dc.gl.drawArrays(GL_TRIANGLES, 0, count)
                start += count
            }
        }
    }

    private fun loadPartColor(program: BasicShaderProgram, part: Int) {
        val k = part * PART_FLOATS
        color.set(parts[k + 2], parts[k + 3], parts[k + 4], parts[k + 5])
        program.loadColor(color)
    }

    companion object {
        val KEY = DrawableScreenTriangles::class
        const val PART_FLOATS = 6
        /** Floats in one buffer pool block, rounded down to whole triangles of x, y vertices. */
        internal const val MAX_CHUNK_FLOATS = BufferPool.DEFAULT_BLOCK_SIZE / Float.SIZE_BYTES / 6 * 6

        fun obtain(pool: Pool<DrawableScreenTriangles>): DrawableScreenTriangles {
            val instance = pool.acquire() ?: DrawableScreenTriangles()
            instance.pool = pool
            return instance
        }
    }
}

/**
 * Collects flat-coloured screen-space triangles for [DrawableScreenTriangles]: filled rectangles, lines as thin quads
 * and filled areas under a polyline. Reused from frame to frame.
 */
internal class ScreenTriangles {
    var vertices = FloatArray(1024)
        private set
    var vertexFloats = 0
        private set
    var parts = FloatArray(16 * DrawableScreenTriangles.PART_FLOATS)
        private set
    var partCount = 0
        private set

    private var partStart = 0
    private val partColor = Color()

    fun clear() {
        vertexFloats = 0
        partCount = 0
        partStart = 0
    }

    /** Starts a part drawn in [color], multiplied by [alpha]; the triangles added next belong to it. */
    fun color(color: Color, alpha: Float = 1f) = apply {
        closePart()
        partColor.set(color.red, color.green, color.blue, color.alpha * alpha)
    }

    fun rectangle(x: Double, y: Double, width: Double, height: Double) = apply {
        quad(x, y, x + width, y, x + width, y + height, x, y + height)
    }

    /** A line [width] pixels wide from ([x1], [y1]) to ([x2], [y2]). */
    fun line(x1: Double, y1: Double, x2: Double, y2: Double, width: Double) = apply {
        val dx = x2 - x1
        val dy = y2 - y1
        val length = kotlin.math.sqrt(dx * dx + dy * dy)
        if (length == 0.0) return@apply
        val nx = -dy / length * width / 2
        val ny = dx / length * width / 2
        quad(x1 + nx, y1 + ny, x1 - nx, y1 - ny, x2 - nx, y2 - ny, x2 + nx, y2 + ny)
    }

    /** The area between y = [baseY] and the polyline through [xs], [ys], its first [count] points. */
    fun area(xs: DoubleArray, ys: DoubleArray, count: Int, baseY: Double) = apply {
        for (i in 0 until count - 1) quad(xs[i], baseY, xs[i + 1], baseY, xs[i + 1], ys[i + 1], xs[i], ys[i])
    }

    /** The polyline through [xs], [ys], its first [count] points, [width] pixels wide. */
    fun polyline(xs: DoubleArray, ys: DoubleArray, count: Int, width: Double) = apply {
        for (i in 0 until count - 1) line(xs[i], ys[i], xs[i + 1], ys[i + 1], width)
    }

    /** Closes the last part; call before handing the triangles to a drawable. */
    fun finish() = apply { closePart() }

    private fun quad(
        x1: Double, y1: Double, x2: Double, y2: Double, x3: Double, y3: Double, x4: Double, y4: Double
    ) {
        vertex(x1, y1); vertex(x2, y2); vertex(x3, y3)
        vertex(x1, y1); vertex(x3, y3); vertex(x4, y4)
    }

    private fun vertex(x: Double, y: Double) {
        if (vertexFloats + 2 > vertices.size) vertices = vertices.copyOf(vertices.size * 2)
        vertices[vertexFloats++] = x.toFloat()
        vertices[vertexFloats++] = y.toFloat()
    }

    private fun closePart() {
        val vertexCount = vertexFloats / 2 - partStart
        if (vertexCount > 0) {
            if ((partCount + 1) * DrawableScreenTriangles.PART_FLOATS > parts.size) parts = parts.copyOf(parts.size * 2)
            val k = partCount++ * DrawableScreenTriangles.PART_FLOATS
            parts[k] = partStart.toFloat()
            parts[k + 1] = vertexCount.toFloat()
            parts[k + 2] = partColor.red
            parts[k + 3] = partColor.green
            parts[k + 4] = partColor.blue
            parts[k + 5] = partColor.alpha
        }
        partStart = vertexFloats / 2
    }
}
