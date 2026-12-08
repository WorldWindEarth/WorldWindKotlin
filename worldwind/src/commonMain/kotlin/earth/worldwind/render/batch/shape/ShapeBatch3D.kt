package earth.worldwind.render.batch.shape

import earth.worldwind.PickedObject
import earth.worldwind.draw.DrawableShape
import earth.worldwind.geom.Vec3
import earth.worldwind.render.Color
import earth.worldwind.render.RenderContext
import earth.worldwind.render.buffer.BufferObject
import earth.worldwind.render.program.TriangleShaderProgram
import earth.worldwind.shape.AbstractShape
import earth.worldwind.shape.ShapeAttributes
import earth.worldwind.util.IntList
import earth.worldwind.util.kgl.GL_TRIANGLES
import earth.worldwind.util.kgl.GL_UNSIGNED_INT

/**
 * The 3D geometry one shape assembled, as [AbstractShape.batch3DGeometry] hands it to a [ShapeBatch3D]: line vertices
 * in the screen-expanded line format with the outline's and the verticals' triangle elements, and fill vertices
 * (x, y, z, s, t) with up to three element parts drawn as [fillMode], all relative to the Cartesian [origin].
 * References the shape's own arrays, for copying only.
 */
internal class Batch3DGeometry {
    val origin = Vec3()
    var lineVertices: FloatArray? = null
    var outlineElements: IntList? = null
    var verticalElements: IntList? = null
    var fillVertices: FloatArray? = null
    val fillParts = arrayOfNulls<IntList>(3)
    /** Whether a fill part's elements are copied in reverse order (a polygon's base faces down). */
    val fillReversed = BooleanArray(3)
    var fillMode = GL_TRIANGLES
    var isFillCulled = false

    fun clear() {
        lineVertices = null
        outlineElements = null
        verticalElements = null
        fillVertices = null
        fillParts.fill(null)
        fillReversed.fill(false)
        fillMode = GL_TRIANGLES
        isFillCulled = false
    }

    val outlineCount get() = if (lineVertices != null) outlineElements?.size ?: 0 else 0
    val verticalCount get() = if (lineVertices != null) verticalElements?.size ?: 0 else 0
    val fillCount: Int get() {
        if (fillVertices == null) return 0
        var count = 0
        for (part in fillParts) count += part?.size ?: 0
        return count
    }
}

/**
 * Draws the static 3D paths and polygons of one [ShapeCell] from the cell's shared buffers (see [ShapeBatch]), with a
 * few [DrawableShape]s per frame (one per draw state: lines or fills, translucent or opaque, culled, lit, depth offset)
 * instead of one or two drawables with their own buffers per shape. Each drawable draws one prim per run of shapes
 * with the same style; runs of adjacent shapes with equal style merge into one draw.
 *
 * Opaque drawables write depth, so the depth buffer orders them: they sort before every other shape. Translucent ones
 * go to the order-independent transparency pass, so they need no camera-distance order; without that pass a shape
 * with a translucent part renders on its own ([AbstractShape.prepareBatched]). A shape farther than [MAX_REACH] from
 * the build's origin renders on its own too, so float vertex offsets stay at millimeter precision.
 *
 * The shapes visited are drawn at the end of the frame, from the buffers as its build left them (see [finishFrame]):
 * the drawables' order does not matter, as the depth buffer or that pass orders what they draw.
 *
 * A picking frame draws the shapes the last drawn frame drew from the buffers again, each in its own pick color, opaque
 * and with depth writes as an individual shape picks (see [pick]).
 */
internal class ShapeBatch3D(cell: ShapeCell) : ShapeBatch(cell) {
    /** This frame's drawables, by draw state ([drawable]). */
    private val drawables = arrayOfNulls<DrawableShape>(KEY_COUNT)
    /** This picking frame's drawables, by draw state ([pickDrawable]). */
    private val pickDrawables = arrayOfNulls<DrawableShape>(PICK_KEY_COUNT)
    private val origin = Vec3()
    private val pickColor = Color()
    /** This frame's draws, resolved at its end (see [finishFrame]): the slot, its attributes, opacity and depth offset. */
    private val drawSlots = ArrayList<ShapeCell.Slot>()
    private val drawAttributes = ArrayList<ShapeAttributes>()
    private var drawOpacities = FloatArray(16)
    private var drawDepthOffsets = DoubleArray(16)

    override fun beginFrame() {
        super.beginFrame()
        drawables.fill(null)
        resetDraws()
    }

    private fun resetDraws() {
        drawSlots.clear()
        drawAttributes.clear()
    }

