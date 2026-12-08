package earth.worldwind.render.oit

import earth.worldwind.draw.DrawContext
import earth.worldwind.render.Framebuffer
import earth.worldwind.render.Texture
import earth.worldwind.util.kgl.*

/**
 * Render targets of the order-independent transparency pass, per [DrawContext] (per window).
 *
 * - The scene framebuffer (RGBA8 colour, 24-bit depth and 8-bit stencil texture) takes the whole frame
 *   while a frame has an OIT pass: the window's own depth buffer cannot be attached to a framebuffer,
 *   and translucent fragments must be depth tested against the opaque scene.
 * - The OIT framebuffer attaches the accumulation target (RGBA16F), the weight target (R16F, whose red channel alone
 *   is read; RGBA16F where the driver refuses a one-channel target) and the scene's depth texture, so translucent
 *   fragments test against opaque depth without writing it.
 *
 * Both follow the viewport, like the pick framebuffer: made again when the viewport outgrows them, or falls below half
 * their area ([fits]), so a window made smaller does not keep targets for its largest size. They take about 22 bytes a
 * pixel, so they are released once no
 * frame has drawn an OIT pass for [IDLE_FRAMES] frames ([noteFrame]), such as after OIT was switched off. Whether the
 * context can make them at all is [DrawContext.capabilities], read when the context is set up.
 */
internal class OitTargets {
    companion object {
        /** Drawn frames without an OIT pass after which the targets are released. */
        const val IDLE_FRAMES = 300

        /**
         * Whether targets of [targetWidth] by [targetHeight] serve a [width] by [height] viewport: large enough, and not
         * more than twice its area. The margin keeps a window resized by a few pixels from making targets again.
         */
        fun fits(targetWidth: Int, targetHeight: Int, width: Int, height: Int) =
            targetWidth >= width && targetHeight >= height &&
                    targetWidth.toLong() * targetHeight <= 2L * width.toLong() * height
    }

    var scene: Framebuffer? = null
        private set
    var oit: Framebuffer? = null
        private set
    /** Whether the driver refused a one-channel weight target on this context: use RGBA16F instead. */
    private var isSingleChannelRefused = false
    /** Drawn frames since the last one with an OIT pass. */
    private var idleFrames = 0

    /**
     * Counts a drawn (not picking) frame, [usedOit] when it drew an OIT pass, and releases the targets once no frame
     * used them for [IDLE_FRAMES] frames.
     */
    fun noteFrame(dc: DrawContext, usedOit: Boolean) {
        if (usedOit) {
            idleFrames = 0
        } else if (scene != null && ++idleFrames >= IDLE_FRAMES) {
            idleFrames = 0
            release(dc)
        }
    }

    /**
     * Makes both framebuffers at least [width] by [height], and at most about twice that area ([fits]). False when they cannot be completed: the context then
     * reports the pass unsupported ([DrawContext.capabilities]), and the engine hands that to the render thread.
     */
    fun ensure(dc: DrawContext, width: Int, height: Int): Boolean {
        val scene = scene
        if (scene != null && oit != null) {
            val color = scene.getAttachedTexture(GL_COLOR_ATTACHMENT0)
            if (fits(color.width, color.height, width, height)) return true
        }
        release(dc)
        if (create(dc, width, height, singleChannelWeights = !isSingleChannelRefused)) return true
        if (!isSingleChannelRefused) {
            // Some drivers render to RGBA16F only: try again with a four-channel weight target.
            isSingleChannelRefused = true
            if (create(dc, width, height, singleChannelWeights = false)) return true
        }
        dc.capabilities = dc.capabilities.copy(isOitSupported = false)
        return false
    }

    /** Makes the framebuffers; false, with nothing left allocated, when either is incomplete. */
    private fun create(dc: DrawContext, width: Int, height: Int, singleChannelWeights: Boolean): Boolean {
        val sceneColor = Texture(width, height, GL_RGBA, GL_UNSIGNED_BYTE, true, GL_RGBA8).nearest()
        val depth = Texture(width, height, GL_DEPTH_STENCIL, GL_UNSIGNED_INT_24_8, true, GL_DEPTH24_STENCIL8).nearest()
        val accum = Texture(width, height, GL_RGBA, GL_HALF_FLOAT, true, GL_RGBA16F).nearest()
        val reveal = if (singleChannelWeights) Texture(width, height, GL_RED, GL_HALF_FLOAT, true, GL_R16F).nearest()
        else Texture(width, height, GL_RGBA, GL_HALF_FLOAT, true, GL_RGBA16F).nearest()
        val newScene = Framebuffer().apply {
            attachTexture(dc, sceneColor, GL_COLOR_ATTACHMENT0)
            attachTexture(dc, depth, GL_DEPTH_STENCIL_ATTACHMENT)
        }
        val newOit = Framebuffer().apply {
            attachTexture(dc, accum, GL_COLOR_ATTACHMENT0)
            attachTexture(dc, reveal, GL_COLOR_ATTACHMENT1)
            attachTexture(dc, depth, GL_DEPTH_STENCIL_ATTACHMENT)
        }
        this.scene = newScene
        this.oit = newOit
        if (newScene.isFramebufferComplete(dc) && newOit.isFramebufferComplete(dc)) return true
        // Drain errors from a format the driver rejected so they do not surface at the next real GL call.
        // Bounded: a lost WebGL context reports an error on every call.
        for (i in 0 until 8) if (dc.gl.getError() == GL_NO_ERROR) break
        release(dc)
        return false
    }

    fun release(dc: DrawContext) {
        scene?.let { releaseFramebuffer(dc, it, GL_COLOR_ATTACHMENT0, GL_DEPTH_STENCIL_ATTACHMENT) }
        oit?.let { releaseFramebuffer(dc, it, GL_COLOR_ATTACHMENT0, GL_COLOR_ATTACHMENT1) }
        scene = null
        oit = null
    }

    fun contextLost(dc: DrawContext) {
        release(dc)
        isSingleChannelRefused = false
        idleFrames = 0
    }

    private fun releaseFramebuffer(dc: DrawContext, framebuffer: Framebuffer, vararg attachments: Int) {
        for (attachment in attachments) framebuffer.getAttachedTexture(attachment).release(dc)
        framebuffer.release(dc)
    }

    private fun Texture.nearest() = apply {
        setTexParameter(GL_TEXTURE_MIN_FILTER, GL_NEAREST)
        setTexParameter(GL_TEXTURE_MAG_FILTER, GL_NEAREST)
    }
}
