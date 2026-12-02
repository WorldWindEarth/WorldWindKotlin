package earth.worldwind.render

import earth.worldwind.draw.DrawableGlyphAtlasCopy
import earth.worldwind.draw.DrawableQueue
import earth.worldwind.geom.Offset
import earth.worldwind.render.program.BasicShaderProgram
import earth.worldwind.shape.TextAttributes
import earth.worldwind.util.kgl.GL_RGBA
import earth.worldwind.util.kgl.GL_UNSIGNED_BYTE
import kotlin.concurrent.Volatile

/**
 * The glyphs labels are drawn from, packed into a few large textures (pages), and the layouts of the texts drawn with
 * them. One atlas serves every layer of a window ([RenderContext.glyphAtlas]): the labels batching layers draw.
 *
 * Glyphs carry no color: a glyph's place holds its coverage in the red channel and the coverage of the glyph with its
 * outline in the green channel (alpha holds the green coverage too, for mipmapping). The text and outline colors are
 * applied when drawing, so labels of any colors share their glyphs. A glyph is keyed by its character, font, outline
 * width and density ([GlyphKey]).
 *
 * Glyph images come from the platform [GlyphRasterizer], which lays a text out as [TextRenderer] draws it, so a label
 * drawn from glyphs anchors and aligns as its text image would. The atlas copies the images into its pages on the GPU,
 * through a framebuffer ([DrawableGlyphAtlasCopy]), so no platform code reads bitmaps. Glyph images stay in the render
 * resource cache only as long as the cache keeps them; a page that must be copied again renders evicted ones again.
 *
 * Pages are mipmapped; entries sit on an [ALIGN] pixel grid with at least [ALIGN] transparent pixels between them,
 * packed in shelves (rows of similar height), so mipmap levels 0 to 2 never filter in a neighbour.
 *
 * When no page has room and [maxPages] are in use, the atlas is repacked from the glyphs of the layouts used within the
 * last [LIVE_FRAMES] frames: their places change, so [layout] moves on and records written with the old places must be
 * written again. A repack rewrites every batched label, so it happens at most once per [REPACK_INTERVAL] frames: a
 * working set just over the atlas draws its extra labels from their text images instead of repacking every frame.
 * Pages a repack leaves empty are dropped with their textures.
 *
 * A copy is offered every frame until the GL thread confirms it ([Entry.copiedEpoch]): a frame that is never drawn
 * loses nothing, and a frame drawn twice copies twice, harmlessly. A page whose texture was evicted from the resource
 * cache (or lost with the context) gets a new texture and every entry on it is copied again.
 */
