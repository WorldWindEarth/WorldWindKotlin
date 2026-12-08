package earth.worldwind.render

import earth.worldwind.draw.DrawContext
import earth.worldwind.draw.DrawableAtlasCopy
import earth.worldwind.draw.DrawableQueue
import earth.worldwind.render.program.BasicShaderProgram
import earth.worldwind.util.kgl.GL_RGBA
import earth.worldwind.util.kgl.GL_TEXTURE_2D
import earth.worldwind.util.kgl.GL_UNSIGNED_BYTE
import kotlin.concurrent.Volatile

/**
 * Images packed into a few large textures (pages), so that quads of many different images draw from one texture: the
 * base of the window's [IconAtlas] (placemark icons). A subclass decides what an entry's key is and where its image
 * comes from ([sourceImage]); this class packs, repacks and copies.
 *
 * The atlas copies the images into its pages on the GPU, through a framebuffer ([DrawableAtlasCopy]), so no platform
 * code reads bitmaps. Source images stay in the render resource cache only as long as the cache keeps them; a page that
 * must be copied again asks for evicted ones again.
 *
 * Pages are mipmapped; entries sit on an [align] pixel grid with at least [align] transparent pixels between them,
 * packed in shelves (rows of similar height). Each image may be surrounded by [border] pixels repeating its edge
 * pixels, so its edges filter as the image's own texture would (images with opaque borders, such as icons). Pages
 * sample mipmap levels up to [maxMipLevel] at most where the GL context allows it, which keeps neighbours apart at the
 * levels drawn.
 *
 * When no page has room and [maxPages] are in use, the atlas is repacked from the entries used within the last
 * [LIVE_FRAMES] frames: their places change, so [layout] moves on and quads written with the old places must be written
 * again. A repack rewrites every quad drawn from the atlas and copies every image again, so it happens at most once per
 * [REPACK_INTERVAL] frames, and only when entries no longer live hold at least [REPACK_MIN_STALE_SHARE] of the placed
 * area: a working set over the atlas draws its extra images individually instead of repacking for little or no room.
 * Pages a repack leaves empty are dropped with their textures.
 *
 * A copy is offered every frame until the GL thread confirms it ([Entry.copiedEpoch]): a frame that is never drawn
 * loses nothing, and a frame drawn twice copies twice, harmlessly. At most [maxCopiesPerFrame] copies are offered per
 * frame, as each copy regenerates its page's mipmaps; the others wait for later frames. A page whose texture was
 * evicted from the resource cache (or lost with the context) gets a new texture and every entry on it is copied again.
 * A page with new contents is cleared even when none of its images can be copied, and quads are drawn from a page only
 * once the GL thread cleared its current contents ([Page.isCleared]).
 *
 * An atlas belongs to one window ([RenderContext]); its pages live in the window's render resource cache, which windows
 * may share. The copies go through each draw context's own framebuffer ([DrawContext.atlasCopyFramebuffer]):
 * framebuffers are never shared between GL contexts.
 */
