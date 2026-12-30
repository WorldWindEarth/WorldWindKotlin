package earth.worldwind.util

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class LruMemoryCacheTest {
    /** Cache with a frame age, as the render resource cache has: entries of the last two frames are in use. */
    private class FrameCache(capacity: Long) : LruMemoryCache<String, String>(capacity) {
        val evicted = mutableListOf<String>()
        override var age = 0L
        override val inUseAge get() = age - 1

        fun nextFrame() { ++age }

        override fun entryRemoved(key: String, oldValue: String, newValue: String?, evicted: Boolean) {
            if (evicted) this.evicted += key
        }
    }

    @Test
    fun entriesOfTheCurrentFrameAreNotEvicted() {
        val cache = FrameCache(capacity = 100)

        for (i in 1..5) cache.put("k$i", "v$i", 30)

        assertTrue(cache.evicted.isEmpty())
        assertEquals(150, cache.usedCapacity)
    }

    @Test
    fun entriesOfThePreviousFrameAreNotEvicted() {
        val cache = FrameCache(capacity = 100)
        for (i in 1..3) cache.put("k$i", "v$i", 30)
        cache.nextFrame()

        cache.put("k4", "v4", 30)

        assertTrue(cache.evicted.isEmpty())
    }

    @Test
    fun staleEntriesAreEvictedFromTheTail() {
        val cache = FrameCache(capacity = 100)
        for (i in 1..3) cache.put("k$i", "v$i", 30)
        repeat(2) { cache.nextFrame() }

        cache.put("k4", "v4", 30)

        assertEquals(listOf("k1"), cache.evicted)
        assertEquals(90, cache.usedCapacity)
    }

    @Test
    fun evictionStopsAtTheFirstEntryInUse() {
        val cache = FrameCache(capacity = 100)
        for (i in 1..3) cache.put("k$i", "v$i", 30)
        repeat(2) { cache.nextFrame() }
        cache["k1"]
        cache["k2"]

        cache.put("k4", "v4", 30)

        assertEquals(listOf("k3"), cache.evicted)
        assertFalse(cache.containsKey("k3"))
        assertEquals(90, cache.usedCapacity)
    }

    @Test
    fun plainCacheEvictsAsBefore() {
        val evictedKeys = mutableListOf<String>()
        val cache = object : LruMemoryCache<String, String>(100) {
            override fun entryRemoved(key: String, oldValue: String, newValue: String?, evicted: Boolean) {
                if (evicted) evictedKeys += key
            }
        }
        for (i in 1..3) cache.put("k$i", "v$i", 30)

        cache.put("k4", "v4", 30)

        assertEquals(listOf("k1"), evictedKeys)
    }
}
