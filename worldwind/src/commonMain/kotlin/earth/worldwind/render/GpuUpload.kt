package earth.worldwind.render

import earth.worldwind.draw.DrawContext

/**
 * A GPU resource whose upload the [earth.worldwind.draw.GpuUploadScheduler] can run ahead of
 * drawing, under a per-frame time budget, in one or more steps.
 *
 * A step is the unit the scheduler times and paces. A resource that uploads in one GL call
 * (a plain [Texture]) has one step. A resource whose upload can be split (a large texture:
 * one allocation step, then pixel strips) has several, so a single resource never needs more
 * of one frame than its largest step.
 *
 * Render-thread code requests an upload with [RenderContext.requestGpuUpload] every frame
 * it still needs the resource, and draws a fallback (a coarser tile, an ancestor image, or
 * nothing) until [isUploadComplete] reads true.
 */
interface GpuUpload {
    /**
     * True once no upload work is left: the resource is on the GPU, its upload failed
     * ([onUploadFailed]), or it was released. Written on the GL thread and read on the render
     * thread; a stale `false` only defers the resource by one frame.
     */
    val isUploadComplete: Boolean

    /**
     * Groups steps that cost about the same, so the scheduler can predict the next step's
     * time from the times it measured for earlier steps in the group. Build it with
     * [uploadStepKey]. Only time is ever predicted or budgeted; the key just tells apart
     * steps whose times differ, such as allocating a 2048² texture and a 256² one.
     */
    val nextUploadStepKey: Long

    /**
     * Runs one step on the GL thread. Returns true when the upload is complete (or there is
     * nothing left to upload, for example after [RenderResource.release]).
     */
    fun uploadStep(dc: DrawContext): Boolean

    /**
     * Whether [dc]'s GL thread may run the next step now. False while another GL context that
     * shares this resource is in the middle of uploading it: the scheduler then skips it this
     * frame, without running or timing a step.
     */
    fun canUploadStep(dc: DrawContext): Boolean = true

    /**
     * Called on the GL thread when a step threw. The upload must then report
     * [isUploadComplete], so it is neither retried every frame nor kept pending.
     */
    fun onUploadFailed()

    companion object {
        const val STEP_CREATE = 1
        const val STEP_ALLOCATE = 2
        const val STEP_STRIP = 3

        /** Packs a step kind, a variant flag and the step's dimensions into a [nextUploadStepKey]. */
        fun uploadStepKey(kind: Int, width: Int, height: Int, variant: Int = 0): Long =
            (kind.toLong() shl 56) or ((variant.toLong() and 0xFF) shl 48) or
                ((width.toLong() and 0xFFFFFF) shl 24) or (height.toLong() and 0xFFFFFF)
    }
}
