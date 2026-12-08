package earth.worldwind.render.batch

import earth.worldwind.geom.Vec3
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotSame
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * Checks how [BatchCells] places members by extent (points in leaves, straddling members in the node they straddle,
 * in the global cell across the top-level cells), splits cells while keeping straddling members, skips the members of a
 * cell out of view, and lets go of a removed member even while its cell is out of view.
 */
class BatchCellsTest {
    private val rc = testWindow()

    private fun point(latitude: Double, longitude: Double) = TestMember(CellExtent().setPoint(latitude, longitude))

    private fun area(minLat: Double, maxLat: Double, minLon: Double, maxLon: Double) =
        TestMember(CellExtent().set(minLat, maxLat, minLon, maxLon))

    @Test
    fun placesPointsInLeavesAndStraddlingMembersAbove() {
        val cells = TestBatchCells(maxCellMembers = 100)
        val inRoot = area(10.0, 80.0, 10.0, 80.0)
        val acrossRoots = area(-10.0, 10.0, 20.0, 30.0) // straddles the equator, between two top-level cells
        val members = listOf(point(48.5, 31.0), inRoot, acrossRoots)
        cells.frame(rc, members)
        assertEquals(0, members[0].cell!!.node!!.level)
        assertEquals(0, inRoot.cell!!.node!!.level)
        assertSame(members[0].cell, inRoot.cell, "one top-level cell holds both until it splits")
        assertEquals(-1, acrossRoots.cell!!.node!!.level, "across the top-level cells: the global cell")
    }

    @Test
    fun splitMovesFittingMembersAndKeepsStraddlingOnes() {
        val cells = TestBatchCells(maxCellMembers = 2)
        // One point in each quadrant of the top-level cell (0..90 N, 0..90 E), and one area across all four.
        val points = listOf(point(20.0, 20.0), point(20.0, 70.0), point(70.0, 20.0), point(70.0, 70.0))
        val straddling = area(10.0, 80.0, 10.0, 80.0)
        val members = points + straddling
        cells.frame(rc, members)
        for (p in points) assertEquals(1, p.cell!!.node!!.level, "a point moves into a child")
        assertEquals(4, points.map { it.cell }.toSet().size)
        assertEquals(0, straddling.cell!!.node!!.level, "the straddling area stays in the split node's cell")
        assertEquals(1, straddling.cell!!.memberCount)
        // The cells keep their members on the next frame.
        cells.frame(rc, members)
        assertEquals(members.toSet(), cells.rendered.toSet())
        assertEquals(0, straddling.cell!!.node!!.level)
    }

    @Test
    fun skipsMembersOfACellOutOfViewAndRendersOnesMovedIntoIt() {
        val cells = TestBatchCells(maxCellMembers = 100)
        val member = point(48.5, 31.0)
        cells.frame(rc, listOf(member))
        // Bounds outside the unit frustum: the cell is out of view from the next frame on.
        member.cell!!.boundsPoint = Vec3(100.0, 0.0, 0.0)
        cells.frame(rc, listOf(member))
        cells.frame(rc, listOf(member))
        assertTrue(cells.rendered.isEmpty())
        assertEquals(listOf(member), cells.culled)

        // A member placed again into the culled cell renders without the cell and clears the cell's bounds.
        val newcomer = point(48.6, 31.1)
        cells.frame(rc, listOf(member, newcomer))
        assertEquals(listOf(newcomer), cells.unplaced)
        cells.frame(rc, listOf(member, newcomer))
        assertEquals(setOf(member, newcomer), cells.rendered.toSet(), "the cell without bounds is visited again")
    }

    @Test
    fun dropsACellNoMemberReachedThisFrame() {
        val cells = TestBatchCells(maxCellMembers = 100)
        val kept = point(48.5, 31.0)
        val removed = point(-30.0, -100.0)
        cells.frame(rc, listOf(kept, removed))
        val removedCell = removed.cell!!
        cells.frame(rc, listOf(kept)) // removed from the layer
        assertEquals(null, removed.cell, "its cell let it go")
        assertEquals(null, removedCell.node, "and was retired")
        assertSame(kept.cell, kept.cell!!.node!!.cell, "the cell still reached stays")
    }

    @Test
    fun rendersMembersWithoutExtentOutsideTheCells() {
        val cells = TestBatchCells(maxCellMembers = 100)
        val member = TestMember(null)
        cells.frame(rc, listOf(member))
        assertEquals(listOf(member), cells.unplaced)
        assertTrue(cells.rendered.isEmpty())
    }

