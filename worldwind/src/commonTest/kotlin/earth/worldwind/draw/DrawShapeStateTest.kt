package earth.worldwind.draw

import earth.worldwind.util.kgl.GL_LINES
import earth.worldwind.util.kgl.GL_TRIANGLES
import earth.worldwind.util.kgl.GL_UNSIGNED_INT
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame

class DrawShapeStateTest {
    @Test
    fun newStateHasNoDrawElements() {
        assertEquals(0, DrawShapeState().prims.size)
    }

    @Test
    fun drawElementsAreMadeAsTheShapeDrawsThem() {
        val state = DrawShapeState()

        state.drawElements(GL_TRIANGLES, 6, GL_UNSIGNED_INT, 0)
        state.drawElements(GL_LINES, 2, GL_UNSIGNED_INT, 24)

        assertEquals(2, state.prims.size)
        assertEquals(GL_LINES, state.prims[1].mode)
        assertEquals(24, state.prims[1].offset)
    }

    @Test
    fun aResetStateReusesItsDrawElements() {
        val state = DrawShapeState()
        state.drawElements(GL_TRIANGLES, 6, GL_UNSIGNED_INT, 0)
        val first = state.prims[0]

        state.reset()
        state.drawElements(GL_LINES, 2, GL_UNSIGNED_INT, 0)

        assertEquals(1, state.prims.size)
        assertSame(first, state.prims[0])
        assertEquals(GL_LINES, first.mode)
    }

    @Test
    fun aStateDrawsAtMostMaxDrawElements() {
        val state = DrawShapeState()
        repeat(DrawShapeState.MAX_DRAW_ELEMENTS) { state.drawElements(GL_TRIANGLES, 3, GL_UNSIGNED_INT, 0) }

        assertFailsWith<IndexOutOfBoundsException> { state.drawElements(GL_TRIANGLES, 3, GL_UNSIGNED_INT, 0) }
    }

    @Test
    fun aCopyMakesTheDrawElementsItNeeds() {
        val source = DrawShapeState()
        source.color.set(1f, 0f, 0f, 1f)
        source.drawElements(GL_TRIANGLES, 6, GL_UNSIGNED_INT, 0)
        source.drawElements(GL_LINES, 2, GL_UNSIGNED_INT, 24)
        val copy = DrawShapeState()

        copy.copy(source)

        assertEquals(2, copy.primCount)
        assertEquals(24, copy.prims[1].offset)
        assertEquals(0f, copy.prims[0].color.green)
    }
}
