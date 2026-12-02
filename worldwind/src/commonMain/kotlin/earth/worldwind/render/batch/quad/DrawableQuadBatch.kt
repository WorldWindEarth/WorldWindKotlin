package earth.worldwind.render.batch.quad

import earth.worldwind.draw.DrawContext
import earth.worldwind.draw.Drawable
import earth.worldwind.geom.Matrix4
import earth.worldwind.geom.Vec3
import earth.worldwind.render.RenderContext
import earth.worldwind.render.Texture
import earth.worldwind.render.buffer.BufferObject
import earth.worldwind.util.Pool
import earth.worldwind.util.kgl.*
import kotlin.jvm.JvmStatic
import kotlin.math.abs

/**
 * Draws a batch of placemark icons, leaders and label glyphs from chunked vertex buffers and a shared 16-bit index
 * buffer: one draw call per segment, a run of quads sharing a texture and depth test state within one chunk (two for
 * glyphs in the opaque pass: the glyphs, then their fills on top, so that no neighbour's outline covers a fill; the
 * soft pass draws glyphs once, so that OIT never averages a glyph's fill with its own outline). Per-icon placement is
 * computed by
 * [QuadBatchProgram]; this drawable carries the frame's camera state, the chunk buffers and the segments.
 *
 * Vertex format, [STRIDE] bytes:
 *
 * | Bytes | Attribute       | Type                         | Content                                               |
 * |-------|-----------------|------------------------------|-------------------------------------------------------|
 * | 0-11  | vertexPoint     | 3 floats                     | point relative to the batch origin                    |
 * | 12-15 | vertexFlags     | 4 unsigned bytes             | corner (0-3, plus 4 for a leader), rotation and tilt  |
 * |       |                 |                              | relative to globe, visible                            |
 * | 16-19 | vertexNormal    | 4 normalized bytes           | billboard normal, zero when billboarding is off;      |
 * |       |                 |                              | direction from ground to place of a leader;           |
 * |       |                 |                              | premultiplied outline color (0-127) of a glyph        |
 * | 20-27 | vertexSize      | 4 shorts                     | width, height, offset x, offset y in quarter pixels   |
 * | 28-35 | vertexAngles    | 4 normalized shorts          | rotation / pi, tilt / pi, minimum image scale / 32,   |
 * |       |                 |                              | depth bias in depth buffer steps                      |
 * | 36-39 | vertexColor     | 4 normalized unsigned bytes  | premultiplied color                                   |
 * | 40-43 | vertexThreshold | 1 float                      | eye-distance scaling threshold, negative when off;    |
 * |       |                 |                              | length of a leader in meters                          |
 * | 44-47 | vertexTexCoord  | 2 normalized unsigned shorts | the corner's texture coordinate: 0 or 1 for an icon,  |
 * |       |                 |                              | its place in a glyph atlas page for a glyph           |
 */
internal class DrawableQuadBatch private constructor() : Drawable {
    var program: QuadBatchProgram? = null
    var indexBuffer: BufferObject? = null
    /** Modelview with the batch origin folded in: vertex points are relative to the origin. */
    val modelview = Matrix4()
    val projection = Matrix4()
    /** Camera point relative to the batch origin. */
    val eyePoint = Vec3()
    var viewportX = 0f
    var viewportY = 0f
    var viewportWidth = 0f
    var viewportHeight = 0f
    var heading = 0f
    var tilt = 0f
    var pixelSizeFactor = 0f
    /** Viewing distance used as the camera distance in 2D; 0 in 3D. */
    var viewingDistance2D = 0f
    var horizonDistance = 0f
    var depthOffset = 0f
    var opacity = 1f
    /**
     * Which fragments this drawable draws: [ALPHA_PASS_ALL], or [ALPHA_PASS_OPAQUE] (with depth writes) and
     * [ALPHA_PASS_SOFT] (icon edges, without depth writes) as two drawables. Icons are drawn in run order, not far to
     * near as individual placemarks are: if a near icon's soft edge wrote depth before a far icon was drawn, the far
     * icon would be cut along that edge. The opaque pass of every batch is ordered before the soft pass of any batch,
     * so soft fragments blend over everything behind them and depth alone decides between opaque ones.
     */
    var alphaPass = ALPHA_PASS_ALL
    var segmentCount = 0
        private set
    private var chunkBuffers = arrayOfNulls<BufferObject>(4)
    private var chunkCount = 0
    private var segmentChunk = IntArray(8)
    private var segmentFirst = IntArray(8)
    private var segmentSize = IntArray(8)
    private var segmentDepthTest = BooleanArray(8)
    private var segmentTextures = arrayOfNulls<Texture>(8)
    private var segmentGlyphs = BooleanArray(8)
    private var pool: Pool<DrawableQuadBatch>? = null

