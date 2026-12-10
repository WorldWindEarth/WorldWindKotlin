package earth.worldwind.render.batch

import earth.worldwind.globe.Globe
import earth.worldwind.render.RenderContext
import kotlin.math.floor
import kotlin.math.max

/**
 * A member's geographic extent in degrees, for placing it in a cell: a point has equal minimum and maximum.
 */
internal class CellExtent {
    var minLatitude = 0.0
    var maxLatitude = 0.0
    var minLongitude = 0.0
    var maxLongitude = 0.0

    fun setPoint(latitude: Double, longitude: Double) = set(latitude, latitude, longitude, longitude)

    fun set(minLatitude: Double, maxLatitude: Double, minLongitude: Double, maxLongitude: Double) = apply {
        this.minLatitude = minLatitude
        this.maxLatitude = maxLatitude
        this.minLongitude = minLongitude
        this.maxLongitude = maxLongitude
    }

    fun copy(extent: CellExtent) = set(extent.minLatitude, extent.maxLatitude, extent.minLongitude, extent.maxLongitude)

    fun equalsExtent(extent: CellExtent) = minLatitude == extent.minLatitude && maxLatitude == extent.maxLatitude &&
            minLongitude == extent.minLongitude && maxLongitude == extent.maxLongitude
}

/**
 * A geographic quadtree of batch cells ([C]) for one layer's members ([M]) of one batch type. Cells follow the terrain
 * tile pyramid (90 degree top-level cells, halved per level) and split when they hold more than [maxCellMembers]
 * members, so busy areas get small cells and sparse areas large ones.
 *
 * A member is placed by its geographic extent ([extentOf]), in the deepest cell whose node contains all of it: a point
 * always reaches a leaf, while a member that straddles the children of a node stays in that node's own cell, and one
 * that straddles the top-level cells in a global cell. When a cell splits, the members that fit a child move into it
 * and the others stay. Members with no extent yet are rendered without a cell ([renderUnplaced]).
 *
 * Each frame, a member goes to its cell: its cached cell while it is still where that cell was chosen for, otherwise a
 * walk down the tree. The first member that reaches a cell in a frame decides whether the cell is in view, from its
 * bounds (see [BatchCell], [intersectsView]). Members of a cell out of view are skipped without any per-member work
 * beyond [onCulled]; a cell keeps its state while out of view and draws it again when it comes back. A member that
 * moves into a cell out of view clears that cell's bounds, so the cell is visited from the next frame on; this frame
 * it is rendered without the cell.
 *
 * Members are rendered as they come, in the caller's order: a cell decides whether its members render, not when.
 *
 * An index serves one window and one [offset] of its globe: a continuous 2D globe draws up to three copies of the map
 * in one frame, each with its own Cartesian points, so each copy has its own index and each window its own set (see
 * [BatchIndexes]). A member holds one slot per index (see [BatchSlotStore]).
 *
 * The batch type supplies the members' locations, their cached cells, how a member renders in its cell and for
 * picking, and how a split cell hands its members to the new cells. Indexes are used on the render thread only.
 */
