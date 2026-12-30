package earth.worldwind.layer.ogc3d.draw

import earth.worldwind.geom.Vec3
import earth.worldwind.util.BasicPool
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** A splat tile is drawn after every tile it can hide, whatever the distance to their centres. */
class GaussianTileSorterTest {
    private val sorter = GaussianTileSorter()
    private val pool = BasicPool<DrawableTileGaussian>()

    /** A tile over [x0]..[x1], [y0]..[y1], 100 m high. */
    private class Tile(val x0: Double, val x1: Double, val y0: Double, val y1: Double) {
        val box = doubleArrayOf(
            (x0 + x1) / 2, (y0 + y1) / 2, 0.0, (x1 - x0) / 2, 0.0, 0.0, 0.0, (y1 - y0) / 2, 0.0, 0.0, 0.0, 50.0
        )
    }

    /** The indices of [boxes] in the order they are drawn, seen from [eye]. */
    private fun order(eye: Vec3, boxes: List<DoubleArray>, hasBox: Boolean = true): List<Int> {
        val drawables = boxes.map { box ->
            DrawableTileGaussian.obtain(pool).apply {
                worldBox = if (hasBox) box else null
                sortKey = Vec3(box[0], box[1], box[2]).distanceToSquared(eye)
            }
        }
        val sorted = drawables.toMutableList()
        sorter.sort(sorted, eye)
        assertEquals(drawables.size, sorted.toSet().size, "every tile is drawn once")
        return sorted.map { drawable -> drawables.indexOfFirst { it === drawable } }
    }

    private val wall = Tile(0.0, 100.0, 0.0, 10.0).box
    private val shedBehindTheWall = Tile(0.0, 10.0, 10.0, 20.0).box

    @Test
    fun aLongTileHidesASmallOneBehindItWhoseCentreIsNearer() {
        val eye = Vec3(0.0, -10.0, 0.0)
        assertEquals(listOf(1, 0), order(eye, listOf(wall, shedBehindTheWall)))
        assertEquals(listOf(0, 1), order(eye, listOf(shedBehindTheWall, wall)))
    }

    @Test
    fun tooManyTilesToCompareInPairsAreOrderedByDistance() {
        val eye = Vec3(0.0, -10.0, 0.0)
        val farTiles = List(GaussianTileSorter.MAX_PAIRED_TILES - 1) {
            Tile(0.0, 10.0, 1000.0 + it * 10, 1010.0 + it * 10).box
        }
        val atTheLimit = order(eye, listOf(wall, shedBehindTheWall) + farTiles.drop(1))
        val overTheLimit = order(eye, listOf(wall, shedBehindTheWall) + farTiles)

        assertEquals(listOf(1, 0), atTheLimit.takeLast(2))
        assertEquals(listOf(0, 1), overTheLimit.takeLast(2))
    }

    @Test
    fun tilesWithoutBoxesAreOrderedByDistance() {
        assertEquals(listOf(0, 1), order(Vec3(0.0, -10.0, 0.0), listOf(wall, shedBehindTheWall), hasBox = false))
    }

    @Test
    fun aTileAndItsDescendantsAreOrderedByDistance() {
        val parent = Tile(0.0, 100.0, 0.0, 100.0).box
        val child = Tile(0.0, 50.0, 0.0, 50.0).box
        assertEquals(listOf(0, 1), order(Vec3(-10.0, -10.0, 0.0), listOf(parent, child)))
        assertEquals(listOf(1, 0), order(Vec3(110.0, 110.0, 0.0), listOf(parent, child)))
    }

