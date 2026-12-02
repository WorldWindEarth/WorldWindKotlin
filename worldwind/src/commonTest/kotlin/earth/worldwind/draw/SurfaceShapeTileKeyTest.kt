package earth.worldwind.draw

import earth.worldwind.geom.Sector
import earth.worldwind.globe.Globe
import earth.worldwind.util.LruMemoryCache
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * The tile cache of [DrawableSurfaceShape] as its batches use it: look a tile's texture up by key,
 * keep it when its content hash is the batch's, otherwise rasterise and store. Drawing itself needs
 * a GL context, so the cache is driven here with the drawable's key and the same lookup.
 */
class SurfaceShapeTileKeyTest {
    private val tile = Sector.fromDegrees(10.0, 20.0, 1.0, 1.0)
    private val otherTile = Sector.fromDegrees(11.0, 20.0, 1.0, 1.0)
    private val cache = LruMemoryCache<Any, Int>(100)
    private var rasterised = 0

    private val layerA = 0x1234567
    private val layerB = -0x7654321
    private val layerC = 42

    /**
     * One frame whose static batches all touch [tile], each given by its group and content hash and
     * numbered among its group's batches as [DrawContext.nextSurfaceShapeBatch] numbers them.
     */
    private fun frame(vararg batches: Pair<Int, Int>, key: (group: Int, batch: Int) -> Any = ::key) {
        val counts = HashMap<Int, Int>()
        for ((group, contentHash) in batches) {
            val batch = counts[group] ?: 0
            counts[group] = batch + 1
            val tileKey = key(group, batch)
            if (cache[tileKey] != contentHash) {
                rasterised++
                cache.put(tileKey, contentHash, 1)
            }
        }
    }

    private fun key(group: Int, batch: Int): Any = DrawableSurfaceShape.tileKey(tile, Globe.Offset.Center, group, batch)

    @Test
    fun batchesSharingATileUnderItsKeyAloneReplaceEachOtherEveryFrame() {
        repeat(10) { frame(layerA to 111, layerA to 222) { _, _ -> key(layerA, 0) } }
        assertEquals(20, rasterised)
    }

    @Test
    fun batchesOfOneLayerSharingATileKeepTheirOwnTextures() {
        repeat(10) { frame(layerA to 111, layerA to 222) }
        assertEquals(2, rasterised)
        assertEquals(2, cache.entryCount)
    }

    @Test
    fun aLayerThatComesAndGoesLeavesTheOthersTexturesAlone() {
        repeat(10) {
            frame(layerA to 111, layerB to 222)
            frame(layerC to 333, layerA to 111, layerB to 222)
        }
        assertEquals(3, rasterised, "each batch is rasterised once, whatever is drawn before it")
        assertEquals(3, cache.entryCount)
    }

    @Test
    fun theKeyTellsTilesOffsetsGroupsAndBatchesApart() {
        val key = DrawableSurfaceShape.tileKey(tile, Globe.Offset.Center, layerA, 0)
        assertEquals(key, DrawableSurfaceShape.tileKey(Sector(tile), Globe.Offset.Center, layerA, 0))
        assertNotEquals(key, DrawableSurfaceShape.tileKey(otherTile, Globe.Offset.Center, layerA, 0))
        assertNotEquals(key, DrawableSurfaceShape.tileKey(tile, Globe.Offset.Right, layerA, 0))
        assertNotEquals(key, DrawableSurfaceShape.tileKey(tile, Globe.Offset.Center, layerB, 0))
        assertNotEquals(key, DrawableSurfaceShape.tileKey(tile, Globe.Offset.Center, layerA, 1))
    }

    @Test
    fun noBatchOfAnOffsetHasTheKeyOfABatchOfAnother() {
        val keys = HashSet<Long>()
        for (offset in Globe.Offset.entries) for (batch in 0 until 200) {
            assertTrue(keys.add(DrawableSurfaceShape.tileKey(tile, offset, layerA, batch)), "$offset batch $batch")
        }
    }
}
