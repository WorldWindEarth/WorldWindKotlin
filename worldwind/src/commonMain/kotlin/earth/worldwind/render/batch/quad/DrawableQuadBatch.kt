package earth.worldwind.render.batch.quad

import earth.worldwind.draw.DrawContext
import earth.worldwind.draw.Drawable
import earth.worldwind.geom.Matrix4
import earth.worldwind.geom.Vec3
import earth.worldwind.render.ImageAtlas
import earth.worldwind.render.RenderContext
import earth.worldwind.render.Texture
import earth.worldwind.render.buffer.BufferObject
import earth.worldwind.util.Pool
import earth.worldwind.util.kgl.*
import kotlin.jvm.JvmStatic
import kotlin.math.abs

/**
 * Draws a batch of placemark icons and leaders from chunked vertex buffers and a shared 16-bit index buffer: one draw
 * call per segment, a run of quads sharing a texture and depth test state within one chunk. An icon is a quad of its
 * own image, or of its place in an [earth.worldwind.render.IconAtlas] page. Per-icon placement is computed
 * by [QuadBatchProgram]; this drawable carries the frame's camera state, the chunk buffers and the segments.
 *
 * Vertex format, [STRIDE] bytes:
 *
 * | Bytes | Attribute       | Type                         | Content                                               |
 * |-------|-----------------|------------------------------|-------------------------------------------------------|
 * | 0-11  | vertexPoint     | 3 floats                     | point relative to the batch origin                    |
 * | 12-15 | vertexFlags     | 4 unsigned bytes             | corner (0-3, plus 4 for a leader), rotation and tilt  |
 * |       |                 |                              | relative to globe, visible                            |
 * | 16-19 | vertexNormal    | 4 normalized bytes           | billboard normal, zero when billboarding is off;      |
 * |       |                 |                              | direction from ground to place of a leader            |
 * | 20-27 | vertexSize      | 4 shorts                     | width, height, offset x, offset y in quarter pixels;  |
 * |       |                 |                              | a leader: width, its icon's minimum scale, and its    |
 * |       |                 |                              | icon's threshold in meters (low and high shorts)      |
 * | 28-35 | vertexAngles    | 4 normalized shorts          | rotation / pi, tilt / pi, minimum image scale / 32,   |
 * |       |                 |                              | depth bias in depth buffer steps; a leader: the       |
 * |       |                 |                              | billboard normal and its icon's offset y in quarter   |
 * |       |                 |                              | pixels                                                |
 * | 36-39 | vertexColor     | 4 normalized unsigned bytes  | premultiplied color                                   |
 * | 40-43 | vertexThreshold | 1 float                      | eye-distance scaling threshold, negative when off;    |
 * |       |                 |                              | length of a leader in meters                          |
 * | 44-47 | vertexTexCoord  | 2 normalized unsigned shorts | the corner's texture coordinate: 0 or 1 for an icon,  |
 * |       |                 |                              | its place in an icon atlas page                       |
 *
 * A picking pass ([ALPHA_PASS_PICK]) reads vertexColor from a pick color buffer of its own per chunk instead, 4
 * normalized unsigned bytes per vertex: a picked member's pick color, opaque, or transparent for the quads of members
 * not picked, which draw nothing.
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
     * Which fragments this drawable draws: [ALPHA_PASS_ALL], or [ALPHA_PASS_OPAQUE] and [ALPHA_PASS_SOFT] (icon edges)
     * as two drawables. Only [ALPHA_PASS_OPAQUE] writes depth. Icons are drawn in run order, not far to
     * near as individual placemarks are: if a near icon's soft edge wrote depth before a far icon was drawn, the far
     * icon would be cut along that edge. Soft passes and [ALPHA_PASS_ALL] draw in the order-independent transparency
     * pass, after every batch's opaque pass, so soft fragments blend over everything behind them and depth alone
     * decides between opaque ones.
     */
    var alphaPass = ALPHA_PASS_ALL
    var segmentCount = 0
        private set
    private var chunkBuffers = arrayOfNulls<BufferObject>(4)
    /** For a picking pass: each chunk's pick colors; a chunk without them draws nothing. */
    private var pickBuffers = arrayOfNulls<BufferObject>(4)
    private var chunkCount = 0
    private var segmentChunk = IntArray(8)
    private var segmentFirst = IntArray(8)
    private var segmentSize = IntArray(8)
    private var segmentDepthTest = BooleanArray(8)
    private var segmentTextures = arrayOfNulls<Texture>(8)
    private var segmentAtlas = BooleanArray(8)
    /** For a segment drawn from the icon atlas: its page, and the page epoch its quads were written against. */
    private var segmentPages = arrayOfNulls<ImageAtlas.Page>(8)
    private var segmentPageEpochs = IntArray(8)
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
        /**
         * Picking: every texel at least half opaque, in its quad's pick color, with depth writes. Only the chunks
         * given pick colors ([setPickBuffer]) draw.
         */
        const val ALPHA_PASS_PICK = 3
        /** Bytes per vertex of a pick color buffer. */
        private const val PICK_STRIDE = 4
        /**
         * One step of a 24-bit depth buffer, the unit of each quad's depth bias. Batches draw into 24-bit buffers: the
         * OIT scene framebuffer and the pick framebuffer (`GL_DEPTH24_STENCIL8`, as batching needs sized formats).
         */
        internal const val DEPTH_STEP = 1f / (1 shl 24)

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

    /** Sets [chunk]'s pick colors, for a picking pass ([ALPHA_PASS_PICK]). */
    fun setPickBuffer(chunk: Int, buffer: BufferObject) {
        if (chunk >= pickBuffers.size) pickBuffers = pickBuffers.copyOf(maxOf(chunk + 1, pickBuffers.size * 2))
        pickBuffers[chunk] = buffer
    }

    /**
     * Adds a draw of [quadCount] quads from [firstQuad] within [chunk]. A segment drawn from the icon atlas ([isAtlas])
     * names its [page] and the page [pageEpoch] this frame: it is drawn only once the GL thread cleared the
     * page's contents of that epoch. Segments must be added in chunk order.
     */
    fun addSegment(
        chunk: Int, firstQuad: Int, quadCount: Int, texture: Texture?, isDepthTest: Boolean, isAtlas: Boolean,
        page: ImageAtlas.Page? = null, pageEpoch: Int = -1
    ) {
        if (segmentCount == segmentFirst.size) {
            val capacity = segmentCount * 2
            segmentChunk = segmentChunk.copyOf(capacity)
            segmentFirst = segmentFirst.copyOf(capacity)
            segmentSize = segmentSize.copyOf(capacity)
            segmentDepthTest = segmentDepthTest.copyOf(capacity)
            segmentTextures = segmentTextures.copyOf(capacity)
            segmentAtlas = segmentAtlas.copyOf(capacity)
            segmentPages = segmentPages.copyOf(capacity)
            segmentPageEpochs = segmentPageEpochs.copyOf(capacity)
        }
        segmentChunk[segmentCount] = chunk
        segmentFirst[segmentCount] = firstQuad
        segmentSize[segmentCount] = quadCount
        segmentDepthTest[segmentCount] = isDepthTest
        segmentTextures[segmentCount] = texture
        segmentAtlas[segmentCount] = isAtlas
        segmentPages[segmentCount] = page
        segmentPageEpochs[segmentCount] = pageEpoch
        segmentCount++
    }

    /** Segment [i]'s quad count. */
    internal fun segmentSize(i: Int) = segmentSize[i]

    /** Whether segment [i] is drawn from an icon atlas page. */
    internal fun isAtlasSegment(i: Int) = segmentAtlas[i]

    /** Segment [i]'s atlas page, null for leaders and icons drawn from their own images. */
    internal fun segmentPage(i: Int) = segmentPages[i]

    /** The page epoch segment [i]'s quads were written against. */
    internal fun segmentPageEpoch(i: Int) = segmentPageEpochs[i]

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
        for (i in 0 until source.chunkCount) {
            source.chunkBuffers[i]?.let { setChunkBuffer(i, it) }
            source.pickBuffers.getOrNull(i)?.let { setPickBuffer(i, it) }
        }
    }

    override fun recycle() {
        for (i in 0 until segmentCount) {
            segmentTextures[i] = null
            segmentPages[i] = null
        }
        for (i in 0 until chunkCount) chunkBuffers[i] = null
        pickBuffers.fill(null)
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

        program.loadFrame(this, DEPTH_STEP)
        dc.activeTextureUnit(GL_TEXTURE0)

        val gl = dc.gl
        // Only opaque texels write depth: soft and translucent ones blend over what is behind them, also when the OIT
        // pass draws its drawables directly because its targets failed. Picking writes depth, as individual picking does.
        val isPick = alphaPass == ALPHA_PASS_PICK
        val writesDepth = alphaPass == ALPHA_PASS_OPAQUE || isPick
        if (!writesDepth) gl.depthMask(false)
        for (i in 1..ATTRIBUTES) gl.enableVertexAttribArray(i) // only vertexPoint is enabled by default
        var boundChunk = -1
        var chunkReady = false
        for (i in 0 until segmentCount) {
            val chunk = segmentChunk[i]
            if (chunk != boundChunk) {
                boundChunk = chunk
                chunkReady = chunkBuffers[chunk]?.bindBuffer(dc) == true // not uploaded yet: skip its segments
                if (chunkReady) setAttributePointers(gl)
                // A picking pass reads each vertex's color from the chunk's pick colors; a chunk without draws nothing.
                if (chunkReady && isPick) {
                    chunkReady = pickBuffers.getOrNull(chunk)?.bindBuffer(dc) == true
                    if (chunkReady) gl.vertexAttribPointer(5 /*vertexColor*/, 4, GL_UNSIGNED_BYTE, true, PICK_STRIDE, 0)
                }
            }
            if (!chunkReady) continue
            // An atlas page whose current contents were not cleared yet may hold an earlier layout, or nothing defined:
            // the quads would show other images, or garbage. The atlas copy drawable, earlier in the frame, clears it.
            if (segmentAtlas[i] && segmentPages[i]?.isCleared(segmentPageEpochs[i]) != true) continue

            val texture = segmentTextures[i]
            if (texture?.bindTexture(dc) == true) {
                program.enableTexture(true)
                program.loadTexCoordMatrix(texture.coordTransform)
            } else {
                // Quads without their atlas page would draw as solid rectangles.
                if (segmentAtlas[i]) continue
                program.enableTexture(false)
                // prevent "RENDER WARNING: there is no texture bound to unit 0"
                dc.defaultTexture.bindTexture(dc)
            }
            val isDepthTest = segmentDepthTest[i]
            if (!isDepthTest) gl.disable(GL_DEPTH_TEST)
            val offset = segmentFirst[i] * INDICES_PER_QUAD * Short.SIZE_BYTES
            val count = segmentSize[i] * INDICES_PER_QUAD
            gl.drawElements(GL_TRIANGLES, count, GL_UNSIGNED_SHORT, offset)
            if (!isDepthTest) gl.enable(GL_DEPTH_TEST)
        }

        // Restore the default WorldWind OpenGL state.
        for (i in 1..ATTRIBUTES) gl.disableVertexAttribArray(i)
        if (!writesDepth) gl.depthMask(true)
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