internal class GlyphAtlas(
    private val rasterizer: GlyphRasterizer?,
    /** Page width and height in pixels: as large as the GL context allows, up to [MAX_PAGE_SIZE]. */
    val pageSize: Int = PAGE_SIZE,
    private val maxPages: Int = MAX_PAGES
) {
    /** A glyph's place in a page. */
    internal class Entry(
        val key: GlyphKey,
        val width: Int,
        val height: Int,
        /** The glyph's anchor in its image, from the left edge. */
        val anchorX: Int,
        /** The glyph's anchor in its image, down from the top edge. */
        val anchorY: Int
    ) {
        /** The page, or -1 when a repack found no room for it. */
        var page = -1
        var x = 0
        var y = 0
        /** The [Page.epoch] the GL thread last copied this entry into. */
        @Volatile var copiedEpoch = -1
        var isPending = false
        /** The atlas frame in which this entry was added to the frame's copy drawable. */
        var offeredFrame = -1L
        /** Repack bookkeeping: the repack count in which a live layout last claimed this entry. */
        var liveMark = -1
    }

    /** A page: its texture in the resource cache, its shelves, and the epoch of its current contents. */
    internal inner class Page(val index: Int) {
        val key = Any()
        /** Bumped whenever the page texture is new or cleared: every entry on it must be copied again. */
        var epoch = 0
        /** The [epoch] the GL thread last cleared the texture for. */
        @Volatile var clearedEpoch = -1
        private val shelfY = ArrayList<Int>()
        private val shelfHeight = ArrayList<Int>()
        private val shelfX = ArrayList<Int>()
        private var nextShelfY = 0
        val entries = ArrayList<Entry>()

        fun reset() {
            shelfY.clear(); shelfHeight.clear(); shelfX.clear()
            nextShelfY = 0
            entries.clear()
            epoch++
        }

        /** Places [entry] on a shelf with room, or on a new shelf: false when the page is full. */
        fun place(entry: Entry): Boolean {
            val w = paddedSize(entry.width)
            val h = paddedSize(entry.height)
            var best = -1
            for (i in shelfY.indices) {
                // A shelf no more than a quarter taller than the glyph, to waste little height.
                if (shelfHeight[i] >= h && shelfHeight[i] <= h + h / 4 + ALIGN && shelfX[i] + w <= pageSize &&
                    (best < 0 || shelfHeight[i] < shelfHeight[best])) best = i
            }
            if (best < 0) {
                if (nextShelfY + h > pageSize || w > pageSize) return false
                shelfY.add(nextShelfY); shelfHeight.add(h); shelfX.add(0)
                nextShelfY += h
                best = shelfY.size - 1
            }
            entry.page = index
            entry.x = shelfX[best]
            entry.y = shelfY[best]
            shelfX[best] += w
            entries.add(entry)
            return true
        }
    }

    private val entries = HashMap<GlyphKey, Entry>()
    private val pages = ArrayList<Page>()
    private val pending = ArrayList<Entry>()
    private val layouts = HashMap<LayoutKey, TextLayout>()
    private val scratchLayoutKey = LayoutKey()
    private val scratchGlyphKey = GlyphKey()
    /** Moves on when a repack changes entries' places: records written for an earlier layout must be written again. */
    var layout = 0
        private set
    /** The pages in use, for tests. */
    internal val pageCount get() = pages.size
    /** This atlas's frame counter, advanced by the first use in each frame ([beginUse]). */
    var frame = 0L
        private set
    private var lastFrameNumber = -1L
    private var lastQueue: DrawableQueue? = null
    /** The copy drawable offered this frame, still filling until the frame ends. */
    private var frameCopies: DrawableGlyphAtlasCopy? = null
    /** Whether [pending] holds entries not yet added to this frame's copy drawable. */
    private var hasNewPending = false
    /** The atlas frame of the last repack. */
    private var repackFrame = -REPACK_INTERVAL
    /** Textures of pages a repack dropped, removed from the resource cache at the next use with a context. */
    private val droppedPageKeys = ArrayList<Any>()

    /**
     * Notes a use of the atlas in [rc]'s current frame: the first one of a frame advances [frame] and offers the copies
     * still waiting for the GL thread.
     */
    fun beginUse(rc: RenderContext) {
        val queue = rc.drawableQueue
        if (rc.frameNumber == lastFrameNumber && queue === lastQueue) return
        lastFrameNumber = rc.frameNumber
        lastQueue = queue
        frame++
        frameCopies = null
        if (droppedPageKeys.isNotEmpty()) {
            for (key in droppedPageKeys) rc.renderResourceCache.remove(key)
            droppedPageKeys.clear()
        }
        if (frame % PRUNE_PERIOD == 0L) pruneLayouts()
        hasNewPending = pending.isNotEmpty()
        flushCopies(rc)
    }

    /**
     * The layout of [text] drawn with [attributes], its glyphs placed in the pages: null when the text needs shaping
     * (see [needsShaping]) or its glyphs find no room even after a repack. Then the label must be drawn from its whole
     * text image. Marks the layout used this frame. Without [create], a text not laid out yet returns [PENDING] instead
     * of being laid out: labels far out of view need not render glyphs.
     */
    fun layout(rc: RenderContext, text: String, attributes: TextAttributes, create: Boolean = true): TextLayout? {
        val rasterizer = rasterizer ?: return null
        beginUse(rc)
        val density = rc.densityFactor
        scratchLayoutKey.set(text, attributes, density)
        var textLayout = layouts[scratchLayoutKey]
        if (textLayout == null) {
            if (!create) return PENDING
            textLayout = TextLayout(density)
            if (needsShaping(text) || !rasterizer.layout(text, attributes, textLayout)) textLayout.isSupported = false
            layouts[LayoutKey().also { it.copyOf(scratchLayoutKey) }] = textLayout
            textLayout.outlineWidth = if (attributes.isOutlineEnabled) attributes.outlineWidth else 0f
            textLayout.font.copy(attributes.font)
        }
        if (!textLayout.isSupported) return null
        textLayout.lastUsedFrame = frame
        if (textLayout.resolvedLayout == layout) return textLayout
        // A layout whose glyphs found no room tries again only now and then: each try may repack.
        if (textLayout.failedFrame >= 0 && frame - textLayout.failedFrame < RETRY_FRAMES) return null
        val resolved = resolve(rc, textLayout)
        textLayout.failedFrame = if (resolved) -1L else frame
        flushCopies(rc)
        return if (resolved) textLayout else null
    }

    /** Marks [textLayout] used this frame, so a repack keeps its glyphs: for labels whose drawing is reused. */
    fun touch(textLayout: TextLayout) {
        textLayout.lastUsedFrame = frame
    }

    /** Whether [textLayout]'s glyphs are still at the places it was resolved for. */
    fun isCurrent(textLayout: TextLayout) = textLayout.resolvedLayout == layout

    /** Places every glyph of [textLayout], creating entries as needed: false when one finds no room. */
    private fun resolve(rc: RenderContext, textLayout: TextLayout): Boolean {
        if (textLayout.resolvedLayout == layout) return true
        val count = textLayout.glyphCount
        for (attempt in 0 until 2) {
            val start = layout
            var page = -1
            var failed = false
            for (i in 0 until count) {
                var entry = textLayout.entries[i]
                if (entry == null || entry.page < 0 || entries[entry.key] !== entry) {
                    entry = acquire(rc, textLayout, i)
                    if (entry == null) {
                        failed = true
                        break
                    }
                    textLayout.entries[i] = entry
                }
                page = if (page == -1 || page == entry.page) entry.page else MIXED_PAGES
            }
            if (failed) return false
            if (layout == start) {
                // Glyph quads from the image anchors: lower-left corners in the text image, y up.
                for (i in 0 until count) {
                    val entry = textLayout.entries[i]!!
                    textLayout.quadX[i] = textLayout.anchorX[i] - entry.anchorX
                    textLayout.quadY[i] = textLayout.height - (textLayout.anchorY[i] - entry.anchorY) - entry.height
                }
                textLayout.page = if (count == 0) 0 else page
                textLayout.resolvedLayout = layout
                return true
            }
            // A repack moved glyphs placed before it: check them all again.
        }
        return false
    }

    /** The entry of glyph [i] of [textLayout], placed in a page, rendering its image when it is new. */
    private fun acquire(rc: RenderContext, textLayout: TextLayout, i: Int): Entry? {
        scratchGlyphKey.set(textLayout.glyphs[i]!!, textLayout.font, textLayout.outlineWidth, textLayout.density)
        entries[scratchGlyphKey]?.let { entry ->
            if (entry.page < 0 && !placeNew(entry)) return null
            return entry
        }
        val key = GlyphKey().also { it.copyOf(scratchGlyphKey) }
        val image = sourceImage(rc, key, outline = false) ?: return null
        val entry = Entry(key, image.texture.width, image.texture.height, image.anchorX, image.anchorY)
        if (paddedSize(entry.width) > pageSize || paddedSize(entry.height) > pageSize) return null
        entries[key] = entry
        if (!placeNew(entry)) {
            entries.remove(key)
            return null
        }
        // A repack while placing it rebuilt the map from the live entries, which did not include this one yet.
        entries[key] = entry
        return entry
    }

    /**
     * The image of [key] (with its outline when [outline]) from the resource cache, rendered and cached when the cache
     * has none.
     */
    private fun sourceImage(rc: RenderContext, key: GlyphKey, outline: Boolean): GlyphImage? {
        val sourceKey = if (outline) key.outlineSource else key.fillSource
        val cache = rc.renderResourceCache
        (cache[sourceKey] as? GlyphSourceTexture)?.let { return it.image }
        val image = rasterizer?.render(key.glyph, key.font, key.outlineWidth, outline) ?: return null
        val texture = GlyphSourceTexture(image)
        cache.put(sourceKey, texture, image.texture.byteCount)
        return image
    }

    private fun placeNew(entry: Entry): Boolean {
        if (tryPlace(entry)) return true
        if (pages.size < maxPages) {
            pages.add(Page(pages.size))
            if (tryPlace(entry)) return true
        }
        if (frame - repackFrame < REPACK_INTERVAL) return false
        repack()
        val placed = tryPlace(entry)
        // Live glyphs fill the pages from the first: drop the trailing ones left empty, with their textures.
        while (pages.size > 1 && pages[pages.size - 1].entries.isEmpty()) {
            droppedPageKeys.add(pages.removeAt(pages.size - 1).key)
        }
        return placed
    }

    private fun tryPlace(entry: Entry): Boolean {
        for (i in pages.indices) if (pages[i].place(entry)) {
            markPending(entry)
            return true
        }
        return false
    }

    /**
     * Drops the glyphs no live layout uses (layouts used within the last [LIVE_FRAMES] frames) and the layouts not
     * live, and places the remaining glyphs again, tallest first, from empty pages. A glyph that no longer fits keeps
     * no place; its labels are drawn from their text images until room frees up.
     */
    private fun repack() {
        repackFrame = frame
        layout++
        val mark = layout
        val iterator = layouts.values.iterator()
        while (iterator.hasNext()) {
            val textLayout = iterator.next()
            if (!isLive(textLayout)) {
                iterator.remove()
                continue
            }
            for (i in 0 until textLayout.glyphCount) textLayout.entries[i]?.liveMark = mark
        }
        val live = entries.values.filter { it.liveMark == mark }.sortedByDescending { it.height }
        entries.clear()
        for (page in pages) page.reset()
        for (entry in pending) entry.isPending = false
        pending.clear()
        // Copies already added this frame went to the old places: start the frame's copies over.
        frameCopies?.clearCopies()
        for (entry in live) {
            entry.page = -1
            entry.isPending = false
            entry.offeredFrame = -1L
            entries[entry.key] = entry
            tryPlace(entry)
        }
    }

    private fun isLive(textLayout: TextLayout) = frame - textLayout.lastUsedFrame <= LIVE_FRAMES

    /** Forgets the layouts not used for a while; their glyphs stay until a repack finds them unused. */
    private fun pruneLayouts() {
        val iterator = layouts.values.iterator()
        while (iterator.hasNext()) if (!isLive(iterator.next())) iterator.remove()
    }

    private fun markPending(entry: Entry) {
        if (!entry.isPending) {
            entry.isPending = true
            pending.add(entry)
        }
        entry.offeredFrame = -1L
        hasNewPending = true
    }

    /** The texture of [page] this frame, new when the resource cache evicted the last one (its entries copy again). */
    fun pageTexture(rc: RenderContext, page: Int): Texture? {
        val p = pages.getOrNull(page) ?: return null
        val cache = rc.renderResourceCache
        (cache[p.key] as? Texture)?.let { return it }
        val texture = PageTexture(pageSize)
        cache.put(p.key, texture, texture.byteCount)
        p.epoch++
        for (entry in p.entries) markPending(entry)
        return texture
    }

    /** Adds the entries that became pending since the last call to this frame's copy drawable. */
    fun flushCopies(rc: RenderContext) {
        if (!hasNewPending) return
        hasNewPending = false
        offerCopies(rc)
    }

    /**
     * Adds every copy not yet confirmed by the GL thread, and the clears of pages with new contents, to this frame's
     * [DrawableGlyphAtlasCopy], drawn before anything else of the frame. Entries already in this frame's drawable are
     * not added twice. A page texture made new here marks its entries pending, which the same loop then adds.
     */
    private fun offerCopies(rc: RenderContext) {
        if (pending.isEmpty()) return
        var i = 0
        while (i < pending.size) {
            val entry = pending[i]
            val page = pages.getOrNull(entry.page)
            if (page == null || entry.copiedEpoch == page.epoch && page.clearedEpoch == page.epoch) {
                // Copied (or without a place): no longer pending.
                entry.isPending = false
                pending[i] = pending[pending.size - 1]
                pending.removeAt(pending.size - 1)
                continue
            }
            val texture = pageTexture(rc, page.index)
            val drawable = frameCopies ?: DrawableGlyphAtlasCopy.obtain(rc.getDrawablePool(DrawableGlyphAtlasCopy.KEY))
                .also {
                    it.program = rc.getShaderProgram { BasicShaderProgram() }
                    it.framebuffer = rc.renderResourceCache[FRAMEBUFFER_KEY] as? Framebuffer
                        ?: Framebuffer().also { fb -> rc.renderResourceCache.put(FRAMEBUFFER_KEY, fb, 1) }
                    frameCopies = it
                    rc.offerBackgroundDrawable(it)
                }
            if (texture != null && entry.offeredFrame != frame) {
                val fill = sourceImage(rc, entry.key, outline = false)
                val outline = if (entry.key.outlineWidth > 0f) sourceImage(rc, entry.key, outline = true) else fill
                if (fill != null && outline != null) {
                    drawable.addCopy(page, texture, entry, fill.texture, outline.texture)
                    entry.offeredFrame = frame
                }
            }
            i++
        }
    }

    /** Forgets every entry, layout and page; their textures age out of the resource cache. */
    fun clear() {
        entries.clear()
        pages.clear()
        pending.clear()
        layouts.clear()
        frameCopies = null
        layout++
    }

    /** A page: a render target with a mipmap chain, generated after each copy ([DrawableGlyphAtlasCopy]). */
    internal class PageTexture(size: Int) : Texture(size, size, GL_RGBA, GL_UNSIGNED_BYTE, true) {
        override val hasMipMap get() = true
    }

    /** A glyph image kept in the resource cache, releasing its texture with it. */
    private class GlyphSourceTexture(val image: GlyphImage) : RenderResource {
        override fun release(dc: earth.worldwind.draw.DrawContext) = image.texture.release(dc)
    }

    companion object {
        /** The smallest page size, which every GL context allows. */
        const val PAGE_SIZE = 1024
        /** The largest page size: four pages of it hold the labels of a busy map without a repack. */
        const val MAX_PAGE_SIZE = 2048
        const val MAX_PAGES = 4
        /** Grid entries start on, and the least transparent space between two entries, in pixels. */
        const val ALIGN = 8
        /** [TextLayout.page] of a layout whose glyphs sit on more than one page. */
        const val MIXED_PAGES = -2
        /** Frames a layout stays live after its last use: a repack keeps its glyphs. */
        const val LIVE_FRAMES = 120L
        /** Frames before a layout whose glyphs found no room tries to place them again. */
        private const val RETRY_FRAMES = 60L
        /** What [layout] returns for a text not laid out yet when it may not create the layout. */
        val PENDING = TextLayout(0f).apply { isSupported = false }
        /** Atlas frames between two repacks at most. */
        const val REPACK_INTERVAL = 60L
        /** Frames between drops of layouts not live. */
        private const val PRUNE_PERIOD = 600L
        private val FRAMEBUFFER_KEY = Any()

        /** The space an entry of [size] pixels takes: rounded up to the grid, plus the gap to the next entry. */
        fun paddedSize(size: Int) = ((size + ALIGN - 1) / ALIGN) * ALIGN + ALIGN
    }
}

