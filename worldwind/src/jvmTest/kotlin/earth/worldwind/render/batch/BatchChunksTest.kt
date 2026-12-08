package earth.worldwind.render.batch

import earth.worldwind.draw.UploadQueue
import earth.worldwind.render.RenderContext
import earth.worldwind.render.RenderResourceCache
import earth.worldwind.util.NumericArray
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotSame
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * Checks that [BatchChunks] hands out every chunk's buffer once per frame, in turns that start after the chunk that
 * last used the upload budget, that the budget is shared by the cells of an index, and that a dropped frame's uploads
 * do not hold back the next ones.
 */
class BatchChunksTest {
    private val rc = RenderContext().also { it.renderResourceCache = RenderResourceCache() }
    /** One budget upload per frame, shared. */
    private val budget = UploadBudget(1)
    /** Three chunks of two primitives, one int each. */
    private val chunks = newChunks()

    private fun newChunks() = BatchChunks(primitiveInts = 1, chunkPrimitives = 2, growthPrimitives = 2, budget = budget)

    /** Fetches every chunk's buffer as a batch does in a frame, and returns the chunks in the order fetched. */
    private fun frame(frame: Long, chunks: BatchChunks = this.chunks): List<Int> {
        chunks.beginUploads()
        return List(chunks.chunkCount) { chunks.uploadOrder(it).also { index -> chunks.buffer(rc, frame, index) } }
    }

    /** An upload queue whose uploads complete without a GL context. */
    private class TestUploadQueue : UploadQueue() {
        /** The data arrays queued for upload, in order. */
        fun arrays() = (0 until size).map { (entries[it]!!.array as NumericArray.Ints).array }

        fun complete() {
            for (i in 0 until size) entries[i]?.run {
                buffer?.version = version
                onUploaded?.invoke()
                recycle()
            }
            size = 0
        }
    }

    private val queue = TestUploadQueue().also { rc.uploadQueue = it }

    @Test
    fun everyChunkOncePerFrameWhenABudgetUploadMovesTheTurn() {
        chunks.layout(6)
        assertEquals(listOf(0, 1, 2), frame(1), "a layout uploads every chunk without moving the turn")
        queue.complete()
        chunks.dataFor(0)
        assertEquals(listOf(0, 1, 2), frame(2), "the budget upload of chunk 0 does not skip chunk 1")
        assertEquals(listOf(1, 2, 0), frame(3), "the next frame starts after the chunk that used the budget")
    }

    @Test
    fun budgetIsSharedByTheCellsOfAnIndex() {
        val other = newChunks()
        chunks.layout(2)
        other.layout(2)
        frame(1)
        frame(1, other)
        assertEquals(2, queue.count, "layouts upload whatever the budget")
        queue.complete()
        chunks.dataFor(0)
        other.dataFor(0)
        frame(2)
        frame(2, other)
        assertEquals(1, queue.count, "the first cell took the frame's only upload, the second waits")
        queue.complete()
        frame(3)
        frame(3, other)
        assertEquals(1, queue.count, "the second cell's turn")
    }

    @Test
    fun droppedFrameDoesNotHoldBackUploads() {
        chunks.layout(2)
        frame(1)
        assertEquals(1, queue.count)
        queue.clearUploads() // the frame was dropped, not drawn
        chunks.dataFor(0)
        frame(2)
        assertEquals(1, queue.count, "the change uploads although the dropped upload never reached the GL thread")
    }

    @Test
    fun layoutSizesChunksAndMapsPrimitives() {
        chunks.layout(5)
        assertEquals(3, chunks.chunkCount)
        assertEquals(5, chunks.primitiveCount)
        assertEquals(2, chunks.chunkOf(4))
        assertEquals(4, chunks.firstPrimitiveOf(2))
        assertEquals(1, chunks.offsetOf(3))
        chunks.clear()
        assertEquals(0, chunks.chunkCount)
        assertEquals(0, chunks.primitiveCount)
    }

    @Test
    fun unchangedChunksOfferNoUpload() {
        chunks.layout(4)
        frame(1)
        queue.complete()
        frame(2)
        assertEquals(0, queue.count)
    }

    /** One unbounded chunk, as a shape batch's buffer is. */
    private fun unbounded() = BatchChunks(primitiveInts = 1, chunkPrimitives = BatchChunks.UNBOUNDED, growthPrimitives = 4, budget = null)

