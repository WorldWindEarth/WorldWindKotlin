package earth.worldwind.shape

import earth.worldwind.PickedObject
import earth.worldwind.draw.DrawableScreenTexture
import earth.worldwind.geom.*
import earth.worldwind.geom.Angle.Companion.ZERO
import earth.worldwind.globe.Globe
import earth.worldwind.render.AbstractRenderable
import earth.worldwind.render.Color
import earth.worldwind.render.LabelAtlas
import earth.worldwind.render.RenderContext
import earth.worldwind.render.batch.quad.QuadBatch
import earth.worldwind.render.program.BasicShaderProgram
import kotlin.jvm.JvmOverloads
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * Represents a label at a geographic position. Labels display one or more lines of text, separated by '\n',
 * according to specified [TextAttributes]. Lines are aligned inside the text block by the horizontal fraction of
 * [TextAttributes.textOffset] anchor: 0 = left, 0.5 = center, 1 = right.
 */
open class Label @JvmOverloads constructor(
    /**
     * The label's geographic position.
     */
    position: Position,
    /**
     * Indicates the text displayed by this label. The returned string may be null, indicating that this label displays
     * nothing.
     */
    var text: String? = null,
    /**
     * Indicates this label's "normal" attributes, that is the attributes used when the label's highlighted flag is
     * false. If null and this label is not highlighted, this label displays nothing.
     */
    var attributes: TextAttributes = TextAttributes()
) : AbstractRenderable(text), Highlightable, Movable {
    /**
     * The label's geographic position.
     */
    var position = Position(position)
        set(value) { field.copy(value) }
    /**
     * The label's altitude mode. See [AltitudeMode]
     */
    override var altitudeMode = AltitudeMode.ABSOLUTE
    /**
     * Indicates the rotation applied to this label. The rotation represents clockwise clockwise degrees relative to
     * this label's labelRotationMode.
     */
    var rotation = ZERO
    /**
     * Indicates the orientation mode used to interpret this label's rotation. Label rotation may be either relative to
     * the screen or relative to the globe, as indicated by the following allowable values:
     * `OrientationMode.RELATIVE_TO_SCREEN` - The label's orientation is fixed relative to the screen. Rotation indicates
     * clockwise degrees relative to the screen's vertical axis. This is the default mode.
     * `OrientationMode.RELATIVE_TO_GLOBE` - The label's orientation is fixed relative to the globe. Rotation indicates
     * clockwise degrees relative to North.
     */
    var rotationMode = OrientationMode.RELATIVE_TO_SCREEN
    /**
     * Determines whether the normal or highlighted attributes should be used.
     */
    override var isHighlighted = false
    /**
     * The attributes used when this label's highlighted flag is true. If null and the highlighted flag is true,
     * this label's normal attributes are used. If they, too, are null, this label displays nothing.
     */
    var highlightAttributes: TextAttributes? = null
    /**
     * The attributes identified for use during the current render pass.
     */
    protected lateinit var activeAttributes: TextAttributes
    /**
     * A position associated with the object that indicates its aggregate geographic position. For a Label, this is
     * simply it's position property.
     */
    override val referencePosition get() = position
    override val isPointShape get() = true
    /**
     * Indicates whether this placemark has visual priority over other shapes in the scene.
     */
    var isAlwaysOnTop = false
    /**
     * Sets the eye altitude, in meters, above which this label is not displayed.
     */
    var visibilityThreshold = 0.0
    /**
     * Optional lambda to control current label visibility based on its attributes, frame render context and camera distance
     */
    var isVisible: ((Label, RenderContext, Double) -> Boolean)? = null
    /** Dp beyond the viewport within which this label is still prepared; [Double.POSITIVE_INFINITY] never culls. */
    var offScreenCullMargin = DEFAULT_OFF_SCREEN_CULL_MARGIN
    /**
     * The amount of screen depth offset applied to this label's text during rendering. Values less than zero bias depth
     * values toward the viewer, causing the text to appear above nearby terrain rather than being clipped by it. The
     * offset is applied only while the label is within the horizon distance. Defaults to [DEFAULT_DEPTH_OFFSET].
     */
    var depthOffset = DEFAULT_DEPTH_OFFSET
    /**
     * Reuses window-independent conversion terms of [position] across frames.
     */
    protected val pointMemo = PointMemo()
    /** The text image a [QuadBatch] last drew, which sizes the label for picking; null if never batched. */
    internal var batchedImage: LabelAtlas.Entry? = null
    /**
     * This label's place in the draw order of the [QuadBatch] quads, fixed the first time it is batched, so that
     * overlapping quads keep their stacking from frame to frame, in every cell and in every window. -1 until then.
     */
    internal var batchOrder = -1L

    companion object {
        /**
         * The default amount of screen depth offset applied to the label's text during rendering. Values less than zero
         * bias depth values toward the viewer.
         */
        const val DEFAULT_DEPTH_OFFSET = -0.03

        /** Default [offScreenCullMargin], in dp. */
        const val DEFAULT_OFF_SCREEN_CULL_MARGIN = 512.0

        /**
         * Whether text drawn individually with [attributes] in a layer of [opacity] goes to the order-independent
         * transparency pass: only when the text itself is translucent. Opaque text with a translucent outline stays in
         * the sorted queue, where its core writes depth and hides what is behind it; in the pass, the core would be
         * averaged with the translucent shapes behind it. Its soft outline then shows no tint of those shapes.
         */
        internal fun isOitText(attributes: TextAttributes, opacity: Float) = attributes.textColor.alpha * opacity < 1f

        /**
         * The [QuadBatch] run mode a label drawn with [attributes] takes this frame, by the rule of icons: opaque text
         * drawn with the depth test always ([QuadBatch.MODE_OPAQUE]); translucent text ([isOitText]) or text drawn
         * without the depth test only on frames with an order-independent transparency pass, where it blends in any
         * order. Null when the label must be drawn individually, sorted.
         */
        internal fun batchMode(rc: RenderContext, attributes: TextAttributes) = when {
            !attributes.isDepthTest -> if (rc.isOitActive) QuadBatch.MODE_NO_DEPTH_TEST else null
            isOitText(attributes, rc.currentLayer.opacity) -> if (rc.isOitActive) QuadBatch.MODE_TRANSLUCENT else null
            else -> QuadBatch.MODE_OPAQUE
        }

        /**
         * The label's properties associated with the current render pass.
         */
        private val renderData = RenderData()
    }

    /**
     * Moves the shape over the globe's surface. For a Label, this simply change its position.
     *
     * @param globe    not used.
     * @param position the new position of the shape's reference position.
     */
    override fun moveTo(globe: Globe, position: Position) { this.position.copy(position) }

    override fun doRender(rc: RenderContext) {
        if (!prepareFrame(rc)) return

        // Skip labels far off screen
        if (!projectPlacePoint(rc) || !rc.isPickMode && rc.isOutsideViewport(renderData.screenPlacePoint, offScreenCullMargin)) return

        // Select the currently active attributes. Don't render anything if the attributes are unspecified.
        determineActiveAttributes(rc)
        drawIndividually(rc)
    }

    /**
     * Renders this label through [batch] when it can be drawn batched this frame (see [canDrawBatched]), or
     * individually otherwise. Shares the point and visibility steps with [doRender]; the batch keeps the point and the
     * label's quad across frames.
     */
    internal fun renderBatched(rc: RenderContext, batch: QuadBatch) {
        if (text?.isEmpty() != false || rc.globe.projectionLimits?.contains(position) == false) return batch.hide(this)
        batch.resolvePlacePoint(rc, this, renderData.placePoint)
        if (!isVisibleThisFrame(rc)) return batch.hide(this)
        determineActiveAttributes(rc)
        if (canDrawBatched(rc) && drawBatched(rc, batch)) return
        batch.hide(this)
        batch.markDrawnIndividually(offScreenCullMargin * rc.densityFactor)
        // Batched labels are culled per cell and clipped on the GPU; only this path culls each one off screen.
        if (projectPlacePoint(rc) && !rc.isOutsideViewport(renderData.screenPlacePoint, offScreenCullMargin)) {
            drawIndividually(rc)
        }
    }

    /**
     * Whether this label can be drawn by a [QuadBatch], from the window's label atlas: one not drawn on top of
     * everything and with the default [depthOffset]. Anything else takes the individual path. Subclasses that change
     * how the label is drawn should return false.
     */
    protected open fun canDrawBatched(rc: RenderContext) = !isAlwaysOnTop && depthOffset == DEFAULT_DEPTH_OFFSET

    /**
     * Shows this frame's text in [batch]: false when the batch cannot draw it, and the label must be drawn
     * individually: translucent or without the depth test on a frame without an order-independent transparency pass
     * ([batchMode]), or its text image finds no room in the window's label atlas. A text not rendered yet, which
     * happens once its point is in the frustum, is hidden meanwhile.
     */
    private fun drawBatched(rc: RenderContext, batch: QuadBatch): Boolean {
        val attributes = activeAttributes
        val mode = batchMode(rc, attributes) ?: return false
        val text = text ?: return false
        val image = rc.labelAtlas.image(rc, text, attributes, rc.frustum.containsPoint(renderData.placePoint))
            ?: return false
        if (image === LabelAtlas.PENDING) {
            batch.hide(this)
            return true
        }
        batch.updateLabel(rc, this, attributes, image, mode)
        return true
    }

    /**
     * Computes the label's Cartesian model point; on a 2D globe it lies on the ground whatever the [altitudeMode].
     */
    internal fun computePlacePoint(rc: RenderContext, result: Vec3) {
        val effectiveAltitudeMode = if (rc.globe.is2D) AltitudeMode.CLAMP_TO_GROUND else altitudeMode
        pointMemo.geographicToCartesian(rc, position, effectiveAltitudeMode, result)
    }

    /**
     * Computes the place point and camera distance and checks whether the label shows this frame: false without text,
     * outside the projection limits, beyond the [visibilityThreshold] or refused by [isVisible].
     */
    private fun prepareFrame(rc: RenderContext): Boolean {
        if (text?.isEmpty() != false) return false  // no text to render

        // Filter out renderable outside projection limits.
        if (rc.globe.projectionLimits?.contains(position) == false) return false

        // Compute the label's Cartesian model point.
        computePlacePoint(rc, renderData.placePoint)
        return isVisibleThisFrame(rc)
    }

    /** Computes the camera distance and checks the [visibilityThreshold] and [isVisible]. */
    private fun isVisibleThisFrame(rc: RenderContext): Boolean {
        // Compute the square camera distance to the place point, the value which is used for ordering
        // the label drawable and determining the amount of depth offset to apply
        renderData.cameraDistanceSq = if (isAlwaysOnTop) 0.0
        else if (rc.globe.is2D) rc.viewingDistance * rc.viewingDistance
        else rc.cameraPoint.distanceToSquared(renderData.placePoint)

        // Do not draw labels after the specified threshold
        if (visibilityThreshold > 0.0 && renderData.cameraDistanceSq > visibilityThreshold * visibilityThreshold) return false

        // Do not draw label if it does not pass external visibility check
        return isVisible?.invoke(this, rc, sqrt(renderData.cameraDistanceSq)) != false
    }

    /**
     * Projects the place point to screen coordinates with a screen depth offset appropriate for the current viewing
     * parameters: false when the near or the far plane clips it.
     */
    private fun projectPlacePoint(rc: RenderContext): Boolean {
        // The configurable per-label depthOffset is applied only while the label is within the horizon distance;
        // beyond it no offset is used.
        val absTilt = abs(rc.camera.tilt.inDegrees)
        val screenDepthOffset = if (renderData.cameraDistanceSq < rc.horizonDistance * rc.horizonDistance && absTilt <= 90)
            (1 - absTilt / 90) * depthOffset else 0.0

        // Project the label's model point to screen coordinates, using the screen depth offset to push the screen
        // point's z component closer to the eye point.
        return rc.projectWithDepth(renderData.placePoint, screenDepthOffset, renderData.screenPlacePoint)
    }

    /** Offers this label's drawable, picked under its own picked object ID when picking. */
    private fun drawIndividually(rc: RenderContext) {
        // Keep track of the drawable count to determine whether this label has enqueued drawables.
        val drawableCount = rc.drawableCount
        if (rc.isPickMode) {
            renderData.pickedObjectId = rc.nextPickedObjectId()
            PickedObject.identifierToUniqueColor(renderData.pickedObjectId, renderData.pickColor)
        }

        // Enqueue drawables for processing on the OpenGL thread.
        makeDrawable(rc)

        // Enqueue a picked object that associates the label's drawables with its picked object ID.
        if (rc.isPickMode && rc.drawableCount != drawableCount) {
            rc.offerPickedObject(PickedObject.fromRenderable(renderData.pickedObjectId, this, rc.currentLayer))
        }
    }

    protected open fun determineActiveAttributes(rc: RenderContext) {
        val highlightAttributes = highlightAttributes
        activeAttributes = if (isHighlighted && highlightAttributes != null) highlightAttributes else attributes
    }

    protected open fun makeDrawable(rc: RenderContext) {
        // Render the label's texture when the label's position is in the frustum. If the label's position is outside
        // the frustum we don't do anything. This ensures that label textures are rendered only as necessary. A label
        // drawn batched has no texture until picked: render it when its layout reaches into the pick frustum.
        val render = rc.frustum.containsPoint(renderData.placePoint) || rc.isPickMode &&
                batchedImage?.let { isTextInView(rc, it.width.toDouble(), it.height.toDouble()) } == true
        val texture = rc.getText(text, activeAttributes, render) ?: return
        if (!isTextInView(rc, texture.width.toDouble(), texture.height.toDouble())) return  // outside the viewport

        // Obtain a pooled drawable and configure it to draw the label's text.
        val pool = rc.getDrawablePool(DrawableScreenTexture.KEY)
        val drawable = DrawableScreenTexture.obtain(pool)

        // Use the basic GLSL program to draw the text.
        drawable.program = rc.getShaderProgram { BasicShaderProgram() }

        // Use the text's unit square transform matrix.
        drawable.unitSquareTransform.copy(renderData.unitSquareTransform)

        // Configure the drawable according to the active attributes. Use a color appropriate for the pick mode. When
        // picking use a unique color associated with the picked object ID. Use the texture associated with the active
        // attributes' text image and its associated tex coord transform. The text texture includes the appropriate
        // color for drawing, specifying white for normal drawing ensures the color multiplication in the shader results
        // in the texture's color.
        if (rc.isPickMode) drawable.color.copy(renderData.pickColor)
        else drawable.color.set(1f, 1f, 1f, 1f)
        drawable.opacity = if (rc.isPickMode) 1f else rc.currentLayer.opacity
        drawable.texture = texture
        drawable.enableDepthTest = activeAttributes.isDepthTest
        drawable.enableDepthWrite = true

        // Enqueue a drawable for processing on the OpenGL thread. Opaque text writes depth in the sorted queue, so
        // translucent shapes behind it are hidden and ones in front tint it. Translucent text goes to the
        // order-independent transparency pass when it is active: drawn in the queue, it would be blended before the
        // pass and its depth would cut the translucent shapes behind it out of its glyphs. The texture holds the fill
        // and outline already blended, so the pass sees one fragment per pixel. Opaque text with a translucent outline
        // stays in the queue (see isOitText). Text drawn on top of everything keeps its place after the pass.
        if (isAlwaysOnTop || !isOitText(activeAttributes, rc.currentLayer.opacity) ||
            !rc.offerTranslucentDrawable(drawable, renderData.cameraDistanceSq)) {
            rc.offerShapeDrawable(drawable, renderData.cameraDistanceSq)
        }
    }

    /**
     * Places a text image of [w] by [h] pixels in [RenderData.unitSquareTransform], as the label draws it: whether it
     * shows in the viewport.
     */
    private fun isTextInView(rc: RenderContext, w: Double, h: Double): Boolean {
        // Initialize the unit square transform to the identity matrix.
        renderData.unitSquareTransform.setToIdentity()

        // Apply the label's translation according to its text size and text offset. The text offset is defined with its
        // origin at the text's bottom-left corner and axes that extend up and to the right from the origin point.
        val s = activeAttributes.scale
        activeAttributes.textOffset.offsetForSize(w, h, renderData.offset)
        renderData.unitSquareTransform.setTranslation(
            renderData.screenPlacePoint.x - renderData.offset.x * s,
            renderData.screenPlacePoint.y - renderData.offset.y * s,
            renderData.screenPlacePoint.z
        )

        // Apply the label's rotation according to its rotation value and orientation mode. The rotation is applied
        // such that the text rotates around the text offset point.
        val actualRotation = if (rotationMode == OrientationMode.RELATIVE_TO_GLOBE)
            rc.camera.heading - rotation else -rotation
        if (actualRotation != ZERO) {
            renderData.unitSquareTransform.multiplyByTranslation(
                renderData.offset.x, renderData.offset.y, 0.0
            )
            renderData.unitSquareTransform.multiplyByRotation(0.0, 0.0, 1.0, actualRotation)
            renderData.unitSquareTransform.multiplyByTranslation(
                -renderData.offset.x, -renderData.offset.y, 0.0
            )
        }

        // Apply the label's translation and scale according to its text size.
        renderData.unitSquareTransform.multiplyByScale(w * s, h * s, 1.0)
        renderData.unitSquareTransform.boundingRectForUnitSquare(renderData.screenBounds)
        return rc.frustum.intersectsViewport(renderData.screenBounds)
    }

    /**
     * Properties associated with the label during a render pass.
     */
    protected open class RenderData {
        /**
         * The model coordinate point corresponding to the label's position.
         */
        val placePoint = Vec3()
        /**
         * The screen coordinate point corresponding to the label's position.
         */
        val screenPlacePoint = Vec3()
        /**
         * The screen coordinate offset corresponding to the active attributes.
         */
        val offset = Vec2()
        /**
         * The screen coordinate transform to apply to the drawable unit square.
         */
        val unitSquareTransform = Matrix4()
        /**
         * The screen viewport indicating the label's screen bounds.
         */
        val screenBounds = Viewport()
        /**
         * Unique identifier associated with the label during picking.
         */
        var pickedObjectId = 0
        /**
         * Unique color used to display the label during picking.
         */
        val pickColor = Color()
        /**
         * The squared distance from the camera position to the label position, used for drawable ordering.
         */
        var cameraDistanceSq = 0.0
    }
}