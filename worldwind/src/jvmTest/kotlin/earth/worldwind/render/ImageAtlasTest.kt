package earth.worldwind.render

import earth.worldwind.draw.DrawableAtlasCopy
import earth.worldwind.draw.DrawableQueue
import earth.worldwind.geom.Camera
import earth.worldwind.geom.Sector
import earth.worldwind.globe.Globe
import earth.worldwind.globe.terrain.BasicTerrain
import earth.worldwind.layer.RenderableLayer
import earth.worldwind.util.kgl.GL_RGBA
import earth.worldwind.util.kgl.GL_UNSIGNED_BYTE
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * Checks what [ImageAtlas] does for every kind of entry: entries never overlap and stay on the mipmap grid; an image
 * larger than a page is refused; copies are offered once per frame until confirmed; a repack keeps live entries only,
 * only when it frees a worthwhile share of room, at most once per interval, and drops the pages it empties.
 */
class ImageAtlasTest {
    private lateinit var rc: RenderContext

    /** An atlas of images of given sizes, looked up by name, without borders. */
    private class TestAtlas(pageSize: Int, maxPages: Int) :
        ImageAtlas<ImageAtlas.Entry>(pageSize, maxPages, ALIGN, 0, -1, Int.MAX_VALUE) {
        fun image(rc: RenderContext, name: String, width: Int = 40, height: Int = 16): Entry? {
            beginUse(rc)
            val entry = find(name) ?: Entry(name, width, height).also { add(it) }
            return use(rc, entry)
        }

        fun peek(name: String) = find(name)

        override fun sourceImage(rc: RenderContext, entry: Entry) =
            Texture(entry.width, entry.height, GL_RGBA, GL_UNSIGNED_BYTE)

        companion object {
            const val ALIGN = 8
        }
    }

    @BeforeTest
    fun setUp() {
        val globe = Globe()
        rc = RenderContext()
        rc.globe = globe
        rc.globeState = globe.state
        rc.camera = Camera()
        rc.viewport.set(0, 0, 1000, 1000)
        rc.terrain = BasicTerrain(emptyList(), Sector(), null)
        rc.renderResourceCache = RenderResourceCache()
        rc.currentLayer = RenderableLayer()
        nextFrame()
    }

    private fun nextFrame(): DrawableQueue = DrawableQueue().also { rc.drawableQueue = it }

    private fun copiesOf(queue: DrawableQueue) =
        (0 until queue.count).mapNotNull { queue.getDrawable(it) as? DrawableAtlasCopy }

    private fun assertDisjoint(entries: Collection<ImageAtlas.Entry>, pageSize: Int) {
        val gap = TestAtlas.ALIGN
        val list = entries.toList()
        for (e in list) {
            assertTrue(e.page >= 0)
            assertTrue(e.x >= 0 && e.y >= 0 && e.x + e.width <= pageSize && e.y + e.height <= pageSize, "inside")
            assertTrue(e.x % gap == 0 && e.y % gap == 0, "on the mipmap grid: ${e.x}, ${e.y}")
        }
        for (i in list.indices) for (j in i + 1 until list.size) {
            val a = list[i]
            val b = list[j]
            if (a.page != b.page) continue
            val apart = a.x + a.width + gap <= b.x || b.x + b.width + gap <= a.x ||
                    a.y + a.height + gap <= b.y || b.y + b.height + gap <= a.y
            assertTrue(apart, "'${a.key}' and '${b.key}' are too close")
        }
    }

    @Test
    fun entriesDoNotOverlap() {
        val atlas = TestAtlas(pageSize = 256, maxPages = 4)
        val sizes = listOf(70 to 18, 64 to 18, 80 to 18, 96 to 20, 75 to 16, 60 to 34, 8 to 16, 9 to 16, 200 to 40, 30 to 30)
        val entries = sizes.mapIndexed { i, (w, h) -> assertNotNull(atlas.image(rc, "e$i", w, h)) }
        assertDisjoint(entries, 256)
    }

    @Test
    fun anImageLargerThanAPageIsRefused() {
        val atlas = TestAtlas(pageSize = 64, maxPages = 1)
        assertNull(atlas.image(rc, "wide", width = 300))
    }

    @Test
    fun copiesAreOfferedOncePerFrame() {
        val atlas = TestAtlas(pageSize = 256, maxPages = 1)
        val queue = nextFrame()
        atlas.image(rc, "first")
        atlas.image(rc, "second")
        atlas.flushCopies(rc)
        val copies = copiesOf(queue)
        assertEquals(1, copies.size, "one copy drawable, appended to by the second image")
        assertEquals(2, copies.single().copyCount)
        // Not confirmed by the GL thread: the next frame offers the copies again.
        val next = nextFrame()
        atlas.image(rc, "first")
        assertEquals(1, copiesOf(next).size)
    }

