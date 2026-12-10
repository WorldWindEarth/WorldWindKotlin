package earth.worldwind.draw

import earth.worldwind.geom.Matrix3
import earth.worldwind.geom.Matrix4
import earth.worldwind.render.Color
import earth.worldwind.render.ImageAtlas
import earth.worldwind.render.Texture
import earth.worldwind.render.program.BasicShaderProgram
import earth.worldwind.util.Pool
import earth.worldwind.util.kgl.GL_BLEND
import earth.worldwind.util.kgl.GL_COLOR_ATTACHMENT0
import earth.worldwind.util.kgl.GL_COLOR_BUFFER_BIT
import earth.worldwind.util.kgl.GL_DEPTH_TEST
import earth.worldwind.util.kgl.GL_FLOAT
import earth.worldwind.util.kgl.GL_TEXTURE0
import earth.worldwind.util.kgl.GL_TEXTURE_2D
import earth.worldwind.util.kgl.GL_TRIANGLE_STRIP
import kotlin.jvm.JvmStatic

/**
 * Copies images into the pages of an [ImageAtlas] (text images, icons) on the GPU: each page is attached to the draw
 * context's color-only [DrawContext.atlasCopyFramebuffer], cleared to transparent the first time its current contents
 * are drawn into, and each image is drawn into its place without blending, its premultiplied texels as they are. An
 * image with a border is drawn that many pixels larger on each side with its texture coordinates clamped, so the border
 * repeats its edge pixels. Then the page's mipmaps are generated again. Offered as a background drawable, so it runs
 * before anything of the frame that samples the pages. Confirms each clear to the page and each copy to the atlas
 * through their epochs.
 *
 * A page with new contents is cleared whether or not any of its images can be copied this frame ([addClear]): a
 * cleared page never shows an earlier layout's images at new places, and quads drawn from a page not cleared yet are
 * skipped (see [ImageAtlas.Page.isCleared]).
 */
internal class DrawableAtlasCopy private constructor() : Drawable {
    var program: BasicShaderProgram? = null
    private val pages = ArrayList<ImageAtlas.Page>()
    private val pageTextures = ArrayList<Texture>()
    private val pageEpochs = ArrayList<Int>()
    private val copyPage = ArrayList<Int>()
    private val copyEntries = ArrayList<ImageAtlas.Entry>()
    private val images = ArrayList<Texture>()
    /** Per copy: x, y, width, height and border in page pixels. */
    private var copyRects = IntArray(RECT_INTS * 16)
    private val mvp = Matrix4()
    private val texCoordMatrix = Matrix3()
    private var pool: Pool<DrawableAtlasCopy>? = null

    companion object {
        val KEY = DrawableAtlasCopy::class
        private const val RECT_INTS = 5
        private val white = Color(1f, 1f, 1f, 1f)

        @JvmStatic
        fun obtain(pool: Pool<DrawableAtlasCopy>): DrawableAtlasCopy {
            val instance = pool.acquire() ?: DrawableAtlasCopy()
            instance.pool = pool
            return instance
        }
    }

    /**
     * Adds [page] ([texture] this frame) at its current epoch, cleared when its contents are new, whether or not an
     * image is copied into it. Returns the page's index in this drawable.
     */
    fun addClear(page: ImageAtlas.Page, texture: Texture): Int {
        val index = pages.indexOf(page)
        if (index >= 0) {
            // The page got a new texture since it was added (evicted mid-frame): its entries copy again, into this one.
            pageTextures[index] = texture
            pageEpochs[index] = page.epoch
            return index
        }
        pages.add(page)
        pageTextures.add(texture)
        pageEpochs.add(page.epoch)
        return pages.size - 1
    }

    /**
     * Adds a copy of [entry]'s [image] into [page] ([texture] this frame), at its current place, surrounded by [border]
     * pixels repeating its edges.
     */
    fun addCopy(page: ImageAtlas.Page, texture: Texture, entry: ImageAtlas.Entry, image: Texture, border: Int = 0) {
        val pageIndex = addClear(page, texture)
        val i = copyEntries.size
        if ((i + 1) * RECT_INTS > copyRects.size) copyRects = copyRects.copyOf(copyRects.size * 2)
        val r = i * RECT_INTS
        copyRects[r] = entry.x
        copyRects[r + 1] = entry.y
        copyRects[r + 2] = entry.width
        copyRects[r + 3] = entry.height
        copyRects[r + 4] = border
        copyPage.add(pageIndex)
        copyEntries.add(entry)
        images.add(image)
    }

    /** Drops every copy and clear added so far: the atlas was repacked, and the places changed. */
    fun clearCopies() {
        pages.clear(); pageTextures.clear(); pageEpochs.clear()
        copyPage.clear(); copyEntries.clear(); images.clear()
    }

