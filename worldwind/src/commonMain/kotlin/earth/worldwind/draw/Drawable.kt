package earth.worldwind.draw

interface Drawable {
    /**
     * What this drawable does to [OVER_CLOUDS_BIT] when drawn between the clouds' march and their composite. By default
     * it hides what lies behind it and leaves the clouds free to cover it.
     */
    val cloudStencil get() = CloudStencil.CLEAR

    fun recycle()
    fun draw(dc: DrawContext)
}