    @Test
    fun placesAMemberAgainWhenItMoves() {
        val cells = TestBatchCells(maxCellMembers = 100)
        val member = TestMember(CellExtent().setPoint(48.5, 31.0))
        cells.frame(rc, listOf(member))
        val first = member.cell
        member.extent!!.setPoint(-30.0, -100.0)
        member.isPlaced = false
        cells.frame(rc, listOf(member))
        assertNotSame(first, member.cell)
    }

    @Test
    fun removedMemberLeavesItsCellOutOfView() {
        val cells = TestBatchCells()
        val kept = point(48.5, 31.0)
        val removed = point(48.6, 31.1)
        cells.frame(rc, listOf(kept, removed))
        val cell = kept.cell!!
        assertSame(cell, removed.cell)
        cell.boundsPoint = Vec3(100.0, 0.0, 0.0) // out of view from the next frame on
        cells.frame(rc, listOf(kept, removed))
        cells.frame(rc, listOf(kept))
        assertSame(cell, removed.cell, "a cell out of view does not see the member go")

        cells.remove(removed)
        cells.frame(rc, listOf(kept))
        assertEquals(null, removed.cell, "the cell was visited once and dropped the member")
        assertEquals(listOf(kept), cell.members)
        cells.frame(rc, listOf(kept))
        assertEquals(listOf(kept), cells.culled, "then it is culled again")
    }

    @Test
    fun memberMovingOutOfACellOutOfViewHasTheCellVisited() {
        val cells = TestBatchCells()
        val kept = point(48.5, 31.0)
        val mover = point(48.6, 31.1)
        cells.frame(rc, listOf(kept, mover))
        val cell = kept.cell!!
        cell.boundsPoint = Vec3(100.0, 0.0, 0.0) // out of view from the next frame on
        cells.frame(rc, listOf(kept, mover))
        cells.frame(rc, listOf(kept, mover))
        assertEquals(setOf(kept, mover), cells.culled.toSet())
        assertTrue(cell.hasBounds)

        mover.extent!!.setPoint(-30.0, -100.0)
        mover.isPlaced = false
        cells.frame(rc, listOf(kept, mover))
        assertNotSame(cell, mover.cell)
        assertFalse(cell.hasBounds, "the cell it left is visited next frame, to drop what it kept of the member")
        cells.frame(rc, listOf(kept, mover))
        assertTrue(kept in cells.rendered)
        cells.frame(rc, listOf(kept, mover))
        assertEquals(listOf(kept), cells.culled, "then it is culled again")
    }

    @Test
    fun memberMovingWithinItsCellOutOfViewKeepsTheCellCulled() {
        val cells = TestBatchCells()
        val mover = point(48.5, 31.0)
        cells.frame(rc, listOf(mover))
        val cell = mover.cell!!
        cell.boundsPoint = Vec3(100.0, 0.0, 0.0)
        cells.frame(rc, listOf(mover))
        repeat(3) {
            mover.extent!!.setPoint(48.5 + it * 0.01, 31.0)
            mover.isPlaced = false
            cells.frame(rc, listOf(mover))
            assertEquals(listOf(mover), cells.culled)
            assertTrue(cell.hasBounds)
        }
    }

    @Test
    fun nodesLeftEmptyAreDropped() {
        val cells = TestBatchCells(maxCellMembers = 2)
        // A dense group splits its cells down a few levels, then moves on across the map.
        fun group(latitude: Double, longitude: Double) = List(3) { point(latitude + it * 0.001, longitude) }
        val members = group(48.5, 31.0)
        cells.frame(rc, members)
        val nodesAtStart = cells.nodeCount()
        assertTrue(nodesAtStart > 10, "the group split its cells deep")
        for (step in 1..20) {
            for ((i, member) in members.withIndex()) {
                member.extent!!.setPoint(48.5 + i * 0.001, 31.0 + step * 2.0)
                member.isPlaced = false
            }
            cells.frame(rc, members)
            assertTrue(cells.nodeCount() <= nodesAtStart + 10, "step $step: only the group's current branch is kept")
        }
        cells.frame(rc, emptyList())
        assertEquals(0, cells.nodeCount(), "an empty index keeps only the top-level nodes")
    }

    @Test
    fun splitNodeLeftEmptyBecomesALeafAgain() {
        val cells = TestBatchCells(maxCellMembers = 2)
        val points = listOf(point(20.0, 20.0), point(20.0, 70.0), point(70.0, 20.0), point(70.0, 70.0))
        cells.frame(rc, points)
        assertEquals(1, points[0].cell!!.node!!.level)
        cells.frame(rc, emptyList())
        val newcomer = point(20.0, 20.0)
        cells.frame(rc, listOf(newcomer))
        assertEquals(0, newcomer.cell!!.node!!.level, "the top-level node holds members again")
    }
}