    companion object {
        val KEY = DrawableQuadBatch::class
        /** Bytes per vertex. */
        const val STRIDE = 48
        /** Ints per vertex: vertex data is written as packed ints. */
        const val STRIDE_INTS = STRIDE / Int.SIZE_BYTES
        private const val INDICES_PER_QUAD = 6
        /** The last vertex attribute index; attribute 0 (vertexPoint) is enabled by default. */
        private const val ATTRIBUTES = 7
        const val ALPHA_PASS_ALL = 0
        const val ALPHA_PASS_OPAQUE = 1
        const val ALPHA_PASS_SOFT = 2

        @JvmStatic
        fun obtain(pool: Pool<DrawableQuadBatch>): DrawableQuadBatch {
            val instance = pool.acquire() ?: DrawableQuadBatch()
            instance.pool = pool
            return instance
        }
    }

    /** Captures the camera state this frame's icons are placed with, relative to the batch [origin]. */
    fun prepareFrame(rc: RenderContext, origin: Vec3, defaultDepthOffset: Double) {
        modelview.copy(rc.modelview).multiplyByTranslation(origin.x, origin.y, origin.z)
        projection.copy(rc.projection)
        eyePoint.copy(rc.cameraPoint).subtract(origin)
        viewportX = rc.viewport.x.toFloat()
        viewportY = rc.viewport.y.toFloat()
        viewportWidth = rc.viewport.width.toFloat()
        viewportHeight = rc.viewport.height.toFloat()
        heading = rc.camera.heading.inRadians.toFloat()
        tilt = rc.camera.tilt.inRadians.toFloat()
        pixelSizeFactor = rc.pixelSizeAtDistance(1.0).toFloat()
        viewingDistance2D = if (rc.globe.is2D) rc.viewingDistance.toFloat() else 0f
        horizonDistance = rc.horizonDistance.toFloat()
        val absTilt = abs(rc.camera.tilt.inDegrees)
        depthOffset = if (absTilt <= 90) ((1 - absTilt / 90) * defaultDepthOffset).toFloat() else 0f
        opacity = rc.currentLayer.opacity
    }

    fun setChunkBuffer(chunk: Int, buffer: BufferObject) {
        if (chunk >= chunkBuffers.size) chunkBuffers = chunkBuffers.copyOf(maxOf(chunk + 1, chunkBuffers.size * 2))
        chunkBuffers[chunk] = buffer
        if (chunk >= chunkCount) chunkCount = chunk + 1
    }

    /**
     * Adds a draw of [quadCount] quads from [firstQuad] within [chunk], of label glyphs with [isGlyphs]. Segments must be
     * added in chunk order.
     */
    fun addSegment(
        chunk: Int, firstQuad: Int, quadCount: Int, texture: Texture?, isDepthTest: Boolean, isGlyphs: Boolean
    ) {
        if (segmentCount == segmentFirst.size) {
            val capacity = segmentCount * 2
            segmentChunk = segmentChunk.copyOf(capacity)
            segmentFirst = segmentFirst.copyOf(capacity)
            segmentSize = segmentSize.copyOf(capacity)
            segmentDepthTest = segmentDepthTest.copyOf(capacity)
            segmentTextures = segmentTextures.copyOf(capacity)
            segmentGlyphs = segmentGlyphs.copyOf(capacity)
        }
        segmentChunk[segmentCount] = chunk
        segmentFirst[segmentCount] = firstQuad
        segmentSize[segmentCount] = quadCount
        segmentDepthTest[segmentCount] = isDepthTest
        segmentTextures[segmentCount] = texture
        segmentGlyphs[segmentCount] = isGlyphs
        segmentCount++
    }

    /** Segment [i]'s quad count. */
    internal fun segmentSize(i: Int) = segmentSize[i]

    /** Whether segment [i] holds label glyphs. */
    internal fun isGlyphSegment(i: Int) = segmentGlyphs[i]

    /** Copies the frame state and chunk buffers of [source], without its segments: the same cell drawn by another pass. */
    fun copyFrame(source: DrawableQuadBatch) {
        program = source.program
        indexBuffer = source.indexBuffer
        modelview.copy(source.modelview)
        projection.copy(source.projection)
        eyePoint.copy(source.eyePoint)
        viewportX = source.viewportX
        viewportY = source.viewportY
        viewportWidth = source.viewportWidth
        viewportHeight = source.viewportHeight
        heading = source.heading
        tilt = source.tilt
        pixelSizeFactor = source.pixelSizeFactor
        viewingDistance2D = source.viewingDistance2D
        horizonDistance = source.horizonDistance
        depthOffset = source.depthOffset
        opacity = source.opacity
        for (i in 0 until source.chunkCount) source.chunkBuffers[i]?.let { setChunkBuffer(i, it) }
    }

