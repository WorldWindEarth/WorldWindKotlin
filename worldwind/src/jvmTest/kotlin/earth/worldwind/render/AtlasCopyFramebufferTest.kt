package earth.worldwind.render

import earth.worldwind.draw.DrawContext
import earth.worldwind.util.kgl.GL_COLOR_ATTACHMENT0
import earth.worldwind.util.kgl.GL_FRAMEBUFFER
import earth.worldwind.util.kgl.GL_RGBA
import earth.worldwind.util.kgl.GL_TEXTURE_2D
import earth.worldwind.util.kgl.GL_UNSIGNED_BYTE
import earth.worldwind.util.kgl.Kgl
import earth.worldwind.util.kgl.KglFramebuffer
import earth.worldwind.util.kgl.KglTexture
import io.mockk.every
import io.mockk.mockk
import io.mockk.verifyOrder
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertNotSame
import kotlin.test.assertSame

/**
 * Checks the framebuffer atlas pages are copied through: one per draw context, since framebuffers are never
 * shared between GL contexts, made again after a context loss, and holding no page once a copy is done.
 */
class AtlasCopyFramebufferTest {
    private var nextName = 1

    private companion object {
        val PAGE_NAME = KglTexture(7)
    }

    private fun drawContext() = DrawContext(mockk<Kgl>(relaxed = true).also {
        every { it.createFramebuffer() } answers { KglFramebuffer(nextName++) }
        every { it.createTexture() } returns PAGE_NAME
    })

    @Test
    fun eachDrawContextHasItsOwnFramebuffer() {
        val a = drawContext()
        val b = drawContext()
        assertSame(a.atlasCopyFramebuffer, a.atlasCopyFramebuffer, "cached")
        assertNotSame(a.atlasCopyFramebuffer, b.atlasCopyFramebuffer, "not shared between contexts")
    }

    @Test
    fun aContextLossMakesANewFramebuffer() {
        val dc = drawContext()
        val before = dc.atlasCopyFramebuffer
        dc.contextLost()
        assertNotSame(before, dc.atlasCopyFramebuffer)
    }

    @Test
    fun detachingLetsGoOfThePage() {
        val dc = drawContext()
        val framebuffer = dc.atlasCopyFramebuffer
        val page = Texture(64, 64, GL_RGBA, GL_UNSIGNED_BYTE, true)
        framebuffer.attachTexture(dc, page, GL_COLOR_ATTACHMENT0)
        framebuffer.detachTexture(dc, GL_COLOR_ATTACHMENT0)
        verifyOrder {
            dc.gl.framebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, PAGE_NAME, 0)
            dc.gl.framebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, KglTexture.NONE, 0)
        }
        assertFailsWith<IllegalStateException> { framebuffer.getAttachedTexture(GL_COLOR_ATTACHMENT0) }
    }
}