    @Test
    fun tilesEachInFrontOfTheNextAreAllDrawn() {
        // Three beams, each passing over the next one, seen from above
        val beams = listOf(
            doubleArrayOf(0.0, -3.0, 0.0, 9.9, 0.0, 1.2, 0.0, 1.0, 0.0, -0.05, 0.0, 0.4),
            doubleArrayOf(3.0, 0.0, 0.0, 0.0, 9.9, 1.2, 1.0, 0.0, 0.0, 0.0, -0.05, 0.4),
            doubleArrayOf(0.0, 3.0, 0.0, -9.9, 0.0, 1.2, 0.0, 1.0, 0.0, 0.05, 0.0, 0.4),
            doubleArrayOf(-3.0, 0.0, 0.0, 0.0, -9.9, 1.2, 1.0, 0.0, 0.0, 0.0, 0.05, 0.4),
        )
        assertEquals(4, order(Vec3(0.0, 0.0, 50.0), beams).size)
    }

    @Test
    fun nothingIsDrawnOverATileInFrontOfItInATreeOfMixedTiles() = checkTreeOfMixedTiles(emptyList())

    /** The farthest tile's axes are the ones tried first, here none of the others' ones. */
    @Test
    fun nothingIsDrawnOverATileInFrontOfItBesideATurnedTile() =
        checkTreeOfMixedTiles(listOf(doubleArrayOf(900.0, 0.0, 0.0, 7.0, 7.0, 0.0, -7.0, 7.0, 0.0, 0.0, 0.0, 50.0)))

    private fun checkTreeOfMixedTiles(others: List<DoubleArray>) {
        val random = Random(7)
        var wrongByDistance = 0
        repeat(40) {
            val tiles = ArrayList<Tile>()
            split(Tile(-100.0, 100.0, -100.0, 100.0), random, 0, tiles)
            val eye = Vec3(random.nextDouble(-150.0, 150.0), random.nextDouble(-150.0, 150.0), 20.0)
            val place = IntArray(tiles.size)
            order(eye, tiles.map { it.box } + others).forEachIndexed { at, tile -> if (tile < tiles.size) place[tile] = at }
            repeat(100) {
                val angle = random.nextDouble(0.0, 2 * PI)
                val hit = tiles.indices.mapNotNull { i -> enter(tiles[i], eye, cos(angle), sin(angle))?.let { it to i } }
                    .sortedBy { it.first }.map { it.second }
                for (k in 1 until hit.size) {
                    assertTrue(place[hit[k - 1]] > place[hit[k]], "the nearer tile is drawn later")
                    if (distance(tiles[hit[k - 1]], eye) > distance(tiles[hit[k]], eye)) wrongByDistance++
                }
            }
        }
        assertTrue(wrongByDistance > 0, "the distance alone gets some of these wrong")
    }

    private fun distance(tile: Tile, eye: Vec3) = Vec3(tile.box[0], tile.box[1], tile.box[2]).distanceTo(eye)

    private fun split(tile: Tile, random: Random, depth: Int, into: MutableList<Tile>) {
        if (depth == 7 || depth > 2 && random.nextInt(4) == 0) { into += tile; return }
        val at = random.nextDouble(0.3, 0.7)
        if (tile.x1 - tile.x0 > tile.y1 - tile.y0) {
            val x = tile.x0 + (tile.x1 - tile.x0) * at
            split(Tile(tile.x0, x, tile.y0, tile.y1), random, depth + 1, into)
            split(Tile(x, tile.x1, tile.y0, tile.y1), random, depth + 1, into)
        } else {
            val y = tile.y0 + (tile.y1 - tile.y0) * at
            split(Tile(tile.x0, tile.x1, tile.y0, y), random, depth + 1, into)
            split(Tile(tile.x0, tile.x1, y, tile.y1), random, depth + 1, into)
        }
    }

    /** Where a level ray from [eye] enters [tile]; null if it misses it or only grazes it. */
    private fun enter(tile: Tile, eye: Vec3, dx: Double, dy: Double): Double? {
        val ax = (tile.x0 - eye.x) / dx; val bx = (tile.x1 - eye.x) / dx
        val ay = (tile.y0 - eye.y) / dy; val by = (tile.y1 - eye.y) / dy
        val from = max(max(min(ax, bx), min(ay, by)), 0.0)
        val to = min(max(ax, bx), max(ay, by))
        return if (to - from > 1e-6) from else null
    }
}
