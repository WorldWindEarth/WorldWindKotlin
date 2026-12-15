package earth.worldwind.layer.atmosphere.scattering

import earth.worldwind.draw.DrawContext

/**
 * The window that computes a GPU resource over several frames for every window on its resource cache. The textures and
 * programs are shared between their contexts, a framebuffer is not, so one window at a time does the work: the first
 * to draw, until it stops drawing.
 */
internal class ComputingWindow {
    private var holder: DrawContext? = null
    private var contextVersion = NO_CONTEXT
    private var idleDraws = 0

    fun isHeldBy(dc: DrawContext) = dc === holder

    /**
     * Whether [dc] is to do the next part of the work. [onNewContext] is called first when the work starts or goes on
     * in another context: framebuffers made so far are to be forgotten, not deleted, as their names mean nothing there.
     */
    fun claim(dc: DrawContext, onNewContext: () -> Unit): Boolean {
        if (dc !== holder) {
            // The holder draws until the work is done: one that does not is closed, hidden or without the layer.
            if (holder != null && ++idleDraws < MAX_IDLE_DRAWS) return false
            holder = dc
            contextVersion = NO_CONTEXT
        }
        idleDraws = 0
        if (contextVersion != dc.contextVersion) {
            contextVersion = dc.contextVersion
            onNewContext()
        }
        return true
    }

    fun clear() {
        holder = null
        idleDraws = 0
    }

    companion object {
        /** The draws of other windows without one of the holder's after which another takes the work over. */
        const val MAX_IDLE_DRAWS = 60
        private const val NO_CONTEXT = -1L
    }
}
