package earth.worldwind.render.batch

import earth.worldwind.globe.Globe
import earth.worldwind.render.RenderContext

/**
 * One layer's [BatchCells] indexes of one batch type, one per window ([RenderContext]) and globe offset. Each window
 * has its own globe, camera and terrain, and a continuous 2D globe renders the layers once per visible copy of the map
 * in a frame (center, then right and left), each copy with its own Cartesian points: so each pair has its own points,
 * bounds and cells. The GPU buffers of every index live in the shared render resource cache under keys of their own.
 *
 * An index is dropped, detaching its members, when its window drew [IDLE_FRAMES] frames without using it: a side copy
 * scrolled out of view, or a layer that is disabled, dynamic or no longer in the window's layer list. Each window
 * sweeps the indexes it holds at the end of its drawn frames ([RenderContext.sweepBatchIndexes]), so this happens
 * whether or not the layer still renders, and a window idle between frames (drawing on demand) never loses its
 * indexes to another window's frames. A window that goes away drops its indexes in every layer
 * ([RenderContext.releaseBatchIndexes]); where the platform does not tell, an index unused while the layer drew
 * [ORPHAN_FRAMES] center-copy frames in other windows is dropped instead. A pair that comes back starts over as on its
 * first frame.
 *
 * Entries know their window by [RenderContext.windowKey], not by the context: a layer that outlives its window must not
 * keep the context alive, with its resource cache and, on Android, the window's Context.
 */
internal class BatchIndexes<M : Any, T : BatchCells<M, *>>(private val factory: (Globe.Offset) -> T) {
    private class Entry<T>(val window: Any, val offset: Globe.Offset, val cells: T) {
        /** The window's [RenderContext.drawnFrameNumber] when the index was last used. */
        var lastUsedFrame = 0L
        /** [layerFrames] when the index was last used. */
        var lastUsedLayerFrame = 0L
    }

    private val entries = ArrayList<Entry<T>>(2)
    /** Center-copy frames the layer drew, in any window. */
    private var layerFrames = 0L

    /** The number of live indexes, for tests. */
    internal val size get() = entries.size

    /**
     * The index for [rc]'s window and current globe offset. A picking frame creates no index and returns null instead:
     * a window or copy without one has nothing to cull with.
     */
    fun indexFor(rc: RenderContext): T? {
        val offset = rc.globe.offset
        var entry = entryOf(rc.windowKey, offset)
        if (entry == null) {
            if (rc.isPickMode) return null
            entry = Entry(rc.windowKey, offset, factory(offset)).also { entries.add(it) }
            rc.registerBatchIndexes(this)
        }
        if (!rc.isPickMode) {
            if (offset == Globe.Offset.Center) {
                layerFrames++
                dropOrphans(rc.windowKey)
            }
            entry.lastUsedFrame = rc.drawnFrameNumber
            entry.lastUsedLayerFrame = layerFrames
        }
        return entry.cells
    }

    /**
     * Drops the indexes of [window] it did not use for [IDLE_FRAMES] of its drawn frames, up to [frame]; returns
     * whether the window still has an index here.
     */
    fun sweep(window: Any, frame: Long): Boolean {
        var hasEntry = false
        for (i in entries.indices.reversed()) {
            val entry = entries[i]
            if (entry.window !== window) continue
            if (frame - entry.lastUsedFrame > IDLE_FRAMES) drop(i) else hasEntry = true
        }
        return hasEntry
    }

    /** Drops every index of [window], which goes away. */
    fun release(window: Any) {
        for (i in entries.indices.reversed()) if (entries[i].window === window) drop(i)
    }

    /** Lets go of [member], removed from the layer, in every index (see [BatchCells.remove]). */
    fun remove(member: M) {
        for (i in entries.indices) entries[i].cells.remove(member)
    }

    /** Detaches every member and drops every index. */
    fun clear() {
        for (i in entries.indices) entries[i].cells.clear()
        entries.clear()
    }

    private fun entryOf(window: Any, offset: Globe.Offset): Entry<T>? {
        for (i in entries.indices) entries[i].let { if (it.window === window && it.offset == offset) return it }
        return null
    }

    /** Drops the indexes of windows other than [current] that the layer's frames in other windows left unused long. */
    private fun dropOrphans(current: Any) {
        for (i in entries.indices.reversed()) {
            val entry = entries[i]
            if (entry.window !== current && layerFrames - entry.lastUsedLayerFrame > ORPHAN_FRAMES) drop(i)
        }
    }

    private fun drop(i: Int) {
        entries[i].cells.clear()
        entries.removeAt(i)
    }

    companion object {
        /** Drawn frames of its window without use after which an index is dropped. */
        const val IDLE_FRAMES = 600L
        /**
         * Center-copy frames of the layer in other windows after which an index of a window that never told it went
         * away is dropped: long enough that a window idle between frames keeps its indexes.
         */
        const val ORPHAN_FRAMES = 36_000L
    }
}
