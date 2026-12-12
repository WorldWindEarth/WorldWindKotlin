package earth.worldwind.render

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class RenderContextAssemblyBudgetTest {
    private val rc = RenderContext()

    @Test
    fun aLightSceneKeepsTheFixedBudget() {
        rc.recordFrameTime(MILLIS)
        rc.reset()

        assertEquals(RenderContext.maxAssemblyTimeMillis, budgetMillis())
    }

    @Test
    fun aHeavySceneMayBuildAsLongAsTheRestOfItsLastFrame() {
        rc.recordFrameTime(100 * MILLIS)
        rc.reset()

        assertEquals(100, budgetMillis())
    }

    @Test
    fun theBudgetDoesNotGrowFromItsOwnAssemblyTime() {
        rc.recordFrameTime(100 * MILLIS)
        rc.reset()
        assertTrue(rc.canAssembleGeometry())
        rc.recordAssemblyTime(100 * MILLIS)

        rc.recordFrameTime(200 * MILLIS)
        rc.reset()

        assertEquals(100, budgetMillis())
    }

    @Test
    fun aFrameStopsBuildingOnceItsBudgetIsSpent() {
        rc.recordFrameTime(20 * MILLIS)
        rc.reset()
        assertTrue(rc.canAssembleGeometry())

        rc.recordAssemblyTime(20 * MILLIS)

        assertFalse(rc.canAssembleGeometry())
        assertTrue(rc.isRedrawRequested)
    }

    // Spends the budget 1 ms at a time and counts how many milliseconds it allowed
    private fun budgetMillis(): Long {
        var millis = 0L
        while (rc.canAssembleGeometry() && millis < 10_000) {
            rc.recordAssemblyTime(MILLIS)
            millis++
        }
        return millis
    }

    private companion object {
        const val MILLIS = 1_000_000L
    }
}
