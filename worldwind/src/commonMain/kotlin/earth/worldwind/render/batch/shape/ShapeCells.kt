package earth.worldwind.render.batch.shape

import earth.worldwind.geom.Line
import earth.worldwind.geom.Matrix4
import earth.worldwind.geom.Position
import earth.worldwind.geom.Sector
import earth.worldwind.geom.Vec3
import earth.worldwind.globe.Globe
import earth.worldwind.render.RenderContext
import earth.worldwind.render.batch.BatchCells
import earth.worldwind.render.batch.BatchSlot
import earth.worldwind.render.batch.BatchSlotStore
import earth.worldwind.render.batch.CellExtent
import earth.worldwind.render.batch.SlotCell
import earth.worldwind.shape.AbstractShape
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min

/**
 * The [BatchCells] index of one layer's paths and polygons, for one window and globe offset: it skips every shape of
 * a cell out of view without touching it, where each shape would otherwise run its content check, bounds lookup and
 * frustum test every frame. Shapes in view keep the layer's order: each cell draws its static surface shapes
 * ([SurfaceShapeBatch]) and its static 3D shapes ([ShapeBatch3D]) from shared buffers, and the others render as they
 * would without the index. A picking frame picks the shapes a cell's batches drew in the last drawn frame from those
 * batches, in pick colors ([ShapeCell.pick]), and renders the others on their own.
 *
 * A shape is placed by the extent of the bounds its last render left (see [extentOf]): the bounding sector of a
 * surface shape, or the geographic extent of a 3D shape's bounding sphere. Before its first assembly it has none and
 * renders without a cell. A shape that is assembled again (its positions, altitude or the terrain under it changed) is
 * placed again when its new extent differs.
 *
 * A cell out of view still renders each of its shapes every [CULLED_CHECK_PERIOD]th frame, staggered: a shape changed
 * in place is only seen by its own render, so a shape moved into view from a culled cell shows within that period,
 * and its cell is visited again from then on.
 */
