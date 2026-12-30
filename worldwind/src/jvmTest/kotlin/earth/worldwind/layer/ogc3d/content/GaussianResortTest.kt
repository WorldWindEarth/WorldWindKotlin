package earth.worldwind.layer.ogc3d.content

import earth.worldwind.draw.DrawContext
import earth.worldwind.draw.UploadQueue
import earth.worldwind.render.RenderContext
import earth.worldwind.render.RenderResourceCache
import earth.worldwind.util.kgl.GL_ELEMENT_ARRAY_BUFFER
import earth.worldwind.util.kgl.Kgl
import earth.worldwind.util.kgl.KglBuffer
import io.mockk.clearMocks
import io.mockk.every
import io.mockk.mockk
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals

/** The splat order on the GPU follows the view, also for a tile that was unloaded and loaded again. */
class GaussianResortTest {
    /** The splat order last uploaded to the GPU. */
    private var gpuOrder: List<Int> = emptyList()
    private val gl = mockk<Kgl>(relaxed = true) {
        every { createBuffer() } returns KglBuffer(1)
        every { bufferData(GL_ELEMENT_ARRAY_BUFFER, any(), any<IntArray>(), any(), any()) } answers {
            gpuOrder = thirdArg<IntArray>().toList()
        }
    }
    private val dc = DrawContext(gl)
    private val queue = UploadQueue()
    private val rc = RenderContext().apply {
        renderResourceCache = RenderResourceCache(1L shl 20)
        uploadQueue = queue
    }

    /** Splats at x = 0, 1, 2, 3. */
    private fun load() = GaussianContent(rtcCenter = null).apply {
        prepareGaussianContent(
            GaussianPayload(
                splatCount = 4,
                centers = FloatArray(12) { if (it % 3 == 0) (it / 3).toFloat() else 0f },
                scales = FloatArray(12) { 0.1f },
                rotations = FloatArray(16) { if (it % 4 == 3) 1f else 0f },
                opacities = FloatArray(4) { 1f },
                rgba = ByteArray(16) { -1 },
            ),
            contentUri = "tile.spz",
        )
    }

    /** One render frame looking along x with the sign of [fx], up to the end of its background sort. */
    private fun GaussianContent.render(fx: Float) {
        syncGaussianContentGpu(rc)
        resortByCamera(rc, fx, 0f, 0f)
        val end = System.nanoTime() + 2_000_000_000L
        while (sortJobInFlight && !sortPending && queue.count == 0 && System.nanoTime() < end) Thread.sleep(1)
        Thread.sleep(20)
    }

    private fun GaussianContent.frames(fx: Float, count: Int = 4) = repeat(count) {
        render(fx)
        queue.processUploads(dc)
    }

    private val backToFrontAlongPlusX = listOf(3, 2, 1, 0)
    private val backToFrontAlongMinusX = listOf(0, 1, 2, 3)

    @AfterTest
    fun forgetCalls() = clearMocks(gl)

    @Test
    fun aLoadedTileFollowsTheView() {
        val content = load()
        content.frames(1f)
        assertEquals(backToFrontAlongPlusX, gpuOrder)
        content.frames(-1f)
        assertEquals(backToFrontAlongMinusX, gpuOrder)
    }

    @Test
    fun aReloadedTileFollowsTheView() {
        val first = load()
        repeat(5) { first.frames(if (it % 2 == 0) 1f else -1f) }
        assertEquals(backToFrontAlongPlusX, gpuOrder)
        first.releaseSortState() // As sweepEvictedGaussianTiles does; the buffers stay in the cache

        load().frames(-1f)
        assertEquals(backToFrontAlongMinusX, gpuOrder)
    }

    @Test
    fun aDroppedFrameDoesNotStopTheSorting() {
        val content = load()
        content.frames(1f)
        content.render(-1f) // sorts
        content.render(-1f) // queues the upload
        queue.clearUploads() // As Frame.recycle does with a frame that was never drawn
        content.frames(-1f)
        assertEquals(backToFrontAlongMinusX, gpuOrder)
    }

    /** The first upload is queued by reference, and the first sort then writes into the same array. */
    @Test
    fun theFirstUploadDoesNotShareItsArrayWithTheSort() {
        val content = load()
        var uploaded: IntArray? = null
        every { gl.bufferData(GL_ELEMENT_ARRAY_BUFFER, any(), any<IntArray>(), any(), any()) } answers {
            if (uploaded == null) uploaded = thirdArg()
        }
        content.syncGaussianContentGpu(rc)
        content.resortByCamera(rc, 1f, 0f, 0f)
        val sortTarget = content.sortIndexArray
        val sortRunsNow = content.sortJobInFlight
        queue.processUploads(dc)
        assertEquals(false, sortRunsNow && uploaded === sortTarget, "sort writes the array the GL thread uploads")
    }
}
