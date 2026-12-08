package earth.worldwind.render.batch

import earth.worldwind.geom.Vec3
import earth.worldwind.globe.Globe
import earth.worldwind.globe.projection.MercatorProjection
import earth.worldwind.render.RenderContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * Checks that [BatchIndexes] gives each window and globe offset its own index, keeps them across frames, drops idle
 * ones (a side copy out of view, a layer no longer drawn, a window that went away) by each window's own frames, and
 * creates none for picking.
 */
class BatchIndexesTest {
    private fun indexes() = BatchIndexes { offset -> TestBatchCells(offset = offset) }

    /** A drawn frame of [rc]'s window in which the layer renders through [indexes] (or not, without them). */
    private fun drawFrame(rc: RenderContext, indexes: BatchIndexes<TestMember, TestBatchCells>? = null) {
        indexes?.indexFor(rc)
        rc.sweepBatchIndexes()
    }

    @Test
    fun eachWindowHasItsOwnIndex() {
        val indexes = indexes()
        val main = testWindow()
        val second = testWindow(Globe(projection = MercatorProjection()))
        val mainCells = assertNotNull(indexes.indexFor(main))
        val secondCells = assertNotNull(indexes.indexFor(second))
        assertNotSame(mainCells, secondCells)
        assertSame(mainCells, indexes.indexFor(main))
        assertSame(secondCells, indexes.indexFor(second))
        indexes.clear()
        assertEquals(0, indexes.size)
    }

    @Test
    fun eachOffsetPassOfOneFrameHasItsOwnIndex() {
        val indexes = indexes()
        val globe = Globe(projection = MercatorProjection())
        val rc = testWindow(globe)
        fun at(offset: Globe.Offset) = globe.run { this.offset = offset; assertNotNull(indexes.indexFor(rc)) }
        val center = at(Globe.Offset.Center)
        val right = at(Globe.Offset.Right)
        val left = at(Globe.Offset.Left)
        assertEquals(3, setOf(center, right, left).size)
        assertEquals(Globe.Offset.Right, right.offset)
        repeat(3) {
            assertSame(center, at(Globe.Offset.Center))
            assertSame(right, at(Globe.Offset.Right))
            assertSame(left, at(Globe.Offset.Left))
        }
        indexes.clear()
    }

    @Test
    fun releasedWindowDropsItsIndexes() {
        val indexes = indexes()
        val old = testWindow()
        val recreated = testWindow()
        val oldCells = assertNotNull(indexes.indexFor(old))
        val member = TestMember(CellExtent().setPoint(48.5, 31.0))
        oldCells.frame(old, listOf(member))
        assertNotNull(member.cell)
        val newCells = assertNotNull(indexes.indexFor(recreated))
        assertNotSame(oldCells, newCells, "the new window does not reuse the old one's state")
        old.releaseBatchIndexes()
        assertEquals(1, indexes.size)
        assertNull(member.cell, "and let go of its members")
        indexes.clear()
    }

    @Test
    fun windowThatNeverToldIsDroppedAfterLongUseElsewhere() {
        val indexes = indexes()
        val old = testWindow()
        val other = testWindow()
        assertNotNull(indexes.indexFor(old))
        repeat(BatchIndexes.ORPHAN_FRAMES.toInt()) { drawFrame(other, indexes) }
        assertEquals(2, indexes.size, "within the orphan limit")
        drawFrame(other, indexes)
        assertEquals(1, indexes.size)
        indexes.clear()
    }

    @Test
    fun idleWindowKeepsItsIndexWhileAnotherDraws() {
        val indexes = indexes()
        val idle = testWindow()
        val busy = testWindow()
        val idleCells = assertNotNull(indexes.indexFor(idle))
        drawFrame(idle)
        repeat(BatchIndexes.IDLE_FRAMES.toInt() * 3) { drawFrame(busy, indexes) }
        assertSame(idleCells, indexes.indexFor(idle), "frames of another window do not age it")
        indexes.clear()
    }

    @Test
    fun layerNoLongerDrawnIsDroppedByItsWindow() {
        val indexes = indexes()
        val rc = testWindow()
        val cells = assertNotNull(indexes.indexFor(rc))
        val member = TestMember(CellExtent().setPoint(48.5, 31.0))
        cells.frame(rc, listOf(member))
        rc.sweepBatchIndexes() // the end of the frame that used it
        // Disabled, or removed from the layer list: the window keeps drawing without it.
        repeat(BatchIndexes.IDLE_FRAMES.toInt() - 1) { drawFrame(rc) }
        assertEquals(1, indexes.size, "within the idle limit")
        drawFrame(rc)
        assertEquals(0, indexes.size)
        assertNull(member.cell, "and its members are detached")
    }

    @Test
    fun idleSideCopyIsDroppedButAnIdleMapIsNot() {
        val indexes = indexes()
        val globe = Globe(projection = MercatorProjection())
        val rc = testWindow(globe)
        val center = assertNotNull(indexes.indexFor(rc))
        globe.offset = Globe.Offset.Right
        val right = assertNotNull(indexes.indexFor(rc))
        rc.sweepBatchIndexes()
        globe.offset = Globe.Offset.Center
        repeat(BatchIndexes.IDLE_FRAMES.toInt() - 1) { drawFrame(rc, indexes) }
        globe.offset = Globe.Offset.Right
        assertSame(right, indexes.indexFor(rc), "still within the idle limit")
        rc.sweepBatchIndexes()
        globe.offset = Globe.Offset.Center
        repeat(BatchIndexes.IDLE_FRAMES.toInt() + 1) { drawFrame(rc, indexes) }
        assertEquals(1, indexes.size)
        assertSame(center, indexes.indexFor(rc), "the center copy drawn every frame stays")
        indexes.clear()
    }

    @Test
    fun pickingCreatesNoIndex() {
        val indexes = indexes()
        val rc = testWindow()
        rc.isPickMode = true
        assertNull(indexes.indexFor(rc))
        assertEquals(0, indexes.size)
        rc.isPickMode = false
        val cells = assertNotNull(indexes.indexFor(rc))
        rc.isPickMode = true
        assertSame(cells, indexes.indexFor(rc))
        indexes.clear()
    }

    @Test
    fun removeReachesEveryIndex() {
        val indexes = indexes()
        val main = testWindow()
        val second = testWindow()
        val member = TestMember(CellExtent().setPoint(48.5, 31.0))
        val mainCells = assertNotNull(indexes.indexFor(main))
        mainCells.frame(main, listOf(member))
        val cell = assertNotNull(member.cell)
        cell.boundsPoint = Vec3()
        mainCells.frame(main, listOf(member))
        assertTrue(cell.hasBounds)
        // An index the member never joined ignores it.
        assertNotNull(indexes.indexFor(second)).frame(second, emptyList())
        indexes.remove(member)
        assertFalse(cell.hasBounds, "its cell is visited on the next frame")
        assertNull(member.cell, "and the member no longer holds its cell")
        indexes.clear()
    }
}
