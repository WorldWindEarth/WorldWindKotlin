package earth.worldwind.ogc

import earth.worldwind.formats.gpkg.GpkgContentManager
import earth.worldwind.layer.cache.LowLevelCacheApi
import earth.worldwind.layer.cache.TileSourceFactoryAdapter
import earth.worldwind.layer.cache.attachCache
import earth.worldwind.layer.cache.setOfflineOnly
import earth.worldwind.layer.mercator.MercatorSector
import earth.worldwind.layer.mercator.MercatorTiledSurfaceImage
import earth.worldwind.layer.source.TileBlob
import earth.worldwind.ogc.WebMercatorWmtsFixture.capabilities
import earth.worldwind.ogc.WebMercatorWmtsFixture.createLayer
import earth.worldwind.ogc.WebMercatorWmtsFixture.googleMapsCompatible
import earth.worldwind.util.openLayer
import kotlinx.coroutines.runBlocking
import java.io.File
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull

class WmtsWebMercatorCacheTest {
    private val file = File.createTempFile("wmts-web-mercator", ".gpkg").also { it.delete() }

    @AfterTest
    fun deleteFile() {
        file.delete()
    }

    @OptIn(LowLevelCacheApi::class)
    @Test
    fun aCachedWebMercatorLayerReopensFromItsMetadataWithoutTheNetwork() = runBlocking<Unit> {
        val tile = TileBlob(byteArrayOf(1, 2, 3), contentType = "image/png")
        val first = GpkgContentManager(file.absolutePath)
        val layer = createLayer(capabilities(sets = listOf(googleMapsCompatible())))
        first.attachCache(layer, CONTENT_KEY)
        val levelSet = layer.tiledSurfaceImage!!.levelSet
        first.openImageTileStore(CONTENT_KEY, levelSet, layer.imageFormat).writeTile(3, 4, 2, tile)
        first.close()

        val second = GpkgContentManager(file.absolutePath)
        try {
            val reopened = assertNotNull(second.openLayer<WmtsImageLayer>(CONTENT_KEY))
            val image = assertIs<MercatorTiledSurfaceImage>(reopened.tiledSurfaceImage)
            assertIs<MercatorSector>(image.levelSet.sector)
            assertEquals(levelSet.numLevels, image.levelSet.numLevels)
            // The service address does not resolve, so the tile can only come from the cache
            reopened.setOfflineOnly()
            val source = (image.tileFactory as TileSourceFactoryAdapter).source
            assertContentEquals(tile.bytes, source.fetchTile(3, 4, 2)?.bytes)
        } finally {
            second.close()
        }
    }

    private companion object {
        const val CONTENT_KEY = "wmts_web_mercator"
    }
}
