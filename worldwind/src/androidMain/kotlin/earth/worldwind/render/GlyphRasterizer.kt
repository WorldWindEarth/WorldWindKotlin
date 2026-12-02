package earth.worldwind.render

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import earth.worldwind.geom.Vec2
import earth.worldwind.render.image.BitmapTexture
import earth.worldwind.shape.TextAttributes
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Android [GlyphRasterizer]: the layout of [TextRenderer.drawText] (tight horizontal bounds per line, a constant
 * ascent and descent from the font metrics, the outline's half width as padding), with the glyph anchor at its
 * baseline origin.
 */
internal actual class GlyphRasterizer actual constructor(private val rc: RenderContext) {
    private val canvas = Canvas()
    private val paint = Paint().apply { isAntiAlias = true; textAlign = Paint.Align.LEFT }
    private val bounds = Rect()
    private val offset = Vec2()

    actual fun layout(text: String, attributes: TextAttributes, sink: GlyphLayoutSink): Boolean {
        if (needsShaping(text)) return false
        paint.typeface = attributes.font.typeface
        paint.textSize = attributes.font.size
        paint.strokeWidth = attributes.outlineWidth
        paint.style = Paint.Style.FILL
        val fm = paint.fontMetrics
        val ascentPx = ceil(-fm.top)
        val descentPx = ceil(fm.bottom)
        val lineHeight = ascentPx + descentPx
        val lines = text.split("\n")
        val lineX = FloatArray(lines.size)
        val lineWidths = IntArray(lines.size)
        var maxLineWidth = 0
        for (i in lines.indices) {
            val line = lines[i]
            paint.getTextBounds(line, 0, line.length, bounds)
            lineX[i] = -bounds.left + 1f
            lineWidths[i] = bounds.width()
            maxLineWidth = maxLineWidth.coerceAtLeast(lineWidths[i])
        }
        var strokePad = 0
        var width = maxLineWidth + 2
        var height = (lineHeight * lines.size).toInt() + 2
        if (attributes.isOutlineEnabled) {
            strokePad = ceil(paint.strokeWidth * 0.5f).toInt()
            width += strokePad * 2
            height += strokePad * 2
        }
        val align = (attributes.textOffset.offsetForSize(width.toDouble(), height.toDouble(), offset).x / width)
            .coerceIn(0.0, 1.0)
        sink.setSize(width, height)
        var baseline = ascentPx + 1f + strokePad
        for (i in lines.indices) {
            val line = lines[i]
            val x0 = lineX[i] + strokePad + ((maxLineWidth - lineWidths[i]) * align).toFloat()
            for (k in line.indices) {
                val c = line[k]
                if (isBlankGlyph(c)) continue
                val penX = x0 + if (k == 0) 0f else paint.measureText(line, 0, k)
                sink.addGlyph(c.toString(), penX.roundToInt(), baseline.roundToInt())
            }
            baseline += lineHeight
        }
        return true
    }

    actual fun render(glyph: String, font: Font, outlineWidth: Float, outline: Boolean): GlyphImage? {
        paint.typeface = font.typeface
        paint.textSize = font.size
        paint.strokeWidth = outlineWidth
        paint.style = Paint.Style.FILL
        paint.getTextBounds(glyph, 0, glyph.length, bounds)
        val pad = ceil(outlineWidth * 0.5f).toInt() + GLYPH_PAD
        val width = max(1, bounds.width() + 2 * pad)
        val height = max(1, bounds.height() + 2 * pad)
        val anchorX = pad - bounds.left
        val anchorY = pad - bounds.top
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        canvas.setBitmap(bitmap)
        paint.color = WHITE
        if (outline && outlineWidth > 0f) {
            paint.style = Paint.Style.FILL_AND_STROKE
            canvas.drawText(glyph, anchorX.toFloat(), anchorY.toFloat(), paint)
        }
        paint.style = Paint.Style.FILL
        canvas.drawText(glyph, anchorX.toFloat(), anchorY.toFloat(), paint)
        canvas.setBitmap(null)
        return GlyphImage(BitmapTexture(bitmap), anchorX, anchorY)
    }

    private companion object {
        /** Transparent pixels around a glyph's ink, so filtering never cuts its edge. */
        const val GLYPH_PAD = 2
        const val WHITE = -0x1
    }
}