internal abstract class BatchCells<M : Any, C : BatchCell>(
    val offset: Globe.Offset,
    /** Members above which a cell splits into four. */
    private val maxCellMembers: Int
) {
    /**
     * A quadtree node: a leaf with a [cell], or an inner node with [children], created as members reach them.
     */
    internal class Node<C>(val level: Int, val row: Int, val column: Int, val parent: Node<C>? = null) {
        var cell: C? = null
        var children: Array<Node<C>?>? = null
        /** [offerSequence] of the last drawable this node's cell offered, and of the last one a node below offered. */
        var lastOffer = 0L
        var lastOfferBelow = 0L
    }

    /**
     * Counts the drawables the cells offer, in layer order, so a cell can tell whether a cell whose members may overlap
     * its own offered one since a given point (see [isOrderKeptSince]). Never reset: a value from an earlier frame is
     * smaller than any of this frame's.
     */
    var offerSequence = 0L
        private set

    /** Records that [node]'s cell just offered a drawable. */
    internal fun noteOffer(node: Node<*>) {
        val sequence = ++offerSequence
        node.lastOffer = sequence
        var above = node.parent
        while (above != null) {
            above.lastOfferBelow = sequence
            above = above.parent
        }
        val global = globalNode
        if (global != null && global !== node) global.lastOfferBelow = sequence
    }

    /**
     * Whether no cell whose members can overlap [node]'s offered a drawable after [sequence]: no ancestor (whose
     * members straddle this node's children) and no descendant. Cells of other branches hold members inside disjoint
     * extents, so their drawables cannot cover this cell's and their order does not matter.
     */
    internal fun isOrderKeptSince(node: Node<*>, sequence: Long): Boolean {
        if (node.lastOfferBelow > sequence) return false
        var above = node.parent
        while (above != null) {
            if (above.lastOffer > sequence) return false
            above = above.parent
        }
        val global = globalNode
        return global == null || global === node || global.lastOffer <= sequence
    }

    private var frame = 0L
    /** This index's drawn-frame counter. */
    val frameNumber get() = frame
    private var pickFrame = 0L
    private var isPickCulling = false
    private var roots = newRoots<C>()
    /** The node of members that straddle the top-level cells, created when the first one comes. */
    private var globalNode: Node<C>? = null
    private val scratchExtent = CellExtent()
    /** Every live cell. */
    protected val cells = ArrayList<C>()
    private val visited = ArrayList<C>()
    /** Cells that picked members from their batches this picking frame, for [endPick]. */
    private val pickVisited = ArrayList<C>()
    private var globe: Globe? = null
    private var globeState: Globe.State? = null

    /** A new cell for [node]. */
    protected abstract fun createCell(node: Node<C>): C

    /** The cell [member]'s slot in this index is in, or null without one. */
    protected abstract fun cachedCellOf(member: M): C?

    /** Whether [member] is still at the location its cached cell was chosen for. */
    protected abstract fun isAtCachedLocation(member: M): Boolean

    /**
     * Writes [member]'s geographic extent into [result] for placing it in a cell, or returns false when it has none
     * yet (a shape before its first assembly): it is then rendered by [renderUnplaced].
     */
    protected abstract fun extentOf(rc: RenderContext, member: M, result: CellExtent): Boolean

    /**
     * Renders [member] through [cell], which is in view this frame. A member new to [cell] joins it with the extent
     * [extentOf] just gave, which [placedExtent] holds.
     */
    protected abstract fun renderInCell(rc: RenderContext, member: M, cell: C)

    /** Renders [member] for picking, individually. */
    protected abstract fun renderForPick(rc: RenderContext, member: M)

    /**
     * Calls [action] for each enabled member that [cell] rendered in its last drawn frame, for [pickDrawn]. Does nothing
     * by default: a batch type that does not list them cannot be picked cell by cell.
     */
    protected open fun forEachDrawnMember(cell: C, action: (M) -> Unit) {}

    /**
     * Picks [member] from [cell]'s batch, as the cell's last drawn frame laid it out, and returns true; or returns false
     * when the batch did not draw it there (drawn individually, hidden, or not current), and it is rendered for picking
     * individually. [cell] was drawn in the last drawn frame and [BatchCell.beginPick] started its picking frame.
     * Returns false by default.
     */
    protected open fun pickInCell(rc: RenderContext, member: M, cell: C) = false

    /**
     * Renders [member] without a cell this frame: it has no extent yet, or it moved into a cell out of view. Does
     * nothing by default, which skips the member for the frame.
     */
    protected open fun renderUnplaced(rc: RenderContext, member: M) {}

    /** Called for a member skipped because its cached cell is out of view. Does nothing by default. */
    protected open fun onCulled(rc: RenderContext, member: M, cell: C) {}

    /** Whether picking may skip [member] when its cell is outside the pick frustum (not when it reaches outside). */
    protected open fun canCullPick(member: M) = true

    /**
     * Hands the members of [from], a cell being split, that fit a child of its node to the cells of their extents
     * ([cellFor]) with their cached state, and removes them from [from]. Members that stay keep [from], which is
     * retired once empty. Members left without a cell are placed by their next render.
     */
    protected abstract fun moveMembers(from: C)

    /** The extent [extentOf] gave for the member being placed, for [renderInCell]. */
    protected val placedExtent: CellExtent get() = scratchExtent

    /** Called at the end of every drawn frame, after the cells. */
    protected open fun onFrameEnd(rc: RenderContext) {}

    fun beginFrame(rc: RenderContext) {
        frame++
        // Bounds of cells out of view hold points of the previous globe state: visit every cell again.
        if (rc.globe !== globe || rc.globeState != globeState) {
            globe = rc.globe
            globeState = rc.globeState
            for (i in cells.indices) cells[i].invalidateBounds()
        }
    }

    /**
     * Renders [member] through the cell of its location, or skips it when that cell is out of view.
     */
    fun render(rc: RenderContext, member: M) {
        val cached = cachedCellOf(member)?.takeIf { isLive(it) }
        val cell = if (cached != null && isAtCachedLocation(member)) cached
        else if (extentOf(rc, member, scratchExtent)) cellFor(scratchExtent)
        else null
        // Left its cell: the cell must be visited to drop the member's slot there, even while out of view. Otherwise a
        // culled cell keeps a slot (and the vertex data) of every member that passed through it until it is in view.
        if (cached != null && cell !== cached) cached.invalidateBounds()
        if (cell == null) {
            renderUnplaced(rc, member)
            return
        }
        if (!isInView(rc, cell)) {
            if (cell === cached) onCulled(rc, member, cell) else {
                // Moved in while the cell is out of view: its bounds do not include this member yet.
                cell.invalidateBounds()
                renderUnplaced(rc, member)
            }
            return
        }
        if (!canCullPick(member)) cell.uncullablePickFrame = frame
        renderInCell(rc, member, cell)
    }

    fun endFrame(rc: RenderContext) {
        // Every member rendered through the index tests its cell, culled or not: a cell no member reached this frame
        // has none left (removed from the layer, disabled or moved away), so drop it with the slots it still holds.
        for (i in cells.indices.reversed()) {
            val cell = cells[i]
            if (cell.testedFrame == frame) continue
            cells.removeAt(i)
            val node = cell.node
            cell.node = null
            cell.clear()
            if (node != null && node.cell === cell) {
                node.cell = null
                @Suppress("UNCHECKED_CAST") pruneEmpty(node as Node<C>)
            }
        }
        // Every cell has the same order among the frame's drawables, so they draw in the order they are offered:
        // offer them in their fixed order, not in the order their first member happened to be visited.
        visited.sortWith(CELL_ORDER)
        for (i in visited.indices) {
            val cell = visited[i]
            cell.endFrame(rc)
            val node = cell.node
            if (node != null && cell.memberCount > maxCellMembers && canSplit(node)) {
                @Suppress("UNCHECKED_CAST") split(node as Node<C>, cell)
            }
        }
        visited.clear()
        onFrameEnd(rc)
    }

    /**
     * Detaches every member and drops every cell.
     */
    open fun clear() {
        for (i in cells.indices) cells[i].clear()
        cells.clear()
        visited.clear()
        roots = newRoots()
        globalNode = null
    }

    /**
     * Starts a picking frame. Members of cells outside the pick frustum are skipped, from the bounds the last drawn
     * frame left; members the batch of a cell drawn in that frame drew there are picked from it, in pick colors, so
     * picking allocates nothing the batch already holds (see [pick]). Cell state is not touched. End the picking frame
     * with [endPick].
     */
    fun beginPick(rc: RenderContext) {
        pickFrame++
        pickVisited.clear()
        // Bounds and batches hold points of the drawn globe and globe state: on any other, skip no cell and render
        // every member individually.
        isPickCulling = rc.globe === globe && rc.globeState == globeState
        onBeginPick(rc)
    }

    /** Called when a picking frame starts, after [beginPick] set it up. Does nothing by default. */
    protected open fun onBeginPick(rc: RenderContext) {}

    /**
     * Picks [member] from its cell's batch when the cell was drawn in the last drawn frame and the batch drew the member
     * there ([pickInCell]); otherwise renders it individually for picking. Either way, unless its cell is outside the
     * pick frustum. The test uses the same padded bounds as drawing, so a member culled here was not drawn in the frame
     * being picked either. A member the cells cannot vouch for (not in a cell yet, moved since its cell was chosen) is
     * always rendered individually; one that [canCullPick] excludes is never culled.
     */
    fun pick(rc: RenderContext, member: M) {
        val cell = cachedCellOf(member)
        val isKnown = isPickCulling && cell != null && isLive(cell) && isAtCachedLocation(member)
        if (isKnown && canCullPick(member) && !isInPickView(rc, cell!!)) return
        if (isKnown && isDrawnLastFrame(cell!!)) {
            if (cell.pickStartedFrame != pickFrame) {
                cell.pickStartedFrame = pickFrame
                cell.beginPick(rc)
                pickVisited.add(cell)
            }
            if (pickInCell(rc, member, cell)) return
        }
        renderForPick(rc, member)
    }

    /**
     * Whether this picking frame of [rc] follows the drawn frame [drawnFrame] of the same window directly, on the same
     * globe and globe state: only then do the cells hold what is on the screen, for [pickDrawn]. Call after [beginPick].
     */
    fun isPickOf(rc: RenderContext, drawnFrame: Long) = isPickCulling && rc.drawnFrameNumber == drawnFrame + 1

    /**
     * Picks, cell by cell, the members the cells drew in the last drawn frame, instead of being given every member
     * ([pick]): the cells of members far from the pick region are skipped without touching their members, which with
     * many members costs more than the picking itself. Each member is picked as [pick] picks it: from its cell's batch
     * when the batch drew it, otherwise individually. Members the cells did not render in that frame (not placed, or
     * moved into a cell out of view) are not reached: the caller picks them, as the frame drew them, individually. A
     * member moved since is rendered for picking where it is now, as [pick] does, when its cell is reached; one moved
     * away from a cell the pick does not reach is not picked until the next drawn frame. Only valid while [isPickOf]
     * holds.
     */
    fun pickDrawn(rc: RenderContext) {
        for (i in cells.indices) {
            val cell = cells[i]
            if (!isDrawnLastFrame(cell)) continue
            val inPickView = isInPickView(rc, cell)
            if (!inPickView && cell.uncullablePickFrame != frame) continue
            forEachDrawnMember(cell) { member ->
                if (inPickView || !canCullPick(member)) {
                    if (cell.pickStartedFrame != pickFrame) {
                        cell.pickStartedFrame = pickFrame
                        cell.beginPick(rc)
                        pickVisited.add(cell)
                    }
                    if (!isAtCachedLocation(member) || !pickInCell(rc, member, cell)) renderForPick(rc, member)
                }
            }
        }
    }

    /** Ends a picking frame: the cells that picked members from their batches offer their drawables, in cell order. */
    fun endPick(rc: RenderContext) {
        pickVisited.sortWith(CELL_ORDER)
        for (i in pickVisited.indices) pickVisited[i].endPick(rc)
        pickVisited.clear()
    }

    /** Whether [cell] was in view, and so visited and drawn, in this index's last drawn frame. */
    private fun isDrawnLastFrame(cell: C) = cell.testedFrame == frame && cell.isVisibleThisFrame

    /**
     * Lets go of [member], removed from the layer: it is detached from its cell now, so a removed member the
     * application keeps does not keep the cell's data alive; the cell loses its bounds, so it is visited on the next
     * frame and drops the member's slot there (or is dropped itself when no member reaches it), even if out of view.
     */
    fun remove(member: M) {
        val cell = cachedCellOf(member) ?: return
        if (isLive(cell)) cell.invalidateBounds()
        cell.detachMember(member)
    }

    /**
     * Notes [member], disabled, as skipped this frame: when its cell is in view it keeps the member's slot hidden for a
     * while ([BatchCell.keepSkipped]), so toggling members on and off does not lay the cell out again each time. A
     * cell out of view keeps every slot anyway.
     */
    fun skip(rc: RenderContext, member: M) {
        val cell = cachedCellOf(member)?.takeIf { isLive(it) } ?: return
        if (isAtCachedLocation(member) && isInView(rc, cell)) cell.keepSkipped(rc, member)
    }

    /** Whether [cell] is a current leaf of this index. */
    private fun isLive(cell: C) = cell.owner === this && cell.node != null

    private fun isInPickView(rc: RenderContext, cell: C): Boolean {
        if (cell.pickTestedFrame != pickFrame) {
            cell.pickTestedFrame = pickFrame
            cell.isInPickView = !cell.hasBounds || intersectsView(rc, cell)
        }
        return cell.isInPickView
    }

    /**
     * Decides once per frame whether [cell] is in view, and starts its frame when it is.
     */
    private fun isInView(rc: RenderContext, cell: C): Boolean {
        if (cell.testedFrame == frame) return cell.isVisibleThisFrame
        cell.testedFrame = frame
        val inView = !cell.hasBounds || intersectsView(rc, cell)
        cell.isVisibleThisFrame = inView
        if (inView) {
            cell.beginFrame(rc)
            visited.add(cell)
        } else cell.onCulledFrame()
        return inView
    }

    /**
     * Whether a cell with bounds is in view: by default its bounding sphere, padded by its screen margin at the far
     * side of the sphere, against the frustum. What a member draws in screen space around its point can show although
     * the point is just outside the frustum. A batch type with bounds of its own extends the test.
     */
    protected open fun intersectsView(rc: RenderContext, cell: C) = intersectsFrustum(rc, cell)

    /** The bounding sphere test of [intersectsView]. */
    protected fun intersectsFrustum(rc: RenderContext, cell: C): Boolean {
        val center = cell.center
        val farDistance = if (rc.globe.is2D) rc.viewingDistance else rc.cameraPoint.distanceTo(center) + cell.radius
        val radius = cell.radius + cell.marginPixels * rc.pixelSizeAtDistance(max(farDistance, 0.0))
        val planes = rc.frustum.planes
        for (i in planes.indices) if (planes[i].distanceToPoint(center) <= -radius) return false
        return true
    }

    /** The leaf cell holding a location, creating the nodes on the way. */
    protected fun leafFor(latitude: Double, longitude: Double) = cellFor(scratchExtent.setPoint(latitude, longitude))

    /**
     * The cell of the deepest node that contains all of [extent], creating the nodes on the way: a leaf, an inner node
     * whose children the extent straddles, or the global node for an extent that straddles the top-level cells.
     */
    protected fun cellFor(extent: CellExtent): C {
        val minLat = extent.minLatitude
        val maxLat = extent.maxLatitude
        val minLon = extent.minLongitude
        val maxLon = extent.maxLongitude
        val root = indexOf(minLat, minLon, 0, 0, 0, ROOT_ROWS, ROOT_COLUMNS)
        var node = if (root != indexOf(maxLat, maxLon, 0, 0, 0, ROOT_ROWS, ROOT_COLUMNS)) {
            globalNode ?: Node<C>(GLOBAL_LEVEL, 0, 0).also { globalNode = it }
        } else roots[root]!!
        while (true) {
            val children = node.children ?: break
            val level = node.level + 1
            val index = indexOf(minLat, minLon, level, node.row * 2, node.column * 2, 2, 2)
            if (index != indexOf(maxLat, maxLon, level, node.row * 2, node.column * 2, 2, 2)) break
            node = children[index] ?: Node(level, node.row * 2 + index / 2, node.column * 2 + index % 2, node)
                .also { children[index] = it }
        }
        val leaf = node
        return leaf.cell ?: createCell(leaf).also {
            // The global cell draws first; an inner node's cell shares the key of its south-west child.
            it.orderKey = if (leaf.level == GLOBAL_LEVEL) -1L else orderKeyOf(leaf.level, leaf.row, leaf.column)
            leaf.cell = it
            cells.add(it)
        }
    }

    /**
     * Drops [node], left without a cell, and every ancestor left empty by that, up to a top-level node: nodes are
     * created where members go and cells split, so without this the tree would keep every node members ever passed
     * through. A split node whose children all went empty becomes a leaf again, which members fill and split anew.
     */
    private fun pruneEmpty(node: Node<C>) {
        var current = node
        while (current.cell == null) {
            val children = current.children
            if (children != null) {
                for (child in children) if (child != null) return
                current.children = null
            }
            if (current === globalNode) {
                globalNode = null
                return
            }
            val parent = current.parent ?: return
            val siblings = parent.children ?: return
            for (i in siblings.indices) if (siblings[i] === current) siblings[i] = null
            current = parent
        }
    }

    /** The number of nodes below the top-level ones, and the global node: for tests. */
    internal fun nodeCount(): Int {
        fun count(node: Node<C>?): Int = if (node == null) 0 else 1 + (node.children?.sumOf { count(it) } ?: 0)
        return roots.sumOf { count(it) - 1 } + count(globalNode)
    }

    /** Whether [node]'s cell may split: a leaf of the tree, above the deepest level. */
    private fun canSplit(node: Node<*>) = node.children == null && node.level in 0 until MAX_LEVEL

    /**
     * Turns a leaf into an inner node and moves the members that fit a child, with their cached state, into the child
     * cells; the others stay in the node's cell, which is retired once empty. Children still over [maxCellMembers]
     * split in turn. The new cells have no bounds, so they are visited next frame.
     */
    private fun split(node: Node<C>, cell: C) {
        node.children = arrayOfNulls(4)
        moveMembers(cell)
        if (cell.memberCount == 0) {
            node.cell = null
            cell.node = null
            cells.remove(cell)
            cell.clear()
        }
        val children = node.children ?: return
        for (child in children) {
            val childCell = child?.cell ?: continue
            if (childCell.memberCount > maxCellMembers && canSplit(child)) split(child, childCell)
        }
    }

    companion object {
        /** Deepest level: 90 / 2^12 degrees, about 2.4 km of latitude. */
        const val MAX_LEVEL = 12
        /** Level of the global node, above the top-level cells. */
        private const val GLOBAL_LEVEL = -1
        private const val ROOT_ROWS = 2
        private const val ROOT_COLUMNS = 4

        private fun <C> newRoots() =
            Array<Node<C>?>(ROOT_ROWS * ROOT_COLUMNS) { Node(0, it / ROOT_COLUMNS, it % ROOT_COLUMNS) }

        private val CELL_ORDER = Comparator<BatchCell> { a, b -> a.orderKey.compareTo(b.orderKey) }

        /**
         * The Morton (Z-order) key of a node's south-west corner at [MAX_LEVEL]: leaves never overlap, so their keys
         * differ, and the children of a split node take the keys from their parent's onward, keeping its place among
         * the other cells.
         */
        internal fun orderKeyOf(level: Int, row: Int, column: Int): Long {
            val shift = MAX_LEVEL - level
            val r = row.toLong() shl shift
            val c = column.toLong() shl shift
            var key = 0L
            for (bit in 0 until 15) {
                key = key or (((c shr bit) and 1L) shl (2 * bit)) or (((r shr bit) and 1L) shl (2 * bit + 1))
            }
            return key
        }

        /**
         * The index, within a [rows] by [columns] block starting at ([firstRow], [firstColumn]), of the cell of
         * [level] that holds a location. Rows count from the south, columns from the antimeridian.
         */
        internal fun indexOf(
            latitude: Double, longitude: Double, level: Int, firstRow: Int, firstColumn: Int, rows: Int, columns: Int
        ): Int {
            val delta = 90.0 / (1 shl level)
            val row = (floor((latitude + 90.0) / delta).toInt() - firstRow).coerceIn(0, rows - 1)
            val column = (floor((longitude + 180.0) / delta).toInt() - firstColumn).coerceIn(0, columns - 1)
            return row * columns + column
        }
    }
}
