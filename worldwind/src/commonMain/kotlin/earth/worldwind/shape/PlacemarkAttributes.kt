package earth.worldwind.shape

import earth.worldwind.geom.Offset
import earth.worldwind.render.Color
import earth.worldwind.render.image.ImageSource
import kotlin.jvm.JvmStatic

/**
 * Holds attributes applied to [Placemark] shapes.
 * The defaults indicate a placemark displayed as a white 1x1 pixel square
 * centered on the placemark's geographic position.
 */
open class PlacemarkAttributes(
    /**
     * Returns the source of the placemark's image. If null, the placemark is drawn as a square whose side is the
     * larger of this attribute object's [imageScaleX] and [imageScaleY] values.
     */
    var imageSource: ImageSource?,
    /**
     * Returns the image color. When this attribute bundle has a valid image path the placemark's image is composed with
     * this image color to achieve the final placemark color. Otherwise, the placemark is drawn in this color. The color
     * white, the default, causes the image to be drawn in its native colors.
     */
    imageColor: Color,
    /**
     * Returns the location within the placemark's image to align with the placemark's geographic position. The default
     * value centers the image at the geographic position.
     */
    imageOffset: Offset,
    /**
     * Horizontal multiplier applied to the placemark's image. Together with [imageScaleY]
     * defines the on-screen extent of the image quad in pixels. Set both to the same value
     * for uniform scaling — the convenience [imageScale] property does that in one step.
     * Use a different X than Y when you need to stretch horizontally (highway shields,
     * pill-shaped badges fitting variable-length text — `icon-text-fit: width`).
     */
    var imageScaleX: Double,
    /** Vertical multiplier applied to the placemark's image. See [imageScaleX]. */
    var imageScaleY: Double,
    /**
     * Returns the minimum amount to scale the placemark's image. When a [Placemark.isEyeDistanceScaling] is true,
     * this value controls the minimum size of the rendered placemark. A value of 0 allows the placemark to disappear.
     */
    var minimumImageScale: Double,
    /**
     * Returns whether to draw a placemark's label text.
     */
    var isDrawLabel: Boolean,
    /**
     * Returns whether to draw a line from the placemark's geographic position to the ground.
     */
    var isDrawLeader: Boolean,
    /**
     * Returns whether the placemark should be depth-tested against other objects in the scene. If true, the placemark
     * may be occluded by terrain and other objects in certain viewing situations. If false, the placemark will not be
     * occluded by terrain and other objects. If this value is true, the placemark's label, if any, has an independent
     * depth-test control.
     */
    var isDepthTest: Boolean,
    /**
     * Returns the attributes to apply to the placemark's label
     */
    labelAttributes: TextAttributes,
    /**
     * Returns the attributes to apply to the leader line if it's drawn.
     */
    leaderAttributes: ShapeAttributes,
    /**
     * Width in pixels of the halo drawn around the placemark's image, under it. Zero draws no halo.
     */
    var haloWidth: Float,
    /**
     * Color and opacity of the halo drawn around the placemark's image.
     */
    haloColor: Color,
) {
    /**
     * Returns the image color. When this attribute bundle has a valid image path the placemark's image is composed with
     * this image color to achieve the final placemark color. Otherwise, the placemark is drawn in this color. The color
     * white, the default, causes the image to be drawn in its native colors.
     */
    var imageColor = imageColor
        set(value) {
            field.copy(value)
        }
    /**
     * Returns the location within the placemark's image to align with the placemark's geographic position. The default
     * value centers the image at the geographic position.
     */
    var imageOffset = imageOffset
        set(value) {
            field.copy(value)
        }
    /**
     * Returns the attributes to apply to the placemark's label
     */
    var labelAttributes = labelAttributes
        set(value) {
            field.copy(value)
        }
    /**
     * Returns the attributes to apply to the leader line if it's drawn.
     */
    var leaderAttributes = leaderAttributes
        set(value) {
            field.copy(value)
        }
    /**
     * Color and opacity of the halo drawn around the placemark's image.
     */
    var haloColor = haloColor
        set(value) {
            field.copy(value)
        }

    /**
     * Constructs a placemark attributes bundle. The defaults indicate a placemark displayed as a white 1x1 pixel square
     * centered on the placemark's geographic position.
     */
    constructor(): this(
        imageSource = null,
        imageColor = Color(1f, 1f, 1f, 1f), // white
        imageOffset = Offset.center(),
        imageScaleX = 1.0,
        imageScaleY = 1.0,
        minimumImageScale = 0.0,
        isDrawLabel = true,
        isDrawLeader = false,
        isDepthTest = true,
        labelAttributes = TextAttributes(),
        leaderAttributes = ShapeAttributes(),
        haloWidth = 0f,
        haloColor = Color(1f, 1f, 1f, 1f) // white
    )

    @Deprecated("Kept for binary compatibility", level = DeprecationLevel.HIDDEN)
    constructor(
        imageSource: ImageSource?,
        imageColor: Color,
        imageOffset: Offset,
        imageScaleX: Double,
        imageScaleY: Double,
        minimumImageScale: Double,
        isDrawLabel: Boolean,
        isDrawLeader: Boolean,
        isDepthTest: Boolean,
        labelAttributes: TextAttributes,
        leaderAttributes: ShapeAttributes
    ): this(
        imageSource, imageColor, imageOffset, imageScaleX, imageScaleY, minimumImageScale, isDrawLabel, isDrawLeader,
        isDepthTest, labelAttributes, leaderAttributes, haloWidth = 0f, haloColor = Color(1f, 1f, 1f, 1f),
    )

    /**
     * Convenience uniform-scale accessor. Getting reads [imageScaleY] (the historic
     * "imageScale" semantics); setting writes BOTH [imageScaleX] and [imageScaleY] so
     * existing call sites that treat scale as uniform keep working unchanged.
     */
    var imageScale: Double
        get() = imageScaleY
        set(value) {
            imageScaleX = value
            imageScaleY = value
        }

    /**
     * Constructs a placemark attribute bundle from the specified attributes. Performs a deep copy of the color, offset,
     * label attributes and leader-line attributes.
     *
     * @param attributes The attributes to be copied.
     */
    constructor(attributes: PlacemarkAttributes): this(
        attributes.imageSource,
        Color(attributes.imageColor),
        Offset(attributes.imageOffset),
        attributes.imageScaleX,
        attributes.imageScaleY,
        attributes.minimumImageScale,
        attributes.isDrawLabel,
        attributes.isDrawLeader,
        attributes.isDepthTest,
        TextAttributes(attributes.labelAttributes),
        ShapeAttributes(attributes.leaderAttributes),
        attributes.haloWidth,
        Color(attributes.haloColor),
    )

    fun copy(attributes: PlacemarkAttributes) = apply {
        imageSource = attributes.imageSource
        imageColor.copy(attributes.imageColor)
        imageOffset.copy(attributes.imageOffset)
        imageScaleX = attributes.imageScaleX
        imageScaleY = attributes.imageScaleY
        minimumImageScale = attributes.minimumImageScale
        isDrawLabel = attributes.isDrawLabel
        isDrawLeader = attributes.isDrawLeader
        isDepthTest = attributes.isDepthTest
        labelAttributes.copy(attributes.labelAttributes)
        leaderAttributes.copy(attributes.leaderAttributes)
        haloWidth = attributes.haloWidth
        haloColor.copy(attributes.haloColor)
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is PlacemarkAttributes) return false
        if (imageSource != other.imageSource) return false
        if (imageColor != other.imageColor) return false
        if (imageOffset != other.imageOffset) return false
        if (imageScaleX != other.imageScaleX) return false
        if (imageScaleY != other.imageScaleY) return false
        if (minimumImageScale != other.minimumImageScale) return false
        if (isDrawLabel != other.isDrawLabel) return false
        if (isDrawLeader != other.isDrawLeader) return false
        if (isDepthTest != other.isDepthTest) return false
        if (labelAttributes != other.labelAttributes) return false
        if (leaderAttributes != other.leaderAttributes) return false
        if (haloWidth != other.haloWidth) return false
        if (haloColor != other.haloColor) return false

        return true
    }

    override fun hashCode(): Int {
        var result = imageSource?.hashCode() ?: 0
        result = 31 * result + imageColor.hashCode()
        result = 31 * result + imageOffset.hashCode()
        result = 31 * result + imageScaleX.hashCode()
        result = 31 * result + imageScaleY.hashCode()
        result = 31 * result + minimumImageScale.hashCode()
        result = 31 * result + isDrawLabel.hashCode()
        result = 31 * result + isDrawLeader.hashCode()
        result = 31 * result + isDepthTest.hashCode()
        result = 31 * result + labelAttributes.hashCode()
        result = 31 * result + leaderAttributes.hashCode()
        result = 31 * result + haloWidth.hashCode()
        result = 31 * result + haloColor.hashCode()
        return result
    }

    companion object {
        @JvmStatic
        fun createWithImage(imageSource: ImageSource) = PlacemarkAttributes().apply { this.imageSource = imageSource }

        @JvmStatic
        fun createWithImageAndLeader(imageSource: ImageSource) = PlacemarkAttributes().apply {
            this.imageSource = imageSource
            isDrawLeader = true
        }
    }
}