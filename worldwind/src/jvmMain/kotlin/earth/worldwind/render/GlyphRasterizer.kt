package earth.worldwind.render

import earth.worldwind.geom.Vec2
import earth.worldwind.render.image.ImageTexture
import earth.worldwind.shape.TextAttributes
import java.awt.BasicStroke
import java.awt.Color
import java.awt.Graphics2D
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Desktop [GlyphRasterizer]: the layout of [TextRenderer.drawText] (advance widths and line height from the font
 * metrics, the outline width as padding, scaled by the density), with the glyph anchor at its baseline origin.
 */
internal actual class GlyphRasterizer actual constructor(private val rc: RenderContext) {
    private val probe = BufferedImage(1, 1, BufferedImage.TYPE_INT_ARGB)
    private val probeGraphics: Graphics2D = probe.createGraphics().apply { applyHints(this) }
    private val offset = Vec2()

    actual fun layout(text: String, attributes: TextAttributes, sink: GlyphLayoutSink): Boolean {
        if (needsShaping(text)) return false
        val density = rc.densityFactor.coerceAtLeast(1f)
        val lines = text.split("\n")
        probeGraphics.font = attributes.font.font
        val fm = probeGraphics.fontMetrics
        val lineWidths = IntArray(lines.size) { fm.stringWidth(lines[it]) }
        val maxLineWidth = lineWidths.maxOrNull() ?: 0
        val lineHeight = max(1, fm.height)
        val textHeight = lineHeight * lines.size
        val outlinePadding = if (attributes.isOutlineEnabled) ceil(attributes.outlineWidth).toInt() else 0
        val logicalW = max(1, maxLineWidth + outlinePadding * 2 + 2)
        val logicalH = max(1, textHeight + outlinePadding * 2 + 2)
        sink.setSize(ceil(logicalW * density).toInt(), ceil(logicalH * density).toInt())
        val align = (attributes.textOffset.offsetForSize(logicalW.toDouble(), logicalH.toDouble(), offset).x / logicalW)
            .coerceIn(0.0, 1.0)
        val x0 = (outlinePadding + 1).toFloat()
        var baseline = (outlinePadding + 1 + fm.ascent).toFloat()
        for (i in lines.indices) {
            val line = lines[i]
            val lineX = x0 + ((maxLineWidth - lineWidths[i]) * align).toFloat()
            for (k in line.indices) {
                val c = line[k]
                if (isBlankGlyph(c)) continue
                val penX = lineX + if (k == 0) 0 else fm.stringWidth(line.substring(0, k))
                sink.addGlyph(c.toString(), (penX * density).roundToInt(), (baseline * density).roundToInt())
            }
            baseline += lineHeight
        }
        return true
    }

    actual fun render(glyph: String, font: Font, outlineWidth: Float, outline: Boolean): GlyphImage? {
        val density = rc.densityFactor.coerceAtLeast(1f).toDouble()
        val awtFont = font.font
        val vector = awtFont.createGlyphVector(probeGraphics.fontRenderContext, glyph)
        val visual = vector.visualBounds
        val pad = ceil(outlineWidth.toDouble()) + GLYPH_PAD
        val left = floor(visual.minX) - pad
        val top = floor(visual.minY) - pad
        val right = ceil(visual.maxX) + pad
        val bottom = ceil(visual.maxY) + pad
        val width = max(1, ceil((right - left) * density).toInt())
        val height = max(1, ceil((bottom - top) * density).toInt())
        val anchorX = (-left * density).roundToInt()
        val anchorY = (-top * density).roundToInt()
        val image = BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB)
        val g = image.createGraphics()
        applyHints(g)
        g.translate(anchorX.toDouble(), anchorY.toDouble())
        g.scale(density, density)
        g.font = awtFont
        g.color = Color.WHITE
        if (outline && outlineWidth > 0f) {
            g.stroke = BasicStroke(outlineWidth, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND)
            g.draw(awtFont.createGlyphVector(g.fontRenderContext, glyph).getOutline(0f, 0f))
        }
        g.drawString(glyph, 0f, 0f)
        g.dispose()
        return GlyphImage(ImageTexture(image), anchorX, anchorY)
    }

    private companion object {
        /** Transparent pixels around a glyph's ink, so filtering never cuts its edge. */
        const val GLYPH_PAD = 2.0

        fun applyHints(g: Graphics2D) {
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON)
        }
    }
}
