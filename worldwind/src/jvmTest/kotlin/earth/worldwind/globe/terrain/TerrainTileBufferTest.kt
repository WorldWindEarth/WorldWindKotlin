package earth.worldwind.globe.terrain

import earth.worldwind.geom.Location
import earth.worldwind.geom.Sector
import earth.worldwind.render.RenderContext
import earth.worldwind.render.RenderResourceCache
import earth.worldwind.util.LevelSet
import kotlin.test.Test
import kotlin.test.assertNotSame
import kotlin.test.assertSame

class TerrainTileBufferTest {
    private val rc = RenderContext().apply { renderResourceCache = RenderResourceCache() }
    private val level = LevelSet(
        Sector().setFullSphere(), Sector().setFullSphere(), Location.fromDegrees(45.0, 45.0), 1, 5, 5
    ).firstLevel
    private val sector = Sector.fromDegrees(0.0, 0.0, 45.0, 45.0)

    @Test
    fun testTilesAtTheSameAddressKeepTheirOwnBuffers() {
        // Two windows sharing one cache tessellate their own tile for the same level, row and column.
        val first = TerrainTile(sector, level, 2, 4)
        val second = TerrainTile(sector, level, 2, 4)

        assertNotSame(first.getPointBuffer(rc), second.getPointBuffer(rc))
        assertNotSame(first.getHeightBuffer(rc), second.getHeightBuffer(rc))
    }

    @Test
    fun testATileReusesItsBuffer() {
        val tile = TerrainTile(sector, level, 2, 4)

        assertSame(tile.getPointBuffer(rc), tile.getPointBuffer(rc))
    }
}
