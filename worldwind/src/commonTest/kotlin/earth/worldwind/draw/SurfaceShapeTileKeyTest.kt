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

    /** One frame whose static batches, given by their content hashes, all touch [tile]. */
    private fun frame(vararg contentHashes: Int, key: (batch: Int) -> Int) {
        contentHashes.forEachIndexed { batch, contentHash ->
            val tileKey = key(batch)
            if (cache[tileKey] != contentHash) {
                rasterised++
                cache.put(tileKey, contentHash, 1)
            }
        }
    }

    @Test
    fun batchesSharingATileUnderItsKeyAloneReplaceEachOtherEveryFrame() {
        repeat(10) { frame(111, 222) { DrawableSurfaceShape.tileKey(tile, Globe.Offset.Center, 0) } }
        assertEquals(20, rasterised)
    }

    @Test
    fun batchesSharingATileKeepTheirOwnTextures() {
        repeat(10) { frame(111, 222) { DrawableSurfaceShape.tileKey(tile, Globe.Offset.Center, it) } }
        assertEquals(2, rasterised)
        assertEquals(2, cache.entryCount)
    }

    @Test
    fun aBatchThatComesAndGoesLeavesOneEntryPerPlace() {
        repeat(10) {
            frame(111, 222) { DrawableSurfaceShape.tileKey(tile, Globe.Offset.Center, it) }
            frame(333, 111, 222) { DrawableSurfaceShape.tileKey(tile, Globe.Offset.Center, it) }
        }
        assertTrue(cache.entryCount <= 3)
    }

    @Test
    fun theKeyTellsTilesOffsetsAndBatchesApart() {
        val key = DrawableSurfaceShape.tileKey(tile, Globe.Offset.Center, 0)
        assertEquals(key, DrawableSurfaceShape.tileKey(Sector(tile), Globe.Offset.Center, 0))
        assertNotEquals(key, DrawableSurfaceShape.tileKey(otherTile, Globe.Offset.Center, 0))
        assertNotEquals(key, DrawableSurfaceShape.tileKey(tile, Globe.Offset.Right, 0))
        assertNotEquals(key, DrawableSurfaceShape.tileKey(tile, Globe.Offset.Center, 1))
    }
}
