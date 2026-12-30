package earth.worldwind.layer.ogc3d.draw

import earth.worldwind.geom.Vec3
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Orders a frame's Gaussian-splat tiles back to front. Splats are sorted within their tile only, so a tile drawn after
 * one that stands in front of it paints over that one, and a wall in it vanishes.
 *
 * The distance to the tiles' centres gives a wrong order where tiles are long, or differ in size: a large tile behind a
 * small one can have the nearer centre. Tiles of one tileset hardly overlap, though, so planes parallel to the
 * faces of either box part almost any two of them, and the one on the camera's side is never hidden by the other. The
 * tiles are drawn in an order that respects all these pairs, and by distance where a pair sets none: boxes that
 * overlap (a tile and its finer descendants), tiles without a box, or a cycle of tiles each in front of the next.
 *
 * Every pair is compared, so the cost grows with the square of the number of tiles. A frame with more than
 * [MAX_PAIRED_TILES] of them keeps the distance order, for its sorting to stay a small part of the frame.
 *
 * Not thread-safe: each layer has its own, used on the render thread.
 */
internal class GaussianTileSorter {
    private val byDistance = Comparator<DrawableTileGaussian> { a, b -> b.sortKey.compareTo(a.sortKey) }
    private val sorted = ArrayList<DrawableTileGaussian>()
    /** Per tile: its box's centre (0..2), unit face normals (3..11) and half-lengths along them (12..14). */
    private var boxes = DoubleArray(0)
    private var hasBox = BooleanArray(0)
    /** Per tile, along each face normal of the first box: from where to where it reaches, relative to the eye. */
    private var spans = DoubleArray(0)
    /** Whether a tile's box has the axes of the first one, so that its [spans] are along its own face normals too. */
    private var isAligned = BooleanArray(0)
    /** Row `i`, column `j`: tile `j` must be drawn after tile `i`. */
    private var drawnAfter = BooleanArray(0)
    /** How many tiles still to be drawn must come before each one. */
    private var waitingFor = IntArray(0)
    private var placed = BooleanArray(0)

    /** Sorts [tiles] back to front as seen from [eye]. */
    fun sort(tiles: MutableList<DrawableTileGaussian>, eye: Vec3) {
        tiles.sortWith(byDistance)
        val count = tiles.size
        if (count < 2 || count > MAX_PAIRED_TILES) return
        if (hasBox.size < count) {
            val capacity = count + count / 2
            boxes = DoubleArray(capacity * BOX_SIZE)
            hasBox = BooleanArray(capacity)
            spans = DoubleArray(capacity * SPANS_SIZE)
            isAligned = BooleanArray(capacity)
            drawnAfter = BooleanArray(capacity * capacity)
            waitingFor = IntArray(capacity)
            placed = BooleanArray(capacity)
        }
        drawnAfter.fill(false, 0, count * count)
        waitingFor.fill(0, 0, count)
        placed.fill(false, 0, count)
        var frame = -1
        for (i in 0 until count) {
            hasBox[i] = loadBox(tiles[i].worldBox, i * BOX_SIZE)
            if (!hasBox[i]) continue
            if (frame < 0) frame = i * BOX_SIZE
            isAligned[i] = loadSpans(i, frame, eye)
        }

        var isDistanceOrderRight = true
        for (i in 0 until count) {
            if (!hasBox[i]) continue
            for (j in i + 1 until count) {
                if (!hasBox[j]) continue
                val side = if (isAligned[i] && isAligned[j]) nearerSpan(i * SPANS_SIZE, j * SPANS_SIZE)
                else nearerBox(i * BOX_SIZE, j * BOX_SIZE, eye)
                if (side < 0) {
                    drawnAfter[j * count + i] = true
                    waitingFor[i]++
                    isDistanceOrderRight = false
                } else if (side > 0) {
                    drawnAfter[i * count + j] = true
                    waitingFor[j]++
                }
            }
        }
        if (isDistanceOrderRight) return

        // Topological sort that takes the farthest tile of those that wait for none.
        sorted.clear()
        repeat(count) {
            var next = -1
            for (i in 0 until count) if (!placed[i]) {
                if (next < 0) next = i // The farthest one left, should all wait for each other
                if (waitingFor[i] == 0) { next = i; break }
            }
            placed[next] = true
            sorted.add(tiles[next])
            val row = next * count
            for (j in 0 until count) if (drawnAfter[row + j]) waitingFor[j]--
        }
        for (i in 0 until count) tiles[i] = sorted[i]
        sorted.clear() // The drawables are pooled
    }

    /** Copies [box], as [earth.worldwind.layer.ogc3d.tileset.Tile3d.worldBoundingObb] gives it, to [boxes] at [at].
     *  False for no box, or a flat one, which has no normal along its flat side. */
    private fun loadBox(box: DoubleArray?, at: Int): Boolean {
        if (box == null) return false
        for (k in 0 until 3) boxes[at + k] = box[k]
        for (axis in 0 until 3) {
            val from = 3 + axis * 3
            val x = box[from]; val y = box[from + 1]; val z = box[from + 2]
            val length = sqrt(x * x + y * y + z * z)
            if (!(length > 0.0)) return false
            boxes[at + from] = x / length
            boxes[at + from + 1] = y / length
            boxes[at + from + 2] = z / length
            boxes[at + 12 + axis] = length
        }
        return true
    }

