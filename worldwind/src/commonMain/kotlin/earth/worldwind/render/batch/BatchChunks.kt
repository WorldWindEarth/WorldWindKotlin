package earth.worldwind.render.batch

import earth.worldwind.render.RenderContext
import earth.worldwind.render.buffer.BufferObject
import earth.worldwind.util.NumericArray
import earth.worldwind.util.SynchronizedPool
import earth.worldwind.util.kgl.GL_ARRAY_BUFFER
import kotlin.concurrent.Volatile

/**
 * Uploads of changed (not newly laid out) chunks allowed per frame, shared by every cell of one index, so a bulk change
 * of many members spreads its uploads over frames instead of uploading the whole data set at once.
 */
internal class UploadBudget(private val uploadsPerFrame: Int) {
    private var frame = -1L
    private var remaining = 0

    /** Takes one upload from [frame]'s budget, if any is left. */
    fun take(frame: Long): Boolean {
        if (frame != this.frame) {
            this.frame = frame
            remaining = uploadsPerFrame
        }
        if (remaining == 0) return false
        remaining--
        return true
    }
}

/**
 * The GPU data of one batch cell, split into chunks of up to [chunkPrimitives] primitives, each uploaded to its own
 * buffer as a whole when any of its primitives changes. Knows nothing of the data format: a primitive is
 * [primitiveInts] ints (for an icon quad, four vertices of its stride; for a shape batch, one float of a vertex or one
 * element index, in a single chunk of [UNBOUNDED] primitives).
 *
 * A [layout] sizes the chunks and makes every one of them upload in the same frame. Outside layouts, changed chunks
 * take uploads from the index's [budget], in turns, and keep their previous content until then; without a budget only
 * layouts upload. Outside layouts at most one upload per chunk is in flight, so memory stays bounded however far the
 * GL thread lags.
 *
 * A bounded chunk uploads a copy of its data, pooled, since its primitives change in place from frame to frame. An
 * [UNBOUNDED] chunk (a shape batch's buffer) is written only by layouts, so it uploads its data itself, without a copy:
 * a layout while that upload is in flight writes into a new array and leaves the one in flight to the GL thread, so a
 * cell holds a second copy of its data only while the GL thread has not reached the previous upload yet. Without
 * [keepsUploadedData], an [UNBOUNDED] chunk hands its data over to the upload and keeps nothing: the GPU holds the only
 * copy then, and when its buffer is gone (evicted from the render resource cache, the GL context lost, or the upload
 * dropped with a frame that was not drawn) the owner lays the chunk out again (see [isDataLost]).
 *
 * Render thread only, except the upload completion flags, which the GL thread clears.
 */
