package earth.worldwind.draw

import earth.worldwind.render.Framebuffer
import earth.worldwind.render.program.OitCompositeProgram
import earth.worldwind.util.Logger.ERROR
import earth.worldwind.util.Logger.logMessage
import earth.worldwind.util.Pool
import earth.worldwind.util.kgl.*
import kotlin.jvm.JvmStatic

/**
 * The frame's order-independent transparency pass: one SHAPE drawable that draws every translucent drawable offered
 * through [earth.worldwind.render.RenderContext.offerTranslucentDrawable] into the accumulation and revealage targets,
 * in any order, then composites them over the scene.
 *
 * It sorts after every shape offered at its camera distance, however near, and before always-on-top placemarks
 * (distance 0): the queue gives it a place of its own between them ([DrawableQueue.offerDrawableAfterShapes]). On such frames the scene is drawn into the scene framebuffer of [DrawContext.oitTargets] (see
 * `BasicFrameController.drawFrame`), so translucent fragments are depth tested against everything opaque drawn before,
 * without writing depth.
 *
 * Children sit in the pass's own queue. While they draw, [DrawContext.drawableQueue] points at it, so a child that
 * merges consecutive drawables (as [DrawableScreenTexture] does) merges only with other translucent ones. Passes that
 * walk the frame's queue for shadow casters or sightline occluders (`DrawableShadow`, `DrawableSightline`,
 * `DrawablePathProbe`) walk into [children] themselves.
 */
internal class DrawableOitPass private constructor() : Drawable {
    /** The translucent drawables, in offer order; each keeps its camera distance for a direct draw (see [draw]). */
    internal val children = DrawableQueue()
    private var pool: Pool<DrawableOitPass>? = null

    companion object {

        @JvmStatic
        fun obtain(pool: Pool<DrawableOitPass>): DrawableOitPass {
            val instance = pool.acquire() ?: DrawableOitPass()
            instance.pool = pool
            return instance
        }
    }

    /** The pass composites without writing depth; its children set their own cloud stencil (see [drawChildren]). */
    override val cloudStencil get() = CloudStencil.KEEP

    /** Adds [drawable] at [cameraDistanceSq], the distance it would have been offered at outside the pass. */
    fun addChild(drawable: Drawable, cameraDistanceSq: Double) =
        children.offerDrawable(drawable, DrawableGroup.SHAPE, -cameraDistanceSq)

    override fun recycle() {
        children.clearDrawables()
        pool?.release(this)
        pool = null
    }

    override fun draw(dc: DrawContext) {
        val program = dc.oitProgram
        val scene = dc.oitTargets.scene
        val oit = dc.oitTargets.oit
        // The scene framebuffer is bound only when the targets could be made for this frame; otherwise the children
        // draw with their ordinary programs, back to front as they would outside the pass. The engine stops routing
        // translucent drawables here from the next frame (see OitTargets.ensure).
        if (program == null || scene == null || oit == null || dc.currentFramebuffer != scene.getFramebufferName(dc) ||
            !oit.bindFramebuffer(dc)) {
            children.sortDrawables()
            drawChildren(dc)
            return
        }
        val wasOitSupported = dc.capabilities.isOitSupported
        try {
            dc.gl.drawBuffers(DRAW_BUFFERS)
            // Accumulation clears to (0, 0, 0, 1): no colour, revealage 1. The weight sum lives in the second target's
            // red channel, which this clears to 0.
            dc.gl.clearColor(0f, 0f, 0f, 1f)
            dc.gl.clear(GL_COLOR_BUFFER_BIT)
            dc.gl.clearColor(0f, 0f, 0f, 0f)
            dc.isOitPass = true
            drawChildren(dc)
        } finally {
            dc.isOitPass = false
            dc.gl.blendFunc(GL_ONE, GL_ONE_MINUS_SRC_ALPHA)
            dc.gl.depthMask(true)
            dc.bindFramebuffer(scene.getFramebufferName(dc))
        }
        if (wasOitSupported && !dc.capabilities.isOitSupported || !composite(dc, program, oit)) {
            // An OIT program failed to build while the children drew, leaving their accumulation incomplete, or the
            // accumulated result cannot be composited: draw the children again, directly and back to front, rather
            // than lose the frame's translucent content.
            children.sortDrawables()
            drawChildren(dc)
        }
    }

