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

    /** Step costs run in the current frame, for per-frame assertions. */
    private val stepsInFrame = ArrayList<Long>()

    /** An upload whose steps cost [stepCosts] nanoseconds on the fake clock. */
    private inner class FakeUpload(vararg val stepCosts: Long) : GpuUpload {
        var steps = 0
        var failed = false
        var released = false
        var throwOnStep = false
        var canUpload = true
        override val isUploadComplete get() = failed || released || steps >= stepCosts.size
        override val nextUploadStepKey get() =
            GpuUpload.uploadStepKey(GpuUpload.STEP_CREATE, (stepCosts[steps.coerceAtMost(stepCosts.size - 1)] / 1000).toInt(), 1)
        override fun canUploadStep(dc: DrawContext) = canUpload
        override fun uploadStep(dc: DrawContext): Boolean {
            val cost = stepCosts[steps++]
            scheduler.clock += cost
            stepsInFrame.add(cost)
            if (throwOnStep) throw IllegalStateException("upload failed")
            return isUploadComplete
        }
        override fun onUploadFailed() { failed = true }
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
        scheduler = FakeClockScheduler()
        dc.uploadLimits = GpuUploadLimits(minBudgetNanos = 4 * ms, maxBudgetNanos = 4 * ms)
    }

    /** Runs one frame: requests [uploads], processes, and reports [frameWork] of other GL work. */
    private fun frame(uploads: List<GpuUpload>, frameWork: Long = 0L, immediateBefore: Long = 0L): Long {
        stepsInFrame.clear()
        if (immediateBefore > 0) scheduler.chargeImmediate(immediateBefore)
        val before = scheduler.clock
        scheduler.processUploads(dc, uploads)
        val spent = scheduler.clock - before
        scheduler.endFrame(frameWork + spent + immediateBefore)
        return spent
    }

    /** The budget of the next frame after [frames] frames whose other GL work took [frameWork]. */
    private fun budgetAfter(frames: Int, frameWork: Long): Long {
        repeat(frames) { scheduler.endFrame(frameWork) }
        scheduler.processUploads(dc, emptyList())
        return scheduler.budgetNanos
    }

    private fun List<FakeUpload>.pending() = filterNot { it.isUploadComplete }

    @Test
    fun fasterStepsFitMoreUploadsIntoTheSameTimeBudget() {
        val fast = List(40) { FakeUpload(1 * ms) }
        val slow = List(40) { FakeUpload(4 * ms) }
        repeat(5) { frame(fast.pending()) }
        setUp()
        repeat(5) { frame(slow.pending()) }
        // Fast: 4 per frame. Slow: 1 per frame.
        assertEquals(20, fast.count { it.isUploadComplete })
        assertEquals(5, slow.count { it.isUploadComplete })
    }

    @Test
    fun noFrameSpendsMoreThanTheBudgetOnStepsThatFit() {
        val uploads = List(100) { FakeUpload(1 * ms + 300_000) }
        repeat(30) {
            val spent = frame(uploads.pending())
            assertTrue(spent <= 4 * ms, "frame spent ${spent / 1e6} ms")
        }
    }

    @Test
    fun unusedTimeIsNotCarriedOver() {
        repeat(10) { frame(emptyList()) } // idle frames
        val uploads = List(50) { FakeUpload(1 * ms) }
        frame(uploads.take(1)) // measure the step kind
        assertEquals(4 * ms, frame(uploads.pending()), "an idle stretch earns no extra time")
    }

    @Test
    fun budgetIsTheTimeLeftByOtherGlWork() {
        dc.uploadLimits = GpuUploadLimits(minBudgetNanos = 1 * ms, maxBudgetNanos = 8 * ms)
        val budget = budgetAfter(20, 14 * ms)
        assertTrue(kotlin.math.abs(16_666_667L - 14 * ms - budget) < 50_000L, "budget $budget")
        assertEquals(8 * ms, budgetAfter(20, 2 * ms))
        assertEquals(1 * ms, budgetAfter(20, 30 * ms))
    }

    @Test
    fun changedLimitsApplyFromTheNextFrame() {
        dc.uploadLimits = GpuUploadLimits(minBudgetNanos = 1 * ms, maxBudgetNanos = 8 * ms)
        assertEquals(8 * ms, budgetAfter(20, 2 * ms))
        dc.uploadLimits = GpuUploadLimits(minBudgetNanos = 1 * ms, maxBudgetNanos = 12 * ms)
        assertEquals(12 * ms, budgetAfter(1, 2 * ms))
    }

    @Test
    fun aStepLongerThanTheBudgetRunsAloneInItsFrame() {
        // 2048² allocations of 12 ms against a 4 ms budget, each followed by small strips.
        val uploads = List(6) { FakeUpload(12 * ms, 400_000, 400_000, 400_000, 400_000) }
        var frames = 0
        while (uploads.pending().isNotEmpty() && frames < 60) {
            frame(uploads.pending())
            frames++
            if (stepsInFrame.any { it > 4 * ms }) assertEquals(1, stepsInFrame.size, "long step shared its frame: $stepsInFrame")
        }
        assertTrue(uploads.all { it.isUploadComplete }, "all uploads finish")
        assertTrue(frames <= 2 * uploads.size + 1, "took $frames frames") // allocation frames alternate with strip frames
    }

    @Test
    fun shortStepsDoNotStarveALongOne() {
        val short = List(200) { FakeUpload(1 * ms) }
        frame(short.take(1)) // short steps are measured
        val long = FakeUpload(10 * ms)
        frame(listOf(long)) // the long one is measured
        val long2 = FakeUpload(10 * ms)
        // The long one is requested last, so short ones always take the start of the frame.
        frame(short.pending() + long2)
        assertTrue(!long2.isUploadComplete)
        frame(short.pending() + long2)
        assertTrue(long2.isUploadComplete, "passed over once, it goes first next frame")
        assertEquals(listOf(10 * ms), stepsInFrame, "and runs alone")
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
    fun immediateUploadsBeforeTheStepsComeOutOfThatFramesBudget() {
        val uploads = List(20) { FakeUpload(1 * ms) }
        frame(uploads.take(1)) // measure
        assertEquals(1 * ms, frame(uploads.pending(), immediateBefore = 3 * ms))
        assertEquals(4 * ms, frame(uploads.pending()), "the next frame has its full budget again")
    }

    @Test
    fun unbudgetedRunsEverythingRequested() {
        dc.uploadLimits = GpuUploadLimits(isBudgeted = false)
        val uploads = List(10) { FakeUpload(5 * ms, 5 * ms) }
        frame(uploads)
        assertTrue(uploads.all { it.isUploadComplete })
    }

    @Test
    fun aFailedStepEndsItsUpload() {
        val failing = FakeUpload(1 * ms, 1 * ms, 1 * ms).apply { throwOnStep = true }
        repeat(5) { frame(listOf(failing)) }
        assertEquals(1, failing.steps, "a failed upload is not retried")
        assertTrue(failing.isUploadComplete)
        assertTrue(!scheduler.hasPendingUploads, "a failed upload keeps no frames coming")
    }

    @Test
    fun anUploadReleasedMidwayLeavesWithoutATimedStep() {
        val upload = FakeUpload(8 * ms, 1 * ms, 1 * ms)
        frame(listOf(upload)) // the 8 ms step runs alone and is measured
        val key = GpuUpload.uploadStepKey(GpuUpload.STEP_CREATE, 8000, 1)
        assertEquals(8 * ms, scheduler.estimateNanos(key))
        upload.released = true
        frame(emptyList())
        assertEquals(1, upload.steps, "no step runs after the release")
        assertEquals(8 * ms, scheduler.estimateNanos(key), "and no step time is recorded")
        assertTrue(!scheduler.hasPendingUploads)
    }

    @Test
    fun anUploadAnotherContextOwnsIsSkippedUntimed() {
        val upload = FakeUpload(1 * ms).apply { canUpload = false }
        repeat(3) { frame(listOf(upload)) }
        assertEquals(0, upload.steps)
        assertEquals(-1L, scheduler.estimateNanos(upload.nextUploadStepKey))
        upload.canUpload = true
        frame(listOf(upload))
        assertTrue(upload.isUploadComplete)
    }
}
