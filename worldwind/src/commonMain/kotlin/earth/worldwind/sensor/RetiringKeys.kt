package earth.worldwind.sensor

/**
 * The keys a renderable has put in a cache, and which of them it has stopped using.
 *
 * [use] marks a key as used in the frame being rendered; [endFrame] hands over the keys that have
 * gone unused for more than [framesKept] frames, and forgets them. [beginFrame] does that once per
 * frame however many times the frame renders the renderable, as a continuous 2D map does. The frames kept are the ones a
 * drawable already queued for the drawing thread may still be drawn in: a texture released under
 * it would be created again on its next bind, outside the cache, and never deleted.
 */
internal class RetiringKeys<K>(private val framesKept: Int) {
    private val unusedFrames = mutableMapOf<K, Int>()

    val isEmpty get() = unusedFrames.isEmpty()

    operator fun contains(key: K) = unusedFrames.containsKey(key)

    fun use(key: K) {
        unusedFrames[key] = -1
    }

    private var frame: Long? = null

    /** Ends the frame before [frame], the first time it is called with a new [frame]. */
    fun beginFrame(frame: Long, retire: (K) -> Unit) {
        if (this.frame == frame) return
        this.frame = frame
        endFrame(retire)
    }

    /** Hands over every key at once and forgets them, for a renderable that will not render again. */
    fun retireAll(retire: (K) -> Unit) {
        val keys = unusedFrames.keys.toList()
        unusedFrames.clear()
        keys.forEach(retire)
    }

    fun endFrame(retire: (K) -> Unit) {
        val entries = unusedFrames.entries.iterator()
        while (entries.hasNext()) {
            val entry = entries.next()
            val unused = entry.value + 1
            if (unused > framesKept) {
                // Read the key first: Kotlin/JS invalidates an entry once it is removed
                val key = entry.key
                entries.remove()
                retire(key)
            } else {
                entry.setValue(unused)
            }
        }
    }
}
