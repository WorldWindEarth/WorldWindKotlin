package earth.worldwind.render

import earth.worldwind.geom.Vec2
import earth.worldwind.render.image.ImageTexture
import earth.worldwind.shape.TextAttributes
import kotlinx.browser.document
import org.w3c.dom.BOTTOM
import org.w3c.dom.CanvasLineCap
import org.w3c.dom.CanvasLineJoin
import org.w3c.dom.CanvasRenderingContext2D
import org.w3c.dom.CanvasTextAlign
import org.w3c.dom.CanvasTextBaseline
import org.w3c.dom.HTMLCanvasElement
import org.w3c.dom.LEFT
import org.w3c.dom.ROUND
import kotlin.js.toJsString
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Browser [GlyphRasterizer]: the layout of [TextRenderer.drawText] (canvas text metrics, a line height of 1.15 font
 * sizes, half the outline width as padding, scaled by the density), with the glyph anchor at its pen position on the
 * bottom of the line box ([CanvasTextBaseline.BOTTOM]).
 */
internal actual class GlyphRasterizer actual constructor(private val rc: RenderContext) {
    private val measureContext = (document.createElement("canvas") as HTMLCanvasElement)
        .getContext("2d") as CanvasRenderingContext2D
    private val offset = Vec2()

    actual fun layout(text: String, attributes: TextAttributes, sink: GlyphLayoutSink): Boolean {
        if (needsShaping(text)) return false
        val ctx = measureContext
        ctx.font = attributes.font.toString()
        val density = rc.densityFactor.toDouble()
        val fontSize = attributes.font.size.toDouble()
        val lines = text.split("\n")
        val strokeOffset = if (attributes.isOutlineEnabled) attributes.outlineWidth / 2.0 else 0.0
        // TextRenderer.textSize
        var textHeight = lines.size * (fontSize * (1.0 + LINE_SPACING))
        var textWidth = 0.0
        for (i in lines.indices) textWidth = textWidth.coerceAtLeast(ctx.measureText(lines[i]).width)
        if (attributes.isOutlineEnabled) {
            textWidth += attributes.outlineWidth
            textHeight += attributes.outlineWidth
        }
        sink.setSize(ceil(textWidth * density).toInt(), ceil(textHeight * density).toInt())
        val align = (attributes.textOffset.offsetForSize(textWidth, textHeight, offset).x / textWidth)
            .coerceIn(0.0, 1.0)
        val maxLineWidth = textWidth - strokeOffset * 2.0
        var y = 0.0
        for (i in lines.indices) {
            val line = lines[i]
            y += fontSize * (1.0 + LINE_SPACING) + strokeOffset
            val x = strokeOffset + (maxLineWidth - ctx.measureText(line).width) * align
            for (k in line.indices) {
                val c = line[k]
                if (isBlankGlyph(c)) continue
                val penX = x + if (k == 0) 0.0 else ctx.measureText(line.substring(0, k)).width
                sink.addGlyph(c.toString(), (penX * density).roundToInt(), (y * density).roundToInt())
            }
        }
        return true
    }

    actual fun render(glyph: String, font: Font, outlineWidth: Float, outline: Boolean): GlyphImage? {
        val density = rc.densityFactor.toDouble()
        val fontSize = font.size.toDouble()
        measureContext.font = font.toString()
        val advance = measureContext.measureText(glyph).width
        val pad = outlineWidth / 2.0 + GLYPH_PAD
        // Room for overhangs past the advance (italics) on either side, and below the line box's bottom.
        val overhang = fontSize * OVERHANG
        val lineBox = fontSize * (1.0 + LINE_SPACING)
        val width = max(1, ceil((advance + 2 * (pad + overhang)) * density).toInt())
        val height = max(1, ceil((lineBox + 2 * pad + overhang) * density).toInt())
        val anchorX = ceil((pad + overhang) * density).toInt()
        val anchorY = ceil((pad + lineBox) * density).toInt()
        val canvas = document.createElement("canvas") as HTMLCanvasElement
        canvas.width = width
        canvas.height = height
        val ctx = canvas.getContext("2d") as CanvasRenderingContext2D
        ctx.scale(density, density)
        ctx.font = font.toString()
        ctx.textBaseline = CanvasTextBaseline.BOTTOM
        ctx.textAlign = CanvasTextAlign.LEFT
        ctx.fillStyle = "#ffffff".toJsString()
        ctx.strokeStyle = "#ffffff".toJsString()
        ctx.lineWidth = outlineWidth.toDouble()
        ctx.lineCap = CanvasLineCap.ROUND
        ctx.lineJoin = CanvasLineJoin.ROUND
        val x = anchorX / density
        val y = anchorY / density
        if (outline && outlineWidth > 0f) ctx.strokeText(glyph, x, y)
        ctx.fillText(glyph, x, y)
        return GlyphImage(ImageTexture(canvas), anchorX, anchorY)
    }

    private companion object {
        /** Fraction of the font size between lines, as [TextRenderer] lays lines out. */
        const val LINE_SPACING = 0.15
        /** Transparent pixels around a glyph's ink, so filtering never cuts its edge. */
        const val GLYPH_PAD = 2.0
        /** Fraction of the font size a glyph may reach past its advance or below the line box. */
        const val OVERHANG = 0.25
    }
}
