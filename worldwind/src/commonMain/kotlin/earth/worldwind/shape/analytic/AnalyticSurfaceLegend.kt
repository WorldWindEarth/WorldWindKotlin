package earth.worldwind.shape.analytic

import earth.worldwind.draw.DrawableScreenTexture
import earth.worldwind.geom.Offset
import earth.worldwind.geom.OffsetMode
import earth.worldwind.geom.Vec2
import earth.worldwind.render.AbstractRenderable
import earth.worldwind.render.Color
import earth.worldwind.render.RenderContext
import earth.worldwind.render.Texture
import earth.worldwind.render.image.RgbaTexture
import earth.worldwind.render.program.BasicShaderProgram
import earth.worldwind.shape.TextAttributes
import kotlin.jvm.JvmOverloads
import kotlin.jvm.JvmStatic

/**
 * A colour bar on the screen, with value labels, for surfaces coloured by
 * [AnalyticSurface.createColorGradientAttributes] with the same values and hues. The bar runs from
 * [minValue] at its bottom to [maxValue] at its top; each label sits right of the bar at its
 * value's height, and the [title] sits above the bar, aligned with its left edge.
 */
open class AnalyticSurfaceLegend @JvmOverloads constructor(
    val minValue: Double,
    val maxValue: Double,
    val minHue: Double,
    val maxHue: Double,
    var labels: List<Label> = emptyList(),
    var title: Label? = null,
    val barWidth: Int = DEFAULT_WIDTH,
    val barHeight: Int = DEFAULT_HEIGHT,
    val borderColor: Color? = Color(1f, 1f, 1f, 1f),
) : AbstractRenderable("Analytic Surface Legend") {
    /** Where the bar's bottom left corner sits in the viewport. */
    var screenOffset = Offset(OffsetMode.PIXELS, 20.0, OffsetMode.PIXELS, 40.0)
    var opacity = 1f

    private val barKey = Any()
    private val scratch = Vec2()

    /**
     * A legend label: [text] at [value]'s height on the bar, moved by [offset] pixels (x right,
     * y up). A title's value is not used.
     */
    class Label @JvmOverloads constructor(
        val value: Double,
        val text: String,
        val attributes: TextAttributes = defaultTextAttributes(),
        val offset: Vec2 = Vec2(5.0, 0.0),
    )

    init {
        require(barWidth >= 1 && barHeight >= 2) { "Legend bar must be at least 1 x 2 pixels" }
        isPickEnabled = false
    }

    override fun doRender(rc: RenderContext) {
        if (rc.isPickMode) return
        screenOffset.offsetForSize(rc.viewport.width.toDouble(), rc.viewport.height.toDouble(), scratch)
        val x = scratch.x
        val y = scratch.y

        drawTexture(rc, barTexture(rc), x, y)
        for (label in labels) {
            val factor = interpolationFactor(label.value, minValue, maxValue)
            drawLabel(rc, label, x + barWidth, y + factor * (barHeight - 1), anchorX = 0.0, anchorY = 0.5)
        }
        title?.let { drawLabel(rc, it, x, y + barHeight, anchorX = 0.0, anchorY = 0.0) }
    }

    /** Draws [label] with its anchor, a fraction of its size, at [x], [y] plus the label's offset. */
    private fun drawLabel(rc: RenderContext, label: Label, x: Double, y: Double, anchorX: Double, anchorY: Double) {
        val texture = rc.getText(label.text, label.attributes) ?: return
        drawTexture(
            rc, texture,
            x + label.offset.x - anchorX * texture.width,
            y + label.offset.y - anchorY * texture.height
        )
    }

    private fun drawTexture(rc: RenderContext, texture: Texture, x: Double, y: Double) {
        val drawable = DrawableScreenTexture.obtain(rc.getDrawablePool(DrawableScreenTexture.KEY))
        drawable.program = rc.getShaderProgram { BasicShaderProgram() }
        drawable.unitSquareTransform.setToIdentity()
        drawable.unitSquareTransform.setTranslation(x, y, 0.0)
        drawable.unitSquareTransform.setScale(texture.width.toDouble(), texture.height.toDouble(), 1.0)
        drawable.color.set(1f, 1f, 1f, 1f)
        drawable.opacity = opacity * rc.currentLayer.opacity
        drawable.texture = texture
        drawable.enableDepthTest = false
        drawable.enableDepthWrite = false
        rc.offerScreenDrawable(drawable, 0.0)
    }

    private fun barTexture(rc: RenderContext) = rc.renderResourceCache[barKey] as? Texture
        ?: RgbaTexture(barRgba(), barWidth, barHeight).also {
            it.generateMipmaps = false
            rc.renderResourceCache.put(barKey, it, it.byteCount)
        }

    /** Top-row-first RGBA bytes of the bar: [maxValue]'s hue at the top, a one pixel border around. */
    internal fun barRgba(): ByteArray {
        val rgba = ByteArray(barWidth * barHeight * 4)
        val border = borderColor?.toColorInt()
        for (row in 0 until barHeight) {
            val hue = gradientHue(1.0 - row / (barHeight - 1.0), minHue, maxHue)
            val fill = hueToArgb(hue, 1.0)
            for (column in 0 until barWidth) {
                val isBorder = row == 0 || row == barHeight - 1 || column == 0 || column == barWidth - 1
                val argb = if (isBorder && border != null) border else fill
                val k = (row * barWidth + column) * 4
                rgba[k] = (argb shr 16).toByte()
                rgba[k + 1] = (argb shr 8).toByte()
                rgba[k + 2] = argb.toByte()
                rgba[k + 3] = (argb ushr 24).toByte()
            }
        }
        return rgba
    }

    companion object {
        const val DEFAULT_WIDTH = 32
        const val DEFAULT_HEIGHT = 256

        /** White text with a dark outline, readable over any imagery. */
        @JvmStatic
        fun defaultTextAttributes() = TextAttributes().apply {
            textColor = Color(1f, 1f, 1f, 1f)
            outlineColor = Color(0f, 0f, 0f, 1f)
            isOutlineEnabled = true
        }

        /** Five labels evenly spaced from [minValue] to [maxValue], their text made by [format]. */
        @JvmStatic
        fun createDefaultLabels(minValue: Double, maxValue: Double, format: (Double) -> String) =
            List(5) { minValue + it / 4.0 * (maxValue - minValue) }
                .map { Label(it, format(it)) }
                .filter { it.text.isNotEmpty() }

        /** A title 10 pixels above the bar. */
        @JvmStatic
        fun createDefaultTitle(text: String) = Label(0.0, text, offset = Vec2(0.0, 10.0))
    }
}
