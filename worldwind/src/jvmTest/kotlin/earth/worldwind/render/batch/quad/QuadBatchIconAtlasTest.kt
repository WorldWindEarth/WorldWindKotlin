package earth.worldwind.render.batch.quad

import earth.worldwind.draw.DrawableQueue
import earth.worldwind.geom.Angle.Companion.fromDegrees
import earth.worldwind.geom.Camera
import earth.worldwind.geom.Position
import earth.worldwind.geom.Sector
import earth.worldwind.geom.Vec3
import earth.worldwind.globe.Globe
import earth.worldwind.globe.terrain.BasicTerrain
import earth.worldwind.layer.RenderableLayer
import earth.worldwind.render.IconAtlas
import earth.worldwind.render.RenderContext
import earth.worldwind.render.RenderResourceCache
import earth.worldwind.render.Texture
import earth.worldwind.render.image.ImageSource
import earth.worldwind.shape.Placemark
import earth.worldwind.shape.PlacemarkAttributes
import earth.worldwind.util.kgl.GL_RGBA
import earth.worldwind.util.kgl.GL_UNSIGNED_BYTE
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * Checks that a [QuadBatch] draws icons of different images from the window's icon atlas: one run per atlas page and
 * mode once their images are copied there, icons drawn from their own textures until then, quads written again when
 * the atlas moves their images, and their own textures again when the atlas cannot copy them.
 */
class QuadBatchIconAtlasTest {
    private lateinit var rc: RenderContext
    private lateinit var queue: DrawableQueue

    @BeforeTest
    fun setUp() {
        val globe = Globe()
        rc = RenderContext()
        rc.isOitAvailable = true
        rc.globe = globe
        rc.globeState = globe.state
        rc.camera = Camera()
        rc.viewport.set(0, 0, 1000, 1000)
        rc.terrain = BasicTerrain(emptyList(), Sector(), null)
        rc.renderResourceCache = RenderResourceCache()
        rc.currentLayer = RenderableLayer()
        globe.geographicToCartesian(fromDegrees(50.45), fromDegrees(30.52), 1.0e6, rc.cameraPoint)
    }

    /** An icon image already loaded into the resource cache, as the individual path would have it. */
    private fun loadedImage(name: String, size: Int = 32): ImageSource {
        val source = ImageSource.fromUrlString("https://example.invalid/$name.png")
        val texture = Texture(size, size, GL_RGBA, GL_UNSIGNED_BYTE)
        rc.renderResourceCache.put(source, texture, texture.byteCount)
        return source
    }

    private fun placemarks(images: List<ImageSource>) = images.mapIndexed { i, image ->
        Placemark(Position.fromDegrees(50.45 + i * 1.0e-3, 30.52, 0.0)).apply {
            attributes = PlacemarkAttributes.createWithImage(image)
        }
    }

    /** One frame of [placemarks]; returns the queued opaque batch drawable. */
    private fun frame(cells: QuadCells, batch: QuadBatch, placemarks: List<Placemark>): DrawableQuadBatch? {
        queue = DrawableQueue()
        rc.drawableQueue = queue
        cells.beginFrame(rc)
        batch.beginFrame(rc)
        for (placemark in placemarks) {
            batch.resolvePlacePoint(rc, placemark, Vec3())
            if (batch.reuseFrameState(rc, placemark)) continue
            batch.update(rc, placemark, placemark.attributes)
            batch.recordFrameState(rc, placemark, QuadBatch.LOD_BATCHED)
        }
        batch.endFrame(rc)
        return (0 until queue.count).mapNotNull { queue.getDrawable(it) as? DrawableQuadBatch }
            .firstOrNull { it.alphaPass == DrawableQuadBatch.ALPHA_PASS_OPAQUE }
    }

    private fun setUpBatch(): Pair<QuadCells, QuadBatch> {
        val cells = QuadCells()
        return cells to QuadBatch(cells, null)
    }

    /** What the GL thread confirms after drawing the frame's atlas copies. */
    private fun confirmCopies(placemarks: List<Placemark>, cells: QuadCells) {
        val atlas = rc.iconAtlas
        for (placemark in placemarks) {
            val entry = cells.slotOf(placemark)?.atlasEntry ?: continue
            val page = assertNotNull(atlas.pageAt(entry.page))
            page.clearedEpoch = page.epoch
            entry.copiedEpoch = page.epoch
        }
    }

