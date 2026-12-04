package earth.worldwind.render.batch.shape

import earth.worldwind.globe.Globe
import earth.worldwind.render.RenderContext
import earth.worldwind.render.batch.BatchChunks
import earth.worldwind.render.buffer.BufferObject
import earth.worldwind.shape.AbstractShape
import earth.worldwind.util.IntList
import earth.worldwind.util.kgl.GL_ARRAY_BUFFER
import earth.worldwind.util.kgl.GL_ELEMENT_ARRAY_BUFFER

/**
 * What the batches of one [ShapeCell] share: the cell's copy of its shapes' assembled geometry in one fill and one line
 * buffer (vertices and elements each), rebuilt at the end of a frame in which a shape joined, changed or left, and the
 * bookkeeping that tells whether a shape's geometry in the buffers is current. [SurfaceShapeBatch] draws surface shapes
 * from them into the terrain textures, [ShapeBatch3D] draws 3D shapes in the shape group.
 *
 * Each shape's work is split by how often its inputs change:
 * - **When its geometry changes**: its assembled vertices and elements are copied into the buffers, rebased to the
 *   build's origin. Any change rebuilds the buffers at the end of the frame (see [endFrame]); until then, and while a
 *   shape keeps changing (see [JOIN_DELAY_FRAMES]), the shape renders on its own.
 * - **Every frame the cell is in view**: the checks [AbstractShape.prepareBatched] runs (visibility, content hash,
 *   active attributes), and one run per fill and outline with this frame's colors and widths, which costs no rebuild.
 */
internal abstract class ShapeBatch(protected val cell: ShapeCell) {
    /** This batch's build, unique among every batch's builds: stamps the slots it holds and versions the buffers. */
    protected var buildId = -1
        private set
    private var builtGlobeState: Globe.State? = null
    private var hasBuild = false
    /** Whether the buffers must be built again at the end of the frame: a shape joined, changed or left. */
    var needsRebuild = false
    /** This frame's shapes for the next build, in the order they were visited. */
    protected val candidates = ArrayList<ShapeCell.Slot>()
    /**
     * The four buffers, each one [BatchChunks] chunk of one-int primitives (vertex floats as raw bits, or element
     * indices): a rebuild lays them out and writes them in place, and the chunks queue each upload once, with the
     * in-flight and eviction handling the placemark batches use.
     */
    protected val fillVertices = chunks(GL_ARRAY_BUFFER)
    protected val fillElements = chunks(GL_ELEMENT_ARRAY_BUFFER)
    protected val lineVertices = chunks(GL_ARRAY_BUFFER)
    protected val lineElements = chunks(GL_ELEMENT_ARRAY_BUFFER)
    /** Whether this frame's buffers were fetched (and their uploads offered), by the first drawable. */
    private var hasFrameBuffers = false
    protected var frameFillVertices: BufferObject? = null
        private set
    protected var frameFillElements: BufferObject? = null
        private set
    protected var frameLineVertices: BufferObject? = null
        private set
    protected var frameLineElements: BufferObject? = null
        private set

    private fun chunks(target: Int) = BatchChunks(1, BatchChunks.UNBOUNDED, CHUNK_GROWTH_INTS, null, target)

    open fun beginFrame() {
        hasFrameBuffers = false
        frameFillVertices = null; frameFillElements = null; frameLineVertices = null; frameLineElements = null
        candidates.clear()
    }

    /**
     * Whether the buffers hold [slot]'s current geometry, so the batch can draw it this frame; otherwise it joins the
     * next build once its geometry held still for [JOIN_DELAY_FRAMES] (a shape seen for the first time joins at once),
     * and renders on its own meanwhile. A slot drawn from the buffers stays a candidate of the next build.
     */
    protected fun takeCurrent(rc: RenderContext, slot: ShapeCell.Slot): Boolean {
        val version = slot.shape.geometryVersion
        val frame = cell.cells.frameNumber
        if (version != slot.seenGeometryVersion) {
            slot.seenChangeFrame = if (slot.seenGeometryVersion == ShapeCell.Slot.NEVER_SEEN) {
                frame - JOIN_DELAY_FRAMES
            } else frame
            slot.seenGeometryVersion = version
        }
        if (!isCurrent(rc, slot)) {
            // Join the next build once the geometry held still, so a shape changing every frame does not rebuild the
            // cell every frame.
            if (frame - slot.seenChangeFrame >= JOIN_DELAY_FRAMES) {
                candidates.add(slot)
                needsRebuild = true
            }
            return false
        }
        candidates.add(slot)
        return true
    }

