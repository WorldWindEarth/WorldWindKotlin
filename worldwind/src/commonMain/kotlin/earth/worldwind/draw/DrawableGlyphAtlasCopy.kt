package earth.worldwind.draw

import earth.worldwind.geom.Matrix4
import earth.worldwind.render.Color
import earth.worldwind.render.Framebuffer
import earth.worldwind.render.GlyphAtlas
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
 * Copies glyph images into the pages of a [GlyphAtlas] on the GPU: each page is attached to a color-only framebuffer,
 * cleared to transparent the first time its current contents are drawn into, and each glyph is drawn into its place
 * twice without blending: its fill image into the red channel, then its outlined image into the green and alpha
 * channels. Then the page's mipmaps are generated again. Offered as a background drawable, so it runs before anything
 * of the frame that samples the pages. Confirms each copy to the atlas through the entry's copied epoch.
 */
internal class DrawableGlyphAtlasCopy private constructor() : Drawable {
    var program: BasicShaderProgram? = null
    var framebuffer: Framebuffer? = null
    private val pages = ArrayList<GlyphAtlas.Page>()
    private val pageTextures = ArrayList<Texture>()
    private val pageEpochs = ArrayList<Int>()
    private val copyPage = ArrayList<Int>()
    private val copyEntries = ArrayList<GlyphAtlas.Entry>()
    private val fillTextures = ArrayList<Texture>()
    private val outlineTextures = ArrayList<Texture>()
    private var copyRects = IntArray(4 * 16)
    private val mvp = Matrix4()
    private var pool: Pool<DrawableGlyphAtlasCopy>? = null

    companion object {
        val KEY = DrawableGlyphAtlasCopy::class
        private val white = Color(1f, 1f, 1f, 1f)

        @JvmStatic
        fun obtain(pool: Pool<DrawableGlyphAtlasCopy>): DrawableGlyphAtlasCopy {
            val instance = pool.acquire() ?: DrawableGlyphAtlasCopy()
            instance.pool = pool
            return instance
        }
    }

    /** Adds a copy of [entry]'s glyph images into [page] ([texture] this frame), at its current place. */
    fun addCopy(page: GlyphAtlas.Page, texture: Texture, entry: GlyphAtlas.Entry, fill: Texture, outline: Texture) {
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
        fillTextures.add(fill)
        outlineTextures.add(outline)
    }

    /** Drops every copy added so far: the atlas was repacked, and the places changed. */
    fun clearCopies() {
        pages.clear(); pageTextures.clear(); pageEpochs.clear()
        copyPage.clear(); copyEntries.clear(); fillTextures.clear(); outlineTextures.clear()
    }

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
            dc.activeTextureUnit(GL_TEXTURE0)
            gl.enableVertexAttribArray(1 /*vertexTexCoord*/)
            gl.vertexAttribPointer(0 /*vertexPoint*/, 2, GL_FLOAT, false, 0, 0)
            gl.vertexAttribPointer(1 /*vertexTexCoord*/, 2, GL_FLOAT, false, 0, 0)
            gl.disable(GL_DEPTH_TEST)
            gl.disable(GL_BLEND) // write the glyphs' texels as they are
            for (p in pages.indices) {
                val page = pages[p]
                val pageTexture = pageTextures[p]
                val epoch = pageEpochs[p]
                if (!framebuffer.attachTexture(dc, pageTexture, GL_COLOR_ATTACHMENT0)) continue
                if (!framebuffer.bindFramebuffer(dc)) continue
                val size = pageTexture.width
                gl.viewport(0, 0, size, pageTexture.height)
                if (page.clearedEpoch != epoch) {
                    gl.colorMask(true, true, true, true)
                    gl.clearColor(0f, 0f, 0f, 0f)
                    gl.clear(GL_COLOR_BUFFER_BIT)
                    page.clearedEpoch = epoch
                }
                for (i in copyEntries.indices) {
                    if (copyPage[i] != p) continue
                    // Page pixels to clip coordinates, then the unit square to the glyph's place.
                    mvp.setToIdentity()
                    mvp.multiplyByTranslation(-1.0, -1.0, 0.0)
                    mvp.multiplyByScale(2.0 / size, 2.0 / pageTexture.height, 1.0)
                    mvp.multiplyByTranslation(copyRects[i * 4].toDouble(), copyRects[i * 4 + 1].toDouble(), 0.0)
                    mvp.multiplyByScale(copyRects[i * 4 + 2].toDouble(), copyRects[i * 4 + 3].toDouble(), 1.0)
                    program.loadModelviewProjection(mvp)
                    // Fill coverage into red, then outline coverage into green and alpha.
                    if (!copyChannel(dc, program, fillTextures[i], red = true)) continue
                    if (!copyChannel(dc, program, outlineTextures[i], red = false)) continue
                    copyEntries[i].copiedEpoch = epoch
                }
                gl.colorMask(true, true, true, true)
                // Mipmaps from the new contents; level 0 only is drawn into above.
                dc.bindFramebuffer(previousFramebuffer)
                if (pageTexture.bindTexture(dc)) gl.generateMipmap(GL_TEXTURE_2D)
            }
        } finally {
            gl.colorMask(true, true, true, true)
            dc.bindFramebuffer(previousFramebuffer)
            gl.viewport(dc.viewport.x, dc.viewport.y, dc.viewport.width, dc.viewport.height)
            gl.enable(GL_BLEND)
            gl.enable(GL_DEPTH_TEST)
            gl.disableVertexAttribArray(1 /*vertexTexCoord*/)
        }
    }

    /** Draws [texture] into the bound page, writing red only, or green and alpha only. */
    private fun copyChannel(dc: DrawContext, program: BasicShaderProgram, texture: Texture, red: Boolean): Boolean {
        if (!texture.bindTexture(dc)) return false // not available yet: copied by a later frame
        program.enableTexture(true)
        program.loadTexCoordMatrix(texture.coordTransform)
        dc.gl.colorMask(red, !red, false, !red)
        dc.gl.drawArrays(GL_TRIANGLE_STRIP, 0, 4)
        return true
    }
}
