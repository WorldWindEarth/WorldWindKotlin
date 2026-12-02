@file:OptIn(ExperimentalForeignApi::class, BetaInteropApi::class)

package earth.worldwind.render

import earth.worldwind.geom.Vec2
import earth.worldwind.render.image.ImageData
import earth.worldwind.render.image.ImageTexture
import earth.worldwind.shape.TextAttributes
import kotlinx.cinterop.BetaInteropApi
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.useContents
import kotlinx.cinterop.usePinned
import platform.CoreFoundation.CFRelease
import platform.CoreGraphics.CGBitmapContextCreate
import platform.CoreGraphics.CGColorSpaceCreateDeviceRGB
import platform.CoreGraphics.CGContextScaleCTM
import platform.CoreGraphics.CGContextTranslateCTM
import platform.CoreGraphics.CGImageAlphaInfo
import platform.CoreGraphics.CGPointMake
import platform.CoreGraphics.kCGBitmapByteOrder32Big
import platform.Foundation.NSAttributedString
import platform.Foundation.NSNumber
import platform.Foundation.create
import platform.UIKit.NSFontAttributeName
import platform.UIKit.NSForegroundColorAttributeName
import platform.UIKit.NSStrokeColorAttributeName
import platform.UIKit.NSStrokeWidthAttributeName
import platform.UIKit.UIColor
import platform.UIKit.UIFont
import platform.UIKit.UIGraphicsPopContext
import platform.UIKit.UIGraphicsPushContext
import platform.UIKit.drawAtPoint
import platform.UIKit.size
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * iOS [GlyphRasterizer]: the layout of [TextRenderer.drawText] (attributed string sizes per line, the outline width as
 * padding, scaled by the density), with the glyph anchor at its pen position on the top of its line.
 */