    /**
     * Draws [slot]'s shape, which [AbstractShape.prepareBatched] lets the batch draw, from the buffers as the end of the
     * frame leaves them (see [ShapeBatch.takeCurrent]): false when it must render on its own, as when the current
     * build left it out of reach of the origin.
     */
    fun draw(rc: RenderContext, slot: ShapeCell.Slot): Boolean {
        if (!takeCurrent(rc, slot)) return false
        if (slot.batchBuild == buildId && slot.isOutOfReach) return false
        val shape = slot.shape
        val i = drawSlots.size
        if (i == drawOpacities.size) {
            drawOpacities = drawOpacities.copyOf(i * 2)
            drawDepthOffsets = drawDepthOffsets.copyOf(i * 2)
        }
        drawSlots.add(slot)
        drawAttributes.add(shape.batchAttributes)
        drawOpacities[i] = rc.currentLayer.opacity
        drawDepthOffsets[i] = shape.batchDepthOffset
        return true
    }

    /**
     * Draws this frame's shapes from the build [endFrame] left, with the style each was visited with. A shape that build
     * left out (its geometry gone by the end of the frame), or left out of reach of its origin, renders on its own.
     */
    override fun finishFrame(rc: RenderContext) {
        for (i in drawSlots.indices) {
            val slot = drawSlots[i]
            if (slot.batchBuild != buildId || slot.batchGeometryVersion != slot.shape.geometryVersion ||
                slot.isOutOfReach) {
                cell.renderLate(rc, slot)
                continue
            }
            drawSlot(rc, slot, drawAttributes[i], drawOpacities[i], drawDepthOffsets[i])
        }
        drawables.fill(null)
        resetDraws()
    }

    private fun drawSlot(
        rc: RenderContext, slot: ShapeCell.Slot, attributes: ShapeAttributes, opacity: Float, depthOffset: Double
    ) {
        val isLit = attributes.isLightingEnabled
        val isLineDrawn = attributes.isDrawOutline && slot.lineCount > 0
        val count = slot.lineCount + if (attributes.isDrawVerticals) slot.verticalCount else 0
        slot.isPickLine = isLineDrawn && attributes.isPickOutline
        slot.isPickFill = attributes.isDrawInterior && slot.fillCount > 0 && attributes.isPickInterior
        slot.drawnLineCount = count
        slot.drawnLineWidth = attributes.outlineWidth
        slot.drawnDepthOffset = depthOffset
        if (isLineDrawn) {
            val isTranslucent = attributes.outlineColor.alpha * opacity < 1f
            val state = drawable(rc, true, isTranslucent, false, isLit, depthOffset).drawState
            state.color.copy(attributes.outlineColor)
            state.opacity = opacity
            state.lineWidth = attributes.outlineWidth
            state.drawElementsMerged(GL_TRIANGLES, count, slot.lineOffset)
        }
        if (attributes.isDrawInterior && slot.fillCount > 0) {
            val isTranslucent = attributes.interiorColor.alpha * opacity < 1f
            val state = drawable(rc, false, isTranslucent, slot.isFillCulled, isLit, depthOffset).drawState
            state.color.copy(attributes.interiorColor)
            state.opacity = opacity
            state.lineWidth = 1f
            state.drawElementsMerged(slot.fillMode, slot.fillCount, slot.fillOffset)
        }
    }

    override fun clear() {
        super.clear()
        drawables.fill(null)
        pickDrawables.fill(null)
        resetDraws()
    }

    override fun beginPick(rc: RenderContext) {
        super.beginPick(rc)
        pickDrawables.fill(null)
    }

    override fun endPick() {
        super.endPick()
        pickDrawables.fill(null)
    }

    /**
     * Picks [slot]'s shape, which the last drawn frame drew from the buffers: its outline and fill as that frame drew
     * them, in the shape's pick color, opaque and with depth writes, as [AbstractShape] draws them when picking; only
     * the parts its attributes let be picked. A shape whose bounds miss the pick frustum is not offered, as its own
     * render offers nothing then. False when the buffers on the GPU do not hold what that frame drew (see
     * [ShapeBatch.beginPick]), and the shape must be picked on its own.
     */
    fun pick(rc: RenderContext, slot: ShapeCell.Slot): Boolean {
        if (!canPick(slot) || slot.isOutOfReach) return false
        val bounds = slot.shape.boundsFor(rc.globeState) ?: return false
        if (!bounds.boundingBox.intersectsFrustum(rc.frustum) || !slot.isPickLine && !slot.isPickFill) return true
        val id = rc.nextPickedObjectId()
        PickedObject.identifierToUniqueColor(id, pickColor)
        if (slot.isPickLine) {
            val state = pickDrawable(rc, true, false, slot.drawnDepthOffset).drawState
            state.color.copy(pickColor)
            state.opacity = 1f
            state.lineWidth = slot.drawnLineWidth
            state.drawElements(GL_TRIANGLES, slot.drawnLineCount, GL_UNSIGNED_INT, slot.lineOffset)
        }
        if (slot.isPickFill) {
            val state = pickDrawable(rc, false, slot.isFillCulled, slot.drawnDepthOffset).drawState
            state.color.copy(pickColor)
            state.opacity = 1f
            state.lineWidth = 1f
            state.drawElements(slot.fillMode, slot.fillCount, GL_UNSIGNED_INT, slot.fillOffset)
        }
        rc.offerPickedObject(PickedObject.fromRenderable(id, slot.shape, rc.currentLayer))
        return true
    }