    @Test
    fun iconsOfDifferentImagesShareOneRunPerPage() {
        val (cells, batch) = setUpBatch()
        val placemarks = placemarks((0 until 20).map { loadedImage("icon$it") })
        val drawable = assertNotNull(frame(cells, batch, placemarks))
        assertEquals(1, drawable.segmentCount, "one draw for 20 images")
        assertEquals(20, drawable.segmentSize(0))
        assertTrue(drawable.isAtlasSegment(0))
        val page = assertNotNull(drawable.segmentPage(0), "drawn against its page's current contents")
        assertSame(rc.iconAtlas.pageAt(0), page)
        assertEquals(page.epoch, drawable.segmentPageEpoch(0))
        // The GL thread has not cleared the page yet: the draw skips the icons, which would show garbage.
        assertFalse(page.isCleared(drawable.segmentPageEpoch(0)))
        page.clearedEpoch = page.epoch
        assertTrue(page.isCleared(drawable.segmentPageEpoch(0)))
        for (placemark in placemarks) {
            val slot = assertNotNull(cells.slotOf(placemark))
            assertNotNull(slot.atlasEntry)
            assertTrue(slot.run!!.isAtlas)
            assertFalse(slot.isAtlasPending)
        }
    }

    @Test
    fun withoutTheAtlasEveryImageHasItsOwnRun() {
        val (cells, batch) = setUpBatch()
        cells.isIconAtlasEnabled = false
        val placemarks = placemarks((0 until 5).map { loadedImage("own$it") })
        val drawable = assertNotNull(frame(cells, batch, placemarks))
        assertEquals(5, drawable.segmentCount)
        assertFalse((0 until 5).any { drawable.isAtlasSegment(it) })
    }

    @Test
    fun iconsWaitOnTheirOwnTexturesUntilTheirCopyIsOffered() {
        val (cells, batch) = setUpBatch()
        val count = IconAtlas.MAX_COPIES_PER_FRAME + 6
        val placemarks = placemarks((0 until count).map { loadedImage("wait$it") })
        val drawable = assertNotNull(frame(cells, batch, placemarks))
        assertTrue(drawable.isAtlasSegment(0))
        assertEquals(IconAtlas.MAX_COPIES_PER_FRAME, drawable.segmentSize(0), "the copies this frame allows")
        assertEquals(1 + 6, drawable.segmentCount, "the others draw from their own textures")
        val waiting = placemarks.map { assertNotNull(cells.slotOf(it)) }.filter { it.isAtlasPending }
        assertEquals(6, waiting.size)
        assertTrue(waiting.all { it.atlasEntry == null && it.run!!.imageSource != null })
        // Copies confirmed: the next frame copies the rest, and every icon joins the atlas run.
        confirmCopies(placemarks, cells)
        val next = assertNotNull(frame(cells, batch, placemarks))
        assertEquals(1, next.segmentCount)
        assertEquals(count, next.segmentSize(0))
    }

    @Test
    fun aRepackWritesTheIconsAgain() {
        val (cells, batch) = setUpBatch()
        val placemarks = placemarks((0 until 3).map { loadedImage("repack$it") })
        frame(cells, batch, placemarks)
        confirmCopies(placemarks, cells)
        val slot = assertNotNull(cells.slotOf(placemarks[0]))
        val before = assertNotNull(slot.atlasEntry)
        val layout = slot.atlasLayout
        rc.iconAtlas.clear() // every place is gone, as after a repack that dropped them
        assertFalse(batch.reuseFrameState(rc, placemarks[0]), "a place not current is looked up again")
        val drawable = assertNotNull(frame(cells, batch, placemarks))
        val after = assertNotNull(slot.atlasEntry)
        assertNotSame(before, after)
        assertTrue(rc.iconAtlas.isCurrent(after))
        assertTrue(slot.atlasLayout != layout, "written for the new layout")
        assertEquals(3, drawable.segmentSize(0))
    }

    @Test
    fun anIconWhoseCopyIsLostDrawsFromItsOwnTextureAgain() {
        val (cells, batch) = setUpBatch()
        val placemarks = placemarks(listOf(loadedImage("lost")))
        frame(cells, batch, placemarks)
        confirmCopies(placemarks, cells)
        val slot = assertNotNull(cells.slotOf(placemarks[0]))
        val entry = assertNotNull(slot.atlasEntry)
        // The page texture is evicted, and the image cannot be had to copy again this frame.
        rc.iconAtlas.iconImage = { _, _, retrieve -> if (retrieve) null else rc.getTexture(entry.imageSource, null, false) }
        rc.renderResourceCache.remove(assertNotNull(rc.iconAtlas.pageAt(entry.page)).key)
        val drawable = assertNotNull(frame(cells, batch, placemarks))
        assertNull(slot.atlasEntry)
        assertTrue(slot.isAtlasPending, "back on its own texture until copied again")
        assertFalse(drawable.isAtlasSegment(0))
        assertTrue(rc.iconAtlas.isCurrent(entry), "the entry keeps its place")
    }
}
