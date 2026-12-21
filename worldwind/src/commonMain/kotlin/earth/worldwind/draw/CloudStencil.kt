package earth.worldwind.draw

import earth.worldwind.util.kgl.GL_ALWAYS
import earth.worldwind.util.kgl.GL_KEEP
import earth.worldwind.util.kgl.GL_REPLACE
import earth.worldwind.util.kgl.GL_STENCIL_BUFFER_BIT
import earth.worldwind.util.kgl.GL_STENCIL_TEST

/**
 * Bit 6 of the stencil byte: "the clouds' composite leaves this pixel alone". Set by the drawables that stay visible
 * over the clouds, such as placemarks and labels, where they pass the depth test, and cleared by the opaque drawables
 * drawn over them later.
 *
 * In a frame with clouds the stencil belongs to them from the end of the surface group: [beginCloudStencil] clears all
 * of it, since only the surface group reads what it held before ([GROUND_COVERED_BIT] and the 3D Tiles subtree ids).
 * Drawables after the surface group find neither.
 */
const val OVER_CLOUDS_BIT = 0x40

/**
 * What a drawable does to [OVER_CLOUDS_BIT] where it passes the depth test, in a frame whose clouds composite after the
 * shapes. Only drawables drawn between the end of the surface group and the clouds' composite are asked: the shapes at a
 * camera distance.
 */
enum class CloudStencil {
    /** Set the bit: the clouds do not cover this drawable, wherever they are. Also for drawables without depth test. */
    MARK,
    /** Clear the bit: this drawable hides whatever marked the pixel before it, and the clouds may cover it. */
    CLEAR,
    /** Leave the bit alone: this drawable writes no depth, so it hides nothing drawn before it. */
    KEEP
}

/**
 * Starts asking the drawables that follow for their [CloudStencil]: clears the whole stencil across the viewport (see
 * [OVER_CLOUDS_BIT]). [DrawContext.pollDrawable] applies each drawable's state as it hands it out, until
 * [endCloudStencil] or the end of the queue.
 */
internal fun DrawContext.beginCloudStencil() {
    gl.stencilMask(0xFF)
    gl.clearStencil(0)
    gl.clear(GL_STENCIL_BUFFER_BIT)
    isCloudStencilActive = true
    appliedCloudStencil = null
}

/**
 * The state [drawable] draws in: its own [Drawable.cloudStencil], except that in the order-independent transparency
 * pass nothing writes depth, so nothing there clears the mark.
 */
internal fun DrawContext.cloudStencilOf(drawable: Drawable) =
    drawable.cloudStencil.let { if (isOitPass && it == CloudStencil.CLEAR) CloudStencil.KEEP else it }

/**
 * Sets the whole stencil state for a drawable that is about to draw while the cloud stencil is active. Set in full for
 * every drawable, since a drawable may leave the stencil in any state; code that changes it and then draws more of the
 * same drawable puts it back with [restoreStencilState].
 */
internal fun DrawContext.applyCloudStencil(stencil: CloudStencil) {
    gl.enable(GL_STENCIL_TEST)
    gl.stencilOp(GL_KEEP, GL_KEEP, GL_REPLACE)
    gl.stencilFunc(GL_ALWAYS, if (stencil == CloudStencil.MARK) OVER_CLOUDS_BIT else 0, 0xFF)
    gl.stencilMask(if (stencil == CloudStencil.KEEP) 0x00 else OVER_CLOUDS_BIT)
    appliedCloudStencil = stencil
}

/**
 * Puts the stencil state back after code changed it for its own use: the default WorldWind state, or the state of the
 * drawable being drawn while the cloud stencil is active.
 */
internal fun DrawContext.restoreStencilState() {
    gl.disable(GL_STENCIL_TEST)
    gl.stencilFunc(GL_ALWAYS, 0, 0xFF)
    gl.stencilOp(GL_KEEP, GL_KEEP, GL_KEEP)
    gl.stencilMask(0xFF)
    val stencil = appliedCloudStencil ?: return
    appliedCloudStencil = null
    applyCloudStencil(stencil)
}

/** Stops asking drawables for their [CloudStencil] and restores the default WorldWind stencil state. */
internal fun DrawContext.endCloudStencil() {
    if (appliedCloudStencil != null) {
        gl.disable(GL_STENCIL_TEST)
        gl.stencilFunc(GL_ALWAYS, 0, 0xFF)
        gl.stencilOp(GL_KEEP, GL_KEEP, GL_KEEP)
        gl.stencilMask(0xFF)
    }
    isCloudStencilActive = false
    appliedCloudStencil = null
}
