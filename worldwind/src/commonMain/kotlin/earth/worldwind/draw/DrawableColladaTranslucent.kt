package earth.worldwind.draw

/**
 * The translucent entities of a [DrawableCollada], drawn in the frame's order-independent transparency pass while the
 * model's opaque entities draw in the sorted queue (see [DrawableCollada.offer]).
 */
internal class DrawableColladaTranslucent(private val owner: DrawableCollada) : Drawable {
    override fun draw(dc: DrawContext) = owner.drawTranslucent(dc)

    override fun recycle() {}
}