internal class ShapeCells(offset: Globe.Offset = Globe.Offset.Center) :
    BatchCells<AbstractShape, ShapeCell>(offset, MAX_CELL_SHAPES) {
    private val scratchExtent = CellExtent()
    private val scratchPlacement = CellExtent()
    private val scratchPosition = Position()
    /**
     * This picking frame's footprint (see [onBeginPick]): a sector holding every terrain point the pick region shows,
     * and degrees of latitude per pixel there. Valid while [hasPickFootprint].
     */
    private var hasPickFootprint = false
    private var footMinLatitude = 0.0
    private var footMaxLatitude = 0.0
    private var footMinLongitude = 0.0
    private var footMaxLongitude = 0.0
    private var footDegreesPerPixel = 0.0
    private var footLongitudeScale = 1.0
    private val scratchInverse = Matrix4()
    private val scratchRay = Line()
    private val scratchHit = Vec3()

    /**
     * Finds the terrain the pick region shows: the first terrain hits of a grid of rays through the region, their
     * sector widened on every side by its own size, against terrain between the rays the grid misses. A surface shape
     * draws on the terrain, so only one whose sector, widened by its outline, meets this sector can show in the region
     * (see [isInPickFootprint]). No footprint, and the terrain test alone, when a ray misses the terrain (above the
     * horizon, or beyond the terrain), or near a pole or the antimeridian, where a sector does not bound the hits.
     */
    override fun onBeginPick(rc: RenderContext) {
        hasPickFootprint = false
        val region = rc.pickViewport ?: return
        try {
            scratchInverse.invertMatrix(rc.modelviewProjection)
        } catch (_: IllegalArgumentException) {
            return
        }
        var minLat = Double.MAX_VALUE
        var maxLat = -Double.MAX_VALUE
        var minLon = Double.MAX_VALUE
        var maxLon = -Double.MAX_VALUE
        var distance = 0.0
        for (i in 0 until FOOTPRINT_GRID * FOOTPRINT_GRID) {
            val x = region.x + region.width * (i % FOOTPRINT_GRID) / (FOOTPRINT_GRID - 1.0)
            val y = region.y + region.height * (i / FOOTPRINT_GRID) / (FOOTPRINT_GRID - 1.0)
            val ray = scratchRay
            if (!scratchInverse.unProject(x, y, rc.viewport, ray.origin, ray.direction)) return
            ray.direction.subtract(ray.origin).normalize()
            if (!rc.terrain.intersect(ray, scratchHit)) return
            distance = max(distance, rc.cameraPoint.distanceTo(scratchHit))
            rc.globe.cartesianToGeographic(scratchHit.x, scratchHit.y, scratchHit.z, scratchPosition)
            val lat = scratchPosition.latitude.inDegrees
            val lon = scratchPosition.longitude.inDegrees
            if (abs(lat) > FOOTPRINT_MAX_LATITUDE) return
            minLat = min(minLat, lat)
            maxLat = max(maxLat, lat)
            minLon = min(minLon, lon)
            maxLon = max(maxLon, lon)
        }
        if (maxLon - minLon > 90.0) return // across the antimeridian
        val latPad = maxLat - minLat
        val lonPad = maxLon - minLon
        footMinLatitude = minLat - latPad
        footMaxLatitude = maxLat + latPad
        footMinLongitude = minLon - lonPad
        footMaxLongitude = maxLon + lonPad
        // Degrees of latitude per pixel at the farthest hit, from the globe's equatorial radius: no fewer than on any
        // projection, for the outline widths of isInPickFootprint.
        footDegreesPerPixel = rc.pixelSizeAtDistance(distance) / (rc.globe.equatorialRadius * PI / 180.0)
        footLongitudeScale = 1.0 / max(cos(max(abs(minLat), abs(maxLat)) * PI / 180.0), MIN_COS_LATITUDE)
        hasPickFootprint = true
    }

    /**
     * Whether a surface shape drawn within [slot]'s sector, with [slot]'s outline width in pixels, can show in this
     * picking frame's region: true without a footprint (see [onBeginPick]).
     */
    fun isInPickFootprint(slot: ShapeCell.Slot): Boolean {
        if (!hasPickFootprint) return true
        val latPad = (slot.drawnLineWidth * 0.5 + FOOTPRINT_MARGIN_PIXELS) * footDegreesPerPixel
        val lonPad = latPad * footLongitudeScale
        return slot.minLatitude <= footMaxLatitude + latPad && slot.maxLatitude >= footMinLatitude - latPad &&
                slot.minLongitude <= footMaxLongitude + lonPad && slot.maxLongitude >= footMinLongitude - lonPad
    }

    /** [member]'s slot in this index. */
    fun slotOf(member: AbstractShape) = BatchSlotStore.get(member.batchSlots, this) as ShapeCell.Slot?

    fun setSlotOf(member: AbstractShape, slot: ShapeCell.Slot?) {
        member.batchSlots = BatchSlotStore.set(member.batchSlots, this, slot)
    }

    override fun createCell(node: Node<ShapeCell>) = ShapeCell(this, node)

    override fun cachedCellOf(member: AbstractShape) = slotOf(member)?.cell

    override fun isAtCachedLocation(member: AbstractShape) = slotOf(member)?.isPlaced == true

    /**
     * The extent of [member]'s bounds for this frame's globe state: a surface shape's bounding sector, both halves of
     * one that crosses the antimeridian (which places it in the global cell), or the latitudes and longitudes a 3D
     * shape's bounding sphere spans. False before the shape's first assembly.
     */
    override fun extentOf(rc: RenderContext, member: AbstractShape, result: CellExtent): Boolean {
        val bounds = member.boundsFor(rc.globeState) ?: return false
        val box = bounds.boundingBox
        if (box.isUnitBox) {
            val sector = bounds.boundingSector
            if (sector.isEmpty) return false
            result.set(
                sector.minLatitude.inDegrees, sector.maxLatitude.inDegrees,
                sector.minLongitude.inDegrees, sector.maxLongitude.inDegrees
            )
            if (bounds.crossesAntimeridian) result.set(result.minLatitude, result.maxLatitude, -180.0, 180.0)
            return true
        }
        val center = box.center
        val position = rc.globe.cartesianToGeographic(center.x, center.y, center.z, scratchPosition)
        val latitude = position.latitude.inDegrees
        val longitude = position.longitude.inDegrees
        val radiusDegrees = box.radius / rc.globe.equatorialRadius * 180.0 / PI
        val longitudeDegrees = radiusDegrees / max(cos(latitude * PI / 180.0), MIN_COS_LATITUDE)
        val minLongitude = longitude - longitudeDegrees
        val maxLongitude = longitude + longitudeDegrees
        // A sphere reaching over the antimeridian spans every longitude.
        val isWrapped = minLongitude < -180.0 || maxLongitude > 180.0
        result.set(
            (latitude - radiusDegrees).coerceAtLeast(-90.0), (latitude + radiusDegrees).coerceAtMost(90.0),
            if (isWrapped) -180.0 else minLongitude, if (isWrapped) 180.0 else maxLongitude
        )
        return true
    }

    override fun renderInCell(rc: RenderContext, member: AbstractShape, cell: ShapeCell) =
        cell.render(rc, member, placedExtent)

    override fun renderForPick(rc: RenderContext, member: AbstractShape) {
        // A shape picked on its own offers drawables in its cell's place: its cell's pick drawable must not take later
        // shapes over it (see ShapeCell.isOrderKeptSince), as when drawing.
        val owner = slotOf(member)?.cell
        val drawableCount = rc.drawableCount
        member.render(rc)
        if (owner != null && rc.drawableCount != drawableCount) owner.noteIndividualOffer()
    }

    override fun pickInCell(rc: RenderContext, member: AbstractShape, cell: ShapeCell) = cell.pick(rc, member)

    /** Whether [renderUnplaced] is placing a shape it just assembled, so a second miss renders it on its own. */
    private var isPlacingAssembled = false

    /**
     * Renders a shape the index could not place: one without bounds yet, as a shape is before its first assembly, has
     * its geometry assembled here (without uploading anything, see [AbstractShape.assembleForBatch]) and is placed and
     * rendered through its cell, so a batch draws it from its first frame on. A shape that still cannot be placed, or
     * that lands in a cell out of view, renders on its own.
     */
    override fun renderUnplaced(rc: RenderContext, member: AbstractShape) {
        if (!isPlacingAssembled && member.assembleForBatch(rc) && extentOf(rc, member, scratchPlacement)) {
            isPlacingAssembled = true
            try {
                render(rc, member)
            } finally {
                isPlacingAssembled = false
            }
        } else member.render(rc)
    }

    /**
     * Renders a shape of a culled cell every [CULLED_CHECK_PERIOD]th frame: when it offers drawables it reaches into
     * view, so its cell is visited from the next frame on.
     */
    override fun onCulled(rc: RenderContext, member: AbstractShape, cell: ShapeCell) {
        val slot = slotOf(member) ?: return
        if ((frameNumber + slot.phase) % CULLED_CHECK_PERIOD != 0L) return
        val drawableCount = rc.drawableCount
        member.render(rc)
        if (rc.drawableCount != drawableCount) {
            cell.invalidateBounds()
            cell.noteIndividualOffer()
        }
        checkPlacement(rc, slot)
    }

    /**
     * Places [slot]'s shape again next frame when it was assembled again since it was placed and its extent changed.
     */
    fun checkPlacement(rc: RenderContext, slot: ShapeCell.Slot) {
        val version = slot.shape.geometryVersion
        if (version == slot.geometryVersion) return
        slot.geometryVersion = version
        if (!extentOf(rc, slot.shape, scratchExtent) || !scratchExtent.equalsExtent(slot.extent)) slot.isPlaced = false
    }

    /**
     * In view when the 3D shapes' bounding sphere meets the frustum, an active sightline or a shadow cascade (an
     * off-screen shape there still occludes or casts), or when the surface shapes' sector meets the terrain in view,
     * the tests [AbstractShape] makes per shape.
     */
    override fun intersectsView(rc: RenderContext, cell: ShapeCell): Boolean {
        if (cell.hasSphere) {
            if (intersectsFrustum(rc, cell) || intersectsSightline(rc, cell)) return true
            if (rc.intersectsShadowCasterRegion(cell.center, cell.radius)) return true
        }
        return cell.hasSector && cell.intersectsSector(rc.terrain.sector)
    }

    private fun intersectsSightline(rc: RenderContext, cell: ShapeCell): Boolean {
        val bounds = rc.sightlineBounds
        for (i in bounds.indices) {
            val sphere = bounds[i]
            val dx = sphere.center.x - cell.center.x
            val dy = sphere.center.y - cell.center.y
            val dz = sphere.center.z - cell.center.z
            val reach = sphere.radius + cell.radius
            if (dx * dx + dy * dy + dz * dz <= reach * reach) return true
        }
        return false
    }

    /** Moves the shapes that fit a child of [from]'s node into the child cells; the ones straddling them stay. */
    override fun moveMembers(from: ShapeCell) = from.moveMembers { extent -> cellFor(extent) }

    companion object {
        /** Shapes above which a cell splits into four. */
        const val MAX_CELL_SHAPES = 256
        /** Frames between the renders of a shape in a culled cell, staggered across shapes. */
        const val CULLED_CHECK_PERIOD = 8
        /** Frames a disabled shape keeps its slot and geometry while its cell is in view. */
        const val SKIPPED_RELEASE_FRAMES = 300L
        /** Frames out of view after which a cell trims its buffers' spare capacity. */
        const val CULLED_TRIM_FRAMES = 300
        /** Keeps the longitude span of a sphere near a pole finite. */
        private const val MIN_COS_LATITUDE = 1.0e-3
        /** Rays per side of the grid through the pick region that finds its footprint. */
        private const val FOOTPRINT_GRID = 3
        /** Latitude beyond which a pick has no footprint: near a pole a sector does not bound what it shows. */
        private const val FOOTPRINT_MAX_LATITUDE = 80.0
        /** Pixels added to a shape's half outline width when testing it against the footprint: rounding, smoothing. */
        private const val FOOTPRINT_MARGIN_PIXELS = 4.0
    }
}

