package earth.worldwind.render.oit

import earth.worldwind.draw.CloudStencil
import earth.worldwind.draw.DrawContext
import earth.worldwind.draw.Drawable
import earth.worldwind.draw.OVER_CLOUDS_BIT
import earth.worldwind.draw.beginCloudStencil
import earth.worldwind.draw.DrawableOitPass
import earth.worldwind.draw.GlCapabilities
import earth.worldwind.render.program.BasicShaderProgram
import earth.worldwind.render.program.OitCompositeProgram
import earth.worldwind.util.BasicPool
import earth.worldwind.util.kgl.*
import io.mockk.clearMocks
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.mockk.verifyOrder
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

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

    private fun child(stencil: CloudStencil) = mockk<Drawable>(relaxed = true) { every { cloudStencil } returns stencil }

    private fun passOf(vararg children: Drawable) =
        DrawableOitPass.obtain(BasicPool()).apply { children.forEach { addChild(it, 1.0) } }

    @Test
    fun translucentPlacemarksMarkThePixelsTheyPassAndNothingInThePassClearsThem() {
        val dc = DrawContext(gl)
        assert(dc.oitTargets.ensure(dc, 64, 64))
        assert(checkNotNull(dc.oitTargets.scene).bindFramebuffer(dc))
        dc.oitProgram = OitCompositeProgram()
        dc.beginCloudStencil()
        clearMocks(gl, answers = false)

        passOf(child(CloudStencil.CLEAR), child(CloudStencil.KEEP), child(CloudStencil.MARK)).draw(dc)

        // The composite, the only draw here, leaves the bit alone though the last child marked it.
        verifyOrder {
            gl.stencilFunc(GL_ALWAYS, OVER_CLOUDS_BIT, 0xFF)
            gl.stencilMask(OVER_CLOUDS_BIT)
            gl.stencilMask(0x00)
            gl.drawArrays(GL_TRIANGLE_STRIP, 0, 4)
        }
        // Only the placemark may write the bit: the child that would clear it outside the pass writes nothing.
        verify(exactly = 1) { gl.stencilMask(OVER_CLOUDS_BIT) }
    }

    @Test
    fun drawnDirectlyTheChildrenKeepTheirOwnCloudStencil() {
        val dc = DrawContext(gl) // no OIT targets bound: the pass draws its children directly
        dc.beginCloudStencil()

        passOf(child(CloudStencil.MARK), child(CloudStencil.CLEAR)).draw(dc)

        verify { gl.stencilFunc(GL_ALWAYS, OVER_CLOUDS_BIT, 0xFF) }
        verify { gl.stencilFunc(GL_ALWAYS, 0, 0xFF) }
    }

    @Test
    fun anOitVariantThatFailsToLinkReportsThePassUnsupported() {
        val failing = mockk<Kgl>(relaxed = true) {
            every { createShader(any()) } returns KglShader(1)
            every { createProgram() } returns KglProgram(1)
            every { getShaderParameteri(any(), any()) } returns GL_TRUE
            every { getProgramParameteri(any(), any()) } returns GL_FALSE
        }
        val base = DrawContext(failing).apply { capabilities = GlCapabilities(isOitSupported = true) }
        assertFalse(BasicShaderProgram().useProgram(base))
        assertTrue(base.capabilities.isOitSupported, "only the OIT variant turns the pass off")

        val dc = DrawContext(failing).apply { capabilities = GlCapabilities(isOitSupported = true) }
        assertFalse(checkNotNull(BasicShaderProgram().oitVariant).useProgram(dc))
        assertFalse(dc.capabilities.isOitSupported)
    }

    @Test
    fun aPassWhoseProgramFailsWhileDrawingDrawsItsChildrenDirectlyInstead() {
        val dc = DrawContext(gl)
        dc.capabilities = GlCapabilities(isOitSupported = true)
        assert(dc.oitTargets.ensure(dc, 64, 64))
        assert(checkNotNull(dc.oitTargets.scene).bindFramebuffer(dc))
        dc.oitProgram = OitCompositeProgram()
        val drawnInPass = mutableListOf<Boolean>()
        val failing = mockk<Drawable>(relaxed = true) {
            every { cloudStencil } returns CloudStencil.KEEP
            every { draw(any()) } answers {
                drawnInPass += dc.isOitPass
                // What a failed OIT variant does (see AbstractShaderProgram.useProgram).
                if (dc.isOitPass) dc.capabilities = dc.capabilities.copy(isOitSupported = false)
            }
        }
        clearMocks(gl, answers = false)

        passOf(failing).draw(dc)

        assertEquals(listOf(true, false), drawnInPass)
        verify(exactly = 0) { gl.drawArrays(GL_TRIANGLE_STRIP, 0, 4) } // no composite of the incomplete accumulation
    }

    @Test
    fun withoutCloudsThePassLeavesTheStencilAlone() {
        val dc = DrawContext(gl)

        passOf(child(CloudStencil.MARK)).draw(dc)

        verify(exactly = 0) { gl.enable(GL_STENCIL_TEST) }
    }
}
