package earth.worldwind.render.batch

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertSame

/**
 * Checks that [BatchSlotStore] finds a member's slot by the index it belongs to, keeps the single-index case in the
 * field itself, and reuses the places of indexes the member left instead of growing.
 */
class BatchSlotStoreTest {
    private class Slot(owner: BatchCell) : BatchSlot(owner)

    private fun slotOf(index: TestBatchCells) = Slot(TestCell(index, null))

    @Test
    fun oneIndexKeepsTheSlotInTheField() {
        val index = TestBatchCells()
        val slot = slotOf(index)
        val store = BatchSlotStore.set(null, index, slot)
        assertSame(slot, store)
        assertSame(slot, BatchSlotStore.get(store, index))
        assertNull(BatchSlotStore.get(store, TestBatchCells()), "another index has no slot here")
        assertNull(BatchSlotStore.set(store, index, null))
    }

    @Test
    fun eachIndexHasItsOwnSlot() {
        val first = TestBatchCells()
        val second = TestBatchCells()
        val a = slotOf(first)
        val b = slotOf(second)
        var store = BatchSlotStore.set(null, first, a)
        store = BatchSlotStore.set(store, second, b)
        assertSame(a, BatchSlotStore.get(store, first))
        assertSame(b, BatchSlotStore.get(store, second))
        // A new slot of the same index (a member moved to another cell) replaces the old one.
        val moved = slotOf(first)
        store = BatchSlotStore.set(store, first, moved)
        assertSame(moved, BatchSlotStore.get(store, first))
        assertSame(b, BatchSlotStore.get(store, second))
    }

    @Test
    fun indexesComingAndGoingDoNotGrowTheStore() {
        val kept = TestBatchCells()
        var store = BatchSlotStore.set(null, kept, slotOf(kept))
        repeat(100) {
            // A window recreated over and over: each new index takes the place the dropped one gave back.
            val index = TestBatchCells()
            store = BatchSlotStore.set(store, index, slotOf(index))
            store = BatchSlotStore.set(store, index, null)
        }
        assertEquals(4, assertIs<Array<*>>(store).size)
        assertSame(kept, BatchSlotStore.get(store, kept)?.owner?.owner)
    }
}
