package earth.worldwind.render

import earth.worldwind.draw.DrawableAtlasCopy
import earth.worldwind.draw.DrawableQueue
import earth.worldwind.geom.Camera
import earth.worldwind.geom.Sector
import earth.worldwind.globe.Globe
import earth.worldwind.globe.terrain.BasicTerrain
import earth.worldwind.layer.RenderableLayer
import earth.worldwind.render.image.ImageSource
import earth.worldwind.util.kgl.GL_RGBA
import earth.worldwind.util.kgl.GL_UNSIGNED_BYTE
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * Checks [IconAtlas]: an entry is an icon's loaded image, looked up by its image source; images not loaded yet or too
 * large get no place; entries keep a border of repeated edge pixels and the icon grid between them; copies are capped
 * per frame and carry the border; an image evicted from the cache keeps its place while it loads again.
 */
class IconAtlasTest {
    private lateinit var rc: RenderContext
    private val textures = HashMap<ImageSource, Texture>()
    private var retrieved = 0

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

    private fun atlas(pageSize: Int = IconAtlas.PAGE_SIZE, maxPages: Int = IconAtlas.MAX_PAGES, maxCopies: Int = 64) =
        IconAtlas(pageSize, maxPages, maxCopies).also {
            it.iconImage = { _, imageSource, retrieve ->
                if (retrieve) retrieved++
                textures[imageSource]
            }
        }

    private fun icon(name: String, width: Int = 32, height: Int = 32): ImageSource {
        val source = ImageSource.fromUrlString("https://example.invalid/$name.png")
        textures[source] = Texture(width, height, GL_RGBA, GL_UNSIGNED_BYTE)
        return source
    }

    private fun copiesOf(queue: DrawableQueue) =
        (0 until queue.count).mapNotNull { queue.getDrawable(it) as? DrawableAtlasCopy }

    @Test
    fun anEntryHasTheSizeOfTheImageAndIsSharedBySource() {
        val atlas = atlas()
        val source = icon("a", 24, 40)
        val entry = assertNotNull(atlas.image(rc, source))
        assertEquals(24, entry.width)
        assertEquals(40, entry.height)
        assertSame(entry, atlas.image(rc, ImageSource.fromUrlString("https://example.invalid/a.png")), "equal source")
    }

    @Test
    fun anImageNotLoadedYetHasNoEntry() {
        val atlas = atlas()
        val source = ImageSource.fromUrlString("https://example.invalid/loading.png")
        assertNull(atlas.image(rc, source))
        assertEquals(0, atlas.entryCount, "nothing known until the image loads")
        textures[source] = Texture(16, 16, GL_RGBA, GL_UNSIGNED_BYTE)
        assertNotNull(atlas.image(rc, source))
    }

    @Test
    fun anImageLargerThanTheIconLimitKeepsItsOwnTexture() {
        val atlas = atlas()
        val source = icon("large", IconAtlas.MAX_ICON_SIZE + 1, 16)
        assertNull(atlas.image(rc, source))
        assertNull(atlas.image(rc, source))
        assertEquals(1, atlas.entryCount, "remembered as not eligible, without a place")
        assertEquals(0, atlas.pageCount)
        assertNotNull(atlas.image(rc, icon("limit", IconAtlas.MAX_ICON_SIZE, IconAtlas.MAX_ICON_SIZE)))
    }

    @Test
    fun entriesKeepTheirBorderAndTheGridApart() {
        val atlas = atlas(pageSize = 256)
        val entries = (0 until 12).map { assertNotNull(atlas.image(rc, icon("i$it", 17 + it * 3, 30 - it))) }
        val border = IconAtlas.BORDER
        val gap = IconAtlas.ALIGN
        for (e in entries) {
            assertEquals(0, (e.x - border) % gap, "the border starts on the grid: ${e.x}")
            assertEquals(0, (e.y - border) % gap, "the border starts on the grid: ${e.y}")
            assertTrue(e.x - border >= 0 && e.y - border >= 0)
            assertTrue(e.x + e.width + border <= 256 && e.y + e.height + border <= 256)
        }
        for (i in entries.indices) for (j in i + 1 until entries.size) {
            val a = entries[i]
            val b = entries[j]
            if (a.page != b.page) continue
            // Borders included, at least the gap apart.
            val reach = 2 * border + gap
            val apart = a.x + a.width + reach <= b.x || b.x + b.width + reach <= a.x ||
                    a.y + a.height + reach <= b.y || b.y + b.height + reach <= a.y
            assertTrue(apart, "entries $i and $j are too close")
        }
    }

    @Test
    fun copiesCarryTheBorderAndAreCappedPerFrame() {
        val atlas = atlas(maxCopies = 2)
        val queue = nextFrame()
        val entries = (0 until 5).map { assertNotNull(atlas.image(rc, icon("c$it"))) }
        val copy = copiesOf(queue).single()
        assertEquals(2, copy.copyCount, "at most two copies a frame")
        assertEquals(IconAtlas.BORDER, copy.copyBorder(0))
        assertEquals(2, entries.count { atlas.isCopied(rc, it) }, "offered this frame: drawn from the atlas")
        // What the GL thread confirms after drawing the copies; the next frame offers the next two.
        val page = assertNotNull(atlas.pageAt(entries[0].page))
        page.clearedEpoch = page.epoch
        entries.filter { atlas.isCopied(rc, it) }.forEach { it.copiedEpoch = page.epoch }
        val next = nextFrame()
        atlas.beginUse(rc)
        assertEquals(2, copiesOf(next).single().copyCount)
        assertEquals(4, entries.count { atlas.isCopied(rc, it) })
    }

    @Test
    fun anImageEvictedFromTheCacheKeepsItsPlaceWhileItLoadsAgain() {
        val atlas = atlas()
        val source = icon("evicted")
        val entry = assertNotNull(atlas.image(rc, source))
        assertTrue(atlas.isCopied(rc, entry), "offered in this frame")
        // The cache let the image go before the GL thread confirmed the copy; it is loading again.
        textures.remove(source)
        val queue = nextFrame()
        atlas.beginUse(rc)
        assertEquals(0, copiesOf(queue).single().copyCount, "nothing to copy yet")
        assertTrue(retrieved > 0, "the image is retrieved again")
        assertTrue(atlas.isCurrent(entry), "the entry keeps its place")
        assertFalse(atlas.isCopied(rc, entry), "its icons draw from their own textures meanwhile")
        // Loaded again: the next frame copies it.
        textures[source] = Texture(32, 32, GL_RGBA, GL_UNSIGNED_BYTE)
        val again = nextFrame()
        atlas.beginUse(rc)
        assertEquals(1, copiesOf(again).single().copyCount)
        assertTrue(atlas.isCopied(rc, entry))
    }

    @Test
    fun anEvictedPageCopiesItsEntriesAgain() {
        val atlas = atlas()
        val entry = assertNotNull(atlas.image(rc, icon("p")))
        val page = assertNotNull(atlas.pageAt(entry.page))
        val texture = assertNotNull(atlas.pageTexture(rc, entry.page))
        page.clearedEpoch = page.epoch
        entry.copiedEpoch = page.epoch
        nextFrame()
        assertTrue(atlas.isCopied(rc, entry))
        rc.renderResourceCache.remove(page.key)
        val queue = nextFrame()
        val newTexture = assertNotNull(atlas.pageTexture(rc, entry.page))
        assertTrue(newTexture !== texture)
        atlas.beginUse(rc)
        assertEquals(1, copiesOf(queue).single().copyCount, "copied into the new page texture")
    }
}
