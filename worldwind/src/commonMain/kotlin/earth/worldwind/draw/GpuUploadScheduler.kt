package earth.worldwind.draw

import earth.worldwind.render.GpuUpload
import earth.worldwind.util.Logger.ERROR
import earth.worldwind.util.Logger.logMessage
import kotlin.concurrent.Volatile
import kotlin.math.max
import kotlin.math.min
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
 * [targetFrameNanos] minus the smoothed non-upload GL work of recent frames, kept within
 * [minBudgetNanos]..[maxBudgetNanos]. A device that draws its frame in 4 ms gets the maximum;
 * one already over its frame time gets the minimum.
 *
 * **Credit.** Unused budget carries over as credit, up to [maxCreditNanos]. Steps longer than
 * one frame's budget (for example the indivisible GPU memory allocation of a 2048² texture
 * on Adreno) run alone at the start of a frame once enough credit has built up, or, so that
 * shorter steps cannot starve them, after [maxWaitFrames] frames once no debt is left. A step
 * that overruns leaves the credit negative, and the following frames pay it back before any
 * other work runs. Over time, uploads take about the budget on average.
 *
 * **Work that cannot wait.** Uploads that must happen inside the frame (buffer uploads drawn
 * this frame, textures created on their first bind) are charged with [chargeImmediate], so
 * they come out of the same budget.
 *
 * **Requests.** The render thread requests what it still needs every frame
 * ([earth.worldwind.render.RenderContext.requestGpuUpload]). Started uploads always finish,
 * first in the order they started. Requests that have not started and are not requested
 * again are dropped, so tiles that left the view cost nothing.
 */
open class GpuUploadScheduler {
    /** When false, every requested upload runs to completion in the frame it is requested,
     *  with no budget (for comparison runs). */
    var isBudgeted = true
    /** The frame time the budget aims for: 60 fps by default. */
    var targetFrameNanos = 16_666_667L
    var minBudgetNanos = 1_000_000L
    var maxBudgetNanos = 8_000_000L
    /** Credit cap: the longest one-off step that can run without waiting for [maxWaitFrames]. */
    var maxCreditNanos = 16_000_000L
    /** Frames a step longer than the budget waits for credit before it runs anyway, as soon as no debt is left. */
    var maxWaitFrames = 4

    /** True while uploads remain; the render thread reads it to keep frames coming. */
    @Volatile var hasPendingUploads = false
        private set
    /** This frame's budget, for tests. */
    var budgetNanos = 4_000_000L
        private set
    /** Carried-over budget; negative after an overrun. */
    var creditNanos = 0L
        private set
    /** True while [processUploads] runs a step, so nested texture creation is not charged twice. */
    var isRunningStep = false
        private set

    private val started = ArrayList<GpuUpload>()
    private val queued = ArrayList<GpuUpload>()
    private val queuedSet = HashSet<GpuUpload>()
    private val estimates = HashMap<Long, Long>()
    private var ewmaOtherWorkNanos = -1L
    private var spentThisFrame = 0L
    private var immediateThisFrame = 0L
    private var oversizedWaitFrames = 0
    private var oversizedWaiting = false
    private var waitingUpload: GpuUpload? = null
    private val clockOrigin = TimeSource.Monotonic.markNow()

    /** Monotonic nanoseconds; tests override it with a fake clock. */
    protected open fun now() = clockOrigin.elapsedNow().inWholeNanoseconds

    /**
     * Takes this frame's requests and runs steps until the budget is spent. Call once per
     * non-pick frame, on the GL thread, before drawing.
     */
    open fun processUploads(dc: DrawContext, requests: List<GpuUpload>) {
        spentThisFrame = 0L
        creditNanos = min(creditNanos + budgetNanos, maxCreditNanos)

        // Unstarted uploads from earlier frames are dropped unless requested again.
        queued.clear()
        queuedSet.clear()
        for (i in started.indices) queuedSet.add(started[i])
        for (i in requests.indices) {
            val upload = requests[i]
            if (!upload.isUploadComplete && queuedSet.add(upload)) queued.add(upload)
        }

        if (!isBudgeted) {
            runUnbudgeted(dc)
        } else {
            oversizedWaiting = false
            runOverdue(dc)
            runBudgeted(dc, started)
            runBudgeted(dc, queued)
            if (oversizedWaiting) oversizedWaitFrames++ else {
                waitingUpload = null
                oversizedWaitFrames = 0
            }
        }
        // Uploads that started this frame now live in [started]; keep only the untouched ones here.
        queued.removeAll { it.isUploadComplete || it in started }

        hasPendingUploads = started.isNotEmpty() || queued.isNotEmpty()
    }