    override fun recycle() {
        for (i in 0 until segmentCount) segmentTextures[i] = null
        for (i in 0 until chunkCount) chunkBuffers[i] = null
        segmentCount = 0
        chunkCount = 0
        program = null
        indexBuffer = null
        alphaPass = ALPHA_PASS_ALL
        pool?.release(this)
        pool = null
    }

    override fun draw(dc: DrawContext) {
        val program = dc.programFor(program ?: return)
        val indexBuffer = indexBuffer ?: return
        if (!program.useProgram(dc)) return
        if (!indexBuffer.bindBuffer(dc)) return // the first upload has not happened yet

        program.loadFrame(this, 1f / (1 shl dc.depthBits))
        dc.activeTextureUnit(GL_TEXTURE0)

        val gl = dc.gl
        val isSoftPass = alphaPass == ALPHA_PASS_SOFT
        if (isSoftPass) gl.depthMask(false)
        for (i in 1..ATTRIBUTES) gl.enableVertexAttribArray(i) // only vertexPoint is enabled by default
        var boundChunk = -1
        var chunkReady = false
        for (i in 0 until segmentCount) {
            val chunk = segmentChunk[i]
            if (chunk != boundChunk) {
                boundChunk = chunk
                chunkReady = chunkBuffers[chunk]?.bindBuffer(dc) == true // not uploaded yet: skip its segments
                if (chunkReady) setAttributePointers(gl)
            }
            if (!chunkReady) continue

            val texture = segmentTextures[i]
            val isGlyphs = segmentGlyphs[i]
            if (texture?.bindTexture(dc) == true) {
                program.enableTexture(true)
                program.loadTexCoordMatrix(texture.coordTransform)
            } else {
                // Glyphs without their atlas page would draw as solid quads.
                if (isGlyphs) continue
                program.enableTexture(false)
                // prevent "RENDER WARNING: there is no texture bound to unit 0"
                dc.defaultTexture.bindTexture(dc)
            }
            val isDepthTest = segmentDepthTest[i]
            if (!isDepthTest) gl.disable(GL_DEPTH_TEST)
            val offset = segmentFirst[i] * INDICES_PER_QUAD * Short.SIZE_BYTES
            val count = segmentSize[i] * INDICES_PER_QUAD
            if (isGlyphs) {
                program.loadGlyphPass(QuadBatchProgram.GLYPH_PASS_GLYPH)
                gl.drawElements(GL_TRIANGLES, count, GL_UNSIGNED_SHORT, offset)
                if (!isSoftPass) {
                    program.loadGlyphPass(QuadBatchProgram.GLYPH_PASS_FILL)
                    gl.drawElements(GL_TRIANGLES, count, GL_UNSIGNED_SHORT, offset)
                }
            } else {
                program.loadGlyphPass(QuadBatchProgram.GLYPH_PASS_NONE)
                gl.drawElements(GL_TRIANGLES, count, GL_UNSIGNED_SHORT, offset)
            }
            if (!isDepthTest) gl.enable(GL_DEPTH_TEST)
        }
        program.loadGlyphPass(QuadBatchProgram.GLYPH_PASS_NONE)

        // Restore the default WorldWind OpenGL state.
        for (i in 1..ATTRIBUTES) gl.disableVertexAttribArray(i)
        if (isSoftPass) gl.depthMask(true)
    }

    /** Points the vertex attributes at the bound chunk buffer, in the [STRIDE] format. */
    private fun setAttributePointers(gl: Kgl) {
        gl.vertexAttribPointer(0 /*vertexPoint*/, 3, GL_FLOAT, false, STRIDE, 0)
        gl.vertexAttribPointer(1 /*vertexFlags*/, 4, GL_UNSIGNED_BYTE, false, STRIDE, 12)
        gl.vertexAttribPointer(2 /*vertexNormal*/, 4, GL_BYTE, true, STRIDE, 16)
        gl.vertexAttribPointer(3 /*vertexSize*/, 4, GL_SHORT, false, STRIDE, 20)
        gl.vertexAttribPointer(4 /*vertexAngles*/, 4, GL_SHORT, true, STRIDE, 28)
        gl.vertexAttribPointer(5 /*vertexColor*/, 4, GL_UNSIGNED_BYTE, true, STRIDE, 36)
        gl.vertexAttribPointer(6 /*vertexThreshold*/, 1, GL_FLOAT, false, STRIDE, 40)
        gl.vertexAttribPointer(7 /*vertexTexCoord*/, 2, GL_UNSIGNED_SHORT, true, STRIDE, 44)
    }
}
