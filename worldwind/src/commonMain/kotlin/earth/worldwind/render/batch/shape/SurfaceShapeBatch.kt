package earth.worldwind.render.batch.shape

import earth.worldwind.PickedObject
import earth.worldwind.geom.Angle.Companion.degrees
import earth.worldwind.geom.Sector
import earth.worldwind.geom.Vec3
import earth.worldwind.render.Color
import earth.worldwind.render.RenderContext
import earth.worldwind.render.buffer.BufferObject
import earth.worldwind.render.batch.shape.DrawableSurfaceShapeBatch.Companion.FILL
import earth.worldwind.render.batch.shape.DrawableSurfaceShapeBatch.Companion.LINE
import earth.worldwind.render.program.TriangleShaderProgram
import earth.worldwind.shape.AbstractShape
import earth.worldwind.shape.ShapeAttributes
import earth.worldwind.util.IntList

/**
 * The surface geometry one shape assembled, as [AbstractShape.surfaceBatchGeometry] hands it to a batch: fill vertices
 * in the polygon format with their triangle elements, and line vertices in the surface line format with theirs, both
 * relative to [origin] (longitude, latitude, altitude). References the shape's own arrays, for copying only.
 */
internal class SurfaceBatchGeometry {
    var origin: Vec3 = Vec3()
        private set
    var fillVertices: FloatArray? = null
        private set
    var fillElements: IntList? = null
        private set
    var lineVertices: FloatArray? = null
        private set
    var lineElements: IntList? = null
        private set

    fun set(
        origin: Vec3, fillVertices: FloatArray?, fillElements: IntList?, lineVertices: FloatArray?, lineElements: IntList?
    ) {
        this.origin = origin
        this.fillVertices = fillVertices
        this.fillElements = fillElements
        this.lineVertices = lineVertices
        this.lineElements = lineElements
    }

    fun clear() = set(origin, null, null, null, null)

    val fillElementCount get() = if (fillVertices != null) fillElements?.size ?: 0 else 0
    val lineElementCount get() = if (lineVertices != null) lineElements?.size ?: 0 else 0
}

/**
 * Draws the surface paths and polygons of one [ShapeCell] from the cell's shared buffers (see [ShapeBatch]), with one
 * drawable ([DrawableSurfaceShapeBatch]) per frame, instead of one or two drawables with their own buffers per shape.
 * Runs of adjacent shapes with the same style merge, so a highlight or attribute change costs no rebuild.
 *
 * Shapes keep the layer's order: a drawable takes the place of the first shape it draws, and a cell opens another one
 * (on the same buffers) whenever a shape that may overlap its shapes, of its own or of an ancestor or descendant cell,
 * offered a drawable in between. Cells of other branches hold shapes in disjoint extents and do not split it. A batch
 * serves one index (one window and map copy). The drawables are offered in their places as the shapes are visited, and
 * get their buffers and runs at the end of the frame, from the buffers as its build left them (see [finishFrame]).
 *
 * A picking frame draws the shapes the last drawn frame drew from the buffers again, each in its own pick color, in a
 * drawable of the same kind, which a picking frame draws straight into the pick framebuffer (see [pick]).
 */
internal class SurfaceShapeBatch(cell: ShapeCell) : ShapeBatch(cell) {
    private var drawable: DrawableSurfaceShapeBatch? = null
    private var drawableZOrder = 0.0
    /** This picking frame's open drawable, its z-order, and [BatchCells.offerSequence] when it opened. */
    private var pickDrawable: DrawableSurfaceShapeBatch? = null
    private var pickZOrder = 0.0
    private var pickSequence = 0L
    private val pickColor = Color()
    /** [earth.worldwind.render.batch.BatchCells.offerSequence] when the open drawable was offered. */
    private var drawableSequence = 0L
    private val origin = Vec3()
    private var minLatitude = 0.0
    private var maxLatitude = 0.0
    private var minLongitude = 0.0
    private var maxLongitude = 0.0
    /** This frame's drawables, in the order offered: they get the buffers at the end of the frame. */
    private val frameDrawables = ArrayList<DrawableSurfaceShapeBatch>()
    /**
     * This frame's draws, resolved at its end (see [finishFrame]): the slot, the drawable it went to, its attributes,
     * and the opacity and outline width it is drawn with.
     */
    private val drawSlots = ArrayList<ShapeCell.Slot>()
    private val drawDrawables = ArrayList<DrawableSurfaceShapeBatch>()
    private val drawAttributes = ArrayList<ShapeAttributes>()
    private var drawStyles = FloatArray(2 * 16)

    override fun beginFrame() {
        super.beginFrame()
        drawable = null
        resetDraws()
    }

