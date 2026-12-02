package earth.worldwind.render

import earth.worldwind.draw.DrawableGlyphAtlasCopy
import earth.worldwind.draw.DrawableQueue
import earth.worldwind.geom.Camera
import earth.worldwind.geom.Offset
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
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * Checks [GlyphAtlas] with the desktop [GlyphRasterizer]: a layout's text image size equals the one [TextRenderer]
 * renders, glyphs are shared whatever the colors, never overlap and stay on the mipmap grid, shaped text is refused,
 * copies are offered once per frame, and a repack keeps the glyphs of live layouts only.
 */
class GlyphAtlasTest {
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

    private fun nextFrame(): DrawableQueue = DrawableQueue().also { rc.drawableQueue = it }

    private fun atlas(pageSize: Int = GlyphAtlas.PAGE_SIZE, maxPages: Int = GlyphAtlas.MAX_PAGES) =
        GlyphAtlas(GlyphRasterizer(rc), pageSize, maxPages)

    private fun entriesOf(layout: TextLayout) = (0 until layout.glyphCount).map { layout.entries[it]!! }

    private fun assertDisjoint(entries: Collection<GlyphAtlas.Entry>, pageSize: Int) {
        val gap = GlyphAtlas.ALIGN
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
            assertTrue(apart, "glyphs '${a.key.glyph}' and '${b.key.glyph}' are too close")
        }
    }

    @Test
    fun theLayoutHasTheSizeOfTheTextImage() {
        val atlas = atlas()
        val cases = listOf(
            TextAttributes(),
            TextAttributes().apply { isOutlineEnabled = false },
            TextAttributes().apply { outlineWidth = 6f },
            TextAttributes().apply { textOffset = Offset.center() },
        )
        for (attributes in cases) for (text in listOf("Label", "Київ 42", "two\nlines here", "a")) {
            val layout = assertNotNull(atlas.layout(rc, text, attributes))
            val image = assertNotNull(rc.getText(text, attributes))
            assertEquals(image.width, layout.width, "width of '$text'")
            assertEquals(image.height, layout.height, "height of '$text'")
            // Every glyph quad lies within its text image, give or take the outline and the glyph padding.
            val slack = attributes.outlineWidth + 4
            for (i in 0 until layout.glyphCount) {
                val entry = layout.entries[i]!!
                assertTrue(layout.quadX[i] >= -slack && layout.quadX[i] + entry.width <= layout.width + slack)
                assertTrue(layout.quadY[i] >= -slack && layout.quadY[i] + entry.height <= layout.height + slack)
            }
        }
    }

    @Test
    fun blanksTakeNoGlyph() {
        val layout = assertNotNull(atlas().layout(rc, "A B\nC", TextAttributes()))
        assertEquals(3, layout.glyphCount)
        assertEquals(listOf("A", "B", "C"), (0 until 3).map { layout.glyphs[it] })
        assertTrue(layout.anchorY[2] > layout.anchorY[0], "the second line sits below the first")
    }

    @Test
    fun glyphsAreSharedWhateverTheColors() {
        val atlas = atlas()
        val white = TextAttributes()
        val red = TextAttributes().apply {
            textColor = Color(1f, 0f, 0f, 1f)
            outlineColor = Color(0f, 0f, 1f, 1f)
        }
        val ab = assertNotNull(atlas.layout(rc, "AB", white))
        val ba = assertNotNull(atlas.layout(rc, "BA", red))
        assertSame(ab.entries[0], ba.entries[1])
        assertSame(ab.entries[1], ba.entries[0])
        val thin = assertNotNull(atlas.layout(rc, "A", TextAttributes().apply { outlineWidth = 1f }))
        assertNotEquals(ab.entries[0], thin.entries[0], "another outline width is another glyph")
    }

    @Test
    fun glyphsDoNotOverlap() {
        val atlas = atlas(pageSize = 256, maxPages = 4)
        val entries = HashSet<GlyphAtlas.Entry>()
        for (text in listOf("The quick brown fox", "jumps over the lazy dog", "0123456789", "ЖЩЮЯ їєґ")) {
            entries += entriesOf(assertNotNull(atlas.layout(rc, text, TextAttributes())))
        }
        assertDisjoint(entries, 256)
    }

    @Test
    fun shapedTextIsRefused() {
        val atlas = atlas()
        assertNull(atlas.layout(rc, "مرحبا", TextAttributes()), "Arabic needs shaping")
        assertNull(atlas.layout(rc, "ok 😀", TextAttributes()), "an emoji is a surrogate pair")
        assertNull(atlas.layout(rc, "é", TextAttributes()), "a combining mark")
        assertNotNull(atlas.layout(rc, "Харків", TextAttributes()))
    }

    @Test
    fun aTextNotLaidOutYetIsPendingWithoutCreate() {
        val atlas = atlas()
        assertSame(GlyphAtlas.PENDING, atlas.layout(rc, "far away", TextAttributes(), create = false))
        val layout = assertNotNull(atlas.layout(rc, "far away", TextAttributes()))
        assertSame(layout, atlas.layout(rc, "far away", TextAttributes(), create = false))
    }

    @Test
    fun copiesAreOfferedOncePerFrame() {
        val atlas = atlas()
        val queue = nextFrame()
        atlas.layout(rc, "first", TextAttributes())
        atlas.layout(rc, "second", TextAttributes())
        atlas.flushCopies(rc)
        val copies = (0 until queue.count).count { queue.getDrawable(it) is DrawableGlyphAtlasCopy }
        assertEquals(1, copies, "one copy drawable, appended to by the second layout")
        // Not confirmed by the GL thread: the next frame offers the copies again.
        val next = nextFrame()
        atlas.layout(rc, "first", TextAttributes())
        assertEquals(1, (0 until next.count).count { next.getDrawable(it) is DrawableGlyphAtlasCopy })
    }

    @Test
    fun aRepackKeepsTheGlyphsOfLiveLayoutsOnly() {
        // 64 px pages, one page: a few glyphs fill it.
        val atlas = atlas(pageSize = 128, maxPages = 1)
        val attributes = TextAttributes()
        val old = assertNotNull(atlas.layout(rc, "QW", attributes))
        repeat(GlyphAtlas.LIVE_FRAMES.toInt() + 2) { nextFrame(); atlas.beginUse(rc) }
        val live = assertNotNull(atlas.layout(rc, "ER", attributes))
        val before = atlas.layout
        var placed = 0
        for (c in "TYUIOPASDFGHJKLZXCVBNM") {
            if (atlas.layout(rc, c.toString(), attributes) != null) placed++
            if (atlas.layout != before) break
        }
        assertTrue(placed > 0)
        assertNotEquals(before, atlas.layout, "the page filled up and was repacked")
        assertTrue(entriesOf(live).all { it.page >= 0 }, "a live layout keeps its glyphs")
        assertTrue(entriesOf(old).any { it.page < 0 } || !atlas.isCurrent(old), "a dead layout loses its places")
    }

    @Test
    fun repacksAreSpacedAndDropThePagesTheyEmpty() {
        val atlas = atlas(pageSize = 256, maxPages = 2)
        val attributes = TextAttributes().apply { font = Font("Arial", FontWeight.BOLD, 40) }
        val keys = ("ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789").map { it.toString() }.iterator()
        // Fill both pages within one frame: the first glyph without room repacks, which frees nothing (all live).
        var failed = false
        while (keys.hasNext() && !failed) failed = atlas.layout(rc, keys.next(), attributes) == null
        assertTrue(failed, "the pages filled up")
        assertEquals(2, atlas.pageCount)
        val afterRepack = atlas.layout
        assertEquals(null, atlas.layout(rc, keys.next(), attributes))
        assertEquals(afterRepack, atlas.layout, "no second repack within the interval: the label draws its text image")
        // Later, with every earlier layout dead, the next glyph without room repacks and empties the second page.
        repeat(GlyphAtlas.LIVE_FRAMES.toInt() + 2) { nextFrame(); atlas.beginUse(rc) }
        assertNotNull(atlas.layout(rc, keys.next(), attributes))
        assertNotEquals(afterRepack, atlas.layout, "repacked")
        assertEquals(1, atlas.pageCount, "the emptied page is dropped")
    }
}
