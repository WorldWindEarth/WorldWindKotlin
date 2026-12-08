package earth.worldwind.render.batch

import earth.worldwind.render.RenderContext

/**
 * A member's state in one cell of one [BatchCells] index: the frame it was last rendered in, and whether a change of
 * it is queued for the cell's end of frame. Kinds of member extend it with what their batch keeps.
 */
internal abstract class BatchSlot(
    /** The cell this slot belongs to: a member moved to another cell gets a new slot there. */
    val owner: BatchCell
) {
    /** The owner's frame in which the member was last rendered: slots not rendered in a frame are evicted. */
    var seenFrame = -1L
    /** Whether the slot is in its owner's dirty queue. */
    var isQueued = false
}

/**
 * A member's slots in the indexes it is rendered through, one per index, kept in one field of the member: the slot
 * itself while the member is in one index (one window, one map copy), an array once it is in more. A slot is found by
 * its index (its cell's [BatchCell.owner]), so nothing outside the member and its slots keeps track of the indexes: an
 * index that is dropped, or garbage collected with its layer, leaves no key behind.
 */
internal object BatchSlotStore {
    /** Initial array size: a second window or the side copies of one map. */
    private const val MIN_SLOTS = 4

    /** The slot of [index] in [store]. */
    fun get(store: Any?, index: BatchCells<*, *>): BatchSlot? = when (store) {
        null -> null
        is Array<*> -> {
            var found: BatchSlot? = null
            for (i in store.indices) {
                val slot = store[i] as BatchSlot?
                if (slot != null && slot.owner.owner === index) {
                    found = slot
                    break
                }
            }
            found
        }
        else -> (store as BatchSlot).takeIf { it.owner.owner === index }
    }

    /** [store] with [slot] (or none) as the slot of [index]: the field's new value. */
    fun set(store: Any?, index: BatchCells<*, *>, slot: BatchSlot?): Any? {
        if (store !is Array<*>) {
            val current = store as BatchSlot?
            if (current == null || current.owner.owner === index) return slot
            if (slot == null) return store
            return arrayOfNulls<BatchSlot>(MIN_SLOTS).also {
                it[0] = current
                it[1] = slot
            }
        }
        @Suppress("UNCHECKED_CAST") val array = store as Array<BatchSlot?>
        var free = -1
        for (i in array.indices) {
            val current = array[i]
            if (current == null) {
                if (free < 0) free = i
            } else if (current.owner.owner === index) {
                array[i] = slot
                return array
            }
        }
        if (slot == null) return array
        if (free >= 0) {
            array[free] = slot
            return array
        }
        return array.copyOf(array.size * 2).also { it[array.size] = slot }
    }

    /** Any slot in [store]: for tests of a member in one index. */
    fun first(store: Any?): BatchSlot? = when (store) {
        null -> null
        is Array<*> -> store.firstNotNullOfOrNull { it as BatchSlot? }
        else -> store as BatchSlot
    }
}

/**
 * A cell of a [BatchCells] index that keeps a slot per member ([BatchSlot]): the bookkeeping every kind of batch
 * shares.
 *
 * - [touch] finds or makes the member's slot in this cell and marks it seen this frame;
 * - [evictUnseen] drops the slots of members not rendered this frame (removed from the layer, disabled or moved to
 *   another cell) and detaches them from their members;
 * - [queue] puts a changed slot in the dirty queue, which the cell drains at its end of frame;
 * - [isLayoutDirty] says the cell's GPU data must be laid out again as a whole (a member joined, left or changed
 *   group), rather than only the queued slots rewritten.
 *
 * A member keeps its slots in one field per kind (see [BatchSlotStore]), read and written through [slotOf] and
 * [setSlotOf] for this cell's index.
 */
internal abstract class SlotCell<M : Any, S : BatchSlot>(node: BatchCells.Node<*>?) : BatchCell(node) {
    /** This cell's frame counter, advanced by [beginFrame]. */
    protected var frame = 0L
        private set
    /** Every slot of the cell, including ones a batch adds for itself (such as a placemark's label). */
    protected val slots = ArrayList<S>()
    /** Slots changed this frame, in the order they changed. */
    protected val dirtySlots = ArrayList<S>()
    /** Whether the cell's GPU data must be laid out again as a whole at the end of the frame. */
    protected var isLayoutDirty = false

    override val memberCount get() = slots.size

    /** The member's slot for this cell's index, of any cell. */
    protected abstract fun slotOf(member: M): S?

    protected abstract fun setSlotOf(member: M, slot: S?)

    /** The member a slot belongs to, or null for a slot the batch keeps for itself, attached to no member. */
    protected abstract fun memberOf(slot: S): M?

    override fun beginFrame(rc: RenderContext) {
        frame++
    }

    /**
     * The slot of [member] in this cell, made with [create] when it has none here yet, marked seen this frame.
     */
    protected inline fun touch(member: M, create: () -> S): S {
        val existing = slotOf(member)
        val slot = if (existing != null && existing.owner === this) existing else create().also { attach(member, it) }
        slot.seenFrame = frame
        onTouched(slot)
        return slot
    }

    @Suppress("UNCHECKED_CAST")
    override fun detachMember(member: Any) {
        member as M
        val slot = slotOf(member) ?: return
        if (slot.owner !== this) return
        setSlotOf(member, null)
        // Never equal to a frame: evictUnseen drops it on the next visit.
        slot.seenFrame = RELEASED_FRAME
    }

    /** Called when [touch] marks a slot seen: a batch marks the slots that live and die with it. */
    protected open fun onTouched(slot: S) {}

    /** Adds [slot] to this cell as [member]'s slot for this index. */
    protected fun attach(member: M, slot: S) {
        setSlotOf(member, slot)
        slots.add(slot)
    }

    /** Puts [slot] in the dirty queue, once. */
    protected fun queue(slot: S) {
        if (!slot.isQueued) {
            slot.isQueued = true
            dirtySlots.add(slot)
        }
    }

    /** Empties the dirty queue. */
    protected fun clearDirty() {
        for (i in dirtySlots.indices) dirtySlots[i].isQueued = false
        dirtySlots.clear()
    }

    /**
     * Drops the slots not seen this frame, detaching each from its member and calling [onRemoved]: their members were
     * removed from the layer, disabled or moved to another cell. Returns whether any was dropped; the cell then needs a
     * new layout.
     */
    protected fun evictUnseen(): Boolean {
        var removed = false
        for (i in slots.indices) {
            val slot = slots[i]
            if (slot.seenFrame != frame) {
                detach(slot)
                onRemoved(slot)
                removed = true
            }
        }
        if (removed) {
            slots.removeAll { it.seenFrame != frame }
            isLayoutDirty = true
        }
        return removed
    }

    /** Called for each slot dropped by [evictUnseen] or [clearSlots], after it was detached. */
    protected open fun onRemoved(slot: S) {}

    /** Clears the member's reference to [slot], unless the member has moved on to another slot. */
    protected fun detach(slot: S) {
        val member = memberOf(slot) ?: return
        if (slotOf(member) === slot) setSlotOf(member, null)
    }

    companion object {
        /** [BatchSlot.seenFrame] of a slot whose member was removed from the layer. */
        const val RELEASED_FRAME = Long.MIN_VALUE
    }

    /** Drops every slot, detaching each from its member. */
    protected fun clearSlots() {
        for (i in slots.indices) {
            detach(slots[i])
            onRemoved(slots[i])
        }
        slots.clear()
        clearDirty()
    }
}
