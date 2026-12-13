package earth.worldwind.draw

import earth.worldwind.render.GpuUpload
import earth.worldwind.util.kgl.Kgl
import java.lang.reflect.Proxy
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class GpuUploadSchedulerTest {
    private val ms = 1_000_000L

    /** Fake clock: steps advance it by their cost instead of taking real time. */
    private class FakeClockScheduler : GpuUploadScheduler() {
        var clock = 0L
        override fun now() = clock
    }

    /** An upload whose steps cost [stepCosts] nanoseconds on the fake clock. */
    private inner class FakeUpload(vararg val stepCosts: Long) : GpuUpload {
        var steps = 0
        override val isUploadComplete get() = steps >= stepCosts.size
        override val nextUploadStepKey get() = GpuUpload.uploadStepKey(GpuUpload.STEP_CREATE, stepCosts[steps].toInt() / 1000, 1)
        override fun uploadStep(dc: DrawContext): Boolean {
            scheduler.clock += stepCosts[steps++]
            return isUploadComplete
        }
    }

    private lateinit var scheduler: FakeClockScheduler
    private val dc = DrawContext(
        Proxy.newProxyInstance(Kgl::class.java.classLoader, arrayOf(Kgl::class.java)) { _, method, _ ->
            when (method.returnType) {
                java.lang.Boolean.TYPE -> false
                Integer.TYPE -> 0
                java.lang.Long.TYPE -> 0L
                java.lang.Float.TYPE -> 0f
                java.lang.Double.TYPE -> 0.0
                else -> null
            }
        } as Kgl
    )

    @BeforeTest
    fun setUp() {
        scheduler = FakeClockScheduler().apply {
            minBudgetNanos = 4 * ms
            maxBudgetNanos = 4 * ms
        }
        scheduler.endFrame(0) // budget = 4 ms
    }

    /** Runs one frame: requests [uploads], processes, and reports [frameWork] of other GL work. */
    private fun frame(uploads: List<GpuUpload>, frameWork: Long = 0L): Long {
        val before = scheduler.clock
        scheduler.processUploads(dc, uploads)
        val spent = scheduler.clock - before
        scheduler.endFrame(frameWork + spent)
        return spent
    }

    @Test
    fun fasterStepsFitMoreUploadsIntoTheSameTimeBudget() {
        val fast = List(40) { FakeUpload(1 * ms) }
        val slow = List(40) { FakeUpload(4 * ms) }
        repeat(5) { frame(fast.filterNot { it.isUploadComplete }) }
        setUp()
        repeat(5) { frame(slow.filterNot { it.isUploadComplete }) }
        // Fast: 4 per frame. Slow: 1 per frame.
        assertEquals(20, fast.count { it.isUploadComplete })
        assertEquals(5, slow.count { it.isUploadComplete })
    }

    @Test
    fun noFrameSpendsMoreThanTheBudgetOnStepsThatFit() {
        val uploads = List(100) { FakeUpload(1 * ms + 300_000) }
        repeat(30) {
            val spent = frame(uploads.filterNot { u -> u.isUploadComplete })
            assertTrue(spent <= 4 * ms, "frame spent ${spent / 1e6} ms")
        }
    }

    @Test
    fun budgetIsTheTimeLeftByOtherGlWork() {
        scheduler.minBudgetNanos = 1 * ms
        scheduler.maxBudgetNanos = 8 * ms
        repeat(20) { scheduler.endFrame(14 * ms) }
        assertTrue(kotlin.math.abs(16_666_667L - 14 * ms - scheduler.budgetNanos) < 50_000L, "budget ${scheduler.budgetNanos}")
        repeat(20) { scheduler.endFrame(2 * ms) }
        assertEquals(8 * ms, scheduler.budgetNanos)
        repeat(20) { scheduler.endFrame(30 * ms) }
        assertEquals(1 * ms, scheduler.budgetNanos)
    }

    @Test
    fun stepsLongerThanTheBudgetRunAloneAndKeepTheAverageWithinBudget() {
        // A 2048² allocation of 12 ms against a 4 ms budget, then small strips.
        val uploads = List(8) { FakeUpload(12 * ms, 400_000, 400_000, 400_000, 400_000) }
        var total = 0L
        val frames = 60
        repeat(frames) {
            val spent = frame(uploads.filterNot { u -> u.isUploadComplete })
            total += spent
            // An allocation never shares its frame with another allocation.
            assertTrue(spent <= 12 * ms + 4 * ms, "frame spent ${spent / 1e6} ms")
        }
        assertTrue(uploads.all { it.isUploadComplete }, "all uploads finish")
        assertTrue(total <= frames * 4 * ms + 12 * ms, "average ${total / frames / 1e6} ms per frame")
    }

    @Test
    fun shortStepsDoNotStarveALongOne() {
        val long = FakeUpload(10 * ms)
        val short = List(200) { FakeUpload(1 * ms) }
        var frames = 0
        while (!long.isUploadComplete && frames < 20) {
            // The long one is requested last, so short ones always come first.
            frame(short.filterNot { it.isUploadComplete } + long)
            frames++
        }
        assertTrue(long.isUploadComplete, "long upload ran within $frames frames")
    }

    @Test
    fun unstartedUploadsThatAreNoLongerRequestedAreDropped() {
        val big = FakeUpload(4 * ms)
        val leftView = List(10) { FakeUpload(4 * ms) }
        frame(listOf(big) + leftView) // measures and runs `big` only
        frame(emptyList())
        frame(emptyList())
        assertTrue(leftView.none { it.steps > 0 })
        assertTrue(!scheduler.hasPendingUploads)
    }

    @Test
    fun startedUploadsFinishWithoutBeingRequestedAgain() {
        val staged = FakeUpload(2 * ms, 1 * ms, 1 * ms, 1 * ms, 1 * ms)
        frame(listOf(staged))
        repeat(5) { frame(emptyList()) }
        assertTrue(staged.isUploadComplete)
        assertTrue(!scheduler.hasPendingUploads)
    }

    @Test
    fun immediateUploadsComeOutOfTheSameBudget() {
        val uploads = List(20) { FakeUpload(1 * ms) }
        frame(uploads) // measure: 4 uploads run
        scheduler.chargeImmediate(8 * ms) // e.g. buffers drawn this frame
        assertEquals(0L, frame(uploads.filterNot { it.isUploadComplete }), "debt of 4 ms after this frame's 4 ms credit")
        assertEquals(0L, frame(uploads.filterNot { it.isUploadComplete }), "debt repaid, credit 0")
        assertEquals(4 * ms, frame(uploads.filterNot { it.isUploadComplete }))
    }

    @Test
    fun unbudgetedRunsEverythingRequested() {
        scheduler.isBudgeted = false
        val uploads = List(10) { FakeUpload(5 * ms, 5 * ms) }
        frame(uploads)
        assertTrue(uploads.all { it.isUploadComplete })
    }
}
