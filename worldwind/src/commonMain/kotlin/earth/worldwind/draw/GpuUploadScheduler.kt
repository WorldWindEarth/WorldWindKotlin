package earth.worldwind.draw

import earth.worldwind.render.GpuUpload
import earth.worldwind.util.Logger.ERROR
import earth.worldwind.util.Logger.logMessage
import kotlin.concurrent.Volatile
import kotlin.math.max
import kotlin.time.TimeSource

/**
 * Runs GPU uploads ahead of drawing under a per-frame **time** budget. GL thread only, except
 * [hasPendingUploads].
 *
 * Nothing here counts bytes or uploads. Every step is timed, and the next step's cost is
 * predicted from the times measured for earlier steps with the same [GpuUpload.nextUploadStepKey].
 * So a fast device fits more steps into a frame and a slow device fewer, with no per-device
 * tuning, and a driver whose cost is mostly allocation (Adreno) is modelled as well as one
 * whose cost is mostly copying.
 *
 * **Budget.** Each frame gets the time left over by the GL thread's other work:
 * [GpuUploadLimits.targetFrameNanos] minus the smoothed non-upload GL work of recent frames, kept
 * within [GpuUploadLimits.minBudgetNanos]..[GpuUploadLimits.maxBudgetNanos]. The limits are the
 * frame's [DrawContext.uploadLimits], so a change applies from the next frame on. A device
 * that draws its frame in 4 ms gets the maximum; one already over its frame time gets the
 * minimum. Each frame stands alone: time a frame does not use is not carried over.
 *
 * **Steps longer than the budget** (for example the indivisible GPU memory allocation of a
 * 2048² texture on Adreno) run one at a time, alone in their frame: only when no other step
 * has run yet in that frame, and then nothing else runs after them. If one was passed over
 * because shorter steps came first, it goes first in the next frame, so it cannot be starved.
 *
 * **Work that cannot wait.** Uploads that must happen in the frame before the scheduler runs
 * (buffer uploads drawn this frame) are charged with [chargeImmediate] and come out of that
 * frame's budget. Uploads after it (textures created on their first bind) count as other GL
 * work, so they shrink later budgets. Pick frames charge nothing.
 *
 * **Failures.** A step that throws ends its upload: [GpuUpload.onUploadFailed] marks it
 * complete, so it is not retried every frame and does not keep frames coming.
 *
 * **Requests.** The render thread requests what it still needs every frame
 * ([earth.worldwind.render.RenderContext.requestGpuUpload]). Started uploads always finish,
 * first in the order they started. Requests that have not started and are not requested
 * again are dropped, so tiles that left the view cost nothing.
 */
open class GpuUploadScheduler {

    /** True while uploads remain; the render thread reads it to keep frames coming. */
    @Volatile var hasPendingUploads = false
        private set
    /** This frame's budget, for tests. Set by [processUploads]. */
    var budgetNanos = INITIAL_BUDGET_NANOS
        private set
    /** True while [processUploads] runs a step, so nested texture creation is not charged twice. */
    var isRunningStep = false
        private set

    private val started = ArrayList<GpuUpload>()
    private val queued = ArrayList<GpuUpload>()
    private val queuedSet = HashSet<GpuUpload>()
    private val estimates = HashMap<Long, Long>()
    private var ewmaOtherWorkNanos = -1L
    /** Upload time in this frame so far: immediate uploads charged before [processUploads], then its steps. */
    private var spentThisFrame = 0L
    private var stepNanosThisFrame = 0L
    private var immediateThisFrame = 0L
    private var stepsThisFrame = 0
    private var hasProcessedThisFrame = false
    /** A step longer than the budget that was passed over; it runs first next frame. */
    private var overdue: GpuUpload? = null
    private val clockOrigin = TimeSource.Monotonic.markNow()

    /** Monotonic nanoseconds; tests override it with a fake clock. */
    protected open fun now() = clockOrigin.elapsedNow().inWholeNanoseconds

    /**
     * Takes this frame's requests and runs steps until the budget is spent. Call once per
     * non-pick frame, on the GL thread, before drawing.
     */
    open fun processUploads(dc: DrawContext, requests: List<GpuUpload>) {
        val limits = dc.uploadLimits
        budgetNanos = (if (ewmaOtherWorkNanos < 0) INITIAL_BUDGET_NANOS else limits.targetFrameNanos - ewmaOtherWorkNanos)
            .coerceIn(limits.minBudgetNanos, limits.maxBudgetNanos)
        hasProcessedThisFrame = true
        spentThisFrame = immediateThisFrame
        stepNanosThisFrame = 0L
        stepsThisFrame = 0

        // Unstarted uploads from earlier frames are dropped unless requested again.
        queued.clear()
        queuedSet.clear()
        for (i in started.indices) queuedSet.add(started[i])
        for (i in requests.indices) {
            val upload = requests[i]
            if (!upload.isUploadComplete && queuedSet.add(upload)) queued.add(upload)
        }

        if (!limits.isBudgeted) {
            runUnbudgeted(dc)
        } else {
            val passedOver = overdue
            overdue = null
            if (passedOver != null && !passedOver.isUploadComplete && passedOver in queuedSet && passedOver.canUploadStep(dc)) {
                runStep(dc, passedOver)
            }
            runBudgeted(dc, started)
            runBudgeted(dc, queued)
        }
        // Uploads that started this frame now live in [started]; keep only the untouched ones here.
        var kept = 0
        for (i in queued.indices) {
            val upload = queued[i]
            if (!upload.isUploadComplete && upload !in started) queued[kept++] = upload
        }
        while (queued.size > kept) queued.removeAt(queued.size - 1)

        hasPendingUploads = started.isNotEmpty() || queued.isNotEmpty()
    }

