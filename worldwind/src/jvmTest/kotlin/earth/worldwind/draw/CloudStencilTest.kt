package earth.worldwind.draw

import earth.worldwind.util.kgl.*
import io.mockk.clearMocks
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.mockk.verifyOrder
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull

class CloudStencilTest {
    private val gl = mockk<Kgl>(relaxed = true)
    private val dc = DrawContext(gl)

    @Test
    fun beginningClearsTheWholeStencil() {
        dc.beginCloudStencil()

        verifyOrder {
            gl.stencilMask(0xFF)
            gl.clearStencil(0)
            gl.clear(GL_STENCIL_BUFFER_BIT)
        }
        verify(exactly = 0) { gl.stencilMask(OVER_CLOUDS_BIT) }
    }

    @Test
    fun eachStateWritesTheBitItNeedsWhereverTheDepthTestPasses() {
        dc.beginCloudStencil()
        clearMocks(gl, answers = false)

        dc.applyCloudStencil(CloudStencil.MARK)
        verifyOrder {
            gl.enable(GL_STENCIL_TEST)
            gl.stencilOp(GL_KEEP, GL_KEEP, GL_REPLACE)
            gl.stencilFunc(GL_ALWAYS, OVER_CLOUDS_BIT, 0xFF)
            gl.stencilMask(OVER_CLOUDS_BIT)
        }
        clearMocks(gl, answers = false)

        dc.applyCloudStencil(CloudStencil.CLEAR)
        verify { gl.stencilFunc(GL_ALWAYS, 0, 0xFF) }
        verify { gl.stencilMask(OVER_CLOUDS_BIT) }
        clearMocks(gl, answers = false)

        dc.applyCloudStencil(CloudStencil.KEEP)
        verify { gl.stencilMask(0x00) }
    }

    @Test
    fun theSameStateIsSetInFullAgainAfterADrawableLeftTheStencilOff() {
        dc.beginCloudStencil()
        dc.applyCloudStencil(CloudStencil.MARK)
        // A drawable from outside the library turns the stencil test off when it is done.
        dc.gl.disable(GL_STENCIL_TEST)
        clearMocks(gl, answers = false)

        dc.applyCloudStencil(CloudStencil.MARK)

        verifyOrder {
            gl.enable(GL_STENCIL_TEST)
            gl.stencilOp(GL_KEEP, GL_KEEP, GL_REPLACE)
            gl.stencilFunc(GL_ALWAYS, OVER_CLOUDS_BIT, 0xFF)
            gl.stencilMask(OVER_CLOUDS_BIT)
        }
    }

    @Test
    fun pollingADrawableSetsItsStateAndTheEndOfTheQueueEndsTheCloudStencil() {
        val marked = mockk<Drawable>(relaxed = true) { every { cloudStencil } returns CloudStencil.MARK }
        dc.drawableQueue = DrawableQueue().apply { offerDrawable(marked, DrawableGroup.SHAPE, -1.0) }
        dc.beginCloudStencil()
        clearMocks(gl, answers = false)

        dc.pollDrawable()
        verify { gl.stencilFunc(GL_ALWAYS, OVER_CLOUDS_BIT, 0xFF) }
        verify { gl.stencilMask(OVER_CLOUDS_BIT) }

        assertNull(dc.pollDrawable())
        assertFalse(dc.isCloudStencilActive)
        verify { gl.disable(GL_STENCIL_TEST) }
    }

    @Test
    fun aDrawableTakenOffTheQueueInTheTransparencyPassClearsNoMark() {
        // A drawable that merges the next ones, as screen textures do, takes them off the pass's queue itself.
        val opaque = mockk<Drawable>(relaxed = true) { every { cloudStencil } returns CloudStencil.CLEAR }
        dc.drawableQueue = DrawableQueue().apply { offerDrawable(opaque, DrawableGroup.SHAPE, -1.0) }
        dc.beginCloudStencil()
        dc.isOitPass = true
        clearMocks(gl, answers = false)

        dc.pollDrawable()

        verify { gl.stencilMask(0x00) }
        verify(exactly = 0) { gl.stencilMask(OVER_CLOUDS_BIT) }
    }

    @Test
    fun pollingWithoutCloudsTouchesNoStencilState() {
        dc.drawableQueue = DrawableQueue().apply { offerDrawable(mockk(relaxed = true), DrawableGroup.SHAPE, -1.0) }

        dc.pollDrawable()
        dc.pollDrawable()

        verify(exactly = 0) { gl.stencilFunc(any(), any(), any()) }
        verify(exactly = 0) { gl.stencilMask(any()) }
    }

