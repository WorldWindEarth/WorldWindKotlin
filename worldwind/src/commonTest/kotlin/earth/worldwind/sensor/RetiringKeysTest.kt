package earth.worldwind.sensor

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class RetiringKeysTest {

    private val keys = RetiringKeys<String>(framesKept = 3)

    /** One rendered frame that uses [used]; returns what it retired. */
    private fun frame(vararg used: String): List<String> {
        used.forEach { keys.use(it) }
        return buildList { keys.endFrame { add(it) } }
    }

    @Test
    fun aKeyInUseIsNeverRetired() {
        repeat(100) { assertEquals(emptyList(), frame("a")) }
    }

    @Test
    fun aSupersededKeyIsRetiredOnceTheFramesKeptHavePassed() {
        frame("a")
        // Frames 1 to 3 after its last use may still draw it
        repeat(3) { assertEquals(emptyList(), frame("b")) }
        assertEquals(listOf("a"), frame("b"))
        assertEquals(emptyList(), frame("b"))
    }

    @Test
    fun aKeyReplacedEveryFrameLeavesOnlyTheFramesKeptBehind() {
        val retired = (0 until 50).flatMap { frame("mask$it") }
        // 50 masks made, each retired on the fourth frame after its own
        assertEquals((0 until 46).map { "mask$it" }, retired)
    }

    @Test
    fun aKeyUsedAgainBeforeItIsRetiredStartsOver() {
        frame("a")
        frame(); frame(); frame()
        frame("a")
        repeat(3) { assertEquals(emptyList(), frame()) }
        assertEquals(listOf("a"), frame())
    }

    @Test
    fun aKeyIsContainedUntilItIsRetired() {
        frame("a")
        repeat(3) { frame(); assertTrue("a" in keys) }
        frame()
        assertFalse("a" in keys)
    }

    @Test
    fun keysAreRetiredWhenNothingIsDrawnAnyMore() {
        frame("a", "b")
        assertFalse(keys.isEmpty)
        repeat(3) { frame() }
        assertEquals(setOf("a", "b"), frame().toSet())
        assertTrue(keys.isEmpty)
    }

    @Test
    fun aFrameRenderedInSeveralPassesCountsOnce() {
        val retired = mutableListOf<String>()
        keys.beginFrame(0) { retired += it }
        keys.use("mask")
        // Three passes a frame, as over the three copies of a continuous 2D map
        for (frame in 1L..4L) repeat(3) { keys.beginFrame(frame) { retired += it } }
        assertTrue(retired.isEmpty(), "kept for the frames a queued drawable may still be drawn in")
        repeat(3) { keys.beginFrame(5) { retired += it } }
        assertEquals(listOf("mask"), retired)
    }

    @Test
    fun retireAllHandsOverEveryKeyAtOnce() {
        frame("a", "b")
        val retired = buildList { keys.retireAll { add(it) } }
        assertEquals(setOf("a", "b"), retired.toSet())
        assertTrue(keys.isEmpty)
        assertFalse("a" in keys)
    }
}
