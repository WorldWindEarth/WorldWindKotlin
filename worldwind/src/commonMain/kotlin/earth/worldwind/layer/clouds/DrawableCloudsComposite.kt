package earth.worldwind.layer.clouds

import earth.worldwind.draw.CloudStencil
import earth.worldwind.draw.DrawContext
import earth.worldwind.draw.Drawable
import earth.worldwind.util.Pool

/**
 * Marches the clouds of a [DrawableClouds] and blends them over everything drawn since the surface group: after every
 * shape at a camera distance and the order-independent transparency pass, and before the shapes on top of everything
 * ([earth.worldwind.render.RenderContext.offerDrawableAfterTranslucency]).
 */
internal class DrawableCloudsComposite private constructor() : Drawable {
    var clouds: DrawableClouds? = null
    private var pool: Pool<DrawableCloudsComposite>? = null

    override val cloudStencil get() = CloudStencil.KEEP

    override fun recycle() {
        clouds = null
        pool?.release(this)
        pool = null
    }

    override fun draw(dc: DrawContext) {
        clouds?.drawComposite(dc)
    }

    companion object {
        val KEY = DrawableCloudsComposite::class

        fun obtain(pool: Pool<DrawableCloudsComposite>) =
            (pool.acquire() ?: DrawableCloudsComposite()).also { it.pool = pool }
    }
}