    /** Projects tile [i]'s box on the face normals of the box at [frame]. False if they are not its own ones. */
    private fun loadSpans(i: Int, frame: Int, eye: Vec3): Boolean {
        val box = i * BOX_SIZE
        for (axis in 0 until 3) {
            var isShared = false
            for (own in 0 until 3) {
                val n = frame + 3 + axis * 3; val m = box + 3 + own * 3
                val cos = boxes[n] * boxes[m] + boxes[n + 1] * boxes[m + 1] + boxes[n + 2] * boxes[m + 2]
                if (abs(cos) > MIN_ALIGNED_COS) isShared = true
            }
            if (!isShared) return false
        }
        for (axis in 0 until 3) {
            val normal = frame + 3 + axis * 3
            val x = boxes[normal]; val y = boxes[normal + 1]; val z = boxes[normal + 2]
            val centre = (boxes[box] - eye.x) * x + (boxes[box + 1] - eye.y) * y + (boxes[box + 2] - eye.z) * z
            val reach = reach(box, x, y, z)
            spans[i * SPANS_SIZE + axis * 2] = centre - reach
            spans[i * SPANS_SIZE + axis * 2 + 1] = centre + reach
        }
        return true
    }

    /** [nearerBox] for boxes with the same axes, by their [spans], where the eye is at 0. The boxes of a tileset mostly
     *  share their axes, so this settles nearly all pairs at a fraction of the cost. */
    private fun nearerSpan(a: Int, b: Int): Int {
        var side = 0
        var overlapSide = 0
        var leastOverlap = MAX_OVERLAP
        for (k in 0 until SPANS_SIZE step 2) {
            val fromA = spans[a + k]; val toA = spans[a + k + 1]
            val fromB = spans[b + k]; val toB = spans[b + k + 1]
            val isAFirst = fromA + toA < fromB + toB
            val end = if (isAFirst) toA else toB // Of the first one along the axis
            val start = if (isAFirst) fromB else fromA // Of the second one
            val shallower = min(toA - fromA, toB - fromB) * 0.5
            if (end - start > leastOverlap * shallower) continue // Most pairs, on most axes
            val overlap = (end - start) / shallower
            if (end < 0 && start > 0) return 0 // From within the gap, neither box can hide the other
            val nearer = if ((end + start > 0) == isAFirst) -1 else 1
            if (overlap > TOUCHING) {
                leastOverlap = overlap
                overlapSide = nearer
            } else {
                leastOverlap = TOUCHING
                if (side == 0) side = nearer else if (side != nearer) return 0
            }
        }
        return if (side != 0) side else if (leastOverlap > TOUCHING) overlapSide else 0
    }

    /** Which box can hide the other from [eye]: -1 for [a], 1 for [b], 0 for neither, or if no plane parts them. A box
     *  on the eye's side of a plane that parts the two is never hidden by the other; where two planes say so of both
     *  boxes, an order would only add needless cycles. If the boxes overlap a little, the plane they reach past least
     *  decides alone: the overlap along another one may be all that one tile hides of the other. */
    private fun nearerBox(a: Int, b: Int, eye: Vec3): Int {
        var side = 0
        var overlapSide = 0
        var leastOverlap = MAX_OVERLAP
        for (k in 0 until 6) {
            val normal = (if (k < 3) a else b) + 3 + k % 3 * 3
            val x = boxes[normal]; val y = boxes[normal + 1]; val z = boxes[normal + 2]
            val toB = (boxes[b] - boxes[a]) * x + (boxes[b + 1] - boxes[a + 1]) * y + (boxes[b + 2] - boxes[a + 2]) * z
            val reachA = if (k < 3) boxes[a + 12 + k] else reach(a, x, y, z)
            val reachB = if (k < 3) reach(b, x, y, z) else boxes[b + 9 + k]
            val gap = abs(toB) - reachA - reachB
            val overlap = -gap / min(reachA, reachB)
            if (overlap > leastOverlap) continue
            // From a's centre towards b
            val alongNormal = (eye.x - boxes[a]) * x + (eye.y - boxes[a + 1]) * y + (eye.z - boxes[a + 2]) * z
            val toEye = if (toB < 0) -alongNormal else alongNormal
            // From within the gap, neither box can hide the other
            if (gap > 0 && toEye > reachA && toEye < reachA + gap) return 0
            val nearer = if (toEye < reachA + gap / 2) -1 else 1
            if (overlap > TOUCHING) {
                leastOverlap = overlap
                overlapSide = nearer
            } else {
                leastOverlap = TOUCHING
                if (side == 0) side = nearer else if (side != nearer) return 0
            }
        }
        return if (side != 0) side else if (leastOverlap > TOUCHING) overlapSide else 0
    }

    /** How far [box] reaches from its centre along a unit vector. */
    private fun reach(box: Int, x: Double, y: Double, z: Double): Double {
        var sum = 0.0
        for (axis in 0 until 3) {
            val n = box + 3 + axis * 3
            sum += abs(boxes[n] * x + boxes[n + 1] * y + boxes[n + 2] * z) * boxes[box + 12 + axis]
        }
        return sum
    }

    companion object {
        /** The most tiles ordered by their boxes: about ten times the pairs of the 60 tiles that took 1.1 ms of a
         *  phone's render thread. */
        const val MAX_PAIRED_TILES = 200
        private const val BOX_SIZE = 15
        private const val SPANS_SIZE = 6
        private const val MIN_ALIGNED_COS = 0.999999
        /** How deep two boxes may reach into each other and still be parted, as a share of the shallower half-length:
         *  neighbours' boxes fit their splats, not each other. */
        private const val MAX_OVERLAP = 0.1
        /** The overlap, as such a share, up to which boxes only touch. */
        private const val TOUCHING = 1e-6
    }
}
