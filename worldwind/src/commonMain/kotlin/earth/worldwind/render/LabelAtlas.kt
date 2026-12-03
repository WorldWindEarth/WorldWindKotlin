package earth.worldwind.render

import earth.worldwind.draw.DrawableLabelAtlasCopy
import earth.worldwind.draw.DrawableQueue
import earth.worldwind.render.program.BasicShaderProgram
import earth.worldwind.shape.TextAttributes
import earth.worldwind.util.kgl.GL_RGBA
import earth.worldwind.util.kgl.GL_UNSIGNED_BYTE
import kotlin.concurrent.Volatile

/**
 * The text images labels are drawn from, packed into a few large textures (pages). One atlas serves every layer of a
 * window ([RenderContext.labelAtlas]): the labels batching layers draw.
 *
 * An entry is a label's whole text image, exactly as the individual path draws it ([RenderContext.getText]): its fill
 * and outline already blended, in its colors, shaped by the platform's text renderer. A batched label is thus one
 * textured quad, drawn and blended as an icon is. Labels of the same text and look share an entry ([LabelKey]); the
 * label's scale and offset are applied when drawing.
 *
 * The atlas copies the images into its pages on the GPU, through a framebuffer ([DrawableLabelAtlasCopy]), so no
 * platform code reads bitmaps. Text images stay in the render resource cache only as long as the cache keeps them; a
 * page that must be copied again renders evicted ones again.
 *
 * Pages are mipmapped; entries sit on an [ALIGN] pixel grid with at least [ALIGN] transparent pixels between them,
 * packed in shelves (rows of similar height), so mipmap levels 0 to 2 never filter in a neighbour.
 *
 * When no page has room and [maxPages] are in use, the atlas is repacked from the entries used within the last
 * [LIVE_FRAMES] frames: their places change, so [layout] moves on and quads written with the old places must be written
 * again. A repack rewrites every batched label, so it happens at most once per [REPACK_INTERVAL] frames: a working set
 * just over the atlas draws its extra labels individually instead of repacking every frame. Pages a repack leaves empty
 * are dropped with their textures.
 *
 * A copy is offered every frame until the GL thread confirms it ([Entry.copiedEpoch]): a frame that is never drawn
 * loses nothing, and a frame drawn twice copies twice, harmlessly. A page whose texture was evicted from the resource
 * cache (or lost with the context) gets a new texture and every entry on it is copied again.
 */
