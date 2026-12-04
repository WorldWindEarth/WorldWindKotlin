package earth.worldwind.render.batch

import earth.worldwind.draw.UploadQueue
import earth.worldwind.render.RenderContext
import earth.worldwind.render.RenderResourceCache
import kotlin.test.Test
import kotlin.test.assertEquals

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
}
