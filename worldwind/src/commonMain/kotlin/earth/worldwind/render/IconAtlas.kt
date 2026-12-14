package earth.worldwind.render

import earth.worldwind.render.image.ImageSource
import earth.worldwind.util.kgl.GL_TEXTURE_2D

/**
 * The icon images batched placemarks are drawn from, packed into a few large textures (pages): an [ImageAtlas]. One
 * atlas serves every layer of a window ([RenderContext.iconAtlas]).
 *
 * An entry is an icon's whole image, as the individual path draws it ([RenderContext.getTexture]), looked up by its
 * [ImageSource]. Only a loaded image gets an entry, and only an image no larger than [MAX_ICON_SIZE] on either side
 * gets a place; larger ones keep their own texture. Once an icon is copied, the batch stops touching its texture, so
 * the resource cache may let it go; a page that must be copied again retrieves it, and its entries keep their places
 * while it loads.
 *
 * Icons often have opaque pixels on their edges: each image is surrounded by [BORDER] pixels repeating its edge
 * pixels, so its edges filter as its own texture's do. Icons shrink with eye-distance scaling and sample deep mipmap
 * levels: entries sit on an [ALIGN] pixel grid with [ALIGN] transparent pixels between them, and the pages sample up
 * to mipmap level [MAX_MIP_LEVEL] where the GL context allows it, so the levels drawn never filter in a neighbour.
 * Copies are capped at [MAX_COPIES_PER_FRAME] a frame: icons made while panning (a symbol per set of modifiers) copy
 * over a few frames, drawn from their own textures meanwhile.
 */
internal class IconAtlas(
    pageSize: Int = PAGE_SIZE,
    maxPages: Int = MAX_PAGES,
    maxCopiesPerFrame: Int = MAX_COPIES_PER_FRAME
) : ImageAtlas<IconAtlas.Entry>(pageSize, maxPages, ALIGN, BORDER, MAX_MIP_LEVEL, maxCopiesPerFrame) {
    /** The texture of an icon image, retrieved when asked to: the individual path's own; replaced in tests. */
    internal var iconImage: (RenderContext, ImageSource, Boolean) -> Texture? = { rc, imageSource, retrieve ->
        rc.getTexture(imageSource, null, retrieve)
    }

    /** An icon image's place in a page. */
    internal class Entry(
        val imageSource: ImageSource,
        width: Int,
        height: Int,
        /** Whether the image may take a place: a 2D texture no larger than [MAX_ICON_SIZE]. */
        val isEligible: Boolean
    ) : ImageAtlas.Entry(imageSource, width, height)

    /**
     * The entry of [imageSource], placed in a page: null while its image has not loaded, when it may not take a place
     * ([Entry.isEligible]), or finds no room even after a repack. Then the icon must be drawn from its own texture.
     * Marks the entry used this frame.
     */
    fun image(rc: RenderContext, imageSource: ImageSource): Entry? {
        beginUse(rc)
        var entry = find(imageSource)
        if (entry == null) {
            val texture = iconImage(rc, imageSource, false) ?: return null
            entry = Entry(imageSource, texture.width, texture.height, isEligible(texture))
            add(entry)
        }
        if (!entry.isEligible) return null
        return use(rc, entry)
    }

    /** The entry of [imageSource], placed or not, without marking it used: null when unknown. */
    fun peek(imageSource: ImageSource): Entry? = find(imageSource)

    /** The icon's texture from the resource cache, retrieved again when the cache let it go. */
    override fun sourceImage(rc: RenderContext, entry: Entry) = iconImage(rc, entry.imageSource, true)

    companion object {
        /** About 5.3 MB a page with its mipmaps, which every GL context allows. */
        const val PAGE_SIZE = 1024
        const val MAX_PAGES = 4
        /** Largest icon width or height, in pixels, that takes a place. */
        const val MAX_ICON_SIZE = 256
        /** Grid entries start on, and the least transparent space between two entries, in pixels. */
        const val ALIGN = 16
        /** Pixels around each image repeating its edge pixels. */
        const val BORDER = 4
        /** Highest mipmap level sampled: a texel of level 3 spans 8 pixels, within the space between entries. */
        const val MAX_MIP_LEVEL = 3
        /** Copies offered per frame at most. */
        const val MAX_COPIES_PER_FRAME = 64

        private fun isEligible(texture: Texture) = texture.target == GL_TEXTURE_2D && texture.width > 0 &&
                texture.height > 0 && texture.width <= MAX_ICON_SIZE && texture.height <= MAX_ICON_SIZE
    }
}
