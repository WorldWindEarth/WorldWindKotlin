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
 * A frame's draws are resolved at its end (see [endFrame]): the shapes visited are recorded, a build is made if one is
 * due, and only then are the frame's drawables given the buffers and each shape's ranges in them. So a build made at
 * the end of a frame draws in that frame, and a shape seen for the first time is drawn from the batch at once, never
 * on its own, as is a shape that left a build without changing (moved in from another cell, hidden for a while).
 *
 * Each shape's work is split by how often its inputs change:
 * - **When its geometry changes**: its assembled vertices and elements are copied into the buffers, rebased to the
 *   build's origin. A changed shape joins a build once its geometry held still for [JOIN_DELAY_FRAMES], and builds for
 *   changed shapes are made at most once every [REBUILD_INTERVAL_FRAMES]: until then it renders on its own, so shapes
 *   that keep changing (terrain-following ones while elevations load) do not rebuild their cell every frame.
 * - **Every frame the cell is in view**: the checks [AbstractShape.prepareBatched] runs (visibility, content hash,
 *   active attributes), and one run per fill and outline with this frame's colors and widths, which costs no rebuild.
 *
 * The buffers' data is handed over to the uploads and kept nowhere else: the shapes keep their own geometry. When a
 * buffer is gone (evicted from the render resource cache, the GL context lost, or its upload dropped with a frame
 * that was not drawn), the batch builds again at the end of the frame, and the frame draws from that build. A shape in
 * a build lets go of its own GPU buffers ([AbstractShape.releaseOwnBuffers]), which it makes again if it ever renders
 * on its own.
 *
 * A picking frame draws the shapes the last drawn frame drew from the buffers again, in pick colors, from the buffers as
 * that frame left them on the GPU: only while no build replaced them since and their upload has reached the GPU (see
 * [beginPick]); otherwise every shape is picked on its own.
 */
internal abstract class ShapeBatch(protected val cell: ShapeCell) {
    /** This batch's build, unique among every batch's builds: stamps the slots it holds and versions the buffers. */
    protected var buildId = -1
        private set
    private var builtGlobeState: Globe.State? = null
    private var hasBuild = false
    /** The index frame of the last build. */
    private var builtFrame = 0L
    /** Builds so far. */
    var buildCount = 0
        private set
    /** Builds made because a buffer lost its data (see [endFrame]). */
    var lostBuildCount = 0
        private set
    /**
     * Whether this frame's build is made whatever the interval: a shape joins that was seen for the first time, or that
     * left a build without changing (see [takeCurrent]).
     */
    private var forceBuild = false
    /** Ints of the buffers' data still held in memory (see [BatchChunks.retainedInts]). */
    val retainedDataInts get() =
        fillVertices.retainedInts + fillElements.retainedInts + lineVertices.retainedInts + lineElements.retainedInts
    /**
     * Whether the buffers must be built again: a shape joined, changed or left. Kept until the build, which waits for
     * [REBUILD_INTERVAL_FRAMES] after the previous one.
     */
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
    /** The build whose buffers the last drawn frame fetched, and that frame: what a picking frame may draw from. */
    private var fetchedBuildId = -1
    private var fetchedFrame = -1L
    /** Whether this picking frame can draw from the buffers, and the buffers it draws from (see [beginPick]). */
    protected var isPickReady = false
        private set
    protected var pickFillVertices: BufferObject? = null
        private set
    protected var pickFillElements: BufferObject? = null
        private set
    protected var pickLineVertices: BufferObject? = null
        private set
    protected var pickLineElements: BufferObject? = null
        private set

    private fun chunks(target: Int) =
        BatchChunks(1, BatchChunks.UNBOUNDED, CHUNK_GROWTH_INTS, null, target, keepsUploadedData = false)

    open fun beginFrame() {
        hasFrameBuffers = false
        frameFillVertices = null; frameFillElements = null; frameLineVertices = null; frameLineElements = null
        candidates.clear()
    }

    /**
     * Whether the batch draws [slot]'s shape this frame, from the buffers as they are at the end of the frame (see
     * [endFrame]): when they hold its current geometry, or when it joins a build made at the end of this frame. A shape
     * seen for the first time, or one that left a build without changing since, joins at once and makes that build
     * due. A shape whose geometry changed joins once its geometry held still for [JOIN_DELAY_FRAMES], so one changing
     * every frame does not rebuild the cell every frame, and is drawn from the batch only when the build is due anyway
     * ([REBUILD_INTERVAL_FRAMES]); otherwise it renders on its own. Every slot drawn stays a candidate of the next build.
     */
    protected fun takeCurrent(rc: RenderContext, slot: ShapeCell.Slot): Boolean {
        val version = slot.shape.geometryVersion
        val frame = cell.cells.frameNumber
        var isNew = false
        if (version != slot.seenGeometryVersion) {
            isNew = slot.seenGeometryVersion == ShapeCell.Slot.NEVER_SEEN
            slot.seenChangeFrame = if (isNew) frame - JOIN_DELAY_FRAMES else frame
            slot.seenGeometryVersion = version
        }
        if (isCurrent(rc, slot)) {
            candidates.add(slot)
            return true
        }
        if (frame - slot.seenChangeFrame < JOIN_DELAY_FRAMES) return false
        candidates.add(slot)
        needsRebuild = true
        if (isNew || slot.batchGeometryVersion == version) forceBuild = true
        return isBuildDue()
    }

    /** Whether a build is made at the end of this frame once a shape needs one. */
    private fun isBuildDue() = forceBuild || !hasBuild || cell.cells.frameNumber - builtFrame >= REBUILD_INTERVAL_FRAMES

