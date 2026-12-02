package earth.worldwind.render.batch.shape

import earth.worldwind.geom.Angle.Companion.degrees
import earth.worldwind.geom.Vec3
import earth.worldwind.render.RenderContext
import earth.worldwind.render.batch.shape.DrawableSurfaceShapeBatch.Companion.FILL
import earth.worldwind.render.batch.shape.DrawableSurfaceShapeBatch.Companion.LINE
import earth.worldwind.render.program.TriangleShaderProgram
import earth.worldwind.shape.AbstractShape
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
 * serves one index (one window and map copy); picking renders every shape on its own.
 */
internal class SurfaceShapeBatch(cell: ShapeCell) : ShapeBatch(cell) {
    private var drawable: DrawableSurfaceShapeBatch? = null
    private var drawableZOrder = 0.0
    /** [earth.worldwind.render.batch.BatchCells.offerSequence] when the open drawable was offered. */
    private var drawableSequence = 0L
    private val origin = Vec3()
    private var minLatitude = 0.0
    private var maxLatitude = 0.0
    private var minLongitude = 0.0
    private var maxLongitude = 0.0

    override fun beginFrame() {
        super.beginFrame()
        drawable = null
    }

    /**
     * Draws [slot]'s shape, which [AbstractShape.prepareBatched] lets the batch draw, from the buffers: false when they
     * do not hold its current geometry and it must render on its own.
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
        val opacity = rc.currentLayer.opacity
        if (slot.fillCount > 0 && attributes.isDrawInterior) {
            drawable.addRun(
                FILL, slot.fillOffset, slot.fillCount, attributes.interiorColor, opacity, 0f,
                slot.minLatitude, slot.maxLatitude, slot.minLongitude, slot.maxLongitude
            )
        }
        if (slot.lineCount > 0 && attributes.isDrawOutline) {
            drawable.addRun(
                LINE, slot.lineOffset, slot.lineCount, attributes.outlineColor, opacity,
                attributes.outlineWidth + shape.batchOutlineWidthPad,
                slot.minLatitude, slot.maxLatitude, slot.minLongitude, slot.maxLongitude
            )
        }
        return true
    }

    override fun endFrame(rc: RenderContext) {
        super.endFrame(rc)
        drawable = null
    }

    override fun clear() {
        super.clear()
        drawable = null
    }

    /**
     * A drawable of the cell for this frame, offered in the place of the first shape it draws, on the buffers of the
     * current build. It asks for lit terrain compositing when the first shape's own first drawable would have
     * ([isLit]). A cell offers more than one when its shapes interleave in the layer's order with shapes that may
     * overlap them (see [draw]).
     */
    private fun offerDrawable(rc: RenderContext, zOrder: Double, isLit: Boolean): DrawableSurfaceShapeBatch {
        val drawable = DrawableSurfaceShapeBatch.obtain(rc.getDrawablePool(DrawableSurfaceShapeBatch.KEY))
        drawable.offset = rc.globe.offset
        drawable.sector.minLatitude = minLatitude.degrees
        drawable.sector.maxLatitude = maxLatitude.degrees
        drawable.sector.minLongitude = minLongitude.degrees
        drawable.sector.maxLongitude = maxLongitude.degrees
        drawable.isDynamic = false
        drawable.geometryVersion = buildId
        drawable.drawState.program = TriangleShaderProgram.get(rc)
        drawable.drawState.vertexOrigin.copy(origin)
        drawable.drawState.enableLighting = isLit
        fetchFrameBuffers(rc)
        drawable.fillVertexBuffer = frameFillVertices
        drawable.fillElementBuffer = frameFillElements
        drawable.lineVertexBuffer = frameLineVertices
        drawable.lineElementBuffer = frameLineElements
        rc.offerSurfaceDrawable(drawable, zOrder)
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
        }
        geometry.clear()
    }

    private companion object {
        val scratchGeometry = SurfaceBatchGeometry()
    }
}