    @Test
    fun translucentColladaEntitiesKeepTheBitAndOpaqueOnesClearIt() {
        val collada = DrawableCollada()
        collada.program = mockk(relaxed = true) { every { useProgram(any()) } returns true }
        collada.vertexBuffer = mockk(relaxed = true) { every { bindBuffer(any()) } returns true }
        collada.entities += DrawableCollada.EntityDrawState().apply { opacity = 1f }
        collada.entities += DrawableCollada.EntityDrawState().apply { opacity = 0.5f }
        dc.beginCloudStencil()
        dc.applyCloudStencil(collada.cloudStencil)
        clearMocks(gl, answers = false)

        collada.draw(dc)

        verifyOrder {
            gl.depthMask(true)
            gl.stencilMask(OVER_CLOUDS_BIT)
            gl.depthMask(false)
            gl.stencilMask(0x00)
        }
    }

    @Test
    fun endingRestoresTheDefaultStencilState() {
        dc.beginCloudStencil()
        dc.applyCloudStencil(CloudStencil.MARK)
        clearMocks(gl, answers = false)

        dc.endCloudStencil()

        assertFalse(dc.isCloudStencilActive)
        verify { gl.disable(GL_STENCIL_TEST) }
        verify { gl.stencilFunc(GL_ALWAYS, 0, 0xFF) }
        verify { gl.stencilOp(GL_KEEP, GL_KEEP, GL_KEEP) }
        verify { gl.stencilMask(0xFF) }
    }

    @Test
    fun stencilStateChangedWhileADrawableDrawsComesBackToItsCloudState() {
        dc.beginCloudStencil()
        dc.applyCloudStencil(CloudStencil.MARK)
        // Terrain drawn by the drawable tests the ground coverage and turns the stencil test off after.
        dc.gl.stencilFunc(GL_EQUAL, 0, GROUND_COVERED_BIT)
        clearMocks(gl, answers = false)

        dc.restoreStencilState()

        verifyOrder {
            gl.disable(GL_STENCIL_TEST)
            gl.enable(GL_STENCIL_TEST)
            gl.stencilOp(GL_KEEP, GL_KEEP, GL_REPLACE)
            gl.stencilFunc(GL_ALWAYS, OVER_CLOUDS_BIT, 0xFF)
            gl.stencilMask(OVER_CLOUDS_BIT)
        }
        assertEquals(CloudStencil.MARK, dc.appliedCloudStencil)
    }

    @Test
    fun restoringWithoutCloudsLeavesTheDefaultState() {
        dc.restoreStencilState()

        verify { gl.disable(GL_STENCIL_TEST) }
        verify { gl.stencilFunc(GL_ALWAYS, 0, 0xFF) }
        verify { gl.stencilOp(GL_KEEP, GL_KEEP, GL_KEEP) }
        verify { gl.stencilMask(0xFF) }
        verify(exactly = 0) { gl.enable(any()) }
    }

    @Test
    fun endingWithoutAStateSetTouchesNoState() {
        dc.beginCloudStencil()
        clearMocks(gl, answers = false)

        dc.endCloudStencil()

        verify(exactly = 0) { gl.disable(any()) }
    }

    @Test
    fun translucentShapesKeepTheBitAndOpaqueOnesClearIt() {
        val pool = earth.worldwind.util.BasicPool<DrawableShape>()
        val shape = DrawableShape.obtain(pool)
        assertEquals(CloudStencil.CLEAR, shape.cloudStencil)
        shape.drawState.enableDepthWrite = false
        assertEquals(CloudStencil.KEEP, shape.cloudStencil)
    }

    @Test
    fun shapesAndMeshesWithoutDepthTestStayOverTheClouds() {
        val shape = DrawableShape.obtain(earth.worldwind.util.BasicPool())
        val mesh = DrawableMesh.obtain(earth.worldwind.util.BasicPool())
        for (state in listOf(shape.drawState, mesh.drawState)) {
            state.enableDepthTest = false
            state.enableDepthWrite = true
        }
        assertEquals(CloudStencil.MARK, shape.cloudStencil)
        assertEquals(CloudStencil.MARK, mesh.cloudStencil)
        shape.drawState.enableDepthWrite = false
        assertEquals(CloudStencil.MARK, shape.cloudStencil)
    }

    @Test
    fun screenTexturesMarkOnlyWhenAboveTheClouds() {
        val texture = DrawableScreenTexture.obtain(earth.worldwind.util.BasicPool())
        assertEquals(CloudStencil.CLEAR, texture.cloudStencil)
        texture.enableDepthWrite = false
        assertEquals(CloudStencil.KEEP, texture.cloudStencil)
        texture.isAboveClouds = true
        assertEquals(CloudStencil.MARK, texture.cloudStencil)
        texture.recycle()
        assertFalse(texture.isAboveClouds)
    }

    @Test
    fun imageHalosMarkOnlyWhenAboveTheClouds() {
        val halo = DrawableImageHalo.obtain(earth.worldwind.util.BasicPool())
        assertEquals(CloudStencil.KEEP, halo.cloudStencil)
        halo.isAboveClouds = true
        assertEquals(CloudStencil.MARK, halo.cloudStencil)
        halo.recycle()
        assertFalse(halo.isAboveClouds)
    }
}
