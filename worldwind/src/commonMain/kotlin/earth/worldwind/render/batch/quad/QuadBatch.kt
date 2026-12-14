package earth.worldwind.render.batch.quad

import earth.worldwind.PickedObject
import earth.worldwind.geom.AltitudeMode
import earth.worldwind.geom.Vec2
import earth.worldwind.geom.Vec3
import earth.worldwind.globe.Globe
import earth.worldwind.render.AbstractRenderable
import earth.worldwind.render.Color
import earth.worldwind.render.IconAtlas
import earth.worldwind.render.ImageAtlas
import earth.worldwind.render.RenderContext
import earth.worldwind.render.Texture
import earth.worldwind.render.batch.BatchCells
import earth.worldwind.render.batch.BatchChunks
import earth.worldwind.render.batch.BatchSlot
import earth.worldwind.render.batch.SlotCell
import earth.worldwind.render.buffer.BufferObject
import earth.worldwind.render.image.ImageSource
import earth.worldwind.shape.Movable
import earth.worldwind.shape.OrientationMode
import earth.worldwind.shape.Placemark
import earth.worldwind.shape.PlacemarkAttributes
import earth.worldwind.shape.PointMemo
import earth.worldwind.util.NumericArray
import earth.worldwind.util.Pool
import earth.worldwind.util.kgl.GL_ARRAY_BUFFER
import earth.worldwind.util.kgl.GL_ELEMENT_ARRAY_BUFFER
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.roundToLong
import kotlin.math.sin

/**
 * Draws the icons and leaders of the [Placemark]s in one spatial cell of a [QuadCells] index from a few vertex buffers,
 * with one draw call per texture and chunk, instead of one drawable, one matrix and one draw call per icon. Uses OpenGL
 * ES 2.0 features only.
 *
 * Each placemark's work is split by how often its inputs change:
 * - **When its data changes**: the Cartesian point and the packed instance record (size, offset, rotation, color,
 *   scaling), written into its chunk only when they differ from the stored ones. A point that depends on the terrain is
 *   resolved again through the placemark's [PointMemo] every [LOD_REFRESH_PERIOD]th frame its cell is in view,
 *   staggered, and rewritten only when it moved visibly (see [resolvePlacePoint]).
 * - **While its inputs change, and at least every [LOD_REFRESH_PERIOD]th frame its cell is in view**: the
 *   level-of-detail selector, attribute selection and the comparison against the stored record (see [reuseFrameState]).
 * - **On the GPU, every frame**: projection, pixel offset, rotation and tilt, eye-distance scaling, billboarding and
 *   depth offset, in the vertex shader ([QuadBatchProgram]).
 *
 * The cell's bounds ([earth.worldwind.render.batch.BatchCell]) are a sphere around its icons' points and leaders'
 * ground points, with the largest icon as the screen margin. Points are stored relative to the cell's origin,
 * which keeps float precision.
 *
 * Icons are quads of 4 vertices in a compact 48-byte vertex format ([DrawableQuadBatch.STRIDE]), indexed by a 16-bit
 * index buffer shared by every cell, in [BatchChunks] of up to [CHUNK_QUADS] quads. An icon is drawn from its place in
 * the window's [IconAtlas] once its image is copied there, so icons of different images share a draw call; until then,
 * and for images the atlas does not take, from its own texture (see [update]). A leader is one quad of a screen-space
 * width from its ground point to its place point, drawn before every icon. Labels are not batched: a placemark draws
 * its label individually, pulled towards the eye so it stays in front of its batched icon (see
 * [individualLabelDepthBias]). A batch draws only on frames with an order-independent transparency pass (see
 * [earth.worldwind.layer.RenderableLayer.isPlacemarkBatching]). Opaque icons draw in two passes: opaque texels with
 * depth writes, soft texels (edges) in that pass, after every batch's opaque texels. Translucent icons, and those drawn
 * without the depth test, draw wholly in it, in any order. What this batch cannot draw is drawn individually (see
 * [Placemark.renderBatched]). A picking frame picks the members this batch drew in its last frame from its quads as
 * that frame laid them out, in pick colors ([pick]); it picks the others individually.
 */
