package earth.worldwind.draw

/**
 * What the GL context of a [earth.worldwind.WorldWind] can do, as far as the render phase must know it to build
 * frames. The GL thread reads it when the context is set up ([earth.worldwind.WorldWind.setupDrawContext]) and lowers
 * it when a feature then fails on that context; the window hands every new value to its render thread
 * ([earth.worldwind.WorldWind.capabilitiesListener], [earth.worldwind.WorldWind.applyCapabilities]). Immutable, so a
 * value can cross from one thread to the other as a message.
 *
 * @property maxTextureSize the largest texture side, `GL_MAX_TEXTURE_SIZE`; 0 before a context is set up
 * @property isOitSupported whether the order-independent transparency pass can draw: sized texture formats and a
 * renderable RGBA16F colour target, with its render targets not yet failed on this context
 */
data class GlCapabilities(val maxTextureSize: Int, val isOitSupported: Boolean) {
    companion object {
        /** The capabilities before a context is set up: nothing optional. */
        val NONE = GlCapabilities(maxTextureSize = 0, isOitSupported = false)
    }
}
