package earth.worldwind.draw

import kotlin.math.max

open class DrawableQueue internal constructor(){
    protected var size = 0
    protected var position = 0
    protected var entries = arrayOfNulls<Entry>(size)
    val count get() = size
    /**
     * Sorts drawables by ascending phase (the group, see [Entry.sortKey]), then ascending order, then by ascending
     * ordinal. Uses a pre-computed Long sort key per entry to reduce per-comparison work to a single field access and
     * Long comparison.
     */
    protected open val sortComparator = Comparator<Entry> { lhs, rhs ->
        lhs.sortKey.toULong().compareTo(rhs.sortKey.toULong())
    }

    companion object {
        protected const val MIN_CAPACITY_INCREMENT = 12
        /** Sort phases, in draw order: the groups, with [DrawableGroup.SHAPE] split in four (see [Entry.sortKey]). */
        private const val PHASE_BACKGROUND = 0L
        private const val PHASE_SURFACE = 1L
        private const val PHASE_SHAPE = 2L
        private const val PHASE_AFTER_SHAPES = 3L
        private const val PHASE_AFTER_TRANSLUCENCY = 4L
        private const val PHASE_SHAPE_ON_TOP = 5L
        private const val PHASE_SCREEN = 6L
    }

    fun offerDrawable(drawable: Drawable, groupId: DrawableGroup, depth: Double) {
        val phase = when (groupId) {
            DrawableGroup.BACKGROUND -> PHASE_BACKGROUND
            DrawableGroup.SURFACE -> PHASE_SURFACE
            // A shape offered at a camera distance has a negative order; one drawn on top of everything has order 0.
            DrawableGroup.SHAPE -> if (depth < 0.0) PHASE_SHAPE else PHASE_SHAPE_ON_TOP
            DrawableGroup.SCREEN -> PHASE_SCREEN
        }
        add(drawable, phase, depth)
    }

    /**
     * Offers [drawable] after every [DrawableGroup.SHAPE] drawable offered at a camera distance, however near, and
     * before the ones offered on top of everything (order 0 or more), whatever their orders: the place of a drawable that
     * composites what the shapes drew, such as [DrawableOitPass]. Drawables offered here keep their offer order.
     */
    internal fun offerDrawableAfterShapes(drawable: Drawable) = add(drawable, PHASE_AFTER_SHAPES, 0.0)

    /**
     * Offers [drawable] after every drawable offered by [offerDrawableAfterShapes], so after the order-independent
     * transparency pass, and before the shapes on top of everything: the place of a drawable that covers what every
     * shape at a camera distance drew, such as the clouds' composite. Drawables offered here keep their offer order.
     */
    internal fun offerDrawableAfterTranslucency(drawable: Drawable) = add(drawable, PHASE_AFTER_TRANSLUCENCY, 0.0)

    private fun add(drawable: Drawable, phase: Long, order: Double) {
        val capacity = entries.size
        if (capacity == size) {
            val increment = max(capacity shr 1, MIN_CAPACITY_INCREMENT)
            val newEntries = arrayOfNulls<Entry>(capacity + increment)
            entries.copyInto(newEntries)
            entries = newEntries
        }
        val entry = entries[size] ?: Entry().also { entries[size] = it }
        entry.set(drawable, phase, order, size++)
    }

    fun getDrawable(index: Int) = if (index < size) entries[index]?.drawable else null

    fun peekDrawable() = getDrawable(position)

    fun pollDrawable() = getDrawable(position++)

    fun rewindDrawables() { position = 0 }

    @Suppress("UNCHECKED_CAST")
    fun sortDrawables() {
        // Entries at indices 0..size-1 are always non-null; cast is safe.
        (entries as Array<Entry>).sortWith(sortComparator, 0, size)
        position = 0
    }

    fun clearDrawables() {
        for (idx in 0 until size) {
            entries[idx]?.recycle()
        }
        size = 0
        position = 0
    }

    protected open class Entry {
        var drawable: Drawable? = null
        /**
         * Pre-computed sort key encoding the phase (bits 63-61), order top 30 bits (bits 60-31), ordinal low 30 bits
         * (bits 29-0). The phase is the group, except that [DrawableGroup.SHAPE] drawables with a negative order (at a
         * camera distance) sort before the ones drawn after shapes ([offerDrawableAfterShapes]), those before the ones
         * drawn after them ([offerDrawableAfterTranslucency]), and those before shapes with order 0 or more (on top of
         * everything): the phase, not the order's truncated bits, keeps these apart. The order field is
         * converted via the IEEE 754 total-order transform so negative depths (used by 3D shapes to prioritize closer
         * objects) sort correctly. Bit 63 encodes the phase MSB — use unsigned comparison.
         */
        var sortKey = 0L

        fun set(drawable: Drawable, phase: Long, order: Double, ordinal: Int) {
            this.drawable = drawable
            val orderBits = order.toRawBits()
            // IEEE 754 total-order transform: negative doubles → invert all bits (restores
            // ascending magnitude order); non-negative doubles → flip sign bit only.
            val sortableOrderBits = if (orderBits < 0) orderBits.inv() else orderBits xor Long.MIN_VALUE
            sortKey = (phase shl 61) or
                    ((sortableOrderBits ushr 34) shl 31) or
                    (ordinal.toLong() and 0x3FFFFFFFL)
        }

        fun recycle() {
            drawable?.recycle()
            drawable = null
        }
    }
}