    /** Keeps a hidden shape's geometry for the next build while it is current, so showing it again costs no rebuild. */
    fun keep(rc: RenderContext, slot: ShapeCell.Slot) {
        if (isCurrent(rc, slot)) candidates.add(slot)
    }

    private fun isCurrent(rc: RenderContext, slot: ShapeCell.Slot) =
        // Equality, not identity: Globe.state makes a new, equal State on every call, so each frame has its own.
        hasBuild && slot.batchBuild == buildId && slot.batchGeometryVersion == slot.shape.geometryVersion &&
                builtGlobeState == rc.globeState

    /**
     * Ends the frame: builds the buffers from this frame's shapes when one is due, then resolves the frame's draws
     * against them ([finishFrame]). A build is made when a shape joined, changed or left ([needsRebuild]): at once for
     * a shape seen for the first time, or one that left a build without changing, and when a buffer lost its data
     * ([BatchChunks.isDataLost]), so those draw from the batch this frame; otherwise not within
     * [REBUILD_INTERVAL_FRAMES] of the previous build, so shapes changing one after another (as terrain-following
     * shapes do while elevations load) share one build, and each build lays out and uploads the whole cell.
     */
    open fun endFrame(rc: RenderContext) {
        val frame = cell.cells.frameNumber
        if (hasBuild && (fillVertices.isDataLost(rc) || fillElements.isDataLost(rc) || lineVertices.isDataLost(rc) ||
                    lineElements.isDataLost(rc))) {
            needsRebuild = true
            forceBuild = true
            lostBuildCount++
        }
        if (needsRebuild && isBuildDue()) {
            buildId = nextBuildId++
            builtGlobeState = rc.globeState
            builtFrame = frame
            buildCount++
            hasBuild = true
            needsRebuild = false
            rebuild(rc)
        }
        finishFrame(rc)
        candidates.clear()
        forceBuild = false
    }

    /**
     * Resolves this frame's draws against the buffers as [endFrame] left them: gives the frame's drawables the buffers
     * ([fetchFrameBuffers]) and each shape drawn its ranges. A shape the build left out after all (its geometry was
     * gone by then) renders on its own (see [ShapeCell.renderLate]).
     */
    protected abstract fun finishFrame(rc: RenderContext)

    /**
     * Lets go of the buffers' spare capacity and pooled copies, and of data already on the GPU (see [BatchChunks.trim]).
     */
    fun trim() {
        fillVertices.trim()
        fillElements.trim()
        lineVertices.trim()
        lineElements.trim()
    }

    open fun clear() {
        candidates.clear()
        hasBuild = false
        needsRebuild = false
        forceBuild = false
        fillVertices.clear()
        fillElements.clear()
        lineVertices.clear()
        lineElements.clear()
    }

    /**
     * Copies the geometry of this frame's candidates into the buffers for [buildId], stamping each slot copied with it
     * (and the geometry version it copied) and the others with -1. Each shape copied lets go of its own GPU buffers
     * ([AbstractShape.releaseOwnBuffers]).
     */
    protected abstract fun rebuild(rc: RenderContext)

    /**
     * Fetches the buffers of the current build for this frame, which offers their uploads (and hands the data over to
     * them), once per frame, at its end (see [finishFrame]): the upload queue does not merge uploads of one buffer.
     */
    protected fun fetchFrameBuffers(rc: RenderContext) {
        if (hasFrameBuffers) return
        hasFrameBuffers = true
        fetchedBuildId = buildId
        fetchedFrame = cell.cells.frameNumber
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

    /**
     * Starts a picking frame: it draws from the buffers the last drawn frame fetched, which hold what that frame drew,
     * unless a build replaced them at the end of that frame (the slots then hold the new build's ranges, which the GPU
     * buffers do not have yet), or a buffer's latest upload has not reached the GPU (see [BatchChunks.currentBuffer]):
     * a picking frame may be drawn before the frame rendered just ahead of it.
     */
    open fun beginPick(rc: RenderContext) {
        isPickReady = hasBuild && fetchedBuildId == buildId && fetchedFrame == cell.cells.frameNumber
        pickFillVertices = if (isPickReady) pickBuffer(rc, fillVertices) else null
        pickFillElements = if (isPickReady) pickBuffer(rc, fillElements) else null
        pickLineVertices = if (isPickReady) pickBuffer(rc, lineVertices) else null
        pickLineElements = if (isPickReady) pickBuffer(rc, lineElements) else null
    }

    open fun endPick() {
        isPickReady = false
        pickFillVertices = null; pickFillElements = null; pickLineVertices = null; pickLineElements = null
    }

    private fun pickBuffer(rc: RenderContext, chunks: BatchChunks) =
        if (chunks.chunkCount == 0) null else chunks.currentBuffer(rc, 0)

    /**
     * Whether this picking frame can draw [slot]'s shape as its last drawn frame did: the buffers it was drawn from are
     * on the GPU as that frame left them.
     */
    protected fun canPick(slot: ShapeCell.Slot) = isPickReady && slot.batchBuild == buildId &&
            (!slot.isPickFill || pickFillVertices != null && pickFillElements != null) &&
            (!slot.isPickLine || pickLineVertices != null && pickLineElements != null)

    companion object {
        /**
         * Frames a shape's geometry holds still before it joins the batch: a shape changing more often renders on its
         * own instead of rebuilding its cell on every change.
         */
        const val JOIN_DELAY_FRAMES = 4
        /** Frames between two builds of one batch at least, so a cell's buffers are not laid out and uploaded every frame. */
        const val REBUILD_INTERVAL_FRAMES = 8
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
