package earth.worldwind.util

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertSame

class DrawablePoolTest {
    private fun idleCount(pool: DrawablePool<Any>): Int {
        val drained = generateSequence { pool.acquire() }.toList()
        drained.forEach { pool.release(it) }
        return drained.size
    }

    @Test
    fun reusesReleasedInstances() {
        val pool = DrawablePool<Any>()
        assertNull(pool.acquire())
        val instance = Any()
        pool.release(instance)
        assertSame(instance, pool.acquire())
    }

    @Test
    fun trimsIdleInstancesToRecentDemand() {
        val pool = DrawablePool<Any>()
        // One burst frame leaves 1000 idle instances behind.
        repeat(1000) { pool.release(Any()) }
        pool.endFrame()
        // Then frames that need 10 each: acquire, use, release.
        repeat(DrawablePool.TRIM_FRAMES - 1) {
            val inUse = List(10) { pool.acquire() ?: Any() }
            inUse.forEach { pool.release(it) }
            pool.endFrame()
        }
        // The window's peak is 10, so 10 + MIN_KEEP stay.
        assertEquals(10 + DrawablePool.MIN_KEEP, idleCount(pool))
    }

    @Test
    fun keepsWhatTheBurstWindowNeeded() {
        val pool = DrawablePool<Any>()
        repeat(DrawablePool.TRIM_FRAMES) { frame ->
            val n = if (frame == 5) 500 else 10
            val inUse = List(n) { pool.acquire() ?: Any() }
            inUse.forEach { pool.release(it) }
            pool.endFrame()
        }
        // 500 instances exist; the peak was 500, so the trim keeps all of them.
        assertEquals(500, idleCount(pool))
    }
}