    /**
     * Charges upload time spent outside the scheduler. Before [processUploads] in a frame it
     * comes out of that frame's budget; after it, it counts as other GL work.
     */
    fun chargeImmediate(nanos: Long) {
        if (!hasProcessedThisFrame) immediateThisFrame += nanos
    }

    /**
     * Measures this frame's non-upload GL work, from which the next frames' budgets are sized.
     * Call once per non-pick frame, after drawing.
     */
    open fun endFrame(frameWorkNanos: Long) {
        val otherWork = max(0L, frameWorkNanos - stepNanosThisFrame - immediateThisFrame)
        ewmaOtherWorkNanos = if (ewmaOtherWorkNanos < 0) otherWork
        else (otherWork * EWMA_ALPHA + ewmaOtherWorkNanos * (1.0 - EWMA_ALPHA)).toLong()
        immediateThisFrame = 0L
        hasProcessedThisFrame = false
    }

    /** Forgets all queued work and measurements, for example after a GL context loss. */
    open fun clear() {
        started.clear()
        queued.clear()
        queuedSet.clear()
        estimates.clear()
        overdue = null
        hasPendingUploads = false
    }

    /** Predicted time of [key]'s next step in nanoseconds, or -1 when never measured. */
    fun estimateNanos(key: Long) = estimates[key] ?: -1L

    /** Runs the steps of [list]'s uploads that fit, in order, skipping those that don't fit yet. */
    private fun runBudgeted(dc: DrawContext, list: ArrayList<GpuUpload>) {
        var i = 0
        while (i < list.size) {
            val upload = list[i]
            var done = upload.isUploadComplete
            // Complete (released or failed) uploads leave without a timed step, so a step that does no work
            // never lowers the estimate for real ones. One another GL context is uploading waits its turn.
            while (!done && upload.canUploadStep(dc) && mayRun(upload, estimateNanos(upload.nextUploadStepKey))) {
                done = runStep(dc, upload)
            }
            if (done) {
                list.removeAt(i)
                if (list !== started) started.remove(upload)
            } else i++
        }
    }

    /** Whether [upload]'s next step, predicted to take [predicted] ns (-1: never measured), may run now. */
    private fun mayRun(upload: GpuUpload, predicted: Long): Boolean {
        // Never measured, or longer than the budget: only as the first step of a frame whose budget immediate
        // uploads have not used up, so it runs alone. Passed over, it goes first next frame.
        if (predicted < 0 || predicted > budgetNanos) {
            if (stepsThisFrame == 0 && spentThisFrame < budgetNanos) return true
            if (overdue == null) overdue = upload
            return false
        }
        // Within what is left of this frame's budget.
        return spentThisFrame + predicted <= budgetNanos
    }

    private fun runUnbudgeted(dc: DrawContext) {
        for (list in arrayOf(started, queued)) {
            for (upload in list.toList()) {
                while (!upload.isUploadComplete && upload.canUploadStep(dc)) if (runStep(dc, upload)) break
                if (upload.isUploadComplete) started.remove(upload)
            }
        }
    }

    /** Runs and times one step; returns true when the upload is complete. */
    private fun runStep(dc: DrawContext, upload: GpuUpload): Boolean {
        val key = upload.nextUploadStepKey
        val start = now()
        isRunningStep = true
        val done = try {
            upload.uploadStep(dc)
        } catch (e: Exception) {
            logMessage(ERROR, "GpuUploadScheduler", "runStep", "Exception while uploading '$upload'", e)
            // End it: retrying a failing upload every frame would only repeat the failure.
            try { upload.onUploadFailed() } catch (_: Exception) {}
            true
        } finally {
            isRunningStep = false
        }
        val nanos = now() - start
        spentThisFrame += nanos
        stepNanosThisFrame += nanos
        stepsThisFrame++
        val previous = estimates[key]
        estimates[key] = if (previous == null) nanos else (nanos * EWMA_ALPHA + previous * (1.0 - EWMA_ALPHA)).toLong()
        if (!done && upload !in started) started.add(upload)
        return done
    }

    protected companion object {
        const val EWMA_ALPHA = 0.25
        /** The budget before any frame's GL work has been measured, within the limits. */
        const val INITIAL_BUDGET_NANOS = 4_000_000L
    }
}
