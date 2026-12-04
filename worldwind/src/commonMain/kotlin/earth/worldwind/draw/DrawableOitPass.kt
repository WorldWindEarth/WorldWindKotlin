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
 * It sorts at [ORDER_DISTANCE_SQ]: after every shape offered at its camera distance, before always-on-top placemarks
 * (distance 0). On such frames the scene is drawn into the scene framebuffer of [DrawContext.oitTargets] (see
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
        /** Queue position of the pass: after shapes at their camera distance, before always-on-top ones at 0. */
        const val ORDER_DISTANCE_SQ = 1.0 / 128.0

        @JvmStatic
        fun obtain(pool: Pool<DrawableOitPass>): DrawableOitPass {
            val instance = pool.acquire() ?: DrawableOitPass()
            instance.pool = pool
            return instance
        }
    }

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
        composite(dc, program, oit)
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
                try {
                    next.draw(dc)
                } catch (e: Exception) {
                    logMessage(ERROR, "DrawableOitPass", "drawChildren", "Exception while drawing '$next'", e)
                }
            }
        } finally {
            dc.drawableQueue = queue
        }
    }

    private fun composite(dc: DrawContext, program: OitCompositeProgram, oit: Framebuffer) {
        if (!program.useProgram(dc)) return
        val accum = oit.getAttachedTexture(GL_COLOR_ATTACHMENT0)
        val reveal = oit.getAttachedTexture(GL_COLOR_ATTACHMENT1)
        dc.activeTextureUnit(GL_TEXTURE1)
        if (!reveal.bindTexture(dc)) return
        dc.activeTextureUnit(GL_TEXTURE0)
        if (!accum.bindTexture(dc)) return
        if (!dc.unitSquareBuffer.bindBuffer(dc)) return
        program.loadMode(OitCompositeProgram.MODE_COMPOSITE)
        program.loadTexScale(dc.viewport.width.toFloat() / accum.width, dc.viewport.height.toFloat() / accum.height)
        dc.gl.vertexAttribPointer(0 /*vertexPoint*/, 2, GL_FLOAT, false, 0, 0)
        dc.gl.disable(GL_DEPTH_TEST)
        try {
            dc.gl.drawArrays(GL_TRIANGLE_STRIP, 0, 4)
        } finally {
            dc.gl.enable(GL_DEPTH_TEST)
            // The next frame renders into the revealage target; do not leave it bound to a sampler unit.
            dc.activeTextureUnit(GL_TEXTURE1)
            dc.defaultTexture.bindTexture(dc)
            dc.activeTextureUnit(GL_TEXTURE0)
        }
    }
}

private val DRAW_BUFFERS = intArrayOf(GL_COLOR_ATTACHMENT0, GL_COLOR_ATTACHMENT1)