    private fun resetDraws() {
        frameDrawables.clear()
        drawSlots.clear()
        drawDrawables.clear()
        drawAttributes.clear()
    }

    /**
     * Draws [slot]'s shape, which [AbstractShape.prepareBatched] lets the batch draw, from the buffers as the end of the
     * frame leaves them (see [ShapeBatch.takeCurrent]): false when it must render on its own.
     */
    fun draw(rc: RenderContext, slot: ShapeCell.Slot): Boolean {
        if (!takeCurrent(rc, slot)) return false
        val shape = slot.shape
        // Continue the open drawable only while that keeps the layer's order. When a shape of a cell that can overlap
        // this one, or of this cell drawn on its own, offered a drawable since it opened, or this shape sorts at
        // another z-order, open a new drawable on the same buffers in this shape's place.
        val open = drawable
        val attributes = shape.batchAttributes
        val drawable = if (open != null && shape.zOrder == drawableZOrder && cell.isOrderKeptSince(drawableSequence)) {
            open
        } else offerDrawable(rc, shape.zOrder, shape.batchLeadsLit(attributes))
        slot.drawnZOrder = shape.zOrder
        val i = drawSlots.size
        if (2 * (i + 1) > drawStyles.size) drawStyles = drawStyles.copyOf(drawStyles.size * 2)
        drawSlots.add(slot)
        drawDrawables.add(drawable)
        drawAttributes.add(attributes)
        drawStyles[2 * i] = rc.currentLayer.opacity
        drawStyles[2 * i + 1] = attributes.outlineWidth + shape.batchOutlineWidthPad
        return true
    }

    /**
     * Gives this frame's drawables the buffers of the build [endFrame] left, and each shape drawn its runs in them,
     * with the style it was visited with. A shape that build left out renders on its own, after the layer's other
     * shapes rather than in its place: only when its geometry was gone by the end of the frame.
     */
    override fun finishFrame(rc: RenderContext) {
        if (drawSlots.isNotEmpty()) {
            fetchFrameBuffers(rc)
            for (i in frameDrawables.indices) {
                setBuffers(frameDrawables[i], frameFillVertices, frameFillElements, frameLineVertices, frameLineElements)
            }
            for (i in drawSlots.indices) {
                val slot = drawSlots[i]
                if (slot.batchBuild != buildId || slot.batchGeometryVersion != slot.shape.geometryVersion) {
                    cell.renderLate(rc, slot)
                    continue
                }
                addRuns(drawDrawables[i], slot, drawAttributes[i], drawStyles[2 * i], drawStyles[2 * i + 1])
            }
        }
        drawable = null
        resetDraws()
    }

    /** Adds [slot]'s fill and outline runs to [drawable], and records what picking draws again. */
    private fun addRuns(
        drawable: DrawableSurfaceShapeBatch, slot: ShapeCell.Slot, attributes: ShapeAttributes, opacity: Float,
        lineWidth: Float
    ) {
        slot.isPickFill = slot.fillCount > 0 && attributes.isDrawInterior && attributes.isPickInterior
        slot.isPickLine = slot.lineCount > 0 && attributes.isDrawOutline && attributes.isPickOutline
        slot.drawnLineCount = slot.lineCount
        slot.drawnLineWidth = lineWidth
        if (slot.fillCount > 0 && attributes.isDrawInterior) {
            drawable.addRun(
                FILL, slot.fillOffset, slot.fillCount, attributes.interiorColor, opacity, 0f,
                slot.minLatitude, slot.maxLatitude, slot.minLongitude, slot.maxLongitude
            )
        }
        if (slot.lineCount > 0 && attributes.isDrawOutline) {
            drawable.addRun(
                LINE, slot.lineOffset, slot.lineCount, attributes.outlineColor, opacity, lineWidth,
                slot.minLatitude, slot.maxLatitude, slot.minLongitude, slot.maxLongitude
            )
        }
    }

    override fun clear() {
        super.clear()
        drawable = null
        pickDrawable = null
        resetDraws()
    }

    override fun beginPick(rc: RenderContext) {
        super.beginPick(rc)
        pickDrawable = null
    }

    override fun endPick() {
        super.endPick()
        pickDrawable = null
    }

