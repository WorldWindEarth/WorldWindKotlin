package earth.worldwind.layer.profile

import earth.worldwind.draw.DrawContext
import earth.worldwind.render.Color
import earth.worldwind.render.buffer.BufferPool
import earth.worldwind.render.program.BasicShaderProgram
import earth.worldwind.util.BasicPool
import earth.worldwind.util.kgl.*
import io.mockk.clearMocks
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlin.test.*

/** Draws through a stub GL that builds every program, to check how the vertices reach the buffer pool. */
class DrawableScreenTrianglesTest {
    private val drawnCounts = mutableListOf<Int>()
    private val gl = mockk<Kgl>(relaxed = true) {
        every { createShader(any()) } returns KglShader(1)
        every { createProgram() } returns KglProgram(1)
        every { createBuffer() } returns KglBuffer(1)
        every { getShaderParameteri(any(), any()) } returns GL_TRUE
        every { getProgramParameteri(any(), any()) } returns GL_TRUE
        every { drawArrays(GL_TRIANGLES, any(), capture(drawnCounts)) } returns Unit
    }
    private val dc = DrawContext(gl)

    private fun draw(points: Int): Int {
        val xs = DoubleArray(points) { it.toDouble() }
        val ys = DoubleArray(points) { (it % 7).toDouble() }
        val triangles = ScreenTriangles().color(Color(1f, 1f, 1f, 1f)).polyline(xs, ys, points, 1.0)
            .color(Color(1f, 0f, 0f, 1f)).rectangle(0.0, 0.0, 10.0, 10.0).finish()
        val drawable = DrawableScreenTriangles.obtain(BasicPool()).set(triangles)
        drawable.program = BasicShaderProgram()
        drawable.draw(dc)
        return triangles.vertexFloats / 2
    }

    @AfterTest
    fun forgetCalls() = clearMocks(gl)

    @Test
    fun aSmallGraphDrawsEachPartFromOneUpload() {
        val vertices = draw(100)

        verify(exactly = 1) { gl.bufferSubData(GL_ARRAY_BUFFER, any(), any(), any<FloatArray>()) }
        assertEquals(vertices, drawnCounts.sum())
    }

    @Test
    fun aGraphPastOneBufferBlockIsDrawnInChunksThatFit() {
        val sizes = mutableListOf<Int>()
        every { gl.bufferSubData(GL_ARRAY_BUFFER, any(), capture(sizes), any<FloatArray>()) } returns Unit

        val vertices = draw(3000)

        assertTrue(vertices * 2 * Float.SIZE_BYTES > BufferPool.DEFAULT_BLOCK_SIZE)
        assertTrue(sizes.size > 1)
        assertTrue(sizes.all { it <= BufferPool.DEFAULT_BLOCK_SIZE })
        assertEquals(vertices, drawnCounts.sum())
        assertTrue(drawnCounts.all { it % 3 == 0 }, "whole triangles")
    }
}
