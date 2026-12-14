package earth.worldwind.ogc

import earth.worldwind.geom.Location
import earth.worldwind.layer.cache.TileSourceFactoryAdapter
import earth.worldwind.layer.mercator.AbstractMercatorImageTile
import earth.worldwind.layer.mercator.MercatorSector
import earth.worldwind.layer.mercator.MercatorTiledSurfaceImage
import earth.worldwind.ogc.WebMercatorWmtsFixture.ZOOMS
import earth.worldwind.ogc.WebMercatorWmtsFixture.capabilities
import earth.worldwind.ogc.WebMercatorWmtsFixture.createLayer
import earth.worldwind.ogc.WebMercatorWmtsFixture.googleMapsCompatible
import earth.worldwind.ogc.WebMercatorWmtsFixture.worldCrs84
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class WmtsLayerFactoryWebMercatorTest {

    @Test
    fun aWebMercatorOnlyLayerIsBuiltOnTheMercatorTiling() = runBlocking<Unit> {
        val layer = createLayer(capabilities(sets = listOf(googleMapsCompatible())))
        val image = assertIs<MercatorTiledSurfaceImage>(layer.tiledSurfaceImage)
        val levelSet = image.levelSet
        assertEquals(ZOOMS, levelSet.numLevels)
        assertEquals(256, levelSet.tileWidth)
        assertIs<MercatorSector>(levelSet.sector)
        assertTrue(levelSet.sector.contains(Location.fromDegrees(48.2, 16.4)), "the layer's bounding box holds Vienna")
        assertFalse(levelSet.sector.contains(Location.fromDegrees(0.0, 0.0)), "and not the rest of the world")
        // Level i is the set's i-th matrix, 2^i tiles across
        for (i in 0 until ZOOMS) assertEquals(1 shl i, levelSet.level(i)!!.levelWidth / levelSet.tileWidth)
        val source = assertIs<WmtsTileSource>((image.tileFactory as TileSourceFactoryAdapter).source)
        assertEquals((0 until ZOOMS).map { "$it" }, source.tileMatrixIdentifiers)
        assertEquals("https://tiles.example/layer/default/GoogleMapsCompatible/{TileMatrix}/{TileRow}/{TileCol}.png", source.template)
    }

    @Test
    fun everyUsualSpellingOfWebMercatorIsAccepted() = runBlocking<Unit> {
        val spellings = listOf(
            "urn:ogc:def:crs:EPSG::3857", "urn:ogc:def:crs:EPSG:6.18.3:3857",
            "http://www.opengis.net/def/crs/EPSG/0/3857", "EPSG:3857", "urn:ogc:def:crs:EPSG::900913",
        )
        for (crs in spellings) {
            val layer = createLayer(capabilities(sets = listOf(googleMapsCompatible(crs = crs))))
            assertIs<MercatorTiledSurfaceImage>(layer.tiledSurfaceImage, crs)
        }
    }

    @Test
    fun aSetStartingPastZoomZeroStartsItsFirstLevelThere() = runBlocking<Unit> {
        val layer = createLayer(capabilities(sets = listOf(googleMapsCompatible(firstZoom = 2))))
        val levelSet = layer.tiledSurfaceImage!!.levelSet
        assertEquals(ZOOMS - 2, levelSet.numLevels)
        assertEquals(4, levelSet.firstLevel.levelWidth / levelSet.tileWidth)
        assertEquals(MercatorSector().deltaLongitude.inDegrees / 4, levelSet.firstLevelDelta.longitude.inDegrees, 1e-9)
    }

    @Test
    fun aSouthernLayerStartingPastZoomOneHasTopLevelTiles() = runBlocking<Unit> {
        // Latitudes -55..-45 are both in Mercator row 1 of 4, within 42.5 degrees of the grid's south edge
        val xml = capabilities(sets = listOf(googleMapsCompatible(firstZoom = 2)), bbox = "165 -55 175 -45")
        val image = createLayer(xml).tiledSurfaceImage!!
        val tiles = AbstractMercatorImageTile.assembleMercatorTilesForLevel(image.levelSet.firstLevel, image.tileFactory, mutableListOf())
        assertEquals(listOf(1 to 3), tiles.map { it.row to it.column })
    }

    @Test
    fun matricesStopAtTheFirstOneOffTheGrid() = runBlocking<Unit> {
        val layer = createLayer(capabilities(sets = listOf(googleMapsCompatible(offGridFrom = 3))))
        assertEquals(3, layer.tiledSurfaceImage!!.levelSet.numLevels)
    }

    @Test
    fun aLayerOfferingBothProjectionsKeepsItsGeographicSet() = runBlocking<Unit> {
        val layer = createLayer(capabilities(sets = listOf(googleMapsCompatible(), worldCrs84())))
        assertFalse(layer.tiledSurfaceImage is MercatorTiledSurfaceImage)
        assertFalse(layer.tiledSurfaceImage!!.levelSet.sector is MercatorSector)
    }

    @Test
    fun aWebMercatorSetOffTheStandardGridIsNotCompatible() {
        val local = googleMapsCompatible(corner = "-1000000.0 1000000.0")
        val error = assertFailsWith<IllegalStateException> { runBlocking { createLayer(capabilities(sets = listOf(local))) } }
        assertTrue(error.message!!.contains("Tile Schemes Not Compatible"))
    }

    @Test
    fun kvpGetTileNamesTheWebMercatorSet() = runBlocking<Unit> {
        val layer = createLayer(capabilities(sets = listOf(googleMapsCompatible()), restful = false))
        val source = (layer.tiledSurfaceImage!!.tileFactory as TileSourceFactoryAdapter).source as WmtsTileSource
        assertTrue(source.template.contains("TILEMATRIXSET=GoogleMapsCompatible"), source.template)
        assertTrue(source.template.contains("TILEMATRIX={TileMatrix}&TILEROW={TileRow}&TILECOL={TileCol}"), source.template)
    }

    @Test
    fun aClonedLayerKeepsTheMercatorTiling() = runBlocking<Unit> {
        val layer = createLayer(capabilities(sets = listOf(googleMapsCompatible())))
        val clone = layer.clone()
        assertIs<MercatorTiledSurfaceImage>(clone.tiledSurfaceImage)
        assertIs<MercatorSector>(clone.tiledSurfaceImage!!.levelSet.sector)
    }
}
