package earth.worldwind.layer.atmosphere.scattering

import earth.worldwind.draw.DrawContext
import earth.worldwind.util.kgl.*
import io.mockk.clearMocks
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.mockk.verifyOrder
import kotlin.test.*
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TestTimeSource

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

    @AfterTest
    fun forgetCalls() = clearMocks(gl)

    private fun precomputeToTheEnd(): Int {
        var frames = 0
        while (tables.state == ScatteringTables.State.PENDING && frames < 1000) {
            tables.precompute(dc)
            frames++
        }
        return frames
    }

    @Test
    fun thePrecomputationIsSpreadOverFramesAndDrawsEveryStepOnce() {
        val frames = precomputeToTheEnd()

        val plan = ScatteringPass.plan(tables.parameters.scatteringOrders)
        assertEquals(ScatteringTables.State.READY, tables.state)
        assertTrue(frames in 20..120, "$frames frames")
        verify(exactly = plan.sumOf { it.steps }) { gl.drawArrays(GL_TRIANGLE_STRIP, 0, 4) }
    }

    @Test
    fun noFrameDrawsMoreThanItsBudget() {
        var drawn = 0
        every { gl.drawArrays(any(), any(), any()) } answers { drawn++ }

        while (tables.state == ScatteringTables.State.PENDING) {
            drawn = 0
            tables.precompute(dc)
            assertTrue(drawn <= 8 * ScatteringPass.DENSITY_STRIPS, "$drawn steps in a frame")
        }
    }

    @Test
    fun aFrameStopsAtItsTimeBudgetAfterAtLeastOneStep() {
        val time = TestTimeSource()
        val timed = ScatteringTables(timeSource = time)
        var drawn = 0
        every { gl.drawArrays(any(), any(), any()) } answers { drawn++ }
        every { gl.finish() } answers { time += 5.milliseconds }

        timed.precompute(dc)
        assertEquals(5, drawn, "24 ms of 5 ms steps")

        every { gl.finish() } answers { time += 50.milliseconds }
        timed.precompute(dc)
        assertEquals(6, drawn, "a slow step is still drawn")
    }

    @Test
    fun theScatteringDensityIsDrawnInBandsOfRows() {
        val bands = mutableListOf<Int>()
        every { gl.scissor(0, capture(bands), 256, 16) } returns Unit

        precomputeToTheEnd()

        assertEquals(3 * 32 * ScatteringPass.DENSITY_STRIPS, bands.size)
        assertEquals(listOf(0, 16, 32, 48, 64, 80, 96, 112), bands.take(8))
        verifyOrder {
            gl.enable(GL_SCISSOR_TEST)
            gl.disable(GL_SCISSOR_TEST)
        }
    }

    @Test
    fun aSecondWindowOnTheSameCacheLeavesThePrecomputationToTheFirst() {
        val other = DrawContext(gl)
        tables.precompute(dc)
        var drawn = 0
        every { gl.drawArrays(any(), any(), any()) } answers { drawn++ }

        repeat(10) { tables.precompute(other) }
        assertEquals(0, drawn)
        assertEquals(ScatteringTable.entries.size, textureCount)

        precomputeToTheEnd()
        assertEquals(ScatteringTables.State.READY, tables.state)
    }

    @Test
    fun anotherWindowReleasingTheTablesKeepsItsOwnFramebuffers() {
        tables.precompute(dc)

        tables.release(DrawContext(gl))

        verify(exactly = 0) { gl.deleteFramebuffer(any()) }
        verify(exactly = ScatteringTable.entries.size) { gl.deleteTexture(any()) }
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
    fun aLostContextOfTheWindowGoesOnWithANewFramebufferAndTheSharedTextures() {
        tables.precompute(dc)

        dc.contextLost()
        precomputeToTheEnd()

        assertEquals(ScatteringTables.State.READY, tables.state)
        assertEquals(ScatteringTable.entries.size, textureCount)
        verify(exactly = 2) { gl.createFramebuffer() }
        verify(exactly = plan().sumOf { it.steps }) { gl.drawArrays(GL_TRIANGLE_STRIP, 0, 4) }
    }

    private fun plan() = ScatteringPass.plan(tables.parameters.scatteringOrders)
}