    private fun drawChildren(dc: DrawContext) {
        val queue = dc.drawableQueue
        dc.drawableQueue = children
        try {
            children.rewindDrawables()
            while (true) {
                val next = children.pollDrawable() ?: break
                // Children restore the engine defaults when they finish (depth writes on, premultiplied blend), so the
                // pass state is set again before each one.
                if (dc.isOitPass) {
                    dc.gl.blendFuncSeparate(GL_ONE, GL_ONE, GL_ZERO, GL_ONE_MINUS_SRC_ALPHA)
                    dc.gl.depthMask(false)
                }
                // The accumulation target shares the scene's depth-stencil texture, and stencil is not blended: a
                // translucent placemark marks the pixels it passes as it would outside the pass. Nothing in the pass
                // writes depth, so nothing in it clears the mark.
                if (dc.isCloudStencilActive) dc.applyCloudStencil(dc.cloudStencilOf(next))
                try {
                    next.draw(dc)
                } catch (e: Exception) {
                    logMessage(ERROR, "DrawableOitPass", "drawChildren", "Exception while drawing '$next'", e)
                }
            }
        } finally {
            dc.drawableQueue = queue
            // The composite covers the viewport without a depth test: in a child's stencil state it would mark or clear
            // every pixel it draws.
            if (dc.isCloudStencilActive) dc.applyCloudStencil(CloudStencil.KEEP)
        }
    }

    /**
     * Composites the accumulated translucent result over the scene: false when it could not, the program or a target
     * failing to bind, and nothing was drawn. Leaves texture unit 0 active and the revealage target unbound either way.
     */
    private fun composite(dc: DrawContext, program: OitCompositeProgram, oit: Framebuffer): Boolean {
        if (!program.useProgram(dc)) return false
        val accum = oit.getAttachedTexture(GL_COLOR_ATTACHMENT0)
        val reveal = oit.getAttachedTexture(GL_COLOR_ATTACHMENT1)
        try {
            dc.activeTextureUnit(GL_TEXTURE1)
            if (!reveal.bindTexture(dc)) return false
            dc.activeTextureUnit(GL_TEXTURE0)
            if (!accum.bindTexture(dc)) return false
            if (!dc.unitSquareBuffer.bindBuffer(dc)) return false
            program.loadMode(OitCompositeProgram.MODE_COMPOSITE)
            program.loadTexScale(dc.viewport.width.toFloat() / accum.width, dc.viewport.height.toFloat() / accum.height)
            dc.gl.vertexAttribPointer(0 /*vertexPoint*/, 2, GL_FLOAT, false, 0, 0)
            dc.gl.disable(GL_DEPTH_TEST)
            try {
                dc.gl.drawArrays(GL_TRIANGLE_STRIP, 0, 4)
            } finally {
                dc.gl.enable(GL_DEPTH_TEST)
            }
            return true
        } finally {
            // The next frame renders into the revealage target; do not leave it bound to a sampler unit. Drawables
            // after the pass expect unit 0 active.
            dc.activeTextureUnit(GL_TEXTURE1)
            dc.defaultTexture.bindTexture(dc)
            dc.activeTextureUnit(GL_TEXTURE0)
            // Unit 1 held a shadow cascade, bound once a frame: drawables after the pass bind the cascades again.
            dc.lastShadowTextureBindStamp = -1L
        }
    }
}

private val DRAW_BUFFERS = intArrayOf(GL_COLOR_ATTACHMENT0, GL_COLOR_ATTACHMENT1)
