package earth.worldwind.util

/**
 * A pool of drawables that lets go of instances it no longer needs. Drawables are acquired on the render thread and
 * released on the draw thread, so the pool holds as many as were ever in use at once: one frame that offers many
 * drawables (a picking frame, a burst of individual shapes while batches build) would keep that many alive for good.
 *
 * The render thread counts the instances acquired in each frame and calls [endFrame] after it. Every [TRIM_FRAMES]
 * frames the pool keeps as many idle instances as the most any of those frames acquired, plus a few, and drops the
 * rest. That covers the next frame on its own: the instances of the frame being drawn meanwhile are not idle, and come
 * back once drawn. The pool only grows back by allocating when a later frame needs more.
 *
 * [acquire] and [endFrame] must be called on the render thread; [release] may be called on any thread.
 */
class DrawablePool<T> : Pool<T> {
    private val pool = SynchronizedPool<T>()
    private val scratch = ArrayList<T>()
    private var acquiredThisFrame = 0
    private var peakPerFrame = 0
    private var frames = 0

    override fun acquire(): T? {
        acquiredThisFrame++
        return pool.acquire()
    }

    override fun release(instance: T?) = pool.release(instance)

    /** Ends a render frame: notes its demand and trims the idle instances every [TRIM_FRAMES] frames. */
    fun endFrame() {
        if (acquiredThisFrame > peakPerFrame) peakPerFrame = acquiredThisFrame
        acquiredThisFrame = 0
        if (++frames < TRIM_FRAMES) return
        val keep = peakPerFrame + MIN_KEEP
        frames = 0
        peakPerFrame = 0
        // Drain what is idle now (the draw thread may release more meanwhile, which stays), keep the first ones.
        while (true) scratch.add(pool.acquire() ?: break)
        for (i in 0 until minOf(keep, scratch.size)) pool.release(scratch[i])
        scratch.clear()
    }

    companion object {
        /** Render frames between trims. */
        const val TRIM_FRAMES = 120
        /** Idle instances always kept, so a pool that is rarely used does not allocate on each use. */
        const val MIN_KEEP = 16
    }
}
