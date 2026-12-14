package earth.worldwind.render.batch.quad

import earth.worldwind.geom.Matrix4
import earth.worldwind.globe.Globe
import earth.worldwind.render.AbstractRenderable
import earth.worldwind.render.RenderContext
import earth.worldwind.render.Renderable
import earth.worldwind.render.batch.BatchCells
import earth.worldwind.render.batch.BatchSlotStore
import earth.worldwind.render.batch.CellExtent
import earth.worldwind.render.batch.UploadBudget
import earth.worldwind.render.image.ImageSource
import earth.worldwind.shape.Placemark

/**
 * The [BatchCells] index of one layer's placemarks, one [QuadBatch] per cell, for one window and globe offset. A
 * member's cached cell is its batch slot's ([slotOf]), valid while its latitude and longitude are the ones the slot was
 * placed for.
 */
internal class QuadCells(offset: Globe.Offset = Globe.Offset.Center) :
    BatchCells<AbstractRenderable, QuadBatch>(offset, MAX_CELL_ICONS) {
    /** Uploads of changed chunks per frame, shared by every cell of this index. */
    val uploadBudget = UploadBudget(MAX_CHUNK_UPLOADS_PER_FRAME)
    /** Whether a cell looked an icon up in the window's icon atlas: the atlas's copies are then flushed every frame. */
    var usesIconAtlas = false
    /**
     * Whether icons may be drawn from the window's [earth.worldwind.render.IconAtlas], so that icons of different
     * images share a draw call; set by the layer each frame.
     */
    var isIconAtlasEnabled = true
    /**
     * Drawn frames still needed since the view, the elevations or the vertical exaggeration last changed. Cells
     * defer level-of-detail evaluations and terrain resolutions within tolerance to each placemark's staggered refresh
     * frame, at most [QuadBatch.LOD_REFRESH_PERIOD] - 1 frames away (see [QuadBatch.reuseFrameState] and
     * [QuadBatch.resolvePlacePoint]): a map that draws on demand must draw that many more frames after such a change,
     * or the last frame of a zoom, or of terrain loading, would show the deferred state until something else redraws.
     */
    private var settleFrames = 0
    /** The view, elevations and vertical exaggeration of the last drawn frame, for [settleFrames]. */
    private val settleModelview = Matrix4()
    private val settleProjection = Matrix4()
    private var settleElevationTimestamp = 0L
    private var settleVerticalExaggeration = Double.NaN
    /** Whether a member was rendered through a cell this drawn frame. */
    private var hasRenderedInCell = false
    /** An image's draw order, and the number of runs of it in this index's cells. */
    private class RunOrder(val order: Long) {
        var runs = 0
    }

    /**
     * Fixed draw order of each image in use (times the run modes, plus the mode), shared by this index's cells. An
     * image no cell has a run of any more is forgotten: images come and go for good (a MIL-STD-2525 symbol per set of
     * modifiers, a bitmap per update), and the map would otherwise keep every one the index ever drew.
     */
    private val runOrders = HashMap<ImageSource, RunOrder>()
    /** The order the next new image takes: it only grows, so an image seen again comes after the ones in use. */
    private var nextRunOrder = 0L

    /**
     * The fixed draw order of a new run of [imageSource] in [mode] ([QuadBatch.MODE_OPAQUE] and the others) in every
     * cell of this index: images in the order they were first seen while in use, then by mode. Each call counts a run
     * of the image, which [releaseRunOrder] gives back when the run is dropped.
     */
    fun runOrder(imageSource: ImageSource, mode: Int): Long {
        val entry = runOrders[imageSource] ?: RunOrder(nextRunOrder).also {
            runOrders[imageSource] = it
            nextRunOrder += QuadBatch.MODE_COUNT
        }
        entry.runs++
        return entry.order + mode
    }

    /** Gives back a run of [imageSource] counted by [runOrder]: the image is forgotten with its last run. */
    fun releaseRunOrder(imageSource: ImageSource) {
        val entry = runOrders[imageSource] ?: return
        if (--entry.runs <= 0) runOrders.remove(imageSource)
    }

    /** The number of images in use, for tests. */
    internal val runOrderCount get() = runOrders.size

    /**
     * The fixed draw order of the run of leaders in [mode]: before every icon run, as the individual path offers a
     * leader before its icon, so icons draw over leaders.
     */
    fun leaderRunOrder(mode: Int) = LEADER_RUN_ORDER + mode

    /**
     * The fixed draw order of the run of icons from icon atlas [page] in [mode]: after the leaders, before every icon
     * drawn from its own image. Within a page, icons are drawn in member order.
     */
    fun iconAtlasRunOrder(page: Int, mode: Int) = ICON_ATLAS_RUN_ORDER + QuadBatch.atlasRunKey(page, mode)

    /** The size of the window's icon atlas pages, for the icons' texture coordinates; set with the first icon. */
    var iconPageSize = 1

    override fun onFrameEnd(rc: RenderContext) {
        // Copies of images placed while laying icons out, and of pages made new, draw before this frame's quads; a
        // frame whose members all kept their state still offers the copies the GL thread has not confirmed.
        if (usesIconAtlas) rc.iconAtlas.let { it.beginUse(rc); it.flushCopies(rc) }
        requestSettleFrames(rc)
    }

    /** Requests the frames that let every placemark catch up after a change (see [settleFrames]). */
    private fun requestSettleFrames(rc: RenderContext) {
        val ve = rc.globe.verticalExaggeration
        if (rc.modelview != settleModelview || rc.projection != settleProjection ||
            rc.elevationModelTimestamp != settleElevationTimestamp || ve != settleVerticalExaggeration) {
            settleModelview.copy(rc.modelview)
            settleProjection.copy(rc.projection)
            settleElevationTimestamp = rc.elevationModelTimestamp
            settleVerticalExaggeration = ve
            settleFrames = QuadBatch.LOD_REFRESH_PERIOD - 1
        } else if (settleFrames > 0) settleFrames--
        if (settleFrames > 0 && hasRenderedInCell) rc.requestRedraw()
        hasRenderedInCell = false
    }

    /** [member]'s slot in this index. */
    fun slotOf(member: AbstractRenderable) = BatchSlotStore.get(member.batchSlots, this) as QuadBatch.Slot?

    fun setSlotOf(member: AbstractRenderable, slot: QuadBatch.Slot?) {
        member.batchSlots = BatchSlotStore.set(member.batchSlots, this, slot)
    }

    override fun createCell(node: Node<QuadBatch>) = QuadBatch(this, node)

    override fun cachedCellOf(member: AbstractRenderable) = slotOf(member)?.batch

    override fun isAtCachedLocation(member: AbstractRenderable) = slotOf(member)?.isAtLocation() == true

    /** A member is placed by its point, so it always reaches a leaf. */
    override fun extentOf(rc: RenderContext, member: AbstractRenderable, result: CellExtent): Boolean {
        val position = QuadBatch.positionOf(member)
        result.setPoint(position.latitude.inDegrees, position.longitude.inDegrees)
        return true
    }

    override fun renderInCell(rc: RenderContext, member: AbstractRenderable, cell: QuadBatch) {
        hasRenderedInCell = true
        (member as Placemark).renderBatched(rc, cell)
    }

    override fun renderForPick(rc: RenderContext, member: AbstractRenderable) = member.render(rc)

    override fun pickInCell(rc: RenderContext, member: AbstractRenderable, cell: QuadBatch) = cell.pick(rc, member)

    override fun forEachDrawnMember(cell: QuadBatch, action: (AbstractRenderable) -> Unit) =
        cell.forEachDrawnMember(action)

    /**
     * What a picking frame must render itself after the drawn frame [pickRestFrame] of this index's window (see
     * [BatchCells.pickDrawn]): the layer's renderables this index does not draw, in layer order, and the placemarks it
     * rendered without a cell ([renderUnplaced]), where they came. Kept by [earth.worldwind.layer.RenderableLayer],
     * which records [pickRestVersion], the version of its list of renderables, with it; -1 frame when not recorded.
     */
    val pickRest = ArrayList<Renderable>()
    var pickRestFrame = -1L
    var pickRestVersion = -1L

    /**
     * Draws a member new to a cell that is out of view on its own: the cell was culled by its other members' bounds,
     * which do not include this one, so it may well be in view. Its cell is visited, and draws it, from the next frame
     * on. Placemarks always have an extent, so this is the only case.
     */
    override fun renderUnplaced(rc: RenderContext, member: AbstractRenderable) {
        member.render(rc)
        pickRest.add(member)
    }

    /** A placemark picked by its leader reaches outside the cell bounds. */
    override fun canCullPick(member: AbstractRenderable) = member !is Placemark || !member.isLeaderPickingEnabled

    /**
     * Moves the members with a point, with their cached points and records, into the cells of their locations, and
     * detaches the others, which their next render places: points always fit a child, so [from] ends empty.
     */
    override fun moveMembers(from: QuadBatch) {
        from.forEachSlot { slot -> if (slot.hasPoint) leafFor(slot.latitude, slot.longitude).adopt(slot) }
        from.clear() // detaches only the members not adopted
    }

    companion object {
        /** Icons above which a cell splits into four. */
        const val MAX_CELL_ICONS = 2048
        /** Changed chunks uploaded per frame by all cells together, outside layouts. */
        private const val MAX_CHUNK_UPLOADS_PER_FRAME = 4
        /** Run orders of leaders start here, below any icon's (which start at 0). */
        private const val LEADER_RUN_ORDER = -(1L shl 62)
        /** Run orders of icons drawn from the icon atlas start here: above the leaders', below other icons'. */
        private const val ICON_ATLAS_RUN_ORDER = -(1L shl 61)
    }
}