internal abstract class ImageAtlas<E : ImageAtlas.Entry>(
    /** Page width and height in pixels. */
    val pageSize: Int,
    private val maxPages: Int,
    /** Grid entries start on, and the least transparent space between two entries, in pixels. */
    val align: Int,
    /** Pixels around each image that repeat its edge pixels. */
    val border: Int,
    /** The highest mipmap level the pages sample, where the GL context allows it; -1 for every level. */
    private val maxMipLevel: Int,
    /** Copies offered per frame at most. */
    private val maxCopiesPerFrame: Int
) {
    /** An image's place in a page. */
    internal open class Entry(
        /** What the image is looked up by; never changes. */
        val key: Any,
        /** The image's size in pixels, without its border. */
        val width: Int,
        val height: Int
    ) {
        /** The page, or -1 while it has no place. */
        var page = -1
        /** The image's place in the page, inside its border. */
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
    internal class Page(private val atlas: ImageAtlas<*>, val index: Int) {
        val key = Any()
        /** Bumped whenever the page texture is new or cleared: every entry on it must be copied again. */
        var epoch = 0
        /** The [epoch] the GL thread last cleared the texture for. */
        @Volatile var clearedEpoch = -1

        /**
         * Whether the GL thread cleared the page's contents of [epoch]: until then the texture may hold anything,
         * an earlier layout or nothing defined, and no quad may be drawn from it. Read on the GL thread.
         */
        fun isCleared(epoch: Int) = clearedEpoch == epoch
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
            val pageSize = atlas.pageSize
            val align = atlas.align
            val w = atlas.paddedSize(entry.width)
            val h = atlas.paddedSize(entry.height)
            var best = -1
            for (i in shelfY.indices) {
                // A shelf no more than a quarter taller than the image, to waste little height.
                if (shelfHeight[i] >= h && shelfHeight[i] <= h + h / 4 + align && shelfX[i] + w <= pageSize &&
                    (best < 0 || shelfHeight[i] < shelfHeight[best])) best = i
            }
            if (best < 0) {
                if (nextShelfY + h > pageSize || w > pageSize) return false
                shelfY.add(nextShelfY); shelfHeight.add(h); shelfX.add(0)
                nextShelfY += h
                best = shelfY.size - 1
            }
            entry.page = index
            entry.x = shelfX[best] + atlas.border
            entry.y = shelfY[best] + atlas.border
            entry.placedLayout = atlas.layout
            shelfX[best] += w
            entries.add(entry)
            return true
        }
    }

    private val entries = HashMap<Any, E>()
    private val pages = ArrayList<Page>()
    private val pending = ArrayList<E>()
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
    private var frameCopies: DrawableAtlasCopy? = null
    /** Copies added to this frame's drawable. */
    private var frameCopyCount = 0
    /** Whether [pending] holds entries not yet added to this frame's copy drawable. */
    private var hasNewPending = false
    /** The atlas frame of the last repack. */
    private var repackFrame = -REPACK_INTERVAL
    /** Textures of pages a repack dropped, removed from the resource cache at the next use with a context. */
    private val droppedPageKeys = ArrayList<Any>()

    /**
     * The image to copy into [entry]'s place, from the render resource cache, retrieved again when the cache let it go;
     * null when it cannot be had this frame: the entry keeps its place and stays pending, as for an image still loading.
     */
    protected abstract fun sourceImage(rc: RenderContext, entry: E): Texture?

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
        frameCopyCount = 0
        if (droppedPageKeys.isNotEmpty()) {
            for (key in droppedPageKeys) rc.renderResourceCache.remove(key)
            droppedPageKeys.clear()
        }
        if (frame % PRUNE_PERIOD == 0L) pruneEntries()
        hasNewPending = pending.isNotEmpty()
        flushCopies(rc)
    }

    /** The entry looked up by [key], placed or not, without marking it used: null when unknown. */
    protected fun find(key: Any): E? = entries[key]

    /** Adds [entry], new and without a place, under its [Entry.key]. */
    protected fun add(entry: E) {
        entries[entry.key] = entry
    }

    /**
     * Marks [entry] used this frame and gives it a place if it has none: null when it finds no room even after a
     * repack, or is larger than a page. Call [beginUse] first.
     */
    protected fun use(rc: RenderContext, entry: E): E? {
        entry.lastUsedFrame = frame
        if (entry.page >= 0) return entry
        // An entry that found no room tries again only now and then: each try may repack.
        if (entry.failedFrame >= 0 && frame - entry.failedFrame < RETRY_FRAMES) return null
        val placed = placeNew(entry)
        entry.failedFrame = if (placed) -1L else frame
        flushCopies(rc)
        return if (placed) entry else null
    }

    /** Marks [entry] used this frame, so a repack keeps it: for quads whose drawing is reused. */
    fun touch(entry: Entry) {
        entry.lastUsedFrame = frame
    }

    /**
     * Whether [entry] is still in the atlas at the place it was given in the current [layout]. No map lookup: an entry
     * leaves the map only without a place ([pruneEntries]) or with a new layout ([repack], [clear]).
     */
    fun isCurrent(entry: Entry) = entry.page >= 0 && entry.placedLayout == layout

    /**
     * Whether [entry] is current and its image is in its page when this frame draws: copied by the GL thread into the
     * page's current contents, or offered to this frame's copy drawable, which draws before anything that samples the
     * page.
     */
    fun isCopied(rc: RenderContext, entry: Entry): Boolean {
        beginUse(rc)
        if (!isCurrent(entry)) return false
        val page = pages.getOrNull(entry.page) ?: return false
        return entry.copiedEpoch == page.epoch && page.clearedEpoch == page.epoch || entry.offeredFrame == frame
    }

    private fun placeNew(entry: E): Boolean {
        if (paddedSize(entry.width) > pageSize || paddedSize(entry.height) > pageSize) return false
        if (tryPlace(entry)) return true
        if (pages.size < maxPages) {
            pages.add(Page(this, pages.size))
            if (tryPlace(entry)) return true
        }
        if (frame - repackFrame < REPACK_INTERVAL) return false
        if (!canRepackFreeRoom()) {
            // Checked again only after another interval.
            repackFrame = frame
            return false
        }
        repack()
        val placed = tryPlace(entry)
        // Live entries fill the pages from the first: drop the trailing ones left empty, with their textures.
        while (pages.size > 1 && pages[pages.size - 1].entries.isEmpty()) {
            droppedPageKeys.add(pages.removeAt(pages.size - 1).key)
        }
        return placed
    }

    private fun tryPlace(entry: E): Boolean {
        for (i in pages.indices) if (pages[i].place(entry)) {
            markPending(entry)
            return true
        }
        return false
    }

    /**
     * Drops the entries not used within the last [LIVE_FRAMES] frames, and places the others again, tallest first,
     * from empty pages. An entry that no longer fits keeps no place; its quads are drawn individually until room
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
        frameCopyCount = 0
        for (entry in live) {
            entry.isPending = false
            entry.offeredFrame = -1L
            entries[entry.key] = entry
            if (!tryPlace(entry)) entry.failedFrame = frame
        }
    }

    private fun isLive(entry: Entry) = frame - entry.lastUsedFrame <= LIVE_FRAMES

    /**
     * Whether a repack would free a worthwhile share of the pages: placed entries no longer live hold at least
     * [REPACK_MIN_STALE_SHARE] of the placed area. Otherwise it would move and copy every image again, and the live
     * entries would fill the pages as before.
     */
    private fun canRepackFreeRoom(): Boolean {
        var placedArea = 0L
        var staleArea = 0L
        for (entry in entries.values) {
            if (entry.page < 0) continue
            val area = paddedSize(entry.width).toLong() * paddedSize(entry.height)
            placedArea += area
            if (!isLive(entry)) staleArea += area
        }
        return staleArea > 0 && staleArea >= placedArea * REPACK_MIN_STALE_SHARE
    }

    /** Forgets the entries without a place that were not used for a while; placed ones stay until a repack. */
    private fun pruneEntries() {
        val iterator = entries.values.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            if (entry.page < 0 && !isLive(entry)) iterator.remove()
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun markPending(entry: Entry) {
        if (!entry.isPending) {
            entry.isPending = true
            pending.add(entry as E)
        }
        entry.offeredFrame = -1L
        hasNewPending = true
    }

    /** [index]'s page, or null when the atlas has no such page (any more). */
    fun pageAt(index: Int): Page? = pages.getOrNull(index)

    /** The texture of [page] this frame, new when the resource cache evicted the last one (its entries copy again). */
    fun pageTexture(rc: RenderContext, page: Int): Texture? {
        val p = pages.getOrNull(page) ?: return null
        val cache = rc.renderResourceCache
        (cache[p.key] as? Texture)?.let { return it }
        val texture = PageTexture(pageSize, maxMipLevel)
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
     * Adds every copy not yet confirmed by the GL thread, up to [maxCopiesPerFrame] a frame, and the clears of pages
     * with new contents, to this frame's [DrawableAtlasCopy], drawn before anything else of the frame. Entries already
     * in this frame's drawable are not added twice. A page texture made new here marks its entries pending, which the
     * same loop then adds.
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
            val drawable = frameCopies ?: DrawableAtlasCopy.obtain(rc.getDrawablePool(DrawableAtlasCopy.KEY))
                .also {
                    it.program = rc.getShaderProgram { BasicShaderProgram() }
                    frameCopies = it
                    rc.offerBackgroundDrawable(it)
                }
            if (texture != null) {
                // New contents are cleared whatever happens to the copies: the place must not show an earlier image.
                if (page.clearedEpoch != page.epoch) drawable.addClear(page, texture)
                if (entry.offeredFrame != frame && frameCopyCount < maxCopiesPerFrame) {
                    // An image still loading is offered again by a later frame.
                    val image = sourceImage(rc, entry)
                    if (image != null) {
                        drawable.addCopy(page, texture, entry, image, border)
                        entry.offeredFrame = frame
                        frameCopyCount++
                    }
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

    /** The space an entry of [size] pixels takes: with its border, rounded up to the grid, plus the gap to the next. */
    fun paddedSize(size: Int) = ((size + 2 * border + align - 1) / align) * align + align

    /**
     * A page: a render target with a mipmap chain, generated after each copy ([DrawableAtlasCopy]), sampled up to
     * [maxMipLevel] where the GL context takes `GL_TEXTURE_MAX_LEVEL` (GLES 3, WebGL 2 and desktop GL).
     */
    internal class PageTexture(size: Int, private val maxMipLevel: Int = -1) :
        Texture(size, size, GL_RGBA, GL_UNSIGNED_BYTE, true) {
        override val hasMipMap get() = true

        override fun setTexParameters(dc: DrawContext) {
            super.setTexParameters(dc)
            if (maxMipLevel >= 0 && dc.gl.supportsSizedTextureFormats) {
                dc.gl.texParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAX_LEVEL, maxMipLevel)
            }
        }
    }

    companion object {
        /** Frames an entry stays live after its last use: a repack keeps it. */
        const val LIVE_FRAMES = 120L
        /** Frames before an entry that found no room tries to find a place again. */
        private const val RETRY_FRAMES = 60L
        /** Atlas frames between two repacks at most. */
        const val REPACK_INTERVAL = 60L
        /** The share of the placed area entries no longer live must hold for a repack. */
        const val REPACK_MIN_STALE_SHARE = 0.25
        /** Frames between drops of entries without a place that are not live. */
        private const val PRUNE_PERIOD = 600L
        /** `GL_TEXTURE_MAX_LEVEL`, GLES 3 and WebGL 2. */
        private const val GL_TEXTURE_MAX_LEVEL = 0x813D
    }
}
