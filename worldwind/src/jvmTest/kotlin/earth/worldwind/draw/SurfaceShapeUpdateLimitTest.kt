package earth.worldwind.draw

import earth.worldwind.WorldWind
import earth.worldwind.geom.Sector
import earth.worldwind.geom.Vec3
import earth.worldwind.globe.Globe
import earth.worldwind.render.Texture
import earth.worldwind.render.program.TriangleShaderProgram
import earth.worldwind.util.BasicPool
import earth.worldwind.util.kgl.*
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Draws surface shapes over several terrain tiles with a stub GL and checks which tiles each frame updates. */
class SurfaceShapeUpdateLimitTest {
    private val gl = mockk<Kgl>(relaxed = true) {
        every { createFramebuffer() } returns KglFramebuffer(1)
        every { createTexture() } returns KglTexture(1)
        every { checkFramebufferStatus(any()) } returns GL_FRAMEBUFFER_COMPLETE
    }
    private val program = mockk<TriangleShaderProgram>(relaxed = true) { every { useProgram(any()) } returns true }
    private val dc = DrawContext(gl).apply { maxSurfaceShapeUpdates = 2 }
    private val tiles = List(5) { Sector.fromDegrees(0.0, it * 10.0, 1.0, 1.0) }
    private val terrain = tiles.map { tile ->
        mockk<DrawableTerrain>(relaxed = true) {
            every { sector } returns tile
            every { offset } returns Globe.Offset.Center
            every { vertexOrigin } returns Vec3()
        }
    }
    /** The indices of the tiles in view. */
    private var visible = tiles.indices.toList()
    private val listener = mockk<WorldWind.EventListener>(relaxed = true)

    @BeforeTest
    fun listen() = WorldWind.addListener(listener)

    @AfterTest
    fun stopListening() = WorldWind.removeListener(listener)

    private class Shape(val sector: Sector, val version: Int)

    private fun wholeTiles(version: Int) = tiles.map { Shape(it, version) }

    /** A [side] by [side] grid of shapes on every tile, with gaps between them. */
    private fun grid(side: Int, version: Int) = tiles.flatMap { tile ->
        List(side * side) { i ->
            val lat = tile.minLatitude.inDegrees + (i / side + 0.1) / side
            val lon = tile.minLongitude.inDegrees + (i % side + 0.1) / side
            Shape(Sector.fromDegrees(lat, lon, 0.8 / side, 0.8 / side), version)
        }
    }

    private fun textures(batch: Int = 0): List<Texture?> =
        tiles.map { dc.surfaceShapeTiles[DrawableSurfaceShape.tileKey(it, Globe.Offset.Center, 0, batch)]?.texture }

    /** Draws a frame of [shapes] and returns the indices of the tiles whose texture it replaced. */
    private fun frame(shapes: List<Shape>, isDynamic: Boolean = false) = batches(shapes, isDynamic = isDynamic)[0]

    /**
     * Draws a frame of [batches] of shapes, with another drawable between them, and returns for each the indices of
     * the tiles whose texture it replaced.
     */
    private fun batches(vararg batches: List<Shape>, isDynamic: Boolean = false): List<List<Int>> {
        val before = batches.indices.map { textures(it) }
        dc.reset()
        dc.drawableTerrain = DrawableQueue().apply {
            for (i in visible) offerDrawable(terrain[i], DrawableGroup.SURFACE, i.toDouble())
        }
        dc.drawableQueue = DrawableQueue().apply {
            for (shapes in batches) {
                for (shape in shapes) {
                    val drawable = DrawableSurfaceShape.obtain(BasicPool())
                    drawable.sector.copy(shape.sector)
                    drawable.version = shape.version
                    drawable.isDynamic = isDynamic
                    drawable.drawState.program = program
                    offerDrawable(drawable, DrawableGroup.SURFACE, 0.0)
                }
                offerDrawable(mockk<Drawable>(relaxed = true), DrawableGroup.SURFACE, 0.0)
            }
        }
        while (true) dc.pollDrawable()?.draw(dc) ?: break
        return batches.indices.map { batch ->
            val after = textures(batch)
            tiles.indices.filter { after[it] !== before[batch][it] }
        }
    }

    @Test
    fun tilesWithoutATextureAreAllDrawnAtOnce() {
        assertEquals(listOf(0, 1, 2, 3, 4), frame(wholeTiles(1)))
        verify(exactly = 0) { listener.requestRedraw() }
    }

    @Test
    fun changedTilesAreUpdatedAFewAFrameUntilAllAre() {
        frame(wholeTiles(1))

        assertEquals(listOf(0, 1), frame(wholeTiles(2)))
        assertEquals(listOf(2, 3), frame(wholeTiles(2)))
        verify(exactly = 2) { listener.requestRedraw() }
        assertEquals(listOf(4), frame(wholeTiles(2)))
        assertEquals(emptyList(), frame(wholeTiles(2)))
        verify(exactly = 2) { listener.requestRedraw() } // nothing is left to wait for
    }

    @Test
    fun aTileThatComesBackIntoViewDoesNotShowItsOldShapes() {
        frame(wholeTiles(1))
        visible = listOf(0, 1, 2)
        assertEquals(listOf(0, 1), frame(wholeTiles(2)))

        visible = tiles.indices.toList()
        assertEquals(listOf(2, 3, 4), frame(wholeTiles(2)), "the two that were out of view, and the one waiting")
    }

