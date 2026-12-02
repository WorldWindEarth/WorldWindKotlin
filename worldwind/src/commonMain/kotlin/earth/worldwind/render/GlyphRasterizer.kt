package earth.worldwind.render

import earth.worldwind.shape.TextAttributes

/**
 * One glyph's image for a [GlyphAtlas]: white on transparent, of the glyph alone ([GlyphRasterizer.render] with
 * `outline = false`) or of the glyph with its outline (`outline = true`). Both images of a glyph have the same size and
 * anchor, so the atlas stores them in two channels of one place.
 */
internal class GlyphImage(
    val texture: Texture,
    /** The glyph's anchor in the image, in pixels from the left edge (see [GlyphRasterizer]). */
    val anchorX: Int,
    /** The glyph's anchor in the image, in pixels down from the top edge. */
    val anchorY: Int
)

/**
 * Receives a text's layout from [GlyphRasterizer.layout]: the size of the image [TextRenderer] renders for it, then each
 * drawn glyph with its anchor in that image.
 */
internal interface GlyphLayoutSink {
    fun setSize(width: Int, height: Int)

    /** Adds [glyph] with its anchor at ([x], [y]) pixels from the image's top-left corner. */
    fun addGlyph(glyph: String, x: Int, y: Int)
}

/**
 * Lays out and rasterizes text glyph by glyph exactly as this platform's [TextRenderer] draws a whole text: the same
 * image size, padding, outline width, line height, density and ragged-line alignment, so a label assembled from glyph
 * images lands where its text image would. The glyph anchor is a point of the platform's own choice (the baseline
 * origin, or the top or bottom of the line box) used consistently by [layout] and [render].
 */
internal expect class GlyphRasterizer(rc: RenderContext) {
    /**
     * Lays out [text] with [attributes] into [sink]. False when the text needs shaping that per-glyph drawing cannot
     * reproduce (see [needsShaping]); the sink is then left incomplete.
     */
    fun layout(text: String, attributes: TextAttributes, sink: GlyphLayoutSink): Boolean

    /**
     * Renders [glyph] in [font], white on transparent: the glyph alone, or with [outline] its union with the outline of
     * [outlineWidth] pixels (0 for none). The image is sized for the outline either way.
     */
    fun render(glyph: String, font: Font, outlineWidth: Float, outline: Boolean): GlyphImage?
}

/**
 * Whether [text] needs shaping that drawing its characters one by one cannot reproduce: surrogate pairs (emoji and
 * other supplementary characters), combining marks, joiners, variation selectors and right-to-left or shaped scripts.
 */
internal fun needsShaping(text: String): Boolean {
    for (c in text) {
        val code = c.code
        if (c.isSurrogate()) return true
        when {
            code in 0x0300..0x036F -> return true // combining diacritical marks
            code in 0x0483..0x0489 -> return true // Cyrillic combining marks
            code in 0x0590..0x08FF -> return true // Hebrew, Arabic, Syriac, Thaana, NKo and others
            code in 0x0900..0x0DFF -> return true // Indic scripts
            code in 0x0E00..0x0FFF -> return true // Thai, Lao, Tibetan
            code in 0x1000..0x109F -> return true // Myanmar
            code in 0x1780..0x18AF -> return true // Khmer, Mongolian
            code in 0x1AB0..0x1AFF -> return true // combining diacritical marks extended
            code in 0x1DC0..0x1DFF -> return true // combining diacritical marks supplement
            code in 0x200B..0x200F -> return true // zero-width space, joiners, direction marks
            code in 0x202A..0x202E -> return true // directional embeddings
            code in 0x2066..0x2069 -> return true // directional isolates
            code in 0x20D0..0x20FF -> return true // combining marks for symbols
            code in 0xFB1D..0xFDFF -> return true // Hebrew and Arabic presentation forms
            code in 0xFE00..0xFE0F -> return true // variation selectors
            code in 0xFE20..0xFE2F -> return true // combining half marks
            code in 0xFE70..0xFEFF -> return true // Arabic presentation forms B, byte order mark
        }
    }
    return false
}

/** Whether [c] draws nothing: such characters take no glyph, only their advance. */
internal fun isBlankGlyph(c: Char) = c == ' ' || c == '\t' || c == ' ' || c.isWhitespace()
