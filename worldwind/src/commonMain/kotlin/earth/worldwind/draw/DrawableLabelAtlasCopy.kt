package earth.worldwind.draw

import earth.worldwind.geom.Matrix4
import earth.worldwind.render.Color
import earth.worldwind.render.Framebuffer
import earth.worldwind.render.LabelAtlas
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
 * Copies text images into the pages of a [LabelAtlas] on the GPU: each page is attached to a color-only framebuffer,
 * cleared to transparent the first time its current contents are drawn into, and each image is drawn into its place
 * without blending, its premultiplied texels as they are. Then the page's mipmaps are generated again. Offered as a
 * background drawable, so it runs before anything of the frame that samples the pages. Confirms each copy to the atlas
 * through the entry's copied epoch.
 */
internal class DrawableLabelAtlasCopy private constructor() : Drawable {
    var program: BasicShaderProgram? = null
    var framebuffer: Framebuffer? = null
    private val pages = ArrayList<LabelAtlas.Page>()
    private val pageTextures = ArrayList<Texture>()
    private val pageEpochs = ArrayList<Int>()
    private val copyPage = ArrayList<Int>()
    private val copyEntries = ArrayList<LabelAtlas.Entry>()
    private val images = ArrayList<Texture>()
    private var copyRects = IntArray(4 * 16)
    private val mvp = Matrix4()
    private var pool: Pool<DrawableLabelAtlasCopy>? = null

    companion object {
        val KEY = DrawableLabelAtlasCopy::class
        private val white = Color(1f, 1f, 1f, 1f)

        @JvmStatic
        fun obtain(pool: Pool<DrawableLabelAtlasCopy>): DrawableLabelAtlasCopy {
            val instance = pool.acquire() ?: DrawableLabelAtlasCopy()
            instance.pool = pool
            return instance
        }
    }

    /** Adds a copy of [entry]'s text [image] into [page] ([texture] this frame), at its current place. */
    fun addCopy(page: LabelAtlas.Page, texture: Texture, entry: LabelAtlas.Entry, image: Texture) {
        var pageIndex = pages.indexOf(page)
        if (pageIndex < 0) {
            pages.add(page)
            pageTextures.add(texture)
            pageEpochs.add(page.epoch)
            pageIndex = pages.size - 1
        }
        val i = copyEntries.size
        if ((i + 1) * 4 > copyRects.size) copyRects = copyRects.copyOf(copyRects.size * 2)
        copyRects[i * 4] = entry.x
        copyRects[i * 4 + 1] = entry.y
        copyRects[i * 4 + 2] = entry.width
        copyRects[i * 4 + 3] = entry.height
        copyPage.add(pageIndex)
        copyEntries.add(entry)
        images.add(image)
    }

    /** Drops every copy added so far: the atlas was repacked, and the places changed. */
    fun clearCopies() {
        pages.clear(); pageTextures.clear(); pageEpochs.clear()
        copyPage.clear(); copyEntries.clear(); images.clear()
    }

    /** The copies added, for tests. */
    internal val copyCount get() = copyEntries.size

    override fun recycle() {
        program = null
        framebuffer = null
        clearCopies()
        pool?.release(this)
        pool = null
    }

    override fun draw(dc: DrawContext) {
        val program = program ?: return
        val framebuffer = framebuffer ?: return
        if (dc.isPickMode) return
        if (copyEntries.isEmpty()) return
        if (!program.useProgram(dc)) return
        if (!dc.unitSquareBuffer.bindBuffer(dc)) return
        val gl = dc.gl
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
                if (page.clearedEpoch != epoch) {
                    gl.clearColor(0f, 0f, 0f, 0f)
                    gl.clear(GL_COLOR_BUFFER_BIT)
                    page.clearedEpoch = epoch
                }
                for (i in copyEntries.indices) {
                    if (copyPage[i] != p) continue
                    val image = images[i]
                    if (!image.bindTexture(dc)) continue // not available yet: copied by a later frame
                    // Page pixels to clip coordinates, then the unit square to the image's place.
                    mvp.setToIdentity()
                    mvp.multiplyByTranslation(-1.0, -1.0, 0.0)
                    mvp.multiplyByScale(2.0 / pageTexture.width, 2.0 / pageTexture.height, 1.0)
                    mvp.multiplyByTranslation(copyRects[i * 4].toDouble(), copyRects[i * 4 + 1].toDouble(), 0.0)
                    mvp.multiplyByScale(copyRects[i * 4 + 2].toDouble(), copyRects[i * 4 + 3].toDouble(), 1.0)
                    program.loadModelviewProjection(mvp)
                    program.loadTexCoordMatrix(image.coordTransform)
                    gl.drawArrays(GL_TRIANGLE_STRIP, 0, 4)
                    copyEntries[i].copiedEpoch = epoch
                }
                // Mipmaps from the new contents; level 0 only is drawn into above.
                dc.bindFramebuffer(previousFramebuffer)
                if (pageTexture.bindTexture(dc)) gl.generateMipmap(GL_TEXTURE_2D)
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