    @Test
    fun aPickFrameDoesNotMakeTheTilesOfTheLastFrameOld() {
        frame(wholeTiles(1))
        dc.isPickMode = true
        dc.reset() // as at the end of a pick frame

        assertEquals(listOf(0, 1), frame(wholeTiles(2)))
    }

    @Test
    fun aTileWaitingLongestGoesFirstWhenShapesChangeEveryFrame() {
        frame(wholeTiles(0))
        val waits = IntArray(tiles.size)
        for (version in 1..30) {
            val updated = frame(wholeTiles(version))
            assertEquals(2, updated.size)
            for (i in tiles.indices) if (i in updated) waits[i] = 0 else waits[i]++
            assertTrue(waits.max() <= 2, "waits ${waits.toList()} at frame $version")
        }
    }

    @Test
    fun aShapeWhereTheTextureShowsNoneIsDrawnAtOnce() {
        val left = tiles.map { Shape(Sector(it.minLatitude, it.maxLatitude, it.minLongitude, it.centroidLongitude), 1) }
        val right = tiles.map { Shape(Sector(it.minLatitude, it.maxLatitude, it.centroidLongitude, it.maxLongitude), 1) }
        frame(left)

        assertEquals(listOf(0, 1, 2, 3, 4), frame(left + right))
    }

    @Test
    fun smallerShapesInPlaceOfOneThatCoversThemWait() {
        val left = tiles.map { Shape(Sector(it.minLatitude, it.maxLatitude, it.minLongitude, it.centroidLongitude), 1) }
        val right = tiles.map { Shape(Sector(it.minLatitude, it.maxLatitude, it.centroidLongitude, it.maxLongitude), 1) }
        frame(wholeTiles(1))

        assertEquals(2, frame(left + right).size)
        frame(left + right)
        frame(left + right)
        assertEquals(2, frame(wholeTiles(1)).size, "the halves together cover the whole")
    }

    @Test
    fun aShapeAddedChangedOrRemovedOverOthersWaitsItsTurn() {
        val base = wholeTiles(1)
        frame(base)

        for (shapes in listOf(base + wholeTiles(2), base + wholeTiles(3), base)) {
            assertEquals(2, frame(shapes).size)
            assertEquals(2, frame(shapes).size)
            assertEquals(1, frame(shapes).size)
            assertEquals(emptyList(), frame(shapes))
        }
    }

    @Test
    fun manySmallShapesThatOnlyChangeWaitTheirTurn() {
        frame(grid(10, 1)) // more than the sectors a cover is added up from

        assertEquals(listOf(0, 1), frame(grid(10, 2)))
        assertEquals(listOf(2, 3), frame(grid(10, 2)))
        assertEquals(listOf(4), frame(grid(10, 2)))
    }

    @Test
    fun aGapAmongManySmallShapesIsDrawnAtOnce() {
        val shapes = grid(10, 1)
        frame(shapes.filterIndexed { i, _ -> i % 100 != 99 })

        assertEquals(listOf(0, 1, 2, 3, 4), frame(shapes))
    }

    @Test
    fun theCoverageAddedUpIsLimited() {
        frame(grid(20, 1))
        val tile = dc.surfaceShapeTiles[DrawableSurfaceShape.tileKey(tiles[0], Globe.Offset.Center, 0, 0)]!!
        assertEquals(DrawableSurfaceShape.MAX_COVERAGE, tile.coverage.size)
        assertEquals(400 - DrawableSurfaceShape.MAX_COVERAGE, tile.moreCoverage.size)

        frame(wholeTiles(1) + grid(20, 1))
        val covered = dc.surfaceShapeTiles[DrawableSurfaceShape.tileKey(tiles[0], Globe.Offset.Center, 0, 0)]!!
        assertEquals(listOf(tiles[0]), covered.coverage.toList())
        assertEquals(0, covered.moreCoverage.size)
    }

    @Test
    fun batchesThatShiftDoNotShowEachOthersTextures() {
        val all = tiles.indices.toList()
        batches(wholeTiles(1), wholeTiles(2))

        assertEquals(listOf(all, all, all), batches(wholeTiles(3), wholeTiles(1), wholeTiles(2)), "one added in front")
        assertEquals(listOf(all, all), batches(wholeTiles(1), wholeTiles(2)), "and removed")
    }

    @Test
    fun aBatchThatKeepsItsPlaceStillWaitsAfterAnotherIsAdded() {
        frame(wholeTiles(1))
        assertEquals(emptyList(), batches(wholeTiles(1), wholeTiles(2))[0])

        assertEquals(listOf(0, 1), batches(wholeTiles(3), wholeTiles(2))[0])
    }

    @Test
    fun dynamicShapesDoNotUseTheTileTextures() {
        frame(wholeTiles(1), isDynamic = true)

        assertEquals(tiles.map { null }, textures())
        assertEquals(0, dc.surfaceShapeUpdates)
        verify(exactly = 0) { listener.requestRedraw() }
    }

    @Test
    fun noLimitIsSetByDefault() {
        assertEquals(Int.MAX_VALUE, DrawContext(gl).maxSurfaceShapeUpdates)
    }

    @Test
    fun withoutALimitWaitingTilesAreUpdatedAtOnce() {
        frame(wholeTiles(1))
        frame(wholeTiles(2))
        dc.maxSurfaceShapeUpdates = Int.MAX_VALUE

        assertEquals(listOf(2, 3, 4), frame(wholeTiles(2)))
    }
}
