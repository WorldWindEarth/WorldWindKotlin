package earth.worldwind.layer.shadow

import earth.worldwind.draw.DrawContext
import earth.worldwind.util.kgl.*
import io.mockk.clearMocks
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlin.test.*

class ShadowReceiverProgramTest {
    private val gl = mockk<Kgl>(relaxed = true) {
        every { createTexture() } returns KglTexture(1)
        every { hasShadowSamplers } returns true
    }
    private val program = mockk<ShadowReceiverProgram>(relaxed = true)
    private val dc = DrawContext(gl).apply { shadowState = ShadowState().also { it.isReady = true } }

    @AfterTest
    fun forgetCalls() = clearMocks(gl)

    @Test
    fun aShapeWithoutShadowsFindsShadowMapsOnTheirUnitsAfterAPassThatTookThem() {
        dc.lastShadowTextureBindStamp = -1L

        dc.applyShadowReceiverUniforms(program, applyShadow = false)

        for (i in 0 until ShadowReceiverGlsl.CASCADE_COUNT) verify { gl.activeTexture(GL_TEXTURE1 + i) }
        assertNotEquals(-1L, dc.lastShadowTextureBindStamp)
    }

    @Test
    fun aShapeWithoutShadowsLeavesTheBoundCascadesAlone() {
        dc.lastShadowTextureBindStamp = 7L

        dc.applyShadowReceiverUniforms(program, applyShadow = false)

        verify(exactly = 0) { gl.activeTexture(any()) }
        assertEquals(7L, dc.lastShadowTextureBindStamp)
    }
}
