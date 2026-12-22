package earth.worldwind.draw

import earth.worldwind.util.kgl.GL_ALWAYS
import earth.worldwind.util.kgl.GL_KEEP
import earth.worldwind.util.kgl.GL_REPLACE
import earth.worldwind.util.kgl.GL_STENCIL_BUFFER_BIT
import earth.worldwind.util.kgl.GL_STENCIL_TEST

/**
 * Bit 6 of the stencil byte: "the clouds' composite leaves this pixel alone". Set by the drawables that stay visible
 * over the clouds, such as placemarks and labels, where they pass the depth test, and cleared by the opaque drawables
 * drawn over them later. Bit 7 is [GROUND_COVERED_BIT]. Bits 0..6 also hold 3D Tiles subtree ids during the surface
 * group, so the clouds clear this bit once the surface group is drawn, before any drawable sets it.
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
 * Starts asking the drawables that follow for their [CloudStencil]: clears [OVER_CLOUDS_BIT] across the viewport. The
 * frame controller applies each drawable's state before drawing it until [endCloudStencil].
 */
internal fun DrawContext.beginCloudStencil() {
    gl.stencilMask(OVER_CLOUDS_BIT)
    gl.clearStencil(0)
    gl.clear(GL_STENCIL_BUFFER_BIT)
    gl.stencilMask(0xFF)
    isCloudStencilActive = true
    appliedCloudStencil = null
}

/**
 * Sets the stencil state for a drawable that is about to draw while the cloud stencil is active. The state stays until
 * a drawable asks for another one: no drawable at a camera distance changes the stencil state itself.
 */
internal fun DrawContext.applyCloudStencil(stencil: CloudStencil) {
    if (appliedCloudStencil == stencil) return
    if (appliedCloudStencil == null) {
        gl.enable(GL_STENCIL_TEST)
        gl.stencilOp(GL_KEEP, GL_KEEP, GL_REPLACE)
    }
    gl.stencilFunc(GL_ALWAYS, if (stencil == CloudStencil.MARK) OVER_CLOUDS_BIT else 0, 0xFF)
    gl.stencilMask(if (stencil == CloudStencil.KEEP) 0x00 else OVER_CLOUDS_BIT)
    appliedCloudStencil = stencil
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