internal class LabelAtlas(
    /** Page width and height in pixels: as large as the GL context allows, up to [MAX_PAGE_SIZE]. */
    val pageSize: Int = PAGE_SIZE,
    private val maxPages: Int = MAX_PAGES
) {
    /** A text image's place in a page. */
    internal class Entry(
        val key: LabelKey,
        /** The text and attributes the image is rendered from, to render it again once evicted. */
        val text: String,
        val attributes: TextAttributes,
        /** The text image's size in pixels. */
        val width: Int,
        val height: Int
    ) {
        /** The page, or -1 while it has no place. */
        var page = -1
        var x = 0
        var y = 0
        /** The atlas [layout] the place was given in: a repack moves entries. */
        var placedLayout = -1
        /** The [Page.epoch] the GL thread last copied this entry into. */
        @Volatile var copiedEpoch = -1
        var isPending = false
        /** The atlas frame in which this entry was added to the frame's copy drawable. */
        var offeredFrame = -1L
        /** The atlas frame of the entry's last use: a repack keeps the entries used lately. */
        var lastUsedFrame = 0L
        /** The atlas frame in which placing the entry last failed, or -1. */
        var failedFrame = -1L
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
                // A shelf no more than a quarter taller than the image, to waste little height.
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
            entry.placedLayout = layout
            shelfX[best] += w
            entries.add(entry)
            return true
        }
    }

    private val entries = HashMap<LabelKey, Entry>()
    private val pages = ArrayList<Page>()
    private val pending = ArrayList<Entry>()
    private val scratchKey = LabelKey()
    /** Moves on when a repack changes entries' places: quads written for an earlier layout must be written again. */
    var layout = 0
        private set
    /** The pages in use, for tests. */
    internal val pageCount get() = pages.size
    /** The entries known, placed or not, for tests. */
    internal val entryCount get() = entries.size
    /** This atlas's frame counter, advanced by the first use in each frame ([beginUse]). */
    var frame = 0L
        private set
    private var lastFrameNumber = -1L
    private var lastQueue: DrawableQueue? = null
    /** The copy drawable offered this frame, still filling until the frame ends. */
    private var frameCopies: DrawableLabelAtlasCopy? = null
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
        if (frame % PRUNE_PERIOD == 0L) pruneEntries()
        hasNewPending = pending.isNotEmpty()
        flushCopies(rc)
    }

    /**
     * The entry of [text] drawn with [attributes], placed in a page: null when its image finds no room even after a
     * repack, or is larger than a page. Then the label must be drawn individually. Marks the entry used this frame.
     * Without [create], a text not rendered yet returns [PENDING] instead of being rendered: labels far out of view
     * need not render their text.
     */
    fun image(rc: RenderContext, text: String, attributes: TextAttributes, create: Boolean = true): Entry? {
        beginUse(rc)
        scratchKey.set(text, attributes, rc.densityFactor)
        var entry = entries[scratchKey]
        if (entry == null) {
            if (!create) return PENDING
            val texture = rc.getText(text, attributes, true) ?: return null
            val key = LabelKey().also { it.copyOf(scratchKey) }
            entry = Entry(key, text, TextAttributes(attributes), texture.width, texture.height)
            entries[key] = entry
        }
        entry.lastUsedFrame = frame
        if (entry.page >= 0) return entry
        // An entry that found no room tries again only now and then: each try may repack.
        if (entry.failedFrame >= 0 && frame - entry.failedFrame < RETRY_FRAMES) return null
        val placed = placeNew(entry)
        entry.failedFrame = if (placed) -1L else frame
        flushCopies(rc)
        return if (placed) entry else null
    }

    /** Marks [entry] used this frame, so a repack keeps it: for labels whose drawing is reused. */
    fun touch(entry: Entry) {
        entry.lastUsedFrame = frame
    }

    /** Whether [entry] is still in the atlas at the place it was given in the current [layout]. */
    fun isCurrent(entry: Entry) = entry.page >= 0 && entry.placedLayout == layout && entries[entry.key] === entry

    private fun placeNew(entry: Entry): Boolean {
        if (paddedSize(entry.width) > pageSize || paddedSize(entry.height) > pageSize) return false
        if (tryPlace(entry)) return true
        if (pages.size < maxPages) {
            pages.add(Page(pages.size))
            if (tryPlace(entry)) return true
        }
        if (frame - repackFrame < REPACK_INTERVAL) return false
        repack()
        val placed = tryPlace(entry)
        // Live entries fill the pages from the first: drop the trailing ones left empty, with their textures.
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
     * Drops the entries not used within the last [LIVE_FRAMES] frames, and places the others again, tallest first,
     * from empty pages. An entry that no longer fits keeps no place; its labels are drawn individually until room
     * frees up.
     */
    private fun repack() {
        repackFrame = frame
        layout++
        val live = entries.values.filter { isLive(it) }.sortedByDescending { it.height }
        for (entry in entries.values) entry.page = -1
        entries.clear()
        for (page in pages) page.reset()
        for (entry in pending) entry.isPending = false
        pending.clear()
        // Copies already added this frame went to the old places: start the frame's copies over.
        frameCopies?.clearCopies()
        for (entry in live) {
            entry.isPending = false
            entry.offeredFrame = -1L
            entries[entry.key] = entry
            if (!tryPlace(entry)) entry.failedFrame = frame
        }
    }

    private fun isLive(entry: Entry) = frame - entry.lastUsedFrame <= LIVE_FRAMES

    /** Forgets the entries without a place that were not used for a while; placed ones stay until a repack. */
    private fun pruneEntries() {
        val iterator = entries.values.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            if (entry.page < 0 && !isLive(entry)) iterator.remove()
        }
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
     * [DrawableLabelAtlasCopy], drawn before anything else of the frame. Entries already in this frame's drawable are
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
            val drawable = frameCopies ?: DrawableLabelAtlasCopy.obtain(rc.getDrawablePool(DrawableLabelAtlasCopy.KEY))
                .also {
                    it.program = rc.getShaderProgram { BasicShaderProgram() }
                    it.framebuffer = rc.renderResourceCache[FRAMEBUFFER_KEY] as? Framebuffer
                        ?: Framebuffer().also { fb -> rc.renderResourceCache.put(FRAMEBUFFER_KEY, fb, 1) }
                    frameCopies = it
                    rc.offerBackgroundDrawable(it)
                }
            if (texture != null && entry.offeredFrame != frame) {
                // The text image from the resource cache, rendered again when the cache let it go.
                val image = rc.getText(entry.text, entry.attributes, true)
                if (image != null) {
                    drawable.addCopy(page, texture, entry, image)
                    entry.offeredFrame = frame
                }
            }
            i++
        }
    }

    /** Forgets every entry and page; their textures age out of the resource cache. */
    fun clear() {
        entries.clear()
        pages.clear()
        pending.clear()
        frameCopies = null
        layout++
    }

    /** A page: a render target with a mipmap chain, generated after each copy ([DrawableLabelAtlasCopy]). */
    internal class PageTexture(size: Int) : Texture(size, size, GL_RGBA, GL_UNSIGNED_BYTE, true) {
        override val hasMipMap get() = true
    }

    companion object {
        /** The smallest page size, which every GL context allows. */
        const val PAGE_SIZE = 1024
        /** The largest page size. */
        const val MAX_PAGE_SIZE = 2048
        const val MAX_PAGES = 4
        /** Grid entries start on, and the least transparent space between two entries, in pixels. */
        const val ALIGN = 8
        /** Frames an entry stays live after its last use: a repack keeps it. */
        const val LIVE_FRAMES = 120L
        /** Frames before an entry that found no room tries to find a place again. */
        private const val RETRY_FRAMES = 60L
        /** What [image] returns for a text not rendered yet when it may not render it. */
        val PENDING = Entry(LabelKey(), "", TextAttributes(), 0, 0)
        /** Atlas frames between two repacks at most. */
        const val REPACK_INTERVAL = 60L
        /** Frames between drops of entries without a place that are not live. */
        private const val PRUNE_PERIOD = 600L
        private val FRAMEBUFFER_KEY = Any()

        /** The space an entry of [size] pixels takes: rounded up to the grid, plus the gap to the next entry. */
        fun paddedSize(size: Int) = ((size + ALIGN - 1) / ALIGN) * ALIGN + ALIGN
    }
}