    /**
     * This picking frame's drawable for a draw state, offered when first asked for, on the buffers as the last drawn
     * frame left them. Every one writes depth, as picking draws translucent parts opaque, so the depth buffer orders
     * them: they sort before every other shape, as the opaque drawables of a drawn frame do.
     */
    private fun pickDrawable(rc: RenderContext, isLine: Boolean, isCulled: Boolean, depthOffset: Double): DrawableShape {
        val key = (if (isLine) 1 else 0) or (if (isCulled) 2 else 0) or (if (depthOffset != 0.0) 4 else 0)
        pickDrawables[key]?.let { return it }
        val drawable = newDrawable(
            rc, isLine, isCulled, depthOffset, pickLineVertices, pickLineElements, pickFillVertices, pickFillElements
        )
        drawable.drawState.enableDepthWrite = true
        pickDrawables[key] = drawable
        rc.offerShapeDrawable(drawable, OPAQUE_ORDER_DISTANCE_SQ)
        return drawable
    }

    /** A drawable of the batch's buffers for a draw state, without colors, offered by the caller. */
    private fun newDrawable(
        rc: RenderContext, isLine: Boolean, isCulled: Boolean, depthOffset: Double,
        lineVertices: BufferObject?, lineElements: BufferObject?, fillVertices: BufferObject?, fillElements: BufferObject?
    ): DrawableShape {
        val drawable = DrawableShape.obtain(rc.getDrawablePool(DrawableShape.KEY))
        val state = drawable.drawState
        state.program = TriangleShaderProgram.get(rc)
        state.vertexOrigin.copy(origin)
        state.isLine = isLine
        if (isLine) {
            state.vertexBuffer = lineVertices
            state.elementBuffer = lineElements
        } else {
            state.vertexBuffer = fillVertices
            state.elementBuffer = fillElements
            state.vertexStride = VERTEX_FLOATS * Float.SIZE_BYTES
            state.texCoordAttrib.size = 2
            state.texCoordAttrib.offset = 12
        }
        state.texture = null
        state.enableCullFace = isCulled
        state.enableDepthTest = true
        state.depthOffset = depthOffset
        return drawable
    }

    /**
     * This frame's drawable for a draw state, offered when first asked for: opaque ones before every other shape (the
     * depth buffer orders them), translucent ones to the order-independent transparency pass.
     */
    private fun drawable(
        rc: RenderContext, isLine: Boolean, isTranslucent: Boolean, isCulled: Boolean, isLit: Boolean, depthOffset: Double
    ): DrawableShape {
        val key = (if (isLine) 1 else 0) or (if (isTranslucent) 2 else 0) or (if (isCulled) 4 else 0) or
                (if (isLit) 8 else 0) or (if (depthOffset != 0.0) 16 else 0)
        drawables[key]?.let { return it }
        fetchFrameBuffers(rc)
        val drawable = newDrawable(
            rc, isLine, isCulled, depthOffset, frameLineVertices, frameLineElements, frameFillVertices, frameFillElements
        )
        val state = drawable.drawState
        state.enableDepthWrite = !isTranslucent
        state.enableLighting = isLit
        drawables[key] = drawable
        // Batching frames always have an OIT pass (see RenderableLayer.isShapeBatching).
        if (isTranslucent) rc.offerTranslucentDrawable(drawable, OPAQUE_ORDER_DISTANCE_SQ)
        else rc.offerShapeDrawable(drawable, OPAQUE_ORDER_DISTANCE_SQ)
        return drawable
    }

