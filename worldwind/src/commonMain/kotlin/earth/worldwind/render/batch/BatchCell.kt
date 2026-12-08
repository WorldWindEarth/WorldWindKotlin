package earth.worldwind.render.batch

import earth.worldwind.geom.Vec3
import earth.worldwind.render.RenderContext
import kotlin.math.sqrt

/**
 * One spatial cell of a [BatchCells] index: the state the index culls it by. A batch type extends it with its members,
 * its vertex data and its drawables.
 *
 * The bounds are a sphere around the points of the members visited in the cell's last frame in view, plus a screen
 * margin for what is drawn around those points. They are kept while the cell is out of view, so a cell can be culled
 * without touching its members. A cell without bounds (new, or a member moved in) is always visited.
 */
internal abstract class BatchCell(
    /** The index node holding this cell, null once the cell was split and retired. */
    var node: BatchCells.Node<*>?
) {
    /** The index this cell belongs to. */
    abstract val owner: BatchCells<*, *>
    /** The number of members, for splitting. */
    abstract val memberCount: Int

    /** Frame of the index in which this cell's visibility was last decided, and the decision. */
    var testedFrame = -1L
    var isVisibleThisFrame = false
    /** Pick of the index in which this cell was last tested against the pick frustum, and the outcome. */
    var pickTestedFrame = -1L
    var isInPickView = false
    /** Pick of the index in which this cell started picking members from its batch ([beginPick]). */
    var pickStartedFrame = -1L
    /**
     * Frame of the index in which a member that picking must not cull by this cell's bounds was rendered through this
     * cell (see [BatchCells.canCullPick]): [BatchCells.pickDrawn] looks into the cell outside the pick frustum then.
     */
    var uncullablePickFrame = -1L
    /**
     * This cell's fixed place in the draw order of the index's cells: the Morton key of its quadtree node at the deepest
     * level, so the children of a split take the place of their parent (see [BatchCells.orderKeyOf]).
     */
    var orderKey = 0L

    /**
     * Whether the cell's bounds describe the members: false until a full visit. A cell with bounds of its own beyond
     * the sphere ([center], [radius], [marginPixels]) sets them with [markBounded] after [commitBounds].
     */
    var hasBounds = false
        private set
    val center = Vec3()
    var radius = 0.0
        private set
    /** How far, in pixels, what the members draw reaches beyond their points: the culling margin. */
    var marginPixels = 0.0
        private set
    private var frameMinX = 0.0
    private var frameMinY = 0.0
    private var frameMinZ = 0.0
    private var frameMaxX = 0.0
    private var frameMaxY = 0.0
    private var frameMaxZ = 0.0
    private var framePoints = 0

    /** Starts the cell's frame in view: its members are visited and drawn from here to [endFrame]. */
    abstract fun beginFrame(rc: RenderContext)

    /** Ends the cell's frame in view: offers its drawables. */
    abstract fun endFrame(rc: RenderContext)

    /**
     * Starts a picking frame in which members of this cell are picked from its batch, as the last drawn frame laid them
     * out (see [BatchCells.pick]); called before the first one. Does nothing by default.
     */
    open fun beginPick(rc: RenderContext) {}

    /** Ends a picking frame started by [beginPick]: offers the drawables that pick the members. Does nothing by default. */
    open fun endPick(rc: RenderContext) {}

    /** Detaches every member from this cell. */
    abstract fun clear()

    /**
     * Detaches [member], removed from the layer, from this cell now: it no longer references the cell, so keeping it
     * does not keep the cell (and its index) alive. Its slot leaves the cell on the cell's next visit.
     */
    abstract fun detachMember(member: Any)

    /**
     * Keeps [member], skipped this frame (disabled), in this cell while it is in view: hidden, but with its cached state,
     * so enabling it again costs no layout. A member skipped for long is let go as one removed would be. Does nothing
     * by default, which drops the member at the cell's end of frame.
     */
    open fun keepSkipped(rc: RenderContext, member: Any) {}

    /** Called once per frame of the index in which the cell is out of view. */
    open fun onCulledFrame() {}

    /** Marks bounds a cell keeps beyond the sphere as describing the members (see [hasBounds]). */
    protected fun markBounded() {
        hasBounds = true
    }

    /** Forgets the bounds, so the cell is visited next frame: a member moved in or left while it was out of view. */
    fun invalidateBounds() {
        hasBounds = false
    }

    /** Starts accumulating this frame's bounds; call at the start of [beginFrame]. */
    protected fun resetBounds() {
        framePoints = 0
    }

    /** Takes a visited member's bounding sphere into this frame's bounds. */
    protected fun includeInBounds(center: Vec3, radius: Double) {
        if (framePoints == 0) {
            frameMinX = center.x - radius; frameMaxX = center.x + radius
            frameMinY = center.y - radius; frameMaxY = center.y + radius
            frameMinZ = center.z - radius; frameMaxZ = center.z + radius
        } else {
            if (center.x - radius < frameMinX) frameMinX = center.x - radius
            if (center.x + radius > frameMaxX) frameMaxX = center.x + radius
            if (center.y - radius < frameMinY) frameMinY = center.y - radius
            if (center.y + radius > frameMaxY) frameMaxY = center.y + radius
            if (center.z - radius < frameMinZ) frameMinZ = center.z - radius
            if (center.z + radius > frameMaxZ) frameMaxZ = center.z + radius
        }
        framePoints++
    }

    /** Takes a visited member's point into this frame's bounds. */
    protected fun includeInBounds(point: Vec3) {
        if (framePoints == 0) {
            frameMinX = point.x; frameMaxX = point.x
            frameMinY = point.y; frameMaxY = point.y
            frameMinZ = point.z; frameMaxZ = point.z
        } else {
            if (point.x < frameMinX) frameMinX = point.x else if (point.x > frameMaxX) frameMaxX = point.x
            if (point.y < frameMinY) frameMinY = point.y else if (point.y > frameMaxY) frameMaxY = point.y
            if (point.z < frameMinZ) frameMinZ = point.z else if (point.z > frameMaxZ) frameMaxZ = point.z
        }
        framePoints++
    }

    /**
     * Sets the bounds from the points taken this frame, a box around them as a sphere, with [marginPixels]; no points
     * leave the cell without bounds.
     */
    protected fun commitBounds(marginPixels: Double) {
        if (framePoints == 0) {
            hasBounds = false
            return
        }
        center.set((frameMinX + frameMaxX) * 0.5, (frameMinY + frameMaxY) * 0.5, (frameMinZ + frameMaxZ) * 0.5)
        val dx = frameMaxX - frameMinX
        val dy = frameMaxY - frameMinY
        val dz = frameMaxZ - frameMinZ
        radius = 0.5 * sqrt(dx * dx + dy * dy + dz * dz)
        this.marginPixels = marginPixels
        hasBounds = true
    }
}