    /** Charges upload time spent outside the scheduler (immediate uploads) to the budget. */
    fun chargeImmediate(nanos: Long) {
        immediateThisFrame += nanos
        creditNanos = max(creditNanos - nanos, -MAX_DEBT_FACTOR * maxCreditNanos)
    }

    /**
     * Updates the budget from the GL thread's measured frame work. Call once per non-pick
     * frame, after drawing.
     */
    open fun endFrame(frameWorkNanos: Long) {
        val otherWork = max(0L, frameWorkNanos - spentThisFrame - immediateThisFrame)
        ewmaOtherWorkNanos = if (ewmaOtherWorkNanos < 0) otherWork
        else (otherWork * EWMA_ALPHA + ewmaOtherWorkNanos * (1.0 - EWMA_ALPHA)).toLong()
        budgetNanos = (targetFrameNanos - ewmaOtherWorkNanos).coerceIn(minBudgetNanos, maxBudgetNanos)
        immediateThisFrame = 0L
    }

    /** Forgets all queued work and measurements, for example after a GL context loss. */
    open fun clear() {
        started.clear()
        queued.clear()
        queuedSet.clear()
        estimates.clear()
        creditNanos = 0L
        oversizedWaitFrames = 0
        waitingUpload = null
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
            while (!done && mayRun(upload, estimateNanos(upload.nextUploadStepKey))) done = runStep(dc, upload)
            if (done) {
                list.removeAt(i)
                if (list !== started) started.remove(upload)
            } else i++
        }
    }

    /** Whether [upload]'s next step, predicted to take [predicted] ns (-1: never measured), may run now. */
    private fun mayRun(upload: GpuUpload, predicted: Long): Boolean {
        val allowed = when {
            // Never measured: only as the first step of a frame, so taking the sample costs one frame at most.
            predicted < 0 -> spentThisFrame == 0L && creditNanos > 0L
            // Longer than a frame's budget: alone at frame start, once the credit covers it.
            predicted > budgetNanos -> spentThisFrame == 0L && creditNanos >= min(predicted, maxCreditNanos)
            // Normal step: within what is left of this frame's budget, and covered by the credit.
            else -> return spentThisFrame + predicted <= budgetNanos && predicted <= creditNanos
        }
        if (allowed) {
            if (upload === waitingUpload) waitingUpload = null
            oversizedWaitFrames = 0
        } else {
            oversizedWaiting = true
            if (waitingUpload == null) waitingUpload = upload
        }
        return allowed
    }

    /**
     * Shorter steps earlier in the order take the start of every frame and keep the credit
     * low, so a step that must run alone could wait forever. After [maxWaitFrames] frames, and
     * once no debt is left, the upload that has waited longest runs its step first.
     */
    private fun runOverdue(dc: DrawContext) {
        val upload = waitingUpload ?: return
        if (oversizedWaitFrames < maxWaitFrames || creditNanos < 0L) return
        waitingUpload = null
        oversizedWaitFrames = 0
        if (!upload.isUploadComplete && (upload in started || upload in queuedSet)) runStep(dc, upload)
    }

    private fun runUnbudgeted(dc: DrawContext) {
        for (list in arrayOf(started, queued)) {
            for (upload in list.toList()) {
                while (!upload.isUploadComplete) if (runStep(dc, upload)) break
                started.remove(upload)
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
            true // drop it: retrying a failing upload every frame would only repeat the failure
        } finally {
            isRunningStep = false
        }
        val nanos = now() - start
        spentThisFrame += nanos
        creditNanos = max(creditNanos - nanos, -MAX_DEBT_FACTOR * maxCreditNanos)
        val previous = estimates[key]
        estimates[key] = if (previous == null) nanos else (nanos * EWMA_ALPHA + previous * (1.0 - EWMA_ALPHA)).toLong()
        if (!done && upload !in started) started.add(upload)
        return done
    }

    protected companion object {
        const val EWMA_ALPHA = 0.25
        /** Debt is kept up to this many credit caps, so one huge immediate upload (a first-frame burst)
         *  holds budgeted work back for a bounded number of frames. */
        const val MAX_DEBT_FACTOR = 2L
    }
}
