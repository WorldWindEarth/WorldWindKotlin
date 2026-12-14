package earth.worldwind.render.batch.shape

import earth.worldwind.render.Color
import earth.worldwind.util.BasicPool
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame

/**
 * Checks that a pooled [DrawableSurfaceShapeBatch] gives back run capacity far beyond its last use on recycle, so the
 * pool's instances do not all end up sized for the largest cell any frame drew.
 */
class DrawableSurfaceShapeBatchRunsTest {
    private val pool = BasicPool<DrawableSurfaceShapeBatch>()

    /** One use of a pooled instance with [runs] runs that cannot merge, then its recycle. */
    private fun use(runs: Int): DrawableSurfaceShapeBatch {
        val drawable = DrawableSurfaceShapeBatch.obtain(pool)
        // Every other run is a line, so no run continues the one before it.
        repeat(runs) {
            val kind = if (it % 2 == 0) DrawableSurfaceShapeBatch.FILL else DrawableSurfaceShapeBatch.LINE
            drawable.addRun(kind, it * 400, 10, Color(), 1f, 1f, 0.0, 1.0, 0.0, 1.0)
        }
        assertEquals(runs, drawable.runCount)
        drawable.recycle()
        return drawable
    }

    @Test
    fun largeUseKeepsItsCapacity() {
        val drawable = use(300)
        // 300 runs grew the arrays to 512, within 4 times the 512 that use needs.
        assertEquals(512, drawable.runCapacity)
    }

    @Test
    fun smallUseAfterALargeOneGivesCapacityBack() {
        val drawable = use(300)
        assertSame(drawable, use(3), "the pool hands the same instance out again")
        // 3 runs need 16: the arrays are cut to twice that.
        assertEquals(32, drawable.runCapacity)
    }

    @Test
    fun moderateShrinkKeepsTheArrays() {
        val drawable = use(100) // 128 runs of capacity
        assertSame(drawable, use(40))
        // 40 runs need 64, and 128 is within 4 times that: no reallocation.
        assertEquals(128, drawable.runCapacity)
    }

    @Test
    fun recycledInstanceDrawsNoOldRuns() {
        val drawable = use(300)
        assertSame(drawable, DrawableSurfaceShapeBatch.obtain(pool))
        assertEquals(0, drawable.runCount)
    }
}