/**
 * A glyph of a [GlyphAtlas]: its character (or characters), font, outline width and density. Mutable for allocation-free
 * lookups; keys stored in maps are copies ([copyOf]) and never change.
 */
internal class GlyphKey {
    var glyph = ""
        private set
    val font = Font()
    var outlineWidth = 0f
        private set
    var density = 1f
        private set
    /** Resource cache keys of the glyph's images, stable for this key. */
    val fillSource by lazy { SourceKey(this, false) }
    val outlineSource by lazy { SourceKey(this, true) }

    fun set(glyph: String, font: Font, outlineWidth: Float, density: Float) {
        this.glyph = glyph
        this.font.copy(font)
        this.outlineWidth = outlineWidth
        this.density = density
    }

    fun copyOf(other: GlyphKey) = set(other.glyph, other.font, other.outlineWidth, other.density)

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is GlyphKey) return false
        return glyph == other.glyph && outlineWidth == other.outlineWidth && density == other.density &&
                font == other.font
    }

    override fun hashCode(): Int {
        var result = glyph.hashCode()
        result = 31 * result + font.hashCode()
        result = 31 * result + outlineWidth.hashCode()
        result = 31 * result + density.hashCode()
        return result
    }

    /** A resource cache key of one of the glyph's images. */
    class SourceKey(val glyph: GlyphKey, val outline: Boolean) {
        override fun equals(other: Any?) =
            other is SourceKey && other.outline == outline && other.glyph == glyph

        override fun hashCode() = glyph.hashCode() * 2 + if (outline) 1 else 0
    }
}