    /** Keeps a hidden shape's geometry for the next build while it is current, so showing it again costs no rebuild. */
    fun keep(rc: RenderContext, slot: ShapeCell.Slot) {
        if (isCurrent(rc, slot)) candidates.add(slot)
    }

    private fun isCurrent(rc: RenderContext, slot: ShapeCell.Slot) =
        // Equality, not identity: Globe.state makes a new, equal State on every call, so each frame has its own.
        hasBuild && slot.batchBuild == buildId && slot.batchGeometryVersion == slot.shape.geometryVersion &&
                builtGlobeState == rc.globeState

    /** Rebuilds the buffers from this frame's shapes when one joined, changed or left ([needsRebuild]). */
    open fun endFrame(rc: RenderContext) {
        if (needsRebuild) {
            buildId = nextBuildId++
            builtGlobeState = rc.globeState
            hasBuild = true
            rebuild(rc)
        }
        needsRebuild = false
        candidates.clear()
    }

    /** Lets go of the buffers' spare capacity and pooled copies (see [BatchChunks.trim]); the geometry stays. */
    fun trim() {
        fillVertices.trim()
        fillElements.trim()
        lineVertices.trim()
        lineElements.trim()
    }

    open fun clear() {
        candidates.clear()
        hasBuild = false
        fillVertices.clear()
        fillElements.clear()
        lineVertices.clear()
        lineElements.clear()
    }

    /**
     * Copies the geometry of this frame's candidates into the buffers for [buildId], stamping each slot copied with it
     * (and the geometry version it copied) and the others with -1.
     */
    protected abstract fun rebuild(rc: RenderContext)

    /**
     * Fetches the buffers of the current build for this frame, which offers their uploads, once per frame (the upload
     * queue does not merge uploads of one buffer): never in the frame of the build, whose drawables still draw the
     * previous layout. Later drawables of the frame share them.
     */
    protected fun fetchFrameBuffers(rc: RenderContext) {
        if (hasFrameBuffers) return
        hasFrameBuffers = true
        frameFillVertices = frameBuffer(rc, fillVertices)
        frameFillElements = frameBuffer(rc, fillElements)
        frameLineVertices = frameBuffer(rc, lineVertices)
        frameLineElements = frameBuffer(rc, lineElements)
    }

    /** The buffer of [chunks]'s single chunk this frame, null when it holds nothing. */
    private fun frameBuffer(rc: RenderContext, chunks: BatchChunks): BufferObject? {
        if (chunks.chunkCount == 0) return null
        chunks.beginUploads()
        return chunks.buffer(rc, cell.cells.frameNumber, 0)
    }

    companion object {
        /**
         * Frames a shape's geometry holds still before it joins the batch: a shape changing more often renders on its
         * own instead of rebuilding its cell on every change.
         */
        const val JOIN_DELAY_FRAMES = 4
        /** Floats per vertex in every format: x, y, z and two more (texture coordinates, or orientation and length). */
        internal const val VERTEX_FLOATS = 5
        /** Marks a slot counted in the build being made. */
        internal const val PENDING_BUILD = -2
        internal val EMPTY_INTS = IntArray(0)
        /** Chunk data grows in steps of this many ints. */
        private const val CHUNK_GROWTH_INTS = 4096
        /** Builds of every shape batch, so a build id names one batch's geometry. Render thread only. */
        private var nextBuildId = 1

        /**
         * Copies [source] to [target] at [start] as raw float bits, shifting each vertex's x, y and z; returns the end.
         */
        internal fun copyRebased(
            source: FloatArray, target: IntArray, start: Int, dx: Double, dy: Double, dz: Double
        ): Int {
            var i = 0
            var t = start
            while (i < source.size) {
                target[t] = (source[i] + dx).toFloat().toRawBits()
                target[t + 1] = (source[i + 1] + dy).toFloat().toRawBits()
                target[t + 2] = (source[i + 2] + dz).toFloat().toRawBits()
                target[t + 3] = source[i + 3].toRawBits()
                target[t + 4] = source[i + 4].toRawBits()
                i += VERTEX_FLOATS
                t += VERTEX_FLOATS
            }
            return t
        }

        /** Copies [source] to [target] at [start], adding [shift] to each index; returns the end. */
        internal fun copyShifted(source: IntList, target: IntArray, start: Int, shift: Int): Int {
            val data = source.backingArray
            for (i in 0 until source.size) target[start + i] = data[i] + shift
            return start + source.size
        }

        /** [copyShifted] in reverse order: a polygon's base faces down. */
        internal fun copyShiftedReversed(source: IntList, target: IntArray, start: Int, shift: Int): Int {
            val data = source.backingArray
            val size = source.size
            for (i in 0 until size) target[start + i] = data[size - 1 - i] + shift
            return start + size
        }
    }
}