    /**
     * Copies the geometry of this frame's candidates into the chunks, rebased to the mean of their origins; members
     * farther than [MAX_REACH] from it are marked out of reach and render on their own until their geometry changes.
     */
    override fun rebuild(rc: RenderContext) {
        val globeState = rc.globeState
        val geometry = scratchGeometry
        var members = 0
        var sumX = 0.0
        var sumY = 0.0
        var sumZ = 0.0
        for (i in candidates.indices) {
            val slot = candidates[i]
            geometry.clear()
            if (!slot.shape.batch3DGeometry(globeState, geometry) ||
                geometry.outlineCount + geometry.verticalCount + geometry.fillCount == 0) {
                slot.batchBuild = -1
                continue
            }
            sumX += geometry.origin.x; sumY += geometry.origin.y; sumZ += geometry.origin.z
            members++
            slot.batchBuild = PENDING_BUILD
        }
        if (members > 0) origin.set(sumX / members, sumY / members, sumZ / members)
        var lineFloats = 0
        var lineCount = 0
        var fillFloats = 0
        var fillCount = 0
        for (i in candidates.indices) {
            val slot = candidates[i]
            if (slot.batchBuild != PENDING_BUILD) continue
            geometry.clear()
            slot.shape.batch3DGeometry(globeState, geometry)
            slot.isOutOfReach = geometry.origin.distanceTo(origin) > MAX_REACH
            if (slot.isOutOfReach) continue
            if (geometry.outlineCount + geometry.verticalCount > 0) {
                lineFloats += geometry.lineVertices!!.size
                lineCount += geometry.outlineCount + geometry.verticalCount
            }
            if (geometry.fillCount > 0) {
                fillFloats += geometry.fillVertices!!.size
                fillCount += geometry.fillCount
            }
        }
        lineVertices.layout(lineFloats)
        lineElements.layout(lineCount)
        fillVertices.layout(fillFloats)
        fillElements.layout(fillCount)
        val newLineVertices = if (lineFloats > 0) lineVertices.dataFor(0) else EMPTY_INTS
        val newLineElements = if (lineCount > 0) lineElements.dataFor(0) else EMPTY_INTS
        val newFillVertices = if (fillFloats > 0) fillVertices.dataFor(0) else EMPTY_INTS
        val newFillElements = if (fillCount > 0) fillElements.dataFor(0) else EMPTY_INTS
        var lineFloat = 0
        var lineElement = 0
        var fillFloat = 0
        var fillElement = 0
        for (i in candidates.indices) {
            val slot = candidates[i]
            if (slot.batchBuild != PENDING_BUILD) continue
            slot.batchBuild = buildId
            slot.batchGeometryVersion = slot.shape.geometryVersion
            slot.lineCount = 0
            slot.verticalCount = 0
            slot.fillCount = 0
            if (slot.isOutOfReach) continue
            slot.shape.releaseOwnBuffers(rc)
            geometry.clear()
            slot.shape.batch3DGeometry(globeState, geometry)
            val dx = geometry.origin.x - origin.x
            val dy = geometry.origin.y - origin.y
            val dz = geometry.origin.z - origin.z
            slot.lineOffset = lineElement * Int.SIZE_BYTES
            slot.lineCount = geometry.outlineCount
            slot.verticalCount = geometry.verticalCount
            if (slot.lineCount + slot.verticalCount > 0) {
                val firstVertex = lineFloat / VERTEX_FLOATS
                lineFloat = copyRebased(geometry.lineVertices!!, newLineVertices, lineFloat, dx, dy, dz)
                geometry.outlineElements?.let { lineElement = copyShifted(it, newLineElements, lineElement, firstVertex) }
                geometry.verticalElements?.let { lineElement = copyShifted(it, newLineElements, lineElement, firstVertex) }
            }
            slot.fillOffset = fillElement * Int.SIZE_BYTES
            slot.fillCount = geometry.fillCount
            slot.fillMode = geometry.fillMode
            slot.isFillCulled = geometry.isFillCulled
            if (slot.fillCount > 0) {
                val firstVertex = fillFloat / VERTEX_FLOATS
                fillFloat = copyRebased(geometry.fillVertices!!, newFillVertices, fillFloat, dx, dy, dz)
                for (p in geometry.fillParts.indices) {
                    val part = geometry.fillParts[p] ?: continue
                    fillElement = if (geometry.fillReversed[p]) {
                        copyShiftedReversed(part, newFillElements, fillElement, firstVertex)
                    } else copyShifted(part, newFillElements, fillElement, firstVertex)
                }
            }
        }
        geometry.clear()
    }

    companion object {
        /** Opaque batches sort before every shape with a distance: the depth buffer orders them. */
        private const val OPAQUE_ORDER_DISTANCE_SQ = Double.MAX_VALUE
        /** Meters from the build's origin within which a shape's float vertex offsets stay at millimeter precision. */
        const val MAX_REACH = 100_000.0
        private const val KEY_COUNT = 32
        private const val PICK_KEY_COUNT = 8
        private val scratchGeometry = Batch3DGeometry()
    }
}
