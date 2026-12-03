package earth.worldwind.render

import earth.worldwind.draw.DrawableLabelAtlasCopy
import earth.worldwind.draw.DrawableQueue
import earth.worldwind.geom.Camera
import earth.worldwind.geom.Sector
import earth.worldwind.globe.Globe
import earth.worldwind.globe.terrain.BasicTerrain
import earth.worldwind.layer.RenderableLayer
import earth.worldwind.shape.TextAttributes
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * Checks [LabelAtlas]: an entry is the label's text image, as the individual path renders it, shaped text included;
 * labels of the same text and look share an entry, other colors make another; entries never overlap and stay on the
 * mipmap grid; copies are offered once per frame; a repack keeps live entries only, at most once per interval.
 */
class LabelAtlasTest {
    private lateinit var rc: RenderContext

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

    private fun nextFrame(): DrawableQueue = DrawableQueue().also {
        rc.drawableQueue = it

    }

    private fun atlas(pageSize: Int = LabelAtlas.PAGE_SIZE, maxPages: Int = LabelAtlas.MAX_PAGES) =
        LabelAtlas(pageSize, maxPages)

    private fun assertDisjoint(entries: Collection<LabelAtlas.Entry>, pageSize: Int) {
        val gap = LabelAtlas.ALIGN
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
            assertTrue(apart, "'${a.text}' and '${b.text}' are too close")
        }
    }

    @Test
    fun anEntryHasTheSizeOfTheTextImage() {
        val atlas = atlas()
        val cases = listOf(
            TextAttributes(),
            TextAttributes().apply { isOutlineEnabled = false },
            TextAttributes().apply { outlineWidth = 6f },
        )
        for (attributes in cases) for (text in listOf("Label", "Київ 42", "two\nlines here", "a", "مرحبا", "ok 😀")) {
            val entry = assertNotNull(atlas.image(rc, text, attributes), "'$text' has a place")
            val image = assertNotNull(rc.getText(text, attributes))
            assertEquals(image.width, entry.width, "width of '$text'")
            assertEquals(image.height, entry.height, "height of '$text'")
        }
    }

    @Test
    fun theSameTextAndLookShareAnEntry() {
        val atlas = atlas()
        val white = TextAttributes()
        val a = assertNotNull(atlas.image(rc, "Kyiv", white))
        assertSame(a, atlas.image(rc, "Kyiv", TextAttributes()), "equal attributes, another object")
        val red = TextAttributes().apply { textColor = Color(1f, 0f, 0f, 1f) }
        assertNotSame(a, atlas.image(rc, "Kyiv", red), "another color is another image")
        val thin = TextAttributes().apply { outlineWidth = 1f }
        assertNotSame(a, atlas.image(rc, "Kyiv", thin), "another outline width is another image")
        val noOutline = TextAttributes().apply { isOutlineEnabled = false }
        val noOutlineRed = TextAttributes().apply { isOutlineEnabled = false; outlineColor = Color(1f, 0f, 0f, 1f) }
        assertSame(
            atlas.image(rc, "Kyiv", noOutline), atlas.image(rc, "Kyiv", noOutlineRed),
            "the outline color of a text without an outline does not matter"
        )
        // The entry keeps its own copy of the attributes: changing the caller's does not change the key's text image.
        white.textColor.set(0f, 1f, 0f, 1f)
        assertEquals(1f, a.attributes.textColor.red)
    }

    @Test
    fun entriesDoNotOverlap() {
        val atlas = atlas(pageSize = 256, maxPages = 4)
        val entries = HashSet<LabelAtlas.Entry>()
        for (text in listOf("The quick", "brown fox", "jumps over", "the lazy dog", "0123456789", "ЖЩЮЯ їєґ", "a", "b")) {
            entries += assertNotNull(atlas.image(rc, text, TextAttributes()))
        }
        assertDisjoint(entries, 256)
    }

    @Test
    fun anImageLargerThanAPageIsRefused() {
        val atlas = atlas(pageSize = 64, maxPages = 1)
        assertNull(atlas.image(rc, "a label far wider than the page", TextAttributes()))
    }

    @Test
    fun aTextNotRenderedYetIsPendingWithoutCreate() {
        val atlas = atlas()
        assertSame(LabelAtlas.PENDING, atlas.image(rc, "far away", TextAttributes(), create = false))
        val entry = assertNotNull(atlas.image(rc, "far away", TextAttributes()))
        assertSame(entry, atlas.image(rc, "far away", TextAttributes(), create = false))
    }

    @Test
    fun copiesAreOfferedOncePerFrame() {
        val atlas = atlas()
        val queue = nextFrame()
        atlas.image(rc, "first", TextAttributes())
        atlas.image(rc, "second", TextAttributes())
        atlas.flushCopies(rc)
        val copies = (0 until queue.count).mapNotNull { queue.getDrawable(it) as? DrawableLabelAtlasCopy }
        assertEquals(1, copies.size, "one copy drawable, appended to by the second image")
        assertEquals(2, copies.single().copyCount)
        // Not confirmed by the GL thread: the next frame offers the copies again.
        val next = nextFrame()
        atlas.image(rc, "first", TextAttributes())
        assertEquals(1, (0 until next.count).count { next.getDrawable(it) is DrawableLabelAtlasCopy })
    }

    @Test
    fun aRepackKeepsLiveEntriesOnly() {
        val atlas = atlas(pageSize = 128, maxPages = 1)
        val attributes = TextAttributes()
        val old = assertNotNull(atlas.image(rc, "QW", attributes))
        repeat(LabelAtlas.LIVE_FRAMES.toInt() + 2) { nextFrame(); atlas.beginUse(rc) }
        val live = assertNotNull(atlas.image(rc, "ER", attributes))
        val before = atlas.layout
        var placed = 0
        for (i in 0 until 200) {
            if (atlas.image(rc, "T$i", attributes) != null) placed++
            if (atlas.layout != before) break
        }
        assertTrue(placed > 0)
        assertNotEquals(before, atlas.layout, "the page filled up and was repacked")
        assertTrue(atlas.isCurrent(live), "a live entry keeps a place")
        assertTrue(!atlas.isCurrent(old), "a dead entry loses its place")
    }

    @Test
    fun repacksAreSpacedAndDropThePagesTheyEmpty() {
        val atlas = atlas(pageSize = 256, maxPages = 2)
        val attributes = TextAttributes().apply { font = Font("Arial", FontWeight.BOLD, 40) }
        val keys = (0 until 1000).map { "W$it" }.iterator()
        // Fill both pages within one frame: the first image without room repacks, which frees nothing (all live).
        var failed = false
        while (keys.hasNext() && !failed) failed = atlas.image(rc, keys.next(), attributes) == null
        assertTrue(failed, "the pages filled up")
        assertEquals(2, atlas.pageCount)
        val afterRepack = atlas.layout
        assertEquals(null, atlas.image(rc, keys.next(), attributes))
        assertEquals(afterRepack, atlas.layout, "no second repack within the interval: the label is drawn individually")
        // Later, with every earlier entry dead, the next image without room repacks and empties the second page.
        repeat(LabelAtlas.LIVE_FRAMES.toInt() + 2) { nextFrame(); atlas.beginUse(rc) }
        assertNotNull(atlas.image(rc, keys.next(), attributes))
        assertNotEquals(afterRepack, atlas.layout, "repacked")
        assertEquals(1, atlas.pageCount, "the emptied page is dropped")
    }
}