/** What a [TextLayout] depends on: the text and the attributes that shape its image. Mutable like [GlyphKey]. */
internal class LayoutKey {
    var text = ""
        private set
    val font = Font()
    var isOutlineEnabled = false
        private set
    var outlineWidth = 0f
        private set
    val textOffset = Offset.bottomCenter()
    var density = 1f
        private set

    fun set(text: String, attributes: TextAttributes, density: Float) {
        this.text = text
        font.copy(attributes.font)
        isOutlineEnabled = attributes.isOutlineEnabled
        outlineWidth = attributes.outlineWidth
        textOffset.copy(attributes.textOffset)
        this.density = density
    }

    fun copyOf(other: LayoutKey) {
        text = other.text
        font.copy(other.font)
        isOutlineEnabled = other.isOutlineEnabled
        outlineWidth = other.outlineWidth
        textOffset.copy(other.textOffset)
        density = other.density
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is LayoutKey) return false
        return text == other.text && isOutlineEnabled == other.isOutlineEnabled &&
                outlineWidth == other.outlineWidth && density == other.density && font == other.font &&
                textOffset == other.textOffset
    }

    override fun hashCode(): Int {
        var result = text.hashCode()
        result = 31 * result + font.hashCode()
        result = 31 * result + isOutlineEnabled.hashCode()
        result = 31 * result + outlineWidth.hashCode()
        result = 31 * result + textOffset.hashCode()
        result = 31 * result + density.hashCode()
        return result
    }
}