    /** The copies added, for tests. */
    internal val copyCount get() = copyEntries.size

    /** The pages added, to clear or copy into, for tests. */
    internal val pageCount get() = pages.size

    /** Copy [i]'s border in pixels, for tests. */
    internal fun copyBorder(i: Int) = copyRects[i * RECT_INTS + 4]

    override fun recycle() {
        program = null
        clearCopies()
        pool?.release(this)
        pool = null
    }

    override fun draw(dc: DrawContext) {
        val program = program ?: return
        if (dc.isPickMode) return
        if (pages.isEmpty()) return
        if (!program.useProgram(dc)) return
        if (!dc.unitSquareBuffer.bindBuffer(dc)) return
        val gl = dc.gl
        // This context's own framebuffer: framebuffer names are not shared between contexts, though textures may be.
        val framebuffer = dc.atlasCopyFramebuffer
        val previousFramebuffer = dc.currentFramebuffer
        try {
            program.enablePickMode(false)
            program.loadColor(white)
            program.loadOpacity(1f)
            program.enableTexture(true)
            dc.activeTextureUnit(GL_TEXTURE0)
            gl.enableVertexAttribArray(1 /*vertexTexCoord*/)
            gl.vertexAttribPointer(0 /*vertexPoint*/, 2, GL_FLOAT, false, 0, 0)
            gl.vertexAttribPointer(1 /*vertexTexCoord*/, 2, GL_FLOAT, false, 0, 0)
            gl.disable(GL_DEPTH_TEST)
            gl.disable(GL_BLEND) // write the images' texels as they are
            for (p in pages.indices) {
                val page = pages[p]
                val pageTexture = pageTextures[p]
                val epoch = pageEpochs[p]
                if (!framebuffer.attachTexture(dc, pageTexture, GL_COLOR_ATTACHMENT0)) continue
                if (!framebuffer.bindFramebuffer(dc)) continue
                gl.viewport(0, 0, pageTexture.width, pageTexture.height)
                var changed = false
                if (page.clearedEpoch != epoch) {
                    gl.clearColor(0f, 0f, 0f, 0f)
                    gl.clear(GL_COLOR_BUFFER_BIT)
                    page.clearedEpoch = epoch
                    changed = true
                }
                for (i in copyEntries.indices) {
                    if (copyPage[i] != p) continue
                    val image = images[i]
                    if (!image.bindTexture(dc)) continue // not available yet: copied by a later frame
                    val r = i * RECT_INTS
                    val w = copyRects[r + 2].toDouble()
                    val h = copyRects[r + 3].toDouble()
                    val b = copyRects[r + 4].toDouble()
                    // Page pixels to clip coordinates, then the unit square to the image's place and its border.
                    mvp.setToIdentity()
                    mvp.multiplyByTranslation(-1.0, -1.0, 0.0)
                    mvp.multiplyByScale(2.0 / pageTexture.width, 2.0 / pageTexture.height, 1.0)
                    mvp.multiplyByTranslation(copyRects[r] - b, copyRects[r + 1] - b, 0.0)
                    mvp.multiplyByScale(w + 2 * b, h + 2 * b, 1.0)
                    program.loadModelviewProjection(mvp)
                    // The unit square's texture coordinates reach past the image by the border on each side; the
                    // image's texture clamps them to its edge pixels.
                    texCoordMatrix.copy(image.coordTransform)
                    if (b > 0.0) {
                        texCoordMatrix.multiplyByTranslation(-b / w, -b / h)
                        texCoordMatrix.multiplyByScale((w + 2 * b) / w, (h + 2 * b) / h)
                    }
                    program.loadTexCoordMatrix(texCoordMatrix)
                    gl.drawArrays(GL_TRIANGLE_STRIP, 0, 4)
                    copyEntries[i].copiedEpoch = epoch
                    changed = true
                }
                // Let go of the page: the framebuffer would otherwise keep a released page texture's storage alive.
                dc.bindFramebuffer(previousFramebuffer)
                framebuffer.detachTexture(dc, GL_COLOR_ATTACHMENT0)
                // Mipmaps from the new contents; level 0 only is drawn into above.
                if (changed && pageTexture.bindTexture(dc)) gl.generateMipmap(GL_TEXTURE_2D)
            }
        } finally {
            dc.bindFramebuffer(previousFramebuffer)
            gl.viewport(dc.viewport.x, dc.viewport.y, dc.viewport.width, dc.viewport.height)
            gl.enable(GL_BLEND)
            gl.enable(GL_DEPTH_TEST)
            gl.disableVertexAttribArray(1 /*vertexTexCoord*/)
        }
    }
}