/**
 * One cell of a [ShapeCells] index: its shapes, and the bounds their last visit left, a sphere around the 3D shapes'
 * bounding spheres and a sector around the surface shapes' sectors. A shape without bounds leaves the cell without
 * any, so the cell is visited every frame until it has them.
 */
internal class ShapeCell(val cells: ShapeCells, node: BatchCells.Node<*>?) :
    SlotCell<AbstractShape, ShapeCell.Slot>(node) {
    /**
     * A shape's place in the cell: the extent it was placed by, and the geometry version that extent was taken from.
     */
    internal class Slot(val cell: ShapeCell, val shape: AbstractShape, val phase: Int) : BatchSlot(cell) {
        /** False once the shape's extent changed: it is placed again on its next render. */
        var isPlaced = true
        var geometryVersion = 0
        val extent = CellExtent()
        // The shape's place in its cell's batch: the build and geometry version its ranges are from, its fill and
        // outline element ranges (offsets in bytes), and its sector.
        var batchBuild = -1
        var batchGeometryVersion = 0
        var fillOffset = 0
        var fillCount = 0
        var lineOffset = 0
        var lineCount = 0
        var minLatitude = 0.0
        var maxLatitude = 0.0
        var minLongitude = 0.0
        var maxLongitude = 0.0
        // In a [ShapeBatch3D]: vertical line elements after the outline's, the fill's primitive mode, whether the fill
        // culls back faces, and whether the shape lies too far from the batch origin to be drawn from its buffers.
        var verticalCount = 0
        var fillMode = 0
        var isFillCulled = false
        var isOutOfReach = false
        /** The geometry version last seen, and the index frame it changed in, for the batch's join delay. */
        var seenGeometryVersion = NEVER_SEEN
        var seenChangeFrame = 0L
        /** The cell frame in which the shape was last rendered (not skipped as disabled). */
        var renderedFrame = -1L
        // What a batch drew of the shape in the cell frame [drawnFrame], for a picking frame to draw the same in pick
        // colors (see ShapeCell.pick): which batch, whether its outline and fill were drawn and are pickable, the line
        // elements drawn (the outline's, plus the verticals' when drawn), the line width, and for a 3D shape its depth
        // offset, or for a surface shape its z-order.
        var drawnFrame = -1L
        var drawnBatch = DRAWN_NONE
        var isPickLine = false
        var isPickFill = false
        var drawnLineCount = 0
        var drawnLineWidth = 0f
        var drawnDepthOffset = 0.0
        var drawnZOrder = 0.0

        companion object {
            const val NEVER_SEEN = Int.MIN_VALUE
            const val DRAWN_NONE = 0
            const val DRAWN_SURFACE = 1
            const val DRAWN_3D = 2
        }
    }

    private var slotCounter = 0
    /** Draws the static surface shapes. */
    private val batch = SurfaceShapeBatch(this)
    /** Draws the static 3D paths and polygons. */
    private val batch3D = ShapeBatch3D(this)
    /** This cell's surface shape batch: for tests. */
    internal val surfaceBatch: ShapeBatch get() = batch
    /** Consecutive frames of the index in which this cell was out of view. */
    private var culledFrames = 0
    /** Whether the members visited this frame include one without bounds. */
    private var isUnbounded = false
    private var sectorCount = 0
    private var frameMinLatitude = 0.0
    private var frameMaxLatitude = 0.0
    private var frameMinLongitude = 0.0
    private var frameMaxLongitude = 0.0
    private var minLatitude = 0.0
    private var maxLatitude = 0.0
    private var minLongitude = 0.0
    private var maxLongitude = 0.0
    /** Whether the bounds include a sphere around 3D shapes, and a sector around surface shapes. */
    var hasSphere = false
        private set
    var hasSector = false
        private set
    /** Builds of this cell's batches so far. */
    val buildCount get() = batch.buildCount + batch3D.buildCount

    override val owner get() = cells

    override fun slotOf(member: AbstractShape) = cells.slotOf(member)

    override fun setSlotOf(member: AbstractShape, slot: Slot?) = cells.setSlotOf(member, slot)

    override fun memberOf(slot: Slot) = slot.shape

    override fun beginFrame(rc: RenderContext) {
        super.beginFrame(rc)
        batch.beginFrame()
        batch3D.beginFrame()
        resetBounds()
        isUnbounded = false
        sectorCount = 0
        culledFrames = 0
    }

    /**
     * Keeps [member], disabled this frame, with its geometry in the batches while it is in view (see
     * [earth.worldwind.render.batch.BatchCell.keepSkipped]), so enabling it again costs no rebuild; once disabled for
     * [ShapeCells.SKIPPED_RELEASE_FRAMES] frames it is not kept, and its slot leaves the cell.
     */
    override fun keepSkipped(rc: RenderContext, member: Any) {
        member as AbstractShape
        val slot = slotOf(member)?.takeIf { it.owner === this } ?: return
        if (frame - slot.renderedFrame > ShapeCells.SKIPPED_RELEASE_FRAMES) return
        slot.seenFrame = frame
        batch.keep(rc, slot)
        batch3D.keep(rc, slot)
        includeBounds(rc, member)
    }

    /** Out of view for [ShapeCells.CULLED_TRIM_FRAMES] frames, the cell lets go of its buffers' spare capacity. */
    override fun onCulledFrame() {
        if (++culledFrames != ShapeCells.CULLED_TRIM_FRAMES) return
        batch.trim()
        batch3D.trim()
    }

    /**
     * Renders [shape] from the batch, or on its own as it renders without the index, and takes its bounds into the
     * cell's. A shape new to the cell joins it with [extent], the one it was placed by.
     */
    fun render(rc: RenderContext, shape: AbstractShape, extent: CellExtent) {
        val slot = slotFor(shape, extent)
        slot.renderedFrame = frame
        when (shape.prepareBatched(rc)) {
            AbstractShape.BatchMode.HIDDEN -> {
                batch.keep(rc, slot)
                batch3D.keep(rc, slot)
            }
            AbstractShape.BatchMode.INDIVIDUAL -> renderIndividually(rc, shape)
            AbstractShape.BatchMode.BATCHED -> if (batch.draw(rc, slot)) {
                noteOffer()
                markDrawn(slot, Slot.DRAWN_SURFACE)
            } else renderIndividually(rc, shape)
            // 3D batches draw in the shape group, apart from the surface drawables whose order the cell keeps.
            AbstractShape.BatchMode.BATCHED_3D -> if (batch3D.draw(rc, slot)) markDrawn(slot, Slot.DRAWN_3D)
            else renderIndividually(rc, shape)
        }
        includeBounds(rc, shape)
        cells.checkPlacement(rc, slot)
    }

    private fun markDrawn(slot: Slot, batch: Int) {
        slot.drawnFrame = frame
        slot.drawnBatch = batch
    }

    override fun beginPick(rc: RenderContext) {
        batch.beginPick(rc)
        batch3D.beginPick(rc)
    }

    override fun endPick(rc: RenderContext) {
        batch.endPick()
        batch3D.endPick()
    }

    /**
     * Picks [shape] from the batch that drew it in this cell's last drawn frame, in its pick color, and returns true; or
     * returns false when no batch drew it there (drawn on its own, hidden or disabled), it changed since (its geometry
     * was assembled again, or its positions were changed in place), or the batch's buffers on the GPU no longer hold
     * what that frame drew, and it must be picked on its own.
     */
    fun pick(rc: RenderContext, shape: AbstractShape): Boolean {
        val slot = slotOf(shape)?.takeIf { it.owner === this } ?: return false
        if (slot.drawnFrame != frame || slot.batchGeometryVersion != shape.geometryVersion) return false
        // Drawn on the terrain away from the pick region: nothing to pick, before the content check walks its
        // positions. A shape changed in place since the drawn frame is picked as it is now only from where it was.
        if (slot.drawnBatch == Slot.DRAWN_SURFACE && !cells.isInPickFootprint(slot)) return true
        if (shape.isChangedSinceRender()) return false
        return when (slot.drawnBatch) {
            // Records the cell's place in the order, as drawing does, so the pick drawables of cells that cannot
            // overlap it go on taking shapes.
            Slot.DRAWN_SURFACE -> batch.pick(rc, slot).also { if (it) noteOffer() }
            Slot.DRAWN_3D -> batch3D.pick(rc, slot)
            else -> false
        }
    }

    /**
     * [BatchCells.offerSequence] of the last drawable a shape of this cell offered on its own: the batch's open drawable
     * must not draw later shapes of the cell under it.
     */
    private var lastIndividualOffer = 0L

    /** Renders [shape] on its own, and records its drawables' place in the draw order. */
    private fun renderIndividually(rc: RenderContext, shape: AbstractShape) {
        val drawableCount = rc.drawableCount
        shape.render(rc)
        if (rc.drawableCount != drawableCount) noteIndividualOffer()
    }

    /**
     * Renders [slot]'s shape on its own at the end of the frame: a batch took it to draw, but its build left it out
     * after all (see [ShapeBatch.finishFrame]). A surface shape then draws after the layer's other shapes, not in its
     * place in the layer's order.
     */
    fun renderLate(rc: RenderContext, slot: Slot) {
        slot.drawnFrame = -1L
        slot.drawnBatch = Slot.DRAWN_NONE
        renderIndividually(rc, slot.shape)
    }

    /** Records that a shape of this cell offered drawables of its own. */
    fun noteIndividualOffer() {
        noteOffer()
        lastIndividualOffer = cells.offerSequence
    }

    /** Records that this cell offered a drawable, or added a shape to its batch's open drawable. */
    private fun noteOffer() {
        node?.let { cells.noteOffer(it) }
    }

    /**
     * Whether a drawable this cell opened at [sequence] still draws in the layer's order when it takes another shape:
     * neither another shape of this cell nor a shape of a cell that can overlap it offered a drawable since.
     */
    fun isOrderKeptSince(sequence: Long): Boolean {
        val node = node ?: return false
        return lastIndividualOffer <= sequence && cells.isOrderKeptSince(node, sequence)
    }

    override fun endFrame(rc: RenderContext) {
        // A shape that left takes its geometry out of the buffers.
        if (evictUnseen()) {
            batch.needsRebuild = true
            batch3D.needsRebuild = true
        }
        batch.endFrame(rc)
        batch3D.endFrame(rc)
        commitBounds(0.0)
        hasSphere = hasBounds
        hasSector = sectorCount > 0
        if (hasSector) {
            minLatitude = frameMinLatitude
            maxLatitude = frameMaxLatitude
            minLongitude = frameMinLongitude
            maxLongitude = frameMaxLongitude
        }
        if (isUnbounded || !hasSphere && !hasSector) invalidateBounds() else markBounded()
    }

    /** Whether the surface shapes' sector meets [sector], as [Sector.intersects] tests. */
    fun intersectsSector(sector: Sector) =
        minLatitude < sector.maxLatitude.inDegrees && maxLatitude > sector.minLatitude.inDegrees &&
                minLongitude < sector.maxLongitude.inDegrees && maxLongitude > sector.minLongitude.inDegrees

    /**
     * Moves each member whose extent [cellFor] places in another cell there, with its placement, and removes it here.
     */
    fun moveMembers(cellFor: (CellExtent) -> ShapeCell) {
        var moved = false
        for (i in slots.indices) {
            val slot = slots[i]
            val target = cellFor(slot.extent)
            if (target !== this) {
                target.adopt(slot)
                moved = true
            }
        }
        if (moved) slots.removeAll { cells.slotOf(it.shape)?.cell !== this }
    }

    private fun adopt(from: Slot) {
        val slot = Slot(this, from.shape, slotCounter++ % ShapeCells.CULLED_CHECK_PERIOD)
        slot.seenFrame = frame
        slot.renderedFrame = frame
        slot.isPlaced = from.isPlaced
        slot.geometryVersion = from.geometryVersion
        slot.extent.copy(from.extent)
        // Keep the join delay: the shape joins this cell's batch as soon as it would have joined the old one's.
        slot.seenGeometryVersion = from.seenGeometryVersion
        slot.seenChangeFrame = from.seenChangeFrame
        attach(from.shape, slot)
    }

    override fun clear() {
        clearSlots()
        batch.clear()
        batch3D.clear()
        invalidateBounds()
    }

    private fun slotFor(shape: AbstractShape, extent: CellExtent): Slot {
        val slot = touch(shape) {
            Slot(this, shape, slotCounter++ % ShapeCells.CULLED_CHECK_PERIOD).also {
                it.extent.copy(extent)
                it.geometryVersion = shape.geometryVersion
            }
        }
        if (!slot.isPlaced) {
            // Placed again in the same cell: keep the slot with its new extent.
            slot.extent.copy(extent)
            slot.geometryVersion = shape.geometryVersion
            slot.isPlaced = true
        }
        return slot
    }

    private fun includeBounds(rc: RenderContext, shape: AbstractShape) {
        val bounds = shape.boundsFor(rc.globeState)
        if (bounds == null) {
            isUnbounded = true
            return
        }
        val box = bounds.boundingBox
        if (!box.isUnitBox) {
            includeInBounds(box.center, box.radius)
            return
        }
        val sector = bounds.boundingSector
        if (sector.isEmpty) {
            isUnbounded = true
            return
        }
        includeSector(sector)
        if (bounds.crossesAntimeridian && !bounds.additionalSector.isEmpty) includeSector(bounds.additionalSector)
    }

    private fun includeSector(sector: Sector) {
        val minLat = sector.minLatitude.inDegrees
        val maxLat = sector.maxLatitude.inDegrees
        val minLon = sector.minLongitude.inDegrees
        val maxLon = sector.maxLongitude.inDegrees
        if (sectorCount++ == 0) {
            frameMinLatitude = minLat; frameMaxLatitude = maxLat
            frameMinLongitude = minLon; frameMaxLongitude = maxLon
        } else {
            if (minLat < frameMinLatitude) frameMinLatitude = minLat
            if (maxLat > frameMaxLatitude) frameMaxLatitude = maxLat
            if (minLon < frameMinLongitude) frameMinLongitude = minLon
            if (maxLon > frameMaxLongitude) frameMaxLongitude = maxLon
        }
    }
}