    /**
     * Picks [slot]'s shape, which the last drawn frame drew from the buffers: its fill and outline as that frame drew
     * them, in the shape's pick color and opaque, as [AbstractShape] draws them when picking; only the parts its
     * attributes let be picked. The shape keeps its place in the layer's order, so of overlapping shapes the later one
     * wins: it continues this frame's open pick drawable only when nothing else was offered since the drawable took its
     * last shape. A shape whose sector misses the terrain in the pick frustum is not offered, as its own render offers
     * nothing then. False when the buffers on the GPU do not hold what that frame drew (see [ShapeBatch.beginPick]),
     * and the shape must be picked on its own.
     */
    fun pick(rc: RenderContext, slot: ShapeCell.Slot): Boolean {
        if (!canPick(slot)) return false
        if (!intersects(slot, rc.terrain.sector) || !slot.isPickFill && !slot.isPickLine) return true
        val id = rc.nextPickedObjectId()
        PickedObject.identifierToUniqueColor(id, pickColor)
        val open = pickDrawable
        val isOrderKept = open != null && cell.isOrderKeptSince(pickSequence)
        // As drawing does: continue the open pick drawable while that keeps the layer's order, that is while no shape
        // of a cell that can overlap this one, nor of this cell picked on its own, offered a drawable since it opened.
        val drawable = if (open != null && pickZOrder == slot.drawnZOrder && isOrderKept) {
            open
        } else offerPickDrawable(rc, slot.drawnZOrder)
        if (slot.isPickFill) {
            drawable.addRun(
                FILL, slot.fillOffset, slot.fillCount, pickColor, 1f, 0f,
                slot.minLatitude, slot.maxLatitude, slot.minLongitude, slot.maxLongitude
            )
        }
        if (slot.isPickLine) {
            drawable.addRun(
                LINE, slot.lineOffset, slot.drawnLineCount, pickColor, 1f, slot.drawnLineWidth,
                slot.minLatitude, slot.maxLatitude, slot.minLongitude, slot.maxLongitude
            )
        }
        rc.offerPickedObject(PickedObject.fromRenderable(id, slot.shape, rc.currentLayer, useTerrainPosition = true))
        return true
    }

    /** Whether [slot]'s sector meets [sector], as [Sector.intersects] tests it for a shape of its own. */
    private fun intersects(slot: ShapeCell.Slot, sector: Sector) =
        slot.minLatitude < sector.maxLatitude.inDegrees && slot.maxLatitude > sector.minLatitude.inDegrees &&
                slot.minLongitude < sector.maxLongitude.inDegrees && slot.maxLongitude > sector.minLongitude.inDegrees

    /** A pick drawable of the cell, offered in the place of the shape it picks first, on the buffers on the GPU. */
    private fun offerPickDrawable(rc: RenderContext, zOrder: Double): DrawableSurfaceShapeBatch {
        val drawable = newDrawable(rc)
        setBuffers(drawable, pickFillVertices, pickFillElements, pickLineVertices, pickLineElements)
        rc.offerSurfaceDrawable(drawable, zOrder)
        pickDrawable = drawable
        pickZOrder = zOrder
        pickSequence = cell.cells.offerSequence
        return drawable
    }

    /** A drawable of the batch, without buffers or runs, lit or not as the caller sets it. */
    private fun newDrawable(rc: RenderContext): DrawableSurfaceShapeBatch {
        val drawable = DrawableSurfaceShapeBatch.obtain(rc.getDrawablePool(DrawableSurfaceShapeBatch.KEY))
        drawable.offset = rc.globe.offset
        drawable.isDynamic = false
        drawable.drawState.program = TriangleShaderProgram.get(rc)
        return drawable
    }

    /** Gives [drawable] the buffers of the current build, with its origin, sector and version. */
    private fun setBuffers(
        drawable: DrawableSurfaceShapeBatch, fillVertices: BufferObject?, fillElements: BufferObject?,
        lineVertices: BufferObject?, lineElements: BufferObject?
    ) {
        drawable.sector.minLatitude = minLatitude.degrees
        drawable.sector.maxLatitude = maxLatitude.degrees
        drawable.sector.minLongitude = minLongitude.degrees
        drawable.sector.maxLongitude = maxLongitude.degrees
        drawable.geometryVersion = buildId
        drawable.drawState.vertexOrigin.copy(origin)
        drawable.fillVertexBuffer = fillVertices
        drawable.fillElementBuffer = fillElements
        drawable.lineVertexBuffer = lineVertices
        drawable.lineElementBuffer = lineElements
    }

    /**
     * A drawable of the cell for this frame, offered in the place of the first shape it draws; it gets the buffers of
     * the build at the end of the frame ([finishFrame]). It asks for lit terrain compositing when the first shape's own
     * first drawable would have ([isLit]). A cell offers more than one when its shapes interleave in the layer's order
     * with shapes that may overlap them (see [draw]).
     */
    private fun offerDrawable(rc: RenderContext, zOrder: Double, isLit: Boolean): DrawableSurfaceShapeBatch {
        val drawable = newDrawable(rc)
        drawable.drawState.enableLighting = isLit
        rc.offerSurfaceDrawable(drawable, zOrder)
        frameDrawables.add(drawable)
        this.drawable = drawable
        drawableZOrder = zOrder
        drawableSequence = cell.cells.offerSequence
        return drawable
    }

