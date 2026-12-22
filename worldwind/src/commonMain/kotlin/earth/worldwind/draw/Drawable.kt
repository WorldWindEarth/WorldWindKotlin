package earth.worldwind.draw

interface Drawable {
    /**
     * What this drawable does to [OVER_CLOUDS_BIT] when drawn between the end of the surface group and the clouds'
     * composite. The default, [CloudStencil.CLEAR], suits a drawable that writes depth: it hides what lies behind it
     * and leaves the clouds free to cover it. A drawable that writes no depth, such as a translucent one, should
     * answer [CloudStencil.KEEP], or it takes the mark from a placemark behind it. The stencil state is set again before
     * every drawable, so a drawable may change it while it draws.
     */
    val cloudStencil get() = CloudStencil.CLEAR

    fun recycle()
    fun draw(dc: DrawContext)
}