    @Test
    fun unboundedChunkUploadsItsDataWithoutACopy() {
        val chunks = unbounded()
        chunks.layout(4)
        val data = chunks.dataFor(0)
        frame(1, chunks)
        assertSame(data, queue.arrays().single(), "the upload reads the chunk's own data")
    }

    @Test
    fun layoutWhileAnUploadIsInFlightLeavesItsDataAlone() {
        val chunks = unbounded()
        chunks.layout(4)
        chunks.dataFor(0).fill(1)
        frame(1, chunks)
        val inFlight = queue.arrays().single()

        // Rebuilt before the GL thread reached the upload: the new layout writes elsewhere.
        chunks.layout(4)
        val rewritten = chunks.dataFor(0)
        rewritten.fill(2)
        assertNotSame(inFlight, rewritten)
        assertContentEquals(intArrayOf(1, 1, 1, 1), inFlight, "the upload in flight still holds its frame's data")
        frame(2, chunks)
        assertSame(rewritten, queue.arrays()[1], "the new layout uploads at once, as a layout must")

        // Once uploaded, a layout writes in place again.
        queue.complete()
        chunks.layout(4)
        assertSame(rewritten, chunks.dataFor(0), "no new array when nothing reads the data")
    }

    @Test
    fun droppedUploadFreesUnboundedDataToo() {
        val chunks = unbounded()
        chunks.layout(4)
        val data = chunks.dataFor(0)
        frame(1, chunks)
        queue.clearUploads() // the frame was dropped, not drawn
        chunks.layout(4)
        assertSame(data, chunks.dataFor(0))
    }

    @Test
    fun trimKeepsTheDataAndDropsSpareCapacity() {
        val wide = BatchChunks(primitiveInts = 1, chunkPrimitives = 8, growthPrimitives = 2, budget = budget)
        wide.layout(8)
        wide.layout(2)
        wide.dataFor(1)[wide.offsetOf(1)] = 42
        assertEquals(8, wide.dataFor(0).size, "a layout that shrinks keeps the capacity")
        wide.trim()
        assertEquals(2, wide.dataFor(0).size)
        assertEquals(42, wide.dataFor(1)[wide.offsetOf(1)])
    }

    /** An unbounded chunk that hands its data over to its upload, as a shape batch's buffers do. */
    private fun handingOver() = BatchChunks(
        primitiveInts = 1, chunkPrimitives = BatchChunks.UNBOUNDED, growthPrimitives = 4, budget = null,
        keepsUploadedData = false
    )

    @Test
    fun dataIsHandedOverToItsUpload() {
        val chunks = handingOver()
        chunks.layout(4)
        val data = chunks.dataFor(0).also { it.fill(7) }
        frame(1, chunks)
        assertSame(data, queue.arrays().single(), "the upload has the data")
        assertEquals(0, chunks.retainedInts, "the chunk keeps nothing")
        assertFalse(chunks.isDataLost(rc), "an upload in flight is not lost")
        queue.complete()
        assertFalse(chunks.isDataLost(rc), "the buffer has it")
        frame(2, chunks)
        assertEquals(0, queue.count, "nothing to upload again")
    }

    @Test
    fun droppedUploadIsLostUntilTheNextLayout() {
        val chunks = handingOver()
        chunks.layout(4)
        frame(1, chunks)
        queue.clearUploads() // the frame was dropped, not drawn: no buffer took the data
        assertTrue(chunks.isDataLost(rc))
        chunks.layout(4)
        assertFalse(chunks.isDataLost(rc))
        frame(2, chunks)
        assertEquals(1, queue.count, "the new layout uploads")
    }

    @Test
    fun goneBufferIsLostUntilTheNextLayout() {
        val chunks = handingOver()
        chunks.layout(4)
        frame(1, chunks)
        queue.complete()
        rc.renderResourceCache.clear() // evicted, or the GL context lost
        assertTrue(chunks.isDataLost(rc))
        frame(2, chunks)
        assertEquals(0, queue.count, "no data to upload: the owner lays the chunk out again")
        chunks.layout(4)
        assertFalse(chunks.isDataLost(rc))
        frame(3, chunks)
        assertEquals(1, queue.count, "the new layout uploads")
    }

    @Test
    fun keepingChunksKeepTheirUploadedData() {
        val chunks = unbounded()
        chunks.layout(4)
        frame(1, chunks)
        queue.complete()
        frame(2, chunks)
        chunks.trim()
        assertEquals(4, chunks.retainedInts)
        assertFalse(chunks.isDataLost(rc))
    }
}