    /**
     * Copies the geometry of this frame's candidates into the chunks, in place (an upload in flight has its own copy),
     * rebased to the center of their sector. Element indices shift by the vertices before them.
     */
    override fun rebuild(rc: RenderContext) {
        val globeState = rc.globeState
        val geometry = scratchGeometry
        var fillFloats = 0
        var fillCount = 0
        var lineFloats = 0
        var lineCount = 0
        var members = 0
        for (i in candidates.indices) {
            val slot = candidates[i]
            val shape = slot.shape
            val bounds = shape.boundsFor(globeState)
            geometry.clear()
            if (bounds == null || bounds.boundingSector.isEmpty || !shape.surfaceBatchGeometry(globeState, geometry)) {
                slot.batchBuild = -1
                continue
            }
            val sector = bounds.boundingSector
            slot.minLatitude = sector.minLatitude.inDegrees
            slot.maxLatitude = sector.maxLatitude.inDegrees
            slot.minLongitude = sector.minLongitude.inDegrees
            slot.maxLongitude = sector.maxLongitude.inDegrees
            if (members++ == 0) {
                minLatitude = slot.minLatitude; maxLatitude = slot.maxLatitude
                minLongitude = slot.minLongitude; maxLongitude = slot.maxLongitude
            } else {
                if (slot.minLatitude < minLatitude) minLatitude = slot.minLatitude
                if (slot.maxLatitude > maxLatitude) maxLatitude = slot.maxLatitude
                if (slot.minLongitude < minLongitude) minLongitude = slot.minLongitude
                if (slot.maxLongitude > maxLongitude) maxLongitude = slot.maxLongitude
            }
            if (geometry.fillElementCount > 0) {
                fillFloats += geometry.fillVertices!!.size
                fillCount += geometry.fillElementCount
            }
            if (geometry.lineElementCount > 0) {
                lineFloats += geometry.lineVertices!!.size
                lineCount += geometry.lineElementCount
            }
            slot.batchBuild = PENDING_BUILD
        }
        fillVertices.layout(fillFloats)
        fillElements.layout(fillCount)
        lineVertices.layout(lineFloats)
        lineElements.layout(lineCount)
        if (members == 0) return
        // Surface vertices are degrees relative to the origin: the sector's center keeps the offsets small.
        origin.set((minLongitude + maxLongitude) * 0.5, (minLatitude + maxLatitude) * 0.5, 0.0)
        val newFillVertices = if (fillFloats > 0) fillVertices.dataFor(0) else EMPTY_INTS
        val newFillElements = if (fillCount > 0) fillElements.dataFor(0) else EMPTY_INTS
        val newLineVertices = if (lineFloats > 0) lineVertices.dataFor(0) else EMPTY_INTS
        val newLineElements = if (lineCount > 0) lineElements.dataFor(0) else EMPTY_INTS
        var fillFloat = 0
        var fillElement = 0
        var lineFloat = 0
        var lineElement = 0
        for (i in candidates.indices) {
            val slot = candidates[i]
            if (slot.batchBuild != PENDING_BUILD) continue
            val shape = slot.shape
            geometry.clear()
            shape.surfaceBatchGeometry(globeState, geometry)
            val memberOrigin = geometry.origin
            val dx = memberOrigin.x - origin.x
            val dy = memberOrigin.y - origin.y
            val dz = memberOrigin.z - origin.z
            slot.fillOffset = fillElement * Int.SIZE_BYTES
            slot.fillCount = geometry.fillElementCount
            if (slot.fillCount > 0) {
                val firstVertex = fillFloat / VERTEX_FLOATS
                fillFloat = copyRebased(geometry.fillVertices!!, newFillVertices, fillFloat, dx, dy, dz)
                fillElement = copyShifted(geometry.fillElements!!, newFillElements, fillElement, firstVertex)
            }
            slot.lineOffset = lineElement * Int.SIZE_BYTES
            slot.lineCount = geometry.lineElementCount
            if (slot.lineCount > 0) {
                val firstVertex = lineFloat / VERTEX_FLOATS
                lineFloat = copyRebased(geometry.lineVertices!!, newLineVertices, lineFloat, dx, dy, dz)
                lineElement = copyShifted(geometry.lineElements!!, newLineElements, lineElement, firstVertex)
            }
            slot.batchBuild = buildId
            slot.batchGeometryVersion = shape.geometryVersion
            shape.releaseOwnBuffers(rc)
        }
        geometry.clear()
    }

    private companion object {
        val scratchGeometry = SurfaceBatchGeometry()
    }
}
