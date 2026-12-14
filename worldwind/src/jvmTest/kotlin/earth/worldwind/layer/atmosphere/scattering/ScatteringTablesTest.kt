package earth.worldwind.layer.atmosphere.scattering

import earth.worldwind.draw.DrawContext
import earth.worldwind.util.kgl.*
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.mockk.verifyOrder
import kotlin.test.*

/** Runs the precomputation on a stub GL that builds every program and completes every framebuffer. */
class ScatteringTablesTest {
    private var textureCount = 0
    private val gl = mockk<Kgl>(relaxed = true) {
        every { createShader(any()) } returns KglShader(1)
        every { createProgram() } returns KglProgram(1)
        every { createBuffer() } returns KglBuffer(1)
        every { createFramebuffer() } returns KglFramebuffer(1)
        every { createTexture() } answers { KglTexture(++textureCount) }
        every { getShaderParameteri(any(), any()) } returns GL_TRUE
        every { getProgramParameteri(any(), any()) } returns GL_TRUE
        every { checkFramebufferStatus(any()) } returns GL_FRAMEBUFFER_COMPLETE
        every { supportsTexture3D } returns true
    }
    private val dc = DrawContext(gl)
    private val tables = ScatteringTables()

    private fun precomputeToTheEnd(): Int {
        var frames = 0
        while (tables.state == ScatteringTables.State.PENDING && frames < 1000) {
            tables.precompute(dc)
            frames++
        }
        return frames
    }

    @Test
    fun thePrecomputationIsSpreadOverFramesAndDrawsEveryLayerOnce() {
        val frames = precomputeToTheEnd()

        val plan = ScatteringPass.plan(tables.parameters.scatteringOrders)
        assertEquals(ScatteringTables.State.READY, tables.state)
        assertTrue(frames in 20..120, "$frames frames")
        verify(exactly = plan.sumOf { it.layers }) { gl.drawArrays(GL_TRIANGLE_STRIP, 0, 4) }
    }

    @Test
    fun noFrameDrawsMoreThanItsBudget() {
        var drawn = 0
        every { gl.drawArrays(any(), any(), any()) } answers { drawn++ }

        while (tables.state == ScatteringTables.State.PENDING) {
            drawn = 0
            tables.precompute(dc)
            assertTrue(drawn <= 17, "$drawn layers in a frame")
        }
    }

    @Test
    fun everyFrameLeavesTheDefaultState() {
        tables.precompute(dc)

        verifyOrder {
            gl.disable(GL_DEPTH_TEST)
            gl.enable(GL_BLEND)
            gl.blendFunc(GL_ONE, GL_ONE_MINUS_SRC_ALPHA)
            gl.enable(GL_DEPTH_TEST)
            gl.depthMask(true)
        }
        assertEquals(KglFramebuffer.NONE, dc.currentFramebuffer)
    }

    @Test
    fun readyTablesKeepThreeTexturesAndDropTheScratch() {
        precomputeToTheEnd()

        assertEquals(ScatteringTable.entries.size, textureCount)
        verify(exactly = ScatteringTable.entries.count { it.isScratch }) { gl.deleteTexture(any()) }
        verify(exactly = 1) { gl.deleteFramebuffer(any()) }
        assertTrue(tables.transmittance.isValid() && tables.irradiance.isValid() && tables.scattering.isValid())
    }

    @Test
    fun readyTablesAreNotComputedAgain() {
        precomputeToTheEnd()
        val drawn = mutableListOf<Int>()
        every { gl.drawArrays(any(), any(), capture(drawn)) } returns Unit

        tables.precompute(dc)

        assertTrue(drawn.isEmpty())
    }

    @Test
    fun aDeviceWithout3DTexturesIsUnsupported() {
        every { gl.supportsTexture3D } returns false

        tables.precompute(dc)

        assertEquals(ScatteringTables.State.UNSUPPORTED, tables.state)
        verify(exactly = 0) { gl.drawArrays(any(), any(), any()) }
    }

    @Test
    fun aFramebufferThatCannotTakeHalfFloatsIsUnsupported() {
        every { gl.checkFramebufferStatus(any()) } returns 0x8CD6 // GL_FRAMEBUFFER_INCOMPLETE_ATTACHMENT

        tables.precompute(dc)
        tables.precompute(dc)

        assertEquals(ScatteringTables.State.UNSUPPORTED, tables.state)
        verify(exactly = 0) { gl.drawArrays(any(), any(), any()) }
        verify(exactly = ScatteringTable.entries.size) { gl.deleteTexture(any()) }
        verify { gl.enable(GL_DEPTH_TEST) }
    }

    @Test
    fun aProgramThatDoesNotLinkIsUnsupported() {
        every { gl.getProgramParameteri(any(), any()) } returns GL_FALSE

        tables.precompute(dc)

        assertEquals(ScatteringTables.State.UNSUPPORTED, tables.state)
    }

    @Test
    fun aLostContextStartsThePrecomputationOver() {
        precomputeToTheEnd()

        dc.contextLost()
        tables.precompute(dc)

        assertEquals(ScatteringTables.State.PENDING, tables.state)
        assertEquals(ScatteringTable.entries.size * 2, textureCount)
    }
}