internal class BatchChunks(
    /** Ints per primitive. */
    private val primitiveInts: Int,
    /** Primitives per chunk at most. */
    val chunkPrimitives: Int,
    /** Chunk data grows in steps of this many primitives. */
    private val growthPrimitives: Int,
    /** Uploads of changed chunks outside layouts, shared with the other cells of the index; null for none. */
    private val budget: UploadBudget?,
    /** The buffers' target: vertex data, or element indices. */
    private val target: Int = GL_ARRAY_BUFFER,
    /**
     * Whether an [UNBOUNDED] chunk keeps its data once offered for upload, to upload it again when its buffer is gone.
     * False hands it over to the upload, and the owner lays the chunk out again instead (see [isDataLost]).
     */
    private val keepsUploadedData: Boolean = true
) {
    private class Chunk {
        /** Vertex data, sized to [primitiveCount] rounded up to [growthPrimitives]. */
        var data = IntArray(0)
        val bufferKey = Any()
        var primitiveCount = 0
        var version = 0
        var isDirty = false
        /** Set by a layout: the chunk must upload this frame, whatever the budget, to match the new layout. */
        var isLayoutDirty = false
        /** Set while an upload of this chunk is queued; cleared once the latest one is uploaded or dropped. */
        @Volatile var isUploading = false
        /** The version and buffer of the latest queued upload, so only that upload's completion clears [isUploading]. */
        @Volatile var uploadingVersion = -1
        var uploadingBuffer: BufferObject? = null
        /** The data array of an [UNBOUNDED] chunk an upload in flight reads, until it is uploaded or dropped. */
        @Volatile var uploadingData: IntArray? = null
        /** Whether [data] was handed over to its upload (see [keepsUploadedData]). */
        var isDataReleased = false
    }

    private val chunks = ArrayList<Chunk>()
    /** Upload copies of chunk data, returned once the GL thread has uploaded (or a dropped frame let go of) them. */
    private var uploadPool = SynchronizedPool<IntArray>()
    /** The chunk after the one that last used the budget: the next frame starts there, so every chunk gets its turn. */
    private var uploadCursor = 0
    /** [uploadCursor] when this frame's uploads began: [uploadOrder] stays fixed while uploads move the cursor. */
    private var uploadStart = 0

    /** Primitives laid out by the last [layout]. */
    var primitiveCount = 0
        private set
    val chunkCount get() = chunks.size
    /** Ints the chunks hold on the render thread: their data arrays, without uploads in flight. */
    val retainedInts get() = chunks.sumOf { it.data.size }

    /**
     * Sizes the chunks for [count] primitives. Every chunk is rewritten by the caller and uploads this frame: into a new
     * array when the current one is too small, or when an upload in flight still reads it.
     */
    fun layout(count: Int) {
        primitiveCount = count
        val chunkCount = (count + chunkPrimitives - 1) / chunkPrimitives
        while (chunks.size < chunkCount) chunks.add(Chunk())
        while (chunks.size > chunkCount) chunks.removeAt(chunks.size - 1)
        for (i in 0 until chunkCount) {
            val chunk = chunks[i]
            chunk.primitiveCount = minOf(chunkPrimitives, count - i * chunkPrimitives)
            val capacity = minOf(chunkPrimitives, roundUp(chunk.primitiveCount, growthPrimitives)) * primitiveInts
            if (chunk.data.size < capacity || chunk.data === chunk.uploadingData) chunk.data = IntArray(capacity)
            chunk.isDataReleased = false
            chunk.isDirty = true
            chunk.isLayoutDirty = true
        }
    }

    /** The chunk holding [primitive]. */
    fun chunkOf(primitive: Int) = primitive / chunkPrimitives

    /** The first primitive of [chunk]. */
    fun firstPrimitiveOf(chunk: Int) = chunk * chunkPrimitives

    /** The data array of [primitive]'s chunk, marked changed: the caller writes the primitive at [offsetOf]. */
    fun dataFor(primitive: Int): IntArray {
        val chunk = chunks[primitive / chunkPrimitives]
        chunk.isDirty = true
        return chunk.data
    }

    /** The offset of [primitive] in its chunk's data. */
    fun offsetOf(primitive: Int) = (primitive % chunkPrimitives) * primitiveInts

    /** The number of primitives in [chunk]. */
    fun primitiveCountOf(chunk: Int) = chunks[chunk].primitiveCount

    /**
     * Chunk [index]'s buffer as the last drawn frame left it, without queueing an upload: for a picking frame, which
     * draws what that frame drew. Null when the render resource cache let it go since, or when the chunk's latest
     * upload has not reached it yet: the frame that queued it is not drawn yet (a picking frame may be drawn before the
     * frame rendered just ahead of it), so the buffer may still hold another layout, whose primitives belong to other
     * members.
     */
    fun currentBuffer(rc: RenderContext, index: Int): BufferObject? {
        val chunk = chunks[index]
        val buffer = rc.renderResourceCache[chunk.bufferKey] as? BufferObject ?: return null
        return if (buffer.version >= chunk.version) buffer else null
    }

    /**
     * Whether any chunk handed its data over (see [keepsUploadedData]) and no buffer has it, nor will: the buffer was
     * evicted from the render resource cache or made again after the GL context was lost, or the upload was dropped
     * with a frame that was not drawn. The chunks then draw nothing until the owner lays them out again. An upload
     * still in flight is not lost: its callback, which the GL thread runs after it sets the buffer's version, clears
     * [Chunk.isUploading], so reading that first makes the version current.
     */
    fun isDataLost(rc: RenderContext): Boolean {
        for (i in chunks.indices) {
            val chunk = chunks[i]
            if (!chunk.isDataReleased) continue
            val buffer = rc.renderResourceCache[chunk.bufferKey] as? BufferObject ?: return true
            if (chunk.isUploading && chunk.uploadingBuffer === buffer) continue
            if (buffer.version < chunk.version) return true
        }
        return false
    }

    /** Drops every chunk. */
    fun clear() {
        chunks.clear()
        primitiveCount = 0
    }

    /**
     * Lets go of memory the chunks hold beyond their data: the pooled upload copies, and data capacity beyond the
     * primitives laid out (left by a layout that shrank). For a cell out of view, whose chunks upload nothing until it
     * is back; the contents stay as they are.
     */
    fun trim() {
        uploadPool = SynchronizedPool()
        for (i in chunks.indices) {
            val chunk = chunks[i]
            val capacity = minOf(chunkPrimitives, roundUp(chunk.primitiveCount, growthPrimitives)) * primitiveInts
            if (chunk.data.size > capacity) chunk.data = chunk.data.copyOf(capacity)
        }
    }

    /** Starts this frame's uploads. Then fetch each chunk's buffer with [buffer], in [uploadOrder]. */
    fun beginUploads() {
        uploadStart = uploadCursor
    }

    /** The chunk to fetch [i]th this frame: starting after the chunk that last used the budget. */
    fun uploadOrder(i: Int) = (i + uploadStart) % chunks.size

    /**
     * Returns chunk [index]'s vertex buffer, queueing an upload when its data changed (or the cached buffer was
     * evicted) and no upload of it is already in flight. [frame] is the index's frame counter.
     */
    fun buffer(rc: RenderContext, frame: Long, index: Int): BufferObject {
        val chunk = chunks[index]
        val buffer = rc.getBufferObject(chunk.bufferKey) { BufferObject(target, 0) }
        // A chunk whose data was handed over cannot upload again: its owner lays it out again (see isDataLost).
        if (chunk.isDataReleased) return buffer
        // While an upload is in flight, further changes wait for it, so memory stays bounded. Not after a layout,
        // which is drawn this frame and needs this frame's data, nor when the cache evicted the buffer that upload
        // went to: waiting would draw the new layout from stale data, or skip the chunk.
        if (chunk.isUploading && !chunk.isLayoutDirty && chunk.uploadingBuffer === buffer) return buffer
        // Changed chunks take turns at the index's upload budget and keep their previous content until then; a layout
        // uploads every chunk at once.
        if (chunk.isDirty && (chunk.isLayoutDirty || budget?.take(frame) == true)) {
            if (!chunk.isLayoutDirty) uploadCursor = index + 1
            chunk.isDirty = false
            chunk.isLayoutDirty = false
            chunk.version++
        }
        // Nothing new to upload: return before making the upload's callback, so a frame that changes nothing allocates
        // nothing here.
        if (buffer.version >= chunk.version) return buffer
        var upload: IntArray? = null
        val version = chunk.version
        val isOwnData = chunkPrimitives == UNBOUNDED
        rc.offerGLBufferUpload(chunk.bufferKey, version, {
            // An earlier upload finishing does not end a later one.
            if (chunk.uploadingVersion == version) chunk.isUploading = false
            // An unbounded chunk's data is free to be written in place again; a bounded chunk's copy goes back to the
            // pool for the next upload.
            upload?.let { if (isOwnData) { if (chunk.uploadingData === it) chunk.uploadingData = null } else uploadPool.release(it) }
        }) {
            val ints = chunk.primitiveCount * primitiveInts
            val array = if (isOwnData) {
                chunk.data.also { chunk.uploadingData = it }
            } else {
                val pooled = uploadPool.acquire()
                (if (pooled != null && pooled.size >= ints) pooled else IntArray(chunk.data.size)).also {
                    chunk.data.copyInto(it, 0, 0, ints)
                }
            }
            upload = array
            chunk.uploadingVersion = version
            chunk.uploadingBuffer = buffer
            chunk.isUploading = true
            NumericArray.Ints(array, ints * Int.SIZE_BYTES)
        }
        // Handed over to the upload (or already on the GPU): the upload, not the chunk, holds the data now.
        if (isOwnData && !keepsUploadedData) {
            chunk.data = EMPTY_DATA
            chunk.isDataReleased = true
        }
        return buffer
    }

    companion object {
        private val EMPTY_DATA = IntArray(0)

        /** [chunkPrimitives] for data kept in one chunk, however large: element indices address the whole buffer. */
        const val UNBOUNDED = 1 shl 30

        private fun roundUp(value: Int, step: Int) = (value + step - 1) / step * step
    }
}
