package earth.worldwind.shape.milstd2525

import earth.worldwind.geom.*
import earth.worldwind.render.AbstractSurfaceRenderable
import earth.worldwind.render.Color
import earth.worldwind.render.RenderContext
import earth.worldwind.render.Renderable
import earth.worldwind.render.image.ImageSource
import earth.worldwind.shape.*
import earth.worldwind.shape.Placemark.Companion.DEFAULT_EYE_DISTANCE_SCALING_THRESHOLD
import kotlin.jvm.JvmStatic
import kotlin.math.PI
import kotlin.math.log2
import kotlin.math.roundToInt

abstract class AbstractMilStd2525TacticalGraphic(
    symbolID: String, boundingSector: Sector, modifiers: Map<String, String>?, attributes: Map<String, String>?
) : AbstractSurfaceRenderable(boundingSector), Highlightable {
    override var isHighlighted = false
    /**
     * Highlight look of this graphic. Only its halo applies, to every line, area and image of the graphic. If null,
     * the halo of [graphicsOutlineWidth] and [graphicsOutlineColor] applies.
     */
    var highlightAttributes: ShapeAttributes? = null
    var symbolID = symbolID
        set(value) {
            field = value
            reset()
        }
    var boundingSector = Sector(boundingSector)
        set(value) {
            field.copy(value)
            recalculateScaleLimits()
        }
    var modifiers = modifiers
        set(value) {
            field = value
            reset()
        }
    var attributes = attributes
        set(value) {
            field = value
            reset()
        }
    /**
     * Optional lambda to control current tactical graphics visibility based on its attributes and frame render context
     */
    var isVisible: ((AbstractMilStd2525TacticalGraphic, RenderContext) -> Boolean)? = null

    /**
     * Sets the eye distance above which to reduce the size of placemarks in this tactical graphics, in meters.
     */
    var eyeDistanceScalingThreshold = DEFAULT_EYE_DISTANCE_SCALING_THRESHOLD
    /**
     * Indicates whether the labels and images of this tactical graphics stay visible over the clouds of a cloud layer.
     * When false, a cloud in front of them covers them. Its lines and areas lie on the terrain, under the clouds either
     * way.
     */
    var isAboveClouds = true
    private var minScale = Double.MIN_VALUE
    private var maxScale = Double.MAX_VALUE
    private val lodBuffer = mutableMapOf<Int, List<Renderable>>()
    private val lodSector = mutableMapOf<Int, Sector>()

    companion object {
        private const val MAX_WIDTH_DP = 1e-3
        private const val MIN_WIDTH_DP = 1e-5
        private const val ZERO_LEVEL_PX = 256
        private const val MINIMUM_IMAGE_SCALE = 0.5

        /**
         * Controls the Tactical Graphics labels visibility threshold
         */
        var labelScaleThreshold = 30.0

        /**
         * Controls the Tactical Graphics halo width. If 0, then the halo is disabled.
         */
        var graphicsOutlineWidth = 0.0f

        /**
         * Controls the Tactical Graphics halo color. If null, then automatic contrast color will be used.
         */
        var graphicsOutlineColor: Color? = null

        /**
         * Controls the Tactical Graphics halo behavior. If true, then only highlighted graphics will have a halo.
         */
        var isOutlineHighlightedOnly = false

        @JvmStatic
        fun defaultBoundingSector(locations: List<Location>) = Sector().apply { locations.forEach { l -> union(l) } }

        private fun computeNearestLoD(equatorialRadius: Double, scale: Double) =
            log2(2.0 * PI * equatorialRadius / ZERO_LEVEL_PX / scale).roundToInt()

        private fun computeLoDScale(equatorialRadius: Double, lod: Int) =
            2.0 * PI * equatorialRadius / ZERO_LEVEL_PX / (1 shl lod)
    }

    init {
        recalculateScaleLimits()
    }

    override fun doRender(rc: RenderContext) {
        // Get the current map scale based on observation range.
        val currentScale = rc.pixelSize * rc.densityFactor
        // Limit scale based on clipping sector diagonal size
        val limitedScale = currentScale.coerceIn(minScale, maxScale)
        // Get renderables for current LoD
        val equatorialRadius = rc.globe.equatorialRadius
        val lod = computeNearestLoD(equatorialRadius, limitedScale)
        // Set sector based on selected lod
        sector.copy(lodSector[lod] ?: boundingSector)
        // Check if tactical graphics visible
        val terrainSector = rc.terrain.sector
        if (!terrainSector.isEmpty && terrainSector.intersects(sector) && getExtent(rc).intersectsFrustum(rc.frustum)
            && isVisible?.invoke(this, rc) != false
        ) {
            val shapes = lodBuffer[lod] ?: run {
                sector.setEmpty() // Prepare bounding box to be extended by real graphics measures
                makeRenderables(rc, computeLoDScale(equatorialRadius, lod)).also {
                    lodBuffer[lod] = it
                    lodSector[lod] = Sector(sector) // Remember real bounding box based on LoD
                }
            }
            // Draw every halo first and every stroke after, so no halo covers a stroke of this graphic
            for (renderable in shapes) {
                if (renderable is Highlightable) renderable.isHighlighted = isHighlighted
                if (isHighlighted) applyHalo(renderable)
                when (renderable) {
                    is Placemark -> {
                        renderable.eyeDistanceScalingThreshold = eyeDistanceScalingThreshold
                        renderable.isAboveClouds = isAboveClouds
                    }
                    is Label -> renderable.isAboveClouds = isAboveClouds
                }
                if (renderable is AbstractShape && !rc.isPickMode && drawsHalo(renderable)) {
                    renderable.drawPass = DrawPass.HALO
                    renderable.render(rc)
                }
            }
            for (renderable in shapes) {
                if (renderable is AbstractShape) renderable.drawPass = DrawPass.BODY
                if (renderable !is Label || isHighlighted || currentScale <= labelScaleThreshold) renderable.render(rc)
            }
        }
    }

    /** Tells whether [shape] has a halo this frame, so a graphic without one pays for no halo pass. */
    private fun drawsHalo(shape: AbstractShape) =
        (if (isHighlighted) shape.highlightAttributes ?: shape.attributes else shape.attributes).haloWidth > 0f

    protected abstract fun makeRenderables(rc: RenderContext, scale: Double): List<Renderable> // Platform dependent implementation

    /**
     * Gives [renderable] the halo of [highlightAttributes] through its own highlight bundle, made the first time. A
     * graphic without highlight attributes takes the outline width and color, or else the contrast color of the line.
     * An image's halo is drawn with the image, after the draped strokes, so it covers a stroke next to the image.
     */
    private fun applyHalo(renderable: Renderable) {
        val width = highlightAttributes?.haloWidth ?: graphicsOutlineWidth
        val color = highlightAttributes?.haloColor ?: graphicsOutlineColor
        when (renderable) {
            is AbstractShape -> {
                val attributes = renderable.highlightAttributes
                    ?: if (width > 0f) ShapeAttributes(renderable.attributes).also { renderable.highlightAttributes = it }
                    else return
                attributes.haloWidth = width
                attributes.haloColor = color ?: renderable.attributes.haloColor
            }
            is Placemark -> {
                val attributes = renderable.highlightAttributes
                    ?: if (width > 0f) PlacemarkAttributes(renderable.attributes).also { renderable.highlightAttributes = it }
                    else return
                attributes.haloWidth = width
                attributes.haloColor = color ?: renderable.attributes.haloColor
            }
        }
    }

    protected fun reset() {
        lodBuffer.clear()
        lodSector.clear()
    }

    protected fun createShape(positions: List<Position>, shapeAttributes: ShapeAttributes, enclosed: Boolean) =
        (if (enclosed) Polygon(positions, shapeAttributes) else Path(positions, shapeAttributes)).apply {
            altitudeMode = AltitudeMode.CLAMP_TO_GROUND
            isFollowTerrain = true
            maximumNumEdgeIntervals = 0 // Do not draw intermediate vertices for tactical graphics
            pickDelegate = this@AbstractMilStd2525TacticalGraphic
        }

    protected fun createPlacemark(position: Position, imageSource: ImageSource, label: String?, angle: Angle) =
        Placemark.createWithImage(position, imageSource, label).apply {
            altitudeMode = AltitudeMode.CLAMP_TO_GROUND
            imageRotation = angle
            imageRotationReference = OrientationMode.RELATIVE_TO_GLOBE
            imageTiltReference = OrientationMode.RELATIVE_TO_GLOBE
            isEyeDistanceScaling = true
            attributes.minimumImageScale = MINIMUM_IMAGE_SCALE
            pickDelegate = this@AbstractMilStd2525TacticalGraphic
        }

    protected fun createLabel(position: Position, textAttributes: TextAttributes, text: String?, angle: Angle) =
        Label(position, text, textAttributes).apply {
            altitudeMode = AltitudeMode.CLAMP_TO_GROUND
            rotation = angle
            rotationMode = OrientationMode.RELATIVE_TO_GLOBE
            pickDelegate = this@AbstractMilStd2525TacticalGraphic
        }

    private fun recalculateScaleLimits() {
        val diagonalDistance = Location(boundingSector.minLatitude, boundingSector.minLongitude)
            .greatCircleDistance(Location(boundingSector.maxLatitude, boundingSector.maxLongitude))
        minScale = diagonalDistance / MAX_WIDTH_DP
        maxScale = diagonalDistance / MIN_WIDTH_DP
    }
}