internal actual class GlyphRasterizer actual constructor(private val rc: RenderContext) {
    private val offset = Vec2()

    actual fun layout(text: String, attributes: TextAttributes, sink: GlyphLayoutSink): Boolean {
        if (needsShaping(text)) return false
        val fillAttrs = mapOf<Any?, Any>(NSFontAttributeName to toUIFont(attributes.font))
        val outlineEnabled = attributes.isOutlineEnabled && attributes.outlineWidth > 0f
        val outlinePadding = if (outlineEnabled) ceil(attributes.outlineWidth.toDouble()).toInt() else 0
        val lines = text.split("\n")
        var maxLineWidth = 0.0
        var totalHeight = 0.0
        val lineWidths = DoubleArray(lines.size)
        val lineHeights = DoubleArray(lines.size)
        for (i in lines.indices) {
            sizeOf(lines[i], fillAttrs) { width, height ->
                if (width > maxLineWidth) maxLineWidth = width
                lineWidths[i] = width
                lineHeights[i] = height
                totalHeight += height
            }
        }
        val logicalW = max(1, ceil(maxLineWidth).toInt() + outlinePadding * 2 + 2)
        val logicalH = max(1, ceil(totalHeight).toInt() + outlinePadding * 2 + 2)
        val align = (attributes.textOffset.offsetForSize(logicalW.toDouble(), logicalH.toDouble(), offset).x / logicalW)
            .coerceIn(0.0, 1.0)
        val density = rc.densityFactor.toDouble().coerceAtLeast(1.0)
        sink.setSize(max(1, ceil(logicalW * density).toInt()), max(1, ceil(logicalH * density).toInt()))
        val originX = (outlinePadding + 1).toDouble()
        var y = (outlinePadding + 1).toDouble()
        for (i in lines.indices) {
            val line = lines[i]
            val lineX = originX + (maxLineWidth - lineWidths[i]) * align
            for (k in line.indices) {
                val c = line[k]
                if (isBlankGlyph(c)) continue
                var prefix = 0.0
                if (k > 0) sizeOf(line.substring(0, k), fillAttrs) { width, _ -> prefix = width }
                sink.addGlyph(c.toString(), ((lineX + prefix) * density).roundToInt(), (y * density).roundToInt())
            }
            y += lineHeights[i]
        }
        return true
    }

    actual fun render(glyph: String, font: Font, outlineWidth: Float, outline: Boolean): GlyphImage? {
        val uiFont = toUIFont(font)
        val white = UIColor.colorWithRed(1.0, 1.0, 1.0, 1.0)
        val fillAttrs = mapOf<Any?, Any>(NSFontAttributeName to uiFont, NSForegroundColorAttributeName to white)
        var glyphWidth = 0.0
        var glyphHeight = 0.0
        sizeOf(glyph, fillAttrs) { width, height ->
            glyphWidth = width
            glyphHeight = height
        }
        val density = rc.densityFactor.toDouble().coerceAtLeast(1.0)
        // Room for the outline and for overhangs past the advance (italics) on either side.
        val pad = ceil(outlineWidth.toDouble()) + GLYPH_PAD + uiFont.pointSize * OVERHANG
        val w = max(1, ceil((glyphWidth + 2 * pad) * density).toInt())
        val h = max(1, ceil((glyphHeight + 2 * pad) * density).toInt())
        val anchorX = ceil(pad * density).toInt()
        val anchorY = ceil(pad * density).toInt()
        val rowBytes = w * 4
        val out = ByteArray(rowBytes * h)
        var success = false
        out.usePinned { pinned ->
            val bitmapInfo: UInt = CGImageAlphaInfo.kCGImageAlphaPremultipliedLast.value or kCGBitmapByteOrder32Big
            val ctx = CGBitmapContextCreate(
                data = pinned.addressOf(0),
                width = w.toULong(),
                height = h.toULong(),
                bitsPerComponent = 8u,
                bytesPerRow = rowBytes.toULong(),
                space = sharedColorSpace,
                bitmapInfo = bitmapInfo,
            )
            if (ctx != null) {
                // Top-left origin for UIKit drawing, logical points scaled to physical pixels (see TextRenderer).
                CGContextTranslateCTM(ctx, 0.0, h.toDouble())
                CGContextScaleCTM(ctx, density, -density)
                UIGraphicsPushContext(ctx)
                val point = CGPointMake(anchorX / density, anchorY / density)
                if (outline && outlineWidth > 0f) {
                    val strokeWidthPct = (outlineWidth.toDouble() / uiFont.pointSize) * 100.0
                    val outlineAttrs = mapOf<Any?, Any>(
                        NSFontAttributeName to uiFont,
                        NSStrokeColorAttributeName to white,
                        NSStrokeWidthAttributeName to NSNumber(double = strokeWidthPct),
                    )
                    NSAttributedString.create(string = glyph, attributes = outlineAttrs).drawAtPoint(point = point)
                }
                NSAttributedString.create(string = glyph, attributes = fillAttrs).drawAtPoint(point = point)
                UIGraphicsPopContext()
                CFRelease(ctx)
                success = true
            }
        }
        return if (success) GlyphImage(ImageTexture(ImageData(w, h, out)), anchorX, anchorY) else null
    }

    private inline fun sizeOf(text: String, attrs: Map<Any?, Any>, block: (Double, Double) -> Unit) {
        NSAttributedString.create(string = text, attributes = attrs).size().useContents { block(width, height) }
    }

    /** The `UIFont` [TextRenderer] draws [font] with. */
    private fun toUIFont(font: Font): UIFont {
        val sz = font.size.toDouble()
        val systemFamily = font.family.equals("system", ignoreCase = true)
                || font.family.equals("default", ignoreCase = true)
                || font.family.equals("sans-serif", ignoreCase = true)
        return when {
            systemFamily -> when (font.weight) {
                FontWeight.BOLD -> UIFont.boldSystemFontOfSize(sz)
                FontWeight.ITALIC -> UIFont.italicSystemFontOfSize(sz)
                else -> UIFont.systemFontOfSize(sz)
            }
            else -> UIFont.fontWithName(font.family, sz) ?: UIFont.systemFontOfSize(sz)
        }
    }

    private companion object {
        /** Transparent pixels around a glyph's ink, so filtering never cuts its edge. */
        const val GLYPH_PAD = 2.0
        /** Fraction of the font size a glyph may reach past its advance. */
        const val OVERHANG = 0.25
        private val sharedColorSpace = CGColorSpaceCreateDeviceRGB()
    }
}