/**
 * A text laid out glyph by glyph ([GlyphRasterizer.layout]): the size of its whole text image, which labels anchor by,
 * and each drawn glyph's atlas entry and quad within that image, resolved by [GlyphAtlas].
 */
internal class TextLayout(val density: Float) : GlyphLayoutSink {
    /** False when the text needs shaping: it is drawn from its whole text image. */
    var isSupported = true
    /** The text image's size in pixels. */
    var width = 0
        private set
    var height = 0
        private set
    var glyphCount = 0
        private set
    var glyphs = arrayOfNulls<String>(INITIAL_GLYPHS)
        private set
    /** Each glyph's anchor in the text image (pixels from the top-left corner), from the rasterizer. */
    var anchorX = IntArray(INITIAL_GLYPHS)
        private set
    var anchorY = IntArray(INITIAL_GLYPHS)
        private set
    /** Each glyph's quad: the lower-left corner in the text image, in pixels, y up. Set by [GlyphAtlas]. */
    var quadX = IntArray(INITIAL_GLYPHS)
        private set
    var quadY = IntArray(INITIAL_GLYPHS)
        private set
    var entries = arrayOfNulls<GlyphAtlas.Entry>(INITIAL_GLYPHS)
        private set
    /** The atlas page every glyph is on, or [GlyphAtlas.MIXED_PAGES]. */
    var page = -1
    /** [GlyphAtlas.layout] the entries were resolved for; -1 before. */
    var resolvedLayout = -1
    var lastUsedFrame = 0L
    /** The atlas frame in which placing the glyphs last failed, or -1. */
    var failedFrame = -1L
    val font = Font()
    var outlineWidth = 0f

    override fun setSize(width: Int, height: Int) {
        this.width = width
        this.height = height
    }

    override fun addGlyph(glyph: String, x: Int, y: Int) {
        if (glyphCount == glyphs.size) {
            val capacity = glyphCount * 2
            glyphs = glyphs.copyOf(capacity)
            anchorX = anchorX.copyOf(capacity)
            anchorY = anchorY.copyOf(capacity)
            quadX = quadX.copyOf(capacity)
            quadY = quadY.copyOf(capacity)
            entries = entries.copyOf(capacity)
        }
        glyphs[glyphCount] = glyph
        anchorX[glyphCount] = x
        anchorY[glyphCount] = y
        glyphCount++
    }

    private companion object {
        const val INITIAL_GLYPHS = 8
    }
}