internal class QuadBatch(
    /** The index this cell belongs to. */
    val cells: QuadCells,
    node: BatchCells.Node<*>?
) : SlotCell<AbstractRenderable, QuadBatch.Slot>(node) {
    /**
     * A placemark's state in the batch: its cached place point and the packed record last written to its chunk. Its
     * leader has a slot of its own, hanging off its icon's slot.
     */
    internal class Slot(
        val batch: QuadBatch,
        /** The [Placemark] this slot belongs to. */
        val member: AbstractRenderable,
        /** Staggers the forced evaluations of [reuseFrameState] across a cell's placemarks. */
        val refreshPhase: Int
    ) : BatchSlot(batch) {
        /** The member's fixed draw order (see [batchOrderOf]): quads of a run are laid out by it. */
        val order = batchOrderOf(member)
        /**
         * How many icons of this cell at the same position come before it in [order] (insertion order). Each rank pulls
         * the icon [STACK_DEPTH_UNITS] depth steps towards the eye, so of placemarks at one position the later one wins,
         * as on the individual path, where they tie in depth and draw in insertion order.
         */
        var stackRank = 0
        /** This slot's first quad in the batch (chunk [quad] / [CHUNK_QUADS]), or -1 when not placed. */
        var quad = -1
        var run: Run? = null
        /** The image source and run mode this slot's run was chosen for: identity checks skip the run lookup. */
        var imageSource: ImageSource? = null
        var mode = MODE_OPAQUE
        /** Whether the quad was written visible rather than hidden. */
        var isVisible = false
        var hasPoint = false
        var latitude = 0.0
        var longitude = 0.0
        var altitude = 0.0
        var altitudeMode = AltitudeMode.ABSOLUTE
        /** Whether [point] depends on the terrain. */
        var isTerrainDependent = false
        /** Batch frame in which [point] last changed. */
        var pointFrame = -1L
        // The last full evaluation (level of detail, attributes, record), reused while its inputs hold: see reuseFrameState.
        var lodState = LOD_NONE
        var lodDistance = 0.0
        var lodHighlighted = false
        var lodAttributes: PlacemarkAttributes? = null
        var lodHighlightAttributes: PlacemarkAttributes? = null
        /** [contentStamp] at the last full evaluation. */
        var lodContent = 0L
        /** The texture [record] was packed with: a texture that finishes loading changes the icon size. */
        var recordTexture: Texture? = null
        /** For an icon slot drawn from the window's [IconAtlas]: its image's entry there; null otherwise. */
        var atlasEntry: IconAtlas.Entry? = null
        /** [IconAtlas.layout] the icon quad was written for: a repack moves images, so it must be written again. */
        var atlasLayout = -1
        /**
         * For an icon slot: its image has a place in the icon atlas, but is drawn from its own texture until it is
         * copied there, so the state cannot be reused.
         */
        var isAtlasPending = false
        /** The icon's screen extent from its point, in pixels, for the cell bounds. */
        var iconPixels = 0.0
        val point = Vec3()
        val normal = Vec3()
        val record = IntArray(RECORD_INTS)
        /**
         * For an icon slot: the placemark drew its label individually this frame, its icon and leader from the batch,
         * so a picking frame picks it individually (see [pick]).
         */
        var isLabelDrawn = false
        /** For a member's own slot: the batch frame in which the member was last rendered (not skipped as disabled). */
        var renderedFrame = -1L
        /** The slot of this placemark's batched leader, when it has one. */
        var leader: Slot? = null
        /** For a leader slot: the icon slot it belongs to, whose point is its upper end. */
        var leaderOf: Slot? = null
        /** For an icon slot with a leader: the leader's lower end, on the ground below [point]. */
        val groundPoint = Vec3()
        var hasGroundPoint = false
        /** Whether this is the placemark's own slot, its icon's, not its leader's. */
        val isOwn get() = leaderOf == null

        /** Whether [member] is still at the geographic location this slot was placed for. */
        fun isAtLocation(): Boolean {
            val position = positionOf(member)
            return hasPoint && position.latitude.inDegrees == latitude && position.longitude.inDegrees == longitude
        }
    }

    /**
     * The quads sharing one image (or the leaders, or the icons of one atlas page) and draw [mode]: one texture.
     */
    internal class Run(
        /** The icon image, or null for a run of leaders or of icons from the icon atlas. */
        val imageSource: ImageSource?,
        /** [MODE_OPAQUE], [MODE_TRANSLUCENT] or [MODE_NO_DEPTH_TEST]. */
        val mode: Int,
        /** Fixed draw order of this image and mode among the runs of every cell of the index. */
        val order: Long,
        /** For a run of icons from the [IconAtlas], the page it is drawn from; -1 otherwise. */
        val page: Int = -1
    ) {
        val isDepthTest get() = mode != MODE_NO_DEPTH_TEST
        /** Whether the run is drawn from an [IconAtlas] page. */
        val isAtlas get() = page >= 0
        val slots = ArrayList<Slot>()
        var texture: Texture? = null
        var firstQuad = 0
        var quadCount = 0
        var visibleFrame = -1L
        var retrieveFrame = -1L
        /** For a run drawn from an atlas: its page this frame and the page's epoch, for the draw-side check. */
        var atlasPage: ImageAtlas.Page? = null
        var atlasPageEpoch = -1
    }

    private var slotCounter = 0
    private val runs = ArrayList<Run>()
    /** Runs by image source, one map per run mode. */
    private val runsByMode = Array(MODE_COUNT) { HashMap<ImageSource, Run>() }
    /** Runs of leaders by mode. */
    private val leaderRuns = arrayOfNulls<Run>(MODE_COUNT)
    /** Runs of icons from the icon atlas by page and mode ([atlasRunKey]). */
    private var iconAtlasRuns = arrayOfNulls<Run>(IconAtlas.MAX_PAGES * MODE_COUNT)
    private val chunks = BatchChunks(QUAD_INTS, CHUNK_QUADS, CHUNK_GROWTH_QUADS, cells.uploadBudget)
    private var globeState: Globe.State? = null
    private var globe: Globe? = null
    private var hasOrigin = false
    private val origin = Vec3()
    private val scratchPoint = Vec3()
    private val scratchRecord = IntArray(RECORD_INTS)
    private val scratchOffset = Vec2()
    /** Largest screen extent of a member from its point this frame, in pixels: the cell's culling margin. */
    private var frameMarginPixels = 0.0
    /** Whether an icon was added, removed or moved since [updateStackRanks] last ran. */
    private var isStackDirty = false
    /** Scratch list of [updateStackRanks]. */
    private val scratchStack = ArrayList<Slot>()
    /** Consecutive frames of the index in which this cell was out of view. */
    private var culledFrames = 0
    /** The globe's vertical exaggeration in the last frame, which moves every terrain-dependent point. */
    private var verticalExaggeration = Double.NaN
    /**
     * Whether this frame must resolve every terrain-dependent point, rather than only those due (see
     * [resolvePlacePoint]): the cell comes back into view, or the vertical exaggeration changed.
     */
    private var isTerrainStale = true
    /**
     * This picking frame's pick colors, per chunk: each quad's 4 vertices, a picked member's color (packed bytes, opaque)
     * or 0 (transparent, not drawn); null for a chunk without a picked member.
     */
    private var pickColors = arrayOfNulls<IntArray>(0)
    /** Keys of the chunks' pick color buffers, made with the first pick of each chunk. */
    private val pickBufferKeys = ArrayList<Any>()
    /** Version of the latest pick color upload: every picking frame uploads new colors. */
    private var pickVersion = 0
    /** Whether this picking frame picked a member from this batch. */
    private var hasPicks = false
    /** This picking frame's chunk buffers, null for a chunk that cannot be picked from (see [BatchChunks.currentBuffer]). */
    private var pickChunkBuffers = arrayOfNulls<BufferObject>(0)

    override val owner get() = cells
    val slotCount get() = slots.size

    override fun slotOf(member: AbstractRenderable) = cells.slotOf(member)

    override fun setSlotOf(member: AbstractRenderable, slot: Slot?) = cells.setSlotOf(member, slot)

    /** A placemark's leader slot is the batch's own: it hangs off its icon's slot, not off the member. */
    override fun memberOf(slot: Slot) = if (slot.isOwn) slot.member else null

    /** The leader lives as long as its icon: a frame that reuses the icon's state does not touch it. */
    override fun onTouched(slot: Slot) {
        slot.leader?.seenFrame = frame
    }

    override fun onRemoved(slot: Slot) {
        if (slot.isOwn) isStackDirty = true
        slot.leaderOf?.let { if (it.leader === slot) it.leader = null }
        slot.atlasEntry = null
    }

    override fun beginFrame(rc: RenderContext) {
        super.beginFrame(rc)
        // A different globe or globe state (2D/3D, projection) moves every point: recompute them all.
        if (rc.globe !== globe || rc.globeState != globeState) {
            globe = rc.globe
            globeState = rc.globeState
            for (i in slots.indices) {
                slots[i].hasPoint = !slots[i].isOwn
                slots[i].hasGroundPoint = false
            }
            hasOrigin = false
            isLayoutDirty = true
        }
        val ve = rc.globe.verticalExaggeration
        isTerrainStale = culledFrames > 0 || ve != verticalExaggeration
        verticalExaggeration = ve
        resetBounds()
        frameMarginPixels = 0.0
        culledFrames = 0
        // Pick up textures that finished loading or were evicted since the last frame.
        for (i in runs.indices) {
            val run = runs[i]
            val imageSource = run.imageSource
            if (imageSource != null) run.texture = rc.getTexture(imageSource, null, false)
            else if (run.isAtlas) run.texture = rc.iconAtlas.pageTexture(rc, run.page)
        }
    }

    /**
     * Writes [placemark]'s place point into [result], from the cache when its position did not change. A
     * terrain-dependent point is resolved again through the placemark's [PointMemo], which reads the current terrain,
     * as the individual path does: every [LOD_REFRESH_PERIOD]th frame, staggered across placemarks as the forced
     * evaluations of [reuseFrameState] are, and in any frame after one in which it was not resolved (its cell or the
     * placemark out of view) or after a vertical exaggeration change. Between those, terrain detail that loads or
     * changes level under it shows a few frames late, in frames [QuadCells] asks for. The quads are rewritten only
     * when the point moved visibly.
     */
    fun resolvePlacePoint(rc: RenderContext, placemark: Placemark, result: Vec3) {
        val slot = slotFor(placemark)
        val isTerrainDue = isTerrainStale || slot.renderedFrame != frame - 1 || isRefreshFrame(slot)
        slot.renderedFrame = frame
        val position = positionOf(placemark)
        val altitudeMode = placemark.altitudeMode
        val latitude = position.latitude.inDegrees
        val longitude = position.longitude.inDegrees
        val altitude = position.altitude
        val moved = !slot.hasPoint || latitude != slot.latitude || longitude != slot.longitude ||
                altitude != slot.altitude || altitudeMode != slot.altitudeMode
        if (moved || slot.isTerrainDependent && isTerrainDue) {
            placemark.computePlacePoint(rc, scratchPoint)
            slot.isTerrainDependent = rc.globe.is2D || altitudeMode != AltitudeMode.ABSOLUTE
            // A refresh follows terrain detail changes while the camera moves: rewrite the icon only when its point
            // moved by more than a quarter pixel at its distance, which a refresh at country scale rarely does.
            if (moved || isVisibleShift(rc, slot.point, scratchPoint)) {
                slot.point.copy(scratchPoint)
                slot.pointFrame = frame
                queue(slot)
                slot.leader?.let { queue(it) }
            }
            if (moved) {
                isStackDirty = true
                placemark.computeSurfaceNormal(rc, slot.normal)
                slot.latitude = latitude
                slot.longitude = longitude
                slot.altitude = altitude
                slot.altitudeMode = altitudeMode
                slot.hasPoint = true
                slot.hasGroundPoint = false
            }
        }
        includeInBounds(slot.point)
        // A visible leader reaches down to its ground point: keep it inside the cell's bounds.
        if (slot.leader?.isVisible == true && slot.hasGroundPoint) includeInBounds(slot.groundPoint)
        result.copy(slot.point)
    }

    private fun isVisibleShift(rc: RenderContext, from: Vec3, to: Vec3): Boolean {
        val distance = if (rc.globe.is2D) rc.viewingDistance else rc.cameraPoint.distanceTo(to)
        val threshold = MIN_POINT_SHIFT_PIXELS * rc.pixelSizeAtDistance(distance)
        return from.distanceToSquared(to) > threshold * threshold
    }

    /**
     * Hides [placemark]'s batched quads this frame (its icon and leader): not drawn by the level-of-detail selector,
     * or drawn individually.
     */
    fun hide(placemark: Placemark) {
        val slot = slotFor(placemark)
        slot.isLabelDrawn = false
        hideSlot(slot)
        hideSlot(slot.leader)
    }

    /**
     * Hides [placemark]'s batched quads this frame, far off screen, without evaluating it: not a state [reuseFrameState]
     * keeps, so the placemark is evaluated again once it nears the view.
     */
    fun hideOffScreen(placemark: Placemark) {
        hide(placemark)
        slotFor(placemark).lodState = LOD_NONE
    }

    /** Whether [placemark]'s last full evaluation drew it from this batch ([recordFrameState]). */
    fun isBatched(placemark: Placemark) = slotFor(placemark).lodState == LOD_BATCHED

    /**
     * Notes whether [placemark] drew its label individually this frame, its icon and leader drawn by this batch: a
     * picking frame then picks the whole placemark individually, label included.
     */
    fun setLabelDrawn(placemark: Placemark, isDrawn: Boolean) {
        slotFor(placemark).isLabelDrawn = isDrawn
    }

    /**
     * How far towards the eye, in window depth, [placemark]'s individually drawn label must be pulled to stay in front
     * of its batched icon, as it is drawn after its icon on the individual path: the batch pulls the icon nearer by its
     * stacking rank (see QuadBatchProgram), and the label goes [LABEL_DEPTH_UNITS] further, which covers the shader's
     * single precision projection against the placemark's double precision one (under one step). Both draw into the
     * frame's 24-bit depth buffer, which batching frames always have. The label must be drawn at [iconPoint]: a few
     * steps cover nothing else.
     */
    fun individualLabelDepthBias(placemark: Placemark) =
        (iconDepthUnits(slotFor(placemark).stackRank) + LABEL_DEPTH_UNITS) * DrawableQuadBatch.DEPTH_STEP.toDouble()

    /**
     * Writes into [result] the point [placemark]'s batched icon is drawn at: its place point, lifted along the surface
     * normal when billboarded, from the values packed into its record (the normal in bytes, the offset in quarter
     * pixels, the minimum scale and the threshold), exactly as QuadBatchProgram lifts it. A label drawn individually
     * must stand on this point to share its icon's depth. Lifted from the exact values, as [Placemark] lifts its icon,
     * it would land tens of depth steps off: a steep tilt lifts the icon along the view by a hundred meters or more,
     * the packed normal is off by up to half a percent, and the near plane is far enough for one depth step to span
     * about a centimeter at a few tens of kilometers.
     */
    fun iconPoint(rc: RenderContext, placemark: Placemark, result: Vec3): Vec3 {
        val slot = slotFor(placemark)
        result.copy(slot.point)
        val record = slot.record
        val normal = record[1]
        if (normal == 0) return result // not billboarded
        val distance = cameraDistance(rc, slot.point)
        val threshold = Float.fromBits(record[7]).toDouble()
        val minScale = signedShortValue(record[5]) * MAX_MINIMUM_SCALE
        val scale = if (threshold < 0) 1.0 else (threshold / distance).coerceIn(minScale, 1.0)
        val offsetPixels = (record[3] shr 16) * 0.25 * scale
        val lift = offsetPixels * rc.pixelSizeAtDistance(distance) * sin(rc.camera.tilt.inRadians)
        result.x += signedByteValue(normal) * lift
        result.y += signedByteValue(normal shr 8) * lift
        result.z += signedByteValue(normal shr 16) * lift
        return result
    }

    /** Hides [placemark]'s batched leader this frame. The leader keeps its slot. */
    fun hideLeader(placemark: Placemark) = hideSlot(slotFor(placemark).leader)

    /** Hides [slot]'s quad. */
    private fun hideSlot(slot: Slot?) {
        slot ?: return
        slot.seenFrame = frame
        if (slot.isVisible) {
            slot.isVisible = false
            queue(slot)
        }
    }

    /**
     * Keeps [member], disabled this frame, hidden with its cached state (see [BatchCell.keepSkipped]); once disabled for
     * [SKIPPED_RELEASE_FRAMES] frames it is not kept, and its slot leaves the cell.
     */
    override fun keepSkipped(rc: RenderContext, member: Any) {
        member as Placemark
        val slot = slotOf(member)?.takeIf { it.owner === this } ?: return
        if (frame - slot.renderedFrame > SKIPPED_RELEASE_FRAMES) return
        hide(member)
        // Enabled again, it is evaluated in full: the reused state would not show the quads hidden here.
        slot.lodState = LOD_NONE
        if (slot.hasPoint) includeInBounds(slot.point)
    }

    /**
     * Out of view for [CULLED_TRIM_FRAMES] frames, the cell lets go of what it can make again on its return: the chunk
     * capacity beyond its data and the pooled upload copies. Icons and leaders stay, so the return costs an upload, but
     * no evaluation.
     */
    override fun onCulledFrame() {
        if (++culledFrames == CULLED_TRIM_FRAMES) chunks.trim()
    }

    /**
     * Shows [placemark]'s leader with this frame's [attributes]: a quad of the leader's width in pixels from the
     * placemark's ground point to its place point, in the leader's color, drawn before every icon as the individual
     * path does. The ground point follows the terrain on each full evaluation.
     */
    fun updateLeader(rc: RenderContext, placemark: Placemark, attributes: PlacemarkAttributes) {
        val icon = slotFor(placemark)
        var leader = icon.leader
        if (leader == null) {
            leader = Slot(this, placemark, icon.refreshPhase)
            leader.leaderOf = icon
            leader.hasPoint = true
            icon.leader = leader
            slots.add(leader)
            isLayoutDirty = true
        }
        leader.seenFrame = frame
        placemark.computeGroundPoint(rc, scratchPoint)
        if (!icon.hasGroundPoint || isVisibleShift(rc, icon.groundPoint, scratchPoint)) {
            icon.groundPoint.copy(scratchPoint)
            icon.hasGroundPoint = true
            queue(leader)
        }
        includeInBounds(icon.groundPoint)
        val length = icon.point.distanceTo(icon.groundPoint)
        if (length < MIN_LEADER_LENGTH) return hideSlot(leader)
        val leaderAttributes = attributes.leaderAttributes
        val color = leaderAttributes.outlineColor
        val mode = if (!leaderAttributes.isDepthTest) MODE_NO_DEPTH_TEST
        else if (color.alpha * rc.currentLayer.opacity < 1f) MODE_TRANSLUCENT else MODE_OPAQUE
        val run = leaderRunFor(mode)
        if (leader.run !== run) {
            leader.run = run
            isLayoutDirty = true
        }
        run.visibleFrame = frame
        packLeaderRecord(icon, length, leaderAttributes.outlineWidth, color, scratchRecord)
        if (placemark.isBillboardingEnabled) packLeaderLift(rc, placemark, attributes, icon, scratchRecord)
        val leaderPixels = leaderAttributes.outlineWidth * 0.5
        if (leaderPixels > frameMarginPixels) frameMarginPixels = leaderPixels
        leader.iconPixels = leaderPixels
        if (!leader.isVisible || !scratchRecord.contentEquals(leader.record)) {
            scratchRecord.copyInto(leader.record)
            leader.isVisible = true
            queue(leader)
        }
    }

    /**
     * Keeps [placemark]'s last evaluated batch state this frame, without running its level-of-detail selector,
     * attribute selection or record packing, when nothing that state depends on has changed: its point, its highlight
     * state and attribute objects, the content of the placemark and attributes the evaluation reads ([contentStamp]:
     * changes made in place, such as a new image color, show in the next frame), its texture, and its camera distance
     * within [LOD_DISTANCE_TOLERANCE]. Every [LOD_REFRESH_PERIOD]th visited frame, staggered across placemarks, it is
     * evaluated anyway, which picks up in-place changes the checks cannot see (selector inputs such as model visibility
     * rules or time-based alpha) and camera distance changes within the tolerance: a level-of-detail switch can show
     * up to [LOD_REFRESH_PERIOD] - 1 frames late; [QuadCells] asks for those frames after the camera stops, so a map
     * that draws on demand catches up (see QuadCells.settleFrames). Placemarks drawn individually are always
     * evaluated: their drawables are per frame. So is the label of a batched placemark, which the placemark draws
     * itself (see [Placemark.renderBatched]): nothing about it is part of the state.
     *
     * @return true when the last state was kept and the caller must skip the evaluation
     */
    fun reuseFrameState(rc: RenderContext, placemark: Placemark): Boolean {
        val slot = slotFor(placemark)
        val state = slot.lodState
        if (state != LOD_BATCHED && state != LOD_HIDDEN) return false
        if (slot.pointFrame == frame || isRefreshFrame(slot)) return false
        if (placemark.isHighlighted != slot.lodHighlighted || placemark.attributes !== slot.lodAttributes ||
            placemark.highlightAttributes !== slot.lodHighlightAttributes) return false
        if (contentStamp(rc, placemark) != slot.lodContent) return false
        // An icon waiting for its atlas copy, or whose place is gone or not copied (a repack, a page evicted).
        if (slot.isAtlasPending) return false
        val atlasEntry = slot.atlasEntry
        if (atlasEntry != null && (!cells.isIconAtlasEnabled || !rc.iconAtlas.isCopied(rc, atlasEntry))) return false
        val run = slot.run
        if (state == LOD_BATCHED && (run == null || run.texture !== slot.recordTexture)) return false
        // Smaller changes wait for the next forced evaluation, at most LOD_REFRESH_PERIOD - 1 frames away: a zoom moves
        // the camera distance of every placemark by several percent a frame, so a fine tolerance would evaluate all
        // of them in every frame of it.
        val distance = cameraDistance(rc, slot.point)
        if (abs(distance - slot.lodDistance) > LOD_DISTANCE_TOLERANCE * slot.lodDistance) return false
        if (state == LOD_BATCHED && slot.isVisible) {
            run!!.visibleFrame = frame
            atlasEntry?.let { rc.iconAtlas.touch(it) }
            if (slot.iconPixels > frameMarginPixels) frameMarginPixels = slot.iconPixels
            val leader = slot.leader
            if (leader != null && leader.isVisible) {
                leader.run?.visibleFrame = frame
                if (leader.iconPixels > frameMarginPixels) frameMarginPixels = leader.iconPixels
            }
        }
        return true
    }

    /**
     * Records the outcome of a full evaluation of [placemark] this frame: hidden by the level-of-detail selector,
     * drawn batched, or drawn individually. [reuseFrameState] keeps it while its inputs hold.
     */
    fun recordFrameState(rc: RenderContext, placemark: Placemark, state: Int) {
        val slot = slotFor(placemark)
        slot.lodState = state
        slot.lodDistance = cameraDistance(rc, slot.point)
        slot.lodHighlighted = placemark.isHighlighted
        slot.lodAttributes = placemark.attributes
        slot.lodHighlightAttributes = placemark.highlightAttributes
        slot.lodContent = contentStamp(rc, placemark)
    }

    /**
     * A hash of what an evaluation reads from [placemark] and its attribute bundles, other than the selector's own
     * inputs: everything a record or the batched-or-individual choice depends on. The label is drawn individually
     * every frame, so its text and attributes are not part of it. Attributes and placemarks are
     * changed in place without notice, so a reused state must be checked against their content, not only their
     * identity. Allocation-free; reads a few dozen fields.
     */
    private fun contentStamp(rc: RenderContext, placemark: Placemark): Long {
        var h = placemark.imageRotation.inDegrees.toRawBits()
        // The layer's opacity decides between opaque and translucent runs.
        h = h * 31 + rc.currentLayer.opacity.toRawBits()
        h = h * 31 + placemark.imageTilt.inDegrees.toRawBits()
        h = h * 31 + placemark.imageRotationReference.ordinal
        h = h * 31 + placemark.imageTiltReference.ordinal
        h = h * 31 + (if (placemark.isBillboardingEnabled) 1 else 0) + (if (placemark.isAlwaysOnTop) 2 else 0) +
                (if (placemark.isEyeDistanceScaling) 4 else 0) + (if (placemark.isLeaderPickingEnabled) 8 else 0)
        h = h * 31 + placemark.eyeDistanceScalingThreshold.toRawBits()
        h = h * 31 + placemark.altitudeMode.ordinal
        h = h * 31 + attributesStamp(placemark.attributes)
        placemark.highlightAttributes?.let { h = h * 31 + attributesStamp(it) }
        return h
    }

    private fun attributesStamp(attributes: PlacemarkAttributes): Long {
        val color = attributes.imageColor
        var h = color.red.toRawBits().toLong()
        h = h * 31 + color.green.toRawBits()
        h = h * 31 + color.blue.toRawBits()
        h = h * 31 + color.alpha.toRawBits()
        h = h * 31 + attributes.imageScaleX.toRawBits()
        h = h * 31 + attributes.imageScaleY.toRawBits()
        h = h * 31 + attributes.minimumImageScale.toRawBits()
        val offset = attributes.imageOffset
        h = h * 31 + offset.x.toRawBits()
        h = h * 31 + offset.y.toRawBits()
        h = h * 31 + offset.xUnits.ordinal * 4 + offset.yUnits.ordinal
        h = h * 31 + (attributes.imageSource?.hashCode() ?: 0)
        h = h * 31 + (if (attributes.isDepthTest) 1 else 0) + (if (attributes.isDrawLeader) 2 else 0)
        val leader = attributes.leaderAttributes
        h = h * 31 + leader.outlineColor.hashCode()
        h = h * 31 + leader.outlineWidth.toRawBits()
        h = h * 31 + (if (leader.isDepthTest) 1 else 0)
        return h
    }

    /** Whether this frame forces [slot]'s evaluation and terrain resolution: every [LOD_REFRESH_PERIOD]th, staggered. */
    private fun isRefreshFrame(slot: Slot) = (frame + slot.refreshPhase) % LOD_REFRESH_PERIOD == 0L

    private fun cameraDistance(rc: RenderContext, point: Vec3) =
        if (rc.globe.is2D) rc.viewingDistance else rc.cameraPoint.distanceTo(point)

    /**
     * Notes that a placemark, or its label, was drawn individually this frame, reaching [marginPixels] beyond its point
     * (labels and leaders reach further than icons): the cell's culling margin takes it in.
     */
    fun markDrawnIndividually(marginPixels: Double) {
        if (marginPixels > frameMarginPixels) frameMarginPixels = marginPixels
    }

    /**
     * Shows [placemark]'s icon with this frame's [attributes], rewriting its record when anything changed. The icon is
     * drawn from its image's place in the window's [IconAtlas] once the image is copied there (or its copy draws before
     * this frame's quads), so that icons of different images share a draw call; until then, and for images the atlas
     * does not take or finds no room for, from its own texture, so it never goes missing for a frame.
     */
    fun update(rc: RenderContext, placemark: Placemark, attributes: PlacemarkAttributes) {
        val slot = slotFor(placemark)
        val imageSource = attributes.imageSource ?: return hide(placemark)
        val mode = if (!attributes.isDepthTest) MODE_NO_DEPTH_TEST
        else if (Placemark.isTranslucent(rc, attributes)) MODE_TRANSLUCENT else MODE_OPAQUE
        val entry = if (cells.isIconAtlasEnabled) atlasEntryFor(rc, slot, imageSource) else null
        val isCopied = entry != null && rc.iconAtlas.isCopied(rc, entry)
        slot.isAtlasPending = entry != null && !isCopied
        var run = slot.run
        val iconWidth: Int
        val iconHeight: Int
        if (entry != null && isCopied) {
            val atlas = rc.iconAtlas
            // A new place, or a repack that moved it, rewrites the quad whatever the record.
            if (slot.atlasEntry !== entry || slot.atlasLayout != atlas.layout) slot.isVisible = false
            slot.atlasEntry = entry
            slot.atlasLayout = atlas.layout
            slot.imageSource = imageSource
            slot.mode = mode
            val newRun = iconAtlasRunFor(rc, entry.page, mode)
            if (newRun !== run) {
                slot.run = newRun
                isLayoutDirty = true
            }
            run = newRun
            run.visibleFrame = frame
            iconWidth = entry.width
            iconHeight = entry.height
        } else {
            slot.atlasEntry = null
            // Runs are keyed by image source equality: placemarks often hold equal but distinct sources, so compare the
            // slot's own source by identity first and move the slot only when the run actually changes.
            if (run == null || run.isAtlas || slot.imageSource !== imageSource || slot.mode != mode) {
                slot.imageSource = imageSource
                slot.mode = mode
                val newRun = runFor(rc, imageSource, mode)
                if (newRun !== run) {
                    slot.run = newRun
                    isLayoutDirty = true
                }
                run = newRun
            }
            run.visibleFrame = frame

            // Start loading the texture when the icon is probably in view, as Placemark does.
            if (run.texture == null && run.retrieveFrame != frame && rc.frustum.containsPoint(slot.point)) {
                run.retrieveFrame = frame
                run.texture = rc.getTexture(imageSource, null, true)
            }
            iconWidth = run.texture?.width ?: -1
            iconHeight = run.texture?.height ?: -1
        }

        // Records are compared after packing, so changes below the format's precision do not rewrite the chunk.
        val iconPixels = packRecord(
            placemark, attributes, iconWidth, iconHeight, slot.normal, slot.stackRank, scratchRecord
        )
        if (iconPixels > frameMarginPixels) frameMarginPixels = iconPixels
        slot.iconPixels = iconPixels
        slot.recordTexture = run.texture
        if (!slot.isVisible || !scratchRecord.contentEquals(slot.record)) {
            scratchRecord.copyInto(slot.record)
            slot.isVisible = true
            queue(slot)
        }
    }

    override fun endFrame(rc: RenderContext) {
        evictUnseen()
        commitBounds(frameMarginPixels)
        if (isStackDirty) updateStackRanks()
        if (isLayoutDirty) layout() else for (i in dirtySlots.indices) writeQuads(dirtySlots[i])
        clearDirty()
        if (chunks.primitiveCount == 0) return

        val indexBuffer = rc.getBufferObject(INDEX_BUFFER_KEY) { BufferObject(GL_ELEMENT_ARRAY_BUFFER, 0) }
        rc.offerGLBufferUpload(INDEX_BUFFER_KEY, 1) { NumericArray.Shorts(QUAD_INDICES) }

        val pool = rc.getDrawablePool(DrawableQuadBatch.KEY)
        val frameState = DrawableQuadBatch.obtain(pool)
        frameState.program = rc.getShaderProgram(QuadBatchProgram.KEY) { QuadBatchProgram() }
        frameState.indexBuffer = indexBuffer
        frameState.prepareFrame(rc, origin, Placemark.BATCH_DEPTH_OFFSET)
        chunks.beginUploads()
        for (i in 0 until chunks.chunkCount) {
            val index = chunks.uploadOrder(i)
            frameState.setChunkBuffer(index, chunks.buffer(rc, cells.frameNumber, index))
        }
        // A batch draws thousands of icons with one sort key, so it does not take a camera distance: a distance that
        // moves while the camera pans would flip the whole cell above or below other shapes from frame to frame. The
        // opaque pass keeps only opaque texels and writes depth, so the depth buffer orders it against everything; it
        // draws before every shape that has a distance, as opaque shape batches do, so translucent content drawn by
        // distance outside the OIT pass (Gaussian splats, translucent models) blends over the icons behind it. Soft
        // texels and translucent icons blend in the OIT pass, after every shape; placemarks drawn on top of everything
        // (isAlwaysOnTop, distance 0), such as highlighted ones, draw after that.
        var opaque: DrawableQuadBatch? = null
        var soft: DrawableQuadBatch? = null
        var translucent: DrawableQuadBatch? = null
        val iconAtlas = if (cells.usesIconAtlas) rc.iconAtlas else null
        for (i in runs.indices) {
            val run = runs[i]
            if (run.visibleFrame != frame) continue
            // An atlas run draws against its page's epoch now: a later repack this frame leaves its quads out.
            run.atlasPage = if (run.isAtlas) iconAtlas?.pageAt(run.page) else null
            run.atlasPageEpoch = run.atlasPage?.epoch ?: -1
            if (run.mode == MODE_OPAQUE) {
                addRunSegments(opaque ?: pass(pool, frameState, DrawableQuadBatch.ALPHA_PASS_OPAQUE).also { opaque = it }, run)
                // Leaders are untextured: no soft texels. Icons blend their soft texels (edges) over what is behind them.
                if (run.imageSource != null || run.isAtlas) {
                    addRunSegments(soft ?: pass(pool, frameState, DrawableQuadBatch.ALPHA_PASS_SOFT).also { soft = it }, run)
                }
            } else {
                // Translucent runs and runs without the depth test blend in the OIT pass, in any order.
                addRunSegments(translucent ?: pass(pool, frameState, DrawableQuadBatch.ALPHA_PASS_ALL).also { translucent = it }, run)
            }
        }
        frameState.recycle()
        // Opaque texels with depth writes; soft texels (edges) and translucent runs in the OIT pass, which batching
        // frames always have (see RenderableLayer).
        opaque?.let { rc.offerShapeDrawable(it, OPAQUE_ORDER_DISTANCE_SQ) }
        soft?.let { rc.offerTranslucentDrawable(it, TRANSLUCENT_ORDER_DISTANCE_SQ) }
        translucent?.let { rc.offerTranslucentDrawable(it, TRANSLUCENT_ORDER_DISTANCE_SQ) }
    }

    override fun beginPick(rc: RenderContext) {
        val count = chunks.chunkCount
        if (pickColors.size < count) {
            pickColors = arrayOfNulls(count)
            pickChunkBuffers = arrayOfNulls(count)
        }
        pickColors.fill(null)
        pickChunkBuffers.fill(null)
        for (chunk in 0 until count) pickChunkBuffers[chunk] = chunks.currentBuffer(rc, chunk)
        hasPicks = false
    }

    /**
     * Picks [member] from this batch's quads, as its last frame laid them out, and returns true; or returns false when
     * that frame did not draw the member from this batch (drawn individually, hidden by its level-of-detail selector,
     * disabled, not placed yet, or its label drawn individually): it is picked individually. The member's icon quad,
     * and its leader's when [Placemark.isLeaderPickingEnabled], take its pick color, as the individual path draws them.
     * A member whose quads cannot reach the pick region is not offered at all, as the individual path offers only what
     * intersects the pick frustum: a rectangle pick returns every picked object offered.
     */
    fun pick(rc: RenderContext, member: AbstractRenderable): Boolean {
        val slot = cells.slotOf(member) ?: return false
        // A label drawn individually is picked with the rest of the placemark, individually.
        if (slot.batch !== this || !slot.isOwn || !slot.isVisible || slot.quad < 0 || slot.renderedFrame != frame ||
            slot.isLabelDrawn) {
            return false
        }
        val leader = slot.leader?.takeIf {
            it.isVisible && it.quad >= 0 && slot.hasGroundPoint && (member as Placemark).isLeaderPickingEnabled
        }
        // Every quad of the member must be drawn from a buffer that holds the last drawn frame's layout.
        if (!isPickable(slot.quad) || leader != null && !isPickable(leader.quad)) {
            return false
        }
        if (!reachesPickRegion(rc, slot, leader)) return true
        val id = rc.nextPickedObjectId()
        rc.offerPickedObject(PickedObject.fromRenderable(id, member, rc.currentLayer))
        // The bytes PickedObject.identifierToUniqueColor gives: red, green and blue from the high to the low byte.
        val color = packBytes(id shr 16, id shr 8, id, 0xFF)
        writePickColor(slot.quad, color)
        leader?.let { writePickColor(it.quad, color) }
        hasPicks = true
        return true
    }

    /**
     * Whether [slot]'s icon, within its largest screen extent from the point (as the cell's culling margin takes it), or
     * its pickable [leader] can reach the pick region.
     */
    private fun reachesPickRegion(rc: RenderContext, slot: Slot, leader: Slot?): Boolean {
        val region = rc.pickViewport ?: return true
        if (rc.project(slot.point, scratchPoint)) {
            val extent = slot.iconPixels + PICK_SLACK_PIXELS
            val x = scratchPoint.x
            val y = scratchPoint.y
            if (x + extent >= region.x && x - extent <= region.x + region.width &&
                y + extent >= region.y && y - extent <= region.y + region.height) return true
        }
        return leader != null && rc.frustum.intersectsSegment(slot.groundPoint, slot.point)
    }

    private fun isPickable(quad: Int) = pickChunkBuffers.getOrNull(chunks.chunkOf(quad)) != null

    private fun writePickColor(quad: Int, color: Int) {
        val chunk = chunks.chunkOf(quad)
        val colors = pickColors[chunk]
            ?: IntArray(chunks.primitiveCountOf(chunk) * VERTICES_PER_QUAD).also { pickColors[chunk] = it }
        val offset = (quad - chunks.firstPrimitiveOf(chunk)) * VERTICES_PER_QUAD
        colors.fill(color, offset, offset + VERTICES_PER_QUAD)
    }

    /**
     * Offers the drawables that pick this frame's picked members: the quads of every run the last frame drew, from the
     * chunk buffers as it left them, in pick colors uploaded for the chunks that hold a picked member; the other quads
     * are transparent and draw nothing. Quads with the depth test sort as the opaque pass does, the others after every
     * shape, as the OIT pass that draws them does.
     */
    override fun endPick(rc: RenderContext) {
        if (!hasPicks) return
        val indexBuffer = rc.getBufferObject(INDEX_BUFFER_KEY) { BufferObject(GL_ELEMENT_ARRAY_BUFFER, 0) }
        rc.offerGLBufferUpload(INDEX_BUFFER_KEY, 1) { NumericArray.Shorts(QUAD_INDICES) }
        val pool = rc.getDrawablePool(DrawableQuadBatch.KEY)
        val frameState = DrawableQuadBatch.obtain(pool)
        frameState.program = rc.getShaderProgram(QuadBatchProgram.KEY) { QuadBatchProgram() }
        frameState.indexBuffer = indexBuffer
        frameState.prepareFrame(rc, origin, Placemark.BATCH_DEPTH_OFFSET)
        pickVersion++
        for (chunk in 0 until minOf(chunks.chunkCount, pickColors.size)) {
            val colors = pickColors[chunk] ?: continue
            val buffer = pickChunkBuffers[chunk] ?: continue
            while (pickBufferKeys.size <= chunk) pickBufferKeys.add(Any())
            val key = pickBufferKeys[chunk]
            val pickBuffer = rc.getBufferObject(key) { BufferObject(GL_ARRAY_BUFFER, 0) }
            rc.offerGLBufferUpload(key, pickVersion) { NumericArray.Ints(colors, colors.size * Int.SIZE_BYTES) }
            frameState.setChunkBuffer(chunk, buffer)
            frameState.setPickBuffer(chunk, pickBuffer)
        }
        // Each upload took its array: the next picking frame makes new ones.
        pickColors.fill(null)
        pickChunkBuffers.fill(null)
        var depthTested: DrawableQuadBatch? = null
        var noDepthTest: DrawableQuadBatch? = null
        for (i in runs.indices) {
            val run = runs[i]
            if (run.visibleFrame != frame) continue
            val drawable = if (run.isDepthTest) {
                depthTested ?: pass(pool, frameState, DrawableQuadBatch.ALPHA_PASS_PICK).also { depthTested = it }
            } else {
                noDepthTest ?: pass(pool, frameState, DrawableQuadBatch.ALPHA_PASS_PICK).also { noDepthTest = it }
            }
            addRunSegments(drawable, run)
        }
        frameState.recycle()
        depthTested?.let { rc.offerShapeDrawable(it, OPAQUE_ORDER_DISTANCE_SQ) }
        noDepthTest?.let { rc.drawableQueue?.offerDrawableAfterShapes(it) }
    }

    /** A drawable of this cell's frame state drawing [alphaPass]. */
    private fun pass(pool: Pool<DrawableQuadBatch>, frameState: DrawableQuadBatch, alphaPass: Int) =
        DrawableQuadBatch.obtain(pool).also {
            it.copyFrame(frameState)
            it.alphaPass = alphaPass
        }

    /** Adds [run]'s quads to [drawable], split at chunk boundaries: one draw per texture per chunk. */
    private fun addRunSegments(drawable: DrawableQuadBatch, run: Run) {
        var quad = run.firstQuad
        val end = run.firstQuad + run.quadCount
        while (quad < end) {
            val chunk = chunks.chunkOf(quad)
            val first = chunks.firstPrimitiveOf(chunk)
            val count = minOf(end, first + CHUNK_QUADS) - quad
            drawable.addSegment(
                chunk, quad - first, count, run.texture, run.isDepthTest, run.isAtlas, run.atlasPage, run.atlasPageEpoch
            )
            quad += count
        }
    }

    /**
     * Ranks the icons at each position by insertion order ([Slot.order]) and rewrites those whose rank changed. Runs
     * only after an icon was added, removed or moved.
     */
    private fun updateStackRanks() {
        isStackDirty = false
        val icons = scratchStack
        for (i in slots.indices) if (slots[i].isOwn && slots[i].hasPoint) icons.add(slots[i])
        icons.sortWith(STACK_ORDER)
        var rank = 0
        for (i in icons.indices) {
            val slot = icons[i]
            rank = if (i > 0 && isSamePosition(icons[i - 1], slot)) rank + 1 else 0
            if (slot.stackRank == rank) continue
            slot.stackRank = rank
            setDepthUnits(slot.record, iconDepthUnits(rank))
            if (slot.isVisible) queue(slot)
        }
        icons.clear()
    }

    /** Calls [action] for each member with its cached state. */
    fun forEachSlot(action: (Slot) -> Unit) {
        for (i in slots.indices) if (slots[i].isOwn) action(slots[i])
    }

    /** Calls [action] for each enabled member rendered through this cell in its last drawn frame. */
    fun forEachDrawnMember(action: (AbstractRenderable) -> Unit) {
        for (i in slots.indices) {
            val slot = slots[i]
            if (slot.isOwn && slot.renderedFrame == frame && slot.member.isEnabled) action(slot.member)
        }
    }

    /**
     * Takes over [from], a member of another cell, with its cached point and record, so moving it here (a cell split)
     * costs a layout but no point or record computation. Its leader is made again by the next evaluation.
     */
    fun adopt(from: Slot) {
        val slot = Slot(this, from.member, slotCounter++ % LOD_REFRESH_PERIOD)
        slot.seenFrame = frame
        slot.renderedFrame = frame
        slot.hasPoint = from.hasPoint
        slot.latitude = from.latitude
        slot.longitude = from.longitude
        slot.altitude = from.altitude
        slot.altitudeMode = from.altitudeMode
        slot.isTerrainDependent = from.isTerrainDependent
        slot.point.copy(from.point)
        slot.normal.copy(from.normal)
        from.record.copyInto(slot.record)
        // isVisible stays false: the next update() finds its run here and writes the icon.
        attach(from.member, slot)
        isLayoutDirty = true
        isStackDirty = true
    }

    /** Detaches every placemark from this batch. */
    override fun clear() {
        clearSlots()
        for (i in runs.indices) runs[i].imageSource?.let { cells.releaseRunOrder(it) }
        runs.clear()
        for (map in runsByMode) map.clear()
        leaderRuns.fill(null)
        iconAtlasRuns.fill(null)
        chunks.clear()
        invalidateBounds()
    }

    private fun slotFor(member: AbstractRenderable) =
        touch(member) { Slot(this, member, slotCounter++ % LOD_REFRESH_PERIOD) }

    private fun iconAtlasRunFor(rc: RenderContext, page: Int, mode: Int): Run {
        val key = atlasRunKey(page, mode)
        if (key >= iconAtlasRuns.size) iconAtlasRuns = iconAtlasRuns.copyOf(key + MODE_COUNT)
        return iconAtlasRuns[key] ?: Run(null, mode, cells.iconAtlasRunOrder(page, mode), page).also {
            it.texture = rc.iconAtlas.pageTexture(rc, page)
            iconAtlasRuns[key] = it
            runs.add(it)
        }
    }

    /**
     * [imageSource]'s entry in the window's [IconAtlas], placed in a page: the slot's own while still current, else
     * looked up. Null while the image has not loaded, or when the atlas does not take it or finds no room for it.
     */
    private fun atlasEntryFor(rc: RenderContext, slot: Slot, imageSource: ImageSource): IconAtlas.Entry? {
        val atlas = rc.iconAtlas
        cells.usesIconAtlas = true
        cells.iconPageSize = atlas.pageSize
        val current = slot.atlasEntry
        if (current != null && slot.imageSource === imageSource && atlas.isCurrent(current)) {
            atlas.touch(current)
            return current
        }
        return atlas.image(rc, imageSource)
    }

    private fun leaderRunFor(mode: Int) = leaderRuns[mode]
        ?: Run(null, mode, cells.leaderRunOrder(mode)).also {
            leaderRuns[mode] = it
            runs.add(it)
        }

    private fun runFor(rc: RenderContext, imageSource: ImageSource, mode: Int): Run {
        val map = runsByMode[mode]
        return map[imageSource] ?: Run(imageSource, mode, cells.runOrder(imageSource, mode)).also {
            it.texture = rc.getTexture(imageSource, null, false)
            map[imageSource] = it
            runs.add(it)
        }
    }

    /** Groups the slots by run, places each run contiguously across the chunks and rewrites every quad. */
    private fun layout() {
        for (i in runs.indices) runs[i].slots.clear()
        for (i in slots.indices) {
            val slot = slots[i]
            slot.quad = -1
            slot.run?.slots?.add(slot)
        }
        runs.removeAll { run ->
            run.slots.isEmpty().also {
                if (it) {
                    val image = run.imageSource
                    if (image != null) {
                        runsByMode[run.mode].remove(image)
                        cells.releaseRunOrder(image)
                    }
                    else if (run.isAtlas) iconAtlasRuns[atlasRunKey(run.page, run.mode)] = null
                    else leaderRuns[run.mode] = null
                }
            }
        }
        // A fixed order, whatever order the runs were created and the members joined in: overlapping quads at the same
        // depth keep their stacking across layouts, cell splits and windows.
        runs.sortWith(RUN_ORDER)
        var quad = 0
        for (i in runs.indices) {
            val run = runs[i]
            run.slots.sortWith(SLOT_ORDER)
            run.firstQuad = quad
            for (j in run.slots.indices) {
                val slot = run.slots[j]
                slot.quad = quad
                quad++
            }
            run.quadCount = quad - run.firstQuad
        }
        chunks.layout(quad)
        if (!hasOrigin) slots.firstOrNull { it.isOwn && it.hasPoint }?.let {
            origin.copy(it.point)
            hasOrigin = true
        }
        for (i in runs.indices) {
            val run = runs[i]
            for (j in run.slots.indices) writeQuads(run.slots[j])
        }
        isLayoutDirty = false
    }

    /** Writes [slot]'s quad into its chunk: its icon or its leader. */
    private fun writeQuads(slot: Slot) = if (slot.leaderOf != null) writeLeader(slot) else writeIcon(slot)

    /** Writes a leader's quad: corners 0 and 1 at the ground point, 2 and 3 at the place point. */
    private fun writeLeader(slot: Slot) {
        val icon = slot.leaderOf ?: return
        val quad = slot.quad
        if (quad < 0) return // not placed yet; the next layout writes it
        val data = chunks.dataFor(quad)
        val record = slot.record
        val visible = if (slot.isVisible && icon.hasGroundPoint) 1 shl 24 else 0
        var offset = chunks.offsetOf(quad)
        for (corner in 0 until VERTICES_PER_QUAD) {
            val point = if (corner < 2) icon.groundPoint else icon.point
            data[offset] = (point.x - origin.x).toFloat().toRawBits()
            data[offset + 1] = (point.y - origin.y).toFloat().toRawBits()
            data[offset + 2] = (point.z - origin.z).toFloat().toRawBits()
            data[offset + 3] = (LEADER_CORNER + corner) or visible
            record.copyInto(data, offset + 4, 1, RECORD_VERTEX_INTS)
            data[offset + 11] = 0
            offset += DrawableQuadBatch.STRIDE_INTS
        }
    }

    /**
     * Writes an icon's quad: four vertices sharing the point and the record, differing in the corner, sampling its own
     * image or its place in an icon atlas page.
     */
    private fun writeIcon(slot: Slot) {
        val quad = slot.quad
        if (quad < 0) return // not placed yet; the next layout writes it
        val entry = if (slot.run?.isAtlas == true) slot.atlasEntry else null
        val u0: Int
        val v0: Int
        val u1: Int
        val v1: Int
        if (entry != null) {
            val size = cells.iconPageSize.toDouble()
            u0 = unsignedShort(entry.x / size)
            v0 = unsignedShort(entry.y / size)
            u1 = unsignedShort((entry.x + entry.width) / size)
            v1 = unsignedShort((entry.y + entry.height) / size)
        } else {
            u0 = 0; v0 = 0; u1 = UNSIGNED_SHORT_MAX; v1 = UNSIGNED_SHORT_MAX
        }
        val data = chunks.dataFor(quad)
        val point = slot.point
        val px = (point.x - origin.x).toFloat().toRawBits()
        val py = (point.y - origin.y).toFloat().toRawBits()
        val pz = (point.z - origin.z).toFloat().toRawBits()
        val record = slot.record
        val visible = if (slot.isVisible) 1 shl 24 else 0
        var offset = chunks.offsetOf(quad)
        for (corner in 0 until VERTICES_PER_QUAD) {
            data[offset] = px
            data[offset + 1] = py
            data[offset + 2] = pz
            data[offset + 3] = corner or record[0] or visible
            record.copyInto(data, offset + 4, 1, RECORD_VERTEX_INTS)
            // Int 11: this corner's texture coordinate: 0 or 1 on each axis, or its corner of the atlas place.
            data[offset + 11] = (if (corner and 1 != 0) u1 else u0) or ((if (corner and 2 != 0) v1 else v0) shl 16)
            offset += DrawableQuadBatch.STRIDE_INTS
        }
    }

    /**
     * Packs the instance record from the same inputs Placemark uses: the image size and offset before eye-distance
     * scaling (applied in the shader), the billboard normal, orientation, color and scaling limits. The layout matches
     * the vertex attributes declared by [DrawableQuadBatch]: ints 4 to 10 of a vertex, plus the orientation flags
     * of int 3.
     *
     * @return the icon's largest screen extent from its point in pixels, for the cell's culling margin
     */
    private fun packRecord(
        placemark: Placemark, attributes: PlacemarkAttributes, imageWidth: Int, imageHeight: Int, normal: Vec3,
        stackRank: Int, record: IntArray
    ): Double {
        // Int 3 (bytes 1 and 2): rotation and tilt relative to the globe. Byte 0 is the corner, byte 3 visibility.
        val rotationRelative = if (placemark.imageRotationReference == OrientationMode.RELATIVE_TO_GLOBE) 1 else 0
        val tiltRelative = if (placemark.imageTiltReference == OrientationMode.RELATIVE_TO_GLOBE) 1 else 0
        record[0] = (rotationRelative shl 8) or (tiltRelative shl 16)

        // Int 4: billboard normal as signed normalized bytes, zero when billboarding is off.
        record[1] = if (placemark.isBillboardingEnabled) normalBytes(normal) else 0

        // Ints 5 and 6: width, height, offset x and offset y as shorts in quarter pixels.
        val w: Double
        val h: Double
        val scaleX: Double
        val scaleY: Double
        if (imageWidth >= 0) {
            w = imageWidth.toDouble()
            h = imageHeight.toDouble()
            scaleX = attributes.imageScaleX
            scaleY = attributes.imageScaleY
        } else {
            // A texture that has not loaded yet, drawn at a placeholder size as Placemark draws it.
            w = Placemark.PLACEHOLDER_IMAGE_SIZE
            h = Placemark.PLACEHOLDER_IMAGE_SIZE
            scaleX = 1.0
            scaleY = 1.0
        }
        attributes.imageOffset.offsetForSize(w, h, scratchOffset)
        record[2] = packShorts(quarterPixels(w * scaleX), quarterPixels(h * scaleY))
        // The offset y is also what a billboarded icon is raised by: iconLiftQuarterPixels packs it the same way.
        record[3] = packShorts(quarterPixels(scratchOffset.x * scaleX), quarterPixels(scratchOffset.y * scaleY))

        // Ints 7 and 8: rotation / pi, tilt / pi, minimum image scale / 32 as signed normalized shorts, and the depth
        // bias in depth steps by the icon's stacking rank.
        record[4] = packShorts(
            signedShort(normalizeRadians(placemark.imageRotation.inRadians) / PI),
            signedShort(normalizeRadians(placemark.imageTilt.inRadians) / PI)
        )
        record[5] = packShorts(signedShort(attributes.minimumImageScale / MAX_MINIMUM_SCALE), iconDepthUnits(stackRank))

        // Int 9: premultiplied color as unsigned normalized bytes.
        record[6] = premultipliedBytes(attributes.imageColor)

        // Int 10: eye-distance scaling threshold in meters, negative when scaling is off.
        record[7] = (if (placemark.isEyeDistanceScaling) placemark.eyeDistanceScalingThreshold.toFloat() else -1f)
            .toRawBits()

        // Rotation can turn any corner towards any side, so take the size plus the offset in either direction. The
        // shader scales icons down with distance, but never above 1 unless the minimum scale is above 1.
        val sx = abs(scaleX)
        val sy = abs(scaleY)
        return (max(w * sx, h * sy) + max(abs(scratchOffset.x * sx), abs(scratchOffset.y * sy))) *
                max(1.0, attributes.minimumImageScale)
    }

    /**
     * Packs a leader's record: its direction from [icon]'s ground point to its place point as signed normalized bytes,
     * its [length] in meters, its [width] in quarter pixels and its premultiplied [color].
     */
    private fun packLeaderRecord(icon: Slot, length: Double, width: Float, color: Color, record: IntArray) {
        val ground = icon.groundPoint
        val point = icon.point
        record.fill(0)
        record[1] = packBytes(
            signedByte((point.x - ground.x) / length), signedByte((point.y - ground.y) / length),
            signedByte((point.z - ground.z) / length), 0
        )
        record[2] = packShorts(quarterPixels(width.toDouble()), 0)
        record[6] = premultipliedBytes(color)
        record[7] = length.toFloat().toRawBits()
    }

    /**
     * Raises the top of a billboarded [placemark]'s leader with its icon, as [Placemark] raises the point the leader
     * ends at: the surface normal in ints 7 and 8 (vertexAngles x, y, z) with the icon's offset in quarter pixels
     * (vertexAngles w, raw), and the icon's eye-distance scaling, which scales that offset: its minimum scale
     * (vertexSize y) and threshold in whole meters, negative when off (vertexSize z and w: low and high shorts).
     */
    private fun packLeaderLift(
        rc: RenderContext, placemark: Placemark, attributes: PlacemarkAttributes, icon: Slot, record: IntArray
    ) {
        val normal = icon.normal
        record[2] = packShorts(record[2] and 0xFFFF, signedShort(attributes.minimumImageScale / MAX_MINIMUM_SCALE))
        val threshold = if (placemark.isEyeDistanceScaling) {
            placemark.eyeDistanceScalingThreshold.roundToLong().coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()
        } else -1
        record[3] = packShorts(threshold, threshold shr 16)
        record[4] = packShorts(signedShort(normal.x), signedShort(normal.y))
        record[5] = packShorts(signedShort(normal.z), iconLiftQuarterPixels(rc, attributes))
    }

    /**
     * The vertical offset of the icon [attributes] draw, in quarter pixels before eye-distance scaling, as [packRecord]
     * packs it: what a billboarded placemark is raised by, along its surface normal, per pixel of camera tilt.
     */
    private fun iconLiftQuarterPixels(rc: RenderContext, attributes: PlacemarkAttributes): Int {
        val imageSource = attributes.imageSource
        val texture = imageSource?.let { rc.getTexture(it, null, false) }
        // An icon drawn from the atlas no longer holds its texture, which the cache may have let go: its entry's size.
        val entry = if (texture == null && imageSource != null && cells.usesIconAtlas) {
            rc.iconAtlas.peek(imageSource)
        } else null
        val w: Double
        val h: Double
        val scaleY: Double
        if (texture != null) {
            w = texture.width.toDouble()
            h = texture.height.toDouble()
            scaleY = attributes.imageScaleY
        } else if (entry != null) {
            w = entry.width.toDouble()
            h = entry.height.toDouble()
            scaleY = attributes.imageScaleY
        } else {
            w = Placemark.PLACEHOLDER_IMAGE_SIZE
            h = Placemark.PLACEHOLDER_IMAGE_SIZE
            scaleY = 1.0
        }
        attributes.imageOffset.offsetForSize(w, h, scratchOffset)
        return quarterPixels(scratchOffset.y * scaleY)
    }

    companion object {
        /** Next [Placemark.batchOrder] to hand out. Render thread only, like the batches. */
        private var nextBatchOrder = 0L

        /** [member]'s fixed draw order, handed out the first time it is batched. */
        private fun batchOrderOf(member: AbstractRenderable): Long {
            val placemark = member as Placemark
            return placemark.batchOrder.takeIf { it >= 0 } ?: nextBatchOrder++.also { placemark.batchOrder = it }
        }
        private val RUN_ORDER = Comparator<Run> { a, b -> a.order.compareTo(b.order) }
        private val SLOT_ORDER = Comparator<Slot> { a, b -> a.order.compareTo(b.order) }
        /** Orders icons by position, then by insertion order. */
        private val STACK_ORDER = Comparator<Slot> { a, b ->
            when {
                a.latitude != b.latitude -> a.latitude.compareTo(b.latitude)
                a.longitude != b.longitude -> a.longitude.compareTo(b.longitude)
                a.altitude != b.altitude -> a.altitude.compareTo(b.altitude)
                a.altitudeMode != b.altitudeMode -> a.altitudeMode.ordinal.compareTo(b.altitudeMode.ordinal)
                else -> a.order.compareTo(b.order)
            }
        }
        /** Visited frames between forced full evaluations of a placemark whose state is reused, staggered. */
        const val LOD_REFRESH_PERIOD = 4
        /** Frames a disabled member keeps its slot (hidden) while its cell is in view. */
        const val SKIPPED_RELEASE_FRAMES = 300L
        /** Frames out of view after which a cell trims what it can make again (see onCulledFrame). */
        const val CULLED_TRIM_FRAMES = 300
        /**
         * Relative camera distance change that forces a full evaluation before the next forced one: only zooms faster
         * than about 8% of the distance a frame reach it (see [reuseFrameState]).
         */
        const val LOD_DISTANCE_TOLERANCE = 0.25
        /** Outcomes of a full evaluation, see recordFrameState. */
        const val LOD_NONE = -1
        const val LOD_HIDDEN = 0
        const val LOD_BATCHED = 1
        const val LOD_INDIVIDUAL = 2
        /** Quads per chunk: 4 vertices each, so the largest index (16383) fits a 16-bit index buffer. */
        const val CHUNK_QUADS = 4096
        /** Chunk data grows in steps of this many quads. */
        private const val CHUNK_GROWTH_QUADS = 256
        private const val VERTICES_PER_QUAD = 4
        /** Pixels added to a member's screen extent when testing it against the pick region: rounding, filtering. */
        private const val PICK_SLACK_PIXELS = 2.0
        private const val QUAD_INTS = VERTICES_PER_QUAD * DrawableQuadBatch.STRIDE_INTS
        /** Packed record ints: the flags of vertex int 3, then vertex ints 4 to 10. */
        private const val RECORD_INTS = 8
        /** Record ints copied into a vertex as they are: 1 to 7 (vertex ints 4 to 10). */
        private const val RECORD_VERTEX_INTS = 8
        /** Smallest screen shift of a refreshed point, in pixels, that rewrites its icon. */
        private const val MIN_POINT_SHIFT_PIXELS = 0.25
        /** Leaders shorter than this, in meters, are not drawn: the placemark sits on the ground. */
        private const val MIN_LEADER_LENGTH = 1.0e-3
        /** Added to a leader's corners in the vertex flags: selects the leader branch of [QuadBatchProgram]. */
        private const val LEADER_CORNER = 4
        /** The opaque pass sorts before every shape with a distance: the depth buffer orders it (see endFrame). */
        internal const val OPAQUE_ORDER_DISTANCE_SQ = Double.MAX_VALUE
        /**
         * Squared camera distance of the passes in the OIT pass, which sorts by it only when its targets fail and it
         * draws its drawables directly: nearer than its other drawables, so the soft edges blend over what is behind.
         */
        internal const val TRANSLUCENT_ORDER_DISTANCE_SQ = 1.0
        /** Run modes: opaque icons with the depth test, translucent icons with it, icons without it. */
        const val MODE_OPAQUE = 0
        const val MODE_TRANSLUCENT = 1
        const val MODE_NO_DEPTH_TEST = 2
        const val MODE_COUNT = 3
        /** Upper bound of the minimum image scale the format holds. */
        private const val MAX_MINIMUM_SCALE = 32.0
        /** Depth steps an individually drawn label is pulled towards the eye over its own icon (see individualLabelDepthBias). */
        private const val LABEL_DEPTH_UNITS = 8
        /** Depth steps per stacking rank of icons at one position ([Slot.stackRank]). */
        private const val STACK_DEPTH_UNITS = 2
        /** Highest stacking rank that changes the depth: the bias stays well inside a short. */
        private const val MAX_STACK_RANK = 1000
        /** Every cell draws from the same index buffer. */
        private val INDEX_BUFFER_KEY = Any()

        /** Two triangles per quad, (0, 1, 2) and (2, 1, 3), for every quad of a chunk. */
        private val QUAD_INDICES = ShortArray(CHUNK_QUADS * 6).also {
            for (q in 0 until CHUNK_QUADS) {
                val v = q * VERTICES_PER_QUAD
                val i = q * 6
                it[i] = v.toShort()
                it[i + 1] = (v + 1).toShort()
                it[i + 2] = (v + 2).toShort()
                it[i + 3] = (v + 2).toShort()
                it[i + 4] = (v + 1).toShort()
                it[i + 5] = (v + 3).toShort()
            }
        }

        private fun isSamePosition(a: Slot, b: Slot) = a.latitude == b.latitude && a.longitude == b.longitude &&
                a.altitude == b.altitude && a.altitudeMode == b.altitudeMode

        private fun iconDepthUnits(stackRank: Int) = minOf(stackRank, MAX_STACK_RANK) * STACK_DEPTH_UNITS

        /** Replaces the depth bias (high short of int 8) of a packed record. */
        private fun setDepthUnits(record: IntArray, units: Int) {
            record[5] = (record[5] and 0xFFFF) or ((units and 0xFFFF) shl 16)
        }

        internal fun packBytes(b0: Int, b1: Int, b2: Int, b3: Int) =
            (b0 and 0xFF) or ((b1 and 0xFF) shl 8) or ((b2 and 0xFF) shl 16) or ((b3 and 0xFF) shl 24)

        internal fun packShorts(s0: Int, s1: Int) = (s0 and 0xFFFF) or ((s1 and 0xFFFF) shl 16)

        private const val UNSIGNED_SHORT_MAX = 0xFFFF

        internal fun unsignedShort(v: Double) = (v.coerceIn(0.0, 1.0) * UNSIGNED_SHORT_MAX).roundToInt()

        internal fun signedByte(v: Double) = (v.coerceIn(-1.0, 1.0) * 127.0).roundToInt()

        internal fun unsignedByte(v: Float) = (v.coerceIn(0f, 1f) * 255f).roundToInt()

        internal fun signedShort(v: Double) = (v.coerceIn(-1.0, 1.0) * 32767.0).roundToInt()

        /** The low byte of [v] read back as a signed normalized byte, as the GPU reads it. */
        private fun signedByteValue(v: Int) = maxOf(v.toByte() / 127.0, -1.0)

        /** The low short of [v] read back as a signed normalized short, as the GPU reads it. */
        private fun signedShortValue(v: Int) = maxOf(v.toShort() / 32767.0, -1.0)

        internal fun quarterPixels(v: Double) = (v * 4.0).roundToInt().coerceIn(-32768, 32767)

        /** [color] premultiplied by its alpha, as unsigned normalized bytes. */
        internal fun premultipliedBytes(color: Color): Int {
            val alpha = color.alpha
            return packBytes(
                unsignedByte(color.red * alpha), unsignedByte(color.green * alpha), unsignedByte(color.blue * alpha),
                unsignedByte(alpha)
            )
        }

        /** A unit [normal] as signed normalized bytes, the fourth zero. */
        private fun normalBytes(normal: Vec3) =
            packBytes(signedByte(normal.x), signedByte(normal.y), signedByte(normal.z), 0)

        /** The key of the run of icons from atlas [page] in [mode]. */
        internal fun atlasRunKey(page: Int, mode: Int) = page * MODE_COUNT + mode

        /** The position of a [Placemark]. */
        internal fun positionOf(member: AbstractRenderable) = (member as Movable).referencePosition

        /** The angle in [-pi, pi]. */
        internal fun normalizeRadians(radians: Double): Double {
            var r = radians % (2 * PI)
            if (r > PI) r -= 2 * PI else if (r < -PI) r += 2 * PI
            return r
        }
    }
}