    @Test
    fun aClearedPageWithCopiedEntriesOffersNothing() {
        val atlas = TestAtlas(pageSize = 256, maxPages = 1)
        val entry = assertNotNull(atlas.image(rc, "done"))
        val page = assertNotNull(atlas.pageAt(entry.page))
        // What the GL thread confirms after drawing the copy drawable.
        page.clearedEpoch = page.epoch
        entry.copiedEpoch = page.epoch
        val queue = nextFrame()
        atlas.beginUse(rc)
        assertTrue(copiesOf(queue).isEmpty())
        assertTrue(atlas.isCurrent(entry))
    }

    @Test
    fun findingAnEntryDoesNotUseIt() {
        val atlas = TestAtlas(pageSize = 256, maxPages = 1)
        assertNull(atlas.peek("peek"))
        val entry = assertNotNull(atlas.image(rc, "peek"))
        val used = entry.lastUsedFrame
        repeat(3) { nextFrame(); atlas.beginUse(rc) }
        assertSame(entry, atlas.peek("peek"))
        assertEquals(used, entry.lastUsedFrame)
    }

    /** Fills [atlas] with entries named [prefix] and a number until one finds no room; returns the placed ones. */
    private fun fill(atlas: TestAtlas, prefix: String): List<ImageAtlas.Entry> {
        val placed = ArrayList<ImageAtlas.Entry>()
        for (i in 0 until 1000) placed.add(atlas.image(rc, "$prefix$i") ?: break)
        return placed
    }

    /** Advances [frames] frames, using [entries] in each so that they stay live. */
    private fun frames(atlas: TestAtlas, frames: Long, entries: List<ImageAtlas.Entry> = emptyList()) =
        repeat(frames.toInt()) {
            nextFrame()
            atlas.beginUse(rc)
            for (entry in entries) atlas.image(rc, entry.key as String)
        }

    @Test
    fun aRepackKeepsLiveEntriesOnly() {
        val atlas = TestAtlas(pageSize = 128, maxPages = 1)
        // A full page left unused: every entry goes stale.
        val old = fill(atlas, "Q")
        assertTrue(old.size > 1)
        frames(atlas, ImageAtlas.LIVE_FRAMES + 2)
        val before = atlas.layout
        // The entry that found no room when the page filled.
        val live = assertNotNull(atlas.image(rc, "Q${old.size}"), "placed after a repack")
        assertNotEquals(before, atlas.layout, "the page was full, and was repacked")
        assertTrue(atlas.isCurrent(live), "a live entry keeps a place")
        assertTrue(old.none { atlas.isCurrent(it) }, "dead entries lose their place")
    }

    @Test
    fun aFullAtlasOfLiveEntriesIsNotRepacked() {
        val atlas = TestAtlas(pageSize = 128, maxPages = 1)
        val live = fill(atlas, "L")
        frames(atlas, ImageAtlas.REPACK_INTERVAL + 2, live)
        val before = atlas.layout
        // A repack would free nothing: the new entry is refused, and the others keep their places.
        assertNull(atlas.image(rc, "new"))
        assertEquals(before, atlas.layout, "not repacked")
        assertTrue(live.all { atlas.isCurrent(it) })
    }

    @Test
    fun aRepackWaitsForAWorthwhileShareOfStaleEntries() {
        val atlas = TestAtlas(pageSize = 128, maxPages = 1)
        val entries = fill(atlas, "L")
        assertTrue(entries.size >= 5)
        // One entry in five goes stale: less than the share a repack needs.
        val live = entries.filterIndexed { i, _ -> i % 5 != 0 }
        frames(atlas, ImageAtlas.LIVE_FRAMES + 2, live)
        val before = atlas.layout
        assertNull(atlas.image(rc, "new"))
        assertEquals(before, atlas.layout, "not repacked for so little room")
        assertTrue(live.all { atlas.isCurrent(it) })
    }

    @Test
    fun repacksAreSpacedAndDropThePagesTheyEmpty() {
        val atlas = TestAtlas(pageSize = 256, maxPages = 2)
        val names = (0 until 1000).map { "W$it" }.iterator()
        // Fill both pages within one frame: the first image without room repacks, which frees nothing (all live).
        var failed = false
        while (names.hasNext() && !failed) failed = atlas.image(rc, names.next(), 60, 48) == null
        assertTrue(failed, "the pages filled up")
        assertEquals(2, atlas.pageCount)
        val afterRepack = atlas.layout
        assertNull(atlas.image(rc, names.next(), 60, 48))
        assertEquals(afterRepack, atlas.layout, "no second repack within the interval")
        // Later, with every earlier entry dead, the next image without room repacks and empties the second page.
        repeat(ImageAtlas.LIVE_FRAMES.toInt() + 2) { nextFrame(); atlas.beginUse(rc) }
        assertNotNull(atlas.image(rc, names.next(), 60, 48))
        assertNotEquals(afterRepack, atlas.layout, "repacked")
        assertEquals(1, atlas.pageCount, "the emptied page is dropped")
    }
}