/**
 * What a label's text image depends on: the text, font, colors, outline and density. Mutable for allocation-free
 * lookups; keys stored in maps are copies ([copyOf]) and never change.
 */
internal class LabelKey {
    var text = ""
        private set
    val font = Font()
    val textColor = Color()
    var isOutlineEnabled = false
        private set
    val outlineColor = Color()
    var outlineWidth = 0f
        private set
    var density = 1f
        private set

    fun set(text: String, attributes: TextAttributes, density: Float) {
        this.text = text
        font.copy(attributes.font)
        textColor.copy(attributes.textColor)
        isOutlineEnabled = attributes.isOutlineEnabled
        outlineColor.copy(attributes.outlineColor)
        outlineWidth = attributes.outlineWidth
        this.density = density
    }

    fun copyOf(other: LabelKey) {
        text = other.text
        font.copy(other.font)
        textColor.copy(other.textColor)
        isOutlineEnabled = other.isOutlineEnabled
        outlineColor.copy(other.outlineColor)
        outlineWidth = other.outlineWidth
        density = other.density
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is LabelKey) return false
        return text == other.text && isOutlineEnabled == other.isOutlineEnabled && density == other.density &&
                textColor == other.textColor && font == other.font &&
                (!isOutlineEnabled || outlineWidth == other.outlineWidth && outlineColor == other.outlineColor)
    }

    override fun hashCode(): Int {
        var result = text.hashCode()
        result = 31 * result + font.hashCode()
        result = 31 * result + textColor.hashCode()
        result = 31 * result + isOutlineEnabled.hashCode()
        if (isOutlineEnabled) {
            result = 31 * result + outlineColor.hashCode()
            result = 31 * result + outlineWidth.hashCode()
        }
        result = 31 * result + density.hashCode()
        return result
    }
}
