package earth.worldwind.render.oit

import earth.worldwind.draw.DrawContext
import earth.worldwind.draw.DrawableOitPass
import earth.worldwind.render.program.BasicShaderProgram
import earth.worldwind.render.program.OitCompositeProgram
import earth.worldwind.util.BasicPool
import earth.worldwind.util.kgl.*
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlin.test.Test
import kotlin.test.assertEquals

/** Draws the order-independent transparency pass with a stub GL and checks the state it leaves behind. */
class OitPassDrawTest {
    private val depthLocation = KglUniformLocation(7)
    private val gl = mockk<Kgl>(relaxed = true) {
        every { createShader(any()) } returns KglShader(1)
        every { createProgram() } returns KglProgram(1)
        every { createBuffer() } returns KglBuffer(1)
        every { createFramebuffer() } returns KglFramebuffer(1)
        every { createTexture() } returns KglTexture(1)
        every { getShaderParameteri(any(), any()) } returns GL_TRUE
        every { getProgramParameteri(any(), any()) } returns GL_TRUE
        every { checkFramebufferStatus(any()) } returns GL_FRAMEBUFFER_COMPLETE
        every { getUniformLocation(any(), OitShader.DEPTH_UNIFORM) } returns depthLocation
    }

    @Test
    fun theCompositeLeavesTheShadowMapsToBeBoundAgain() {
        val dc = DrawContext(gl)
        assert(dc.oitTargets.ensure(dc, 64, 64))
        assert(checkNotNull(dc.oitTargets.scene).bindFramebuffer(dc))
        dc.oitProgram = OitCompositeProgram()
        dc.lastShadowTextureBindStamp = 5L

        DrawableOitPass.obtain(BasicPool()).draw(dc)

        verify { gl.drawArrays(GL_TRIANGLE_STRIP, 0, 4) } // the composite ran
        assertEquals(-1L, dc.lastShadowTextureBindStamp)
    }

    @Test
    fun aSharedOitProgramLoadsEachWindowsDepthTermsAtTheSameStamp() {
        val variant = checkNotNull(BasicShaderProgram().oitVariant)
        val first = DrawContext(gl).apply { oitStamp = 1L; oitDepthParams[3] = 0.5f }
        val second = DrawContext(gl).apply { oitStamp = 1L; oitDepthParams[3] = 0.25f }

        variant.useProgram(first)
        variant.useProgram(second)
        variant.useProgram(second)

        verify(exactly = 1) { gl.uniform4f(depthLocation, 0f, 0f, 0f, 0.5f) }
        verify(exactly = 1) { gl.uniform4f(depthLocation, 0f, 0f, 0f, 0.25f) }
    }
}
