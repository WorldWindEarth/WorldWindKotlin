package earth.worldwind.render.image

import android.graphics.Bitmap
import android.opengl.GLES20
import android.opengl.GLUtils
import earth.worldwind.draw.DrawContext
import earth.worldwind.render.GpuUpload
import earth.worldwind.render.Texture
import earth.worldwind.util.kgl.GL_RGBA
import earth.worldwind.util.kgl.GL_TEXTURE_2D
import earth.worldwind.util.kgl.GL_UNSIGNED_BYTE
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.min

/**
 * RGBA texture that uploads in several [GpuUpload] steps, so no frame pays for a whole large
 * texture at once:
 * 1. **Allocate:** create the texture with no pixels and upload one texel. That forces the
 *    driver to back it with GPU memory, which is the part that cannot be split: on Adreno,
 *    7-11 ms for a 2048² texture in a fresh process and 10-30 ms under memory pressure.
 * 2. **Strips:** [STRIP_ROWS] rows per step, about 0.4 ms each for a 2048-wide texture on the
 *    same tablet, against 12-64 ms for the whole texture in one `glTexImage2D`.
 *
 * [isTextureCreated] stays false until the last strip lands, so nothing draws a partial
 * texture. The decoded [Bitmap] is split into strip bitmaps on the decoding (background)
 * thread. They keep their pixels in native memory, like any Bitmap: a copy into a direct
 * ByteBuffer would put 16 MB per 2048² texture on the Java heap, and in a c4ds zoom that
 * left the main thread waiting 50 ms to 1.1 s for the garbage collector in many frames.
 * No mipmaps: 3D-tile textures never had any.
 */
class StagedBitmapTexture private constructor(
    width: Int, height: Int, private var strips: Array<Bitmap?>?,
) : Texture(width, height, GL_RGBA, GL_UNSIGNED_BYTE) {
    private var allocated = false
    private var nextStrip = 0
    private var complete = false

    init {
        coordTransform.setToVerticalFlip() // rows are top-first, as with GLUtils.texImage2D
    }

    override val isTextureCreated get() = complete && name.isValid()

    private val isAllocated get() = allocated && name.isValid()

    override val nextUploadStepKey get() =
        if (!isAllocated) GpuUpload.uploadStepKey(GpuUpload.STEP_ALLOCATE, width, height)
        else GpuUpload.uploadStepKey(GpuUpload.STEP_STRIP, width, min(STRIP_ROWS, height - nextStrip * STRIP_ROWS))

    override fun uploadStep(dc: DrawContext): Boolean {
        if (isTextureCreated) return true
        val strips = strips ?: return true // released, nothing left to upload
        val previous = dc.currentTexture
        try {
            if (!isAllocated) {
                allocated = true
                nextStrip = 0
                name = dc.gl.createTexture()
                dc.gl.bindTexture(GL_TEXTURE_2D, name)
                GLES20.glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA, width, height, 0, GL_RGBA, GL_UNSIGNED_BYTE, null)
                TOUCH_TEXEL.position(0)
                GLES20.glTexSubImage2D(GL_TEXTURE_2D, 0, 0, 0, 1, 1, GL_RGBA, GL_UNSIGNED_BYTE, TOUCH_TEXEL)
                return false
            }
            dc.gl.bindTexture(GL_TEXTURE_2D, name)
            val strip = strips[nextStrip]
            if (strip != null) {
                GLUtils.texSubImage2D(GL_TEXTURE_2D, 0, 0, nextStrip * STRIP_ROWS, strip)
                strip.recycle()
                strips[nextStrip] = null
            }
            if (++nextStrip < strips.size) return false
            setTexParameters(dc)
            complete = true
            this.strips = null // the GPU copy is the only one now
            return true
        } finally {
            dc.gl.bindTexture(GL_TEXTURE_2D, previous)
        }
    }

    /** Anything that binds before the steps finished completes them at once. */
    override fun createTexture(dc: DrawContext) {
        while (!uploadStep(dc)) Unit
    }

    override fun bindTexture(dc: DrawContext): Boolean {
        if (!complete && strips != null) createTextureCharged(dc)
        return super.bindTexture(dc)
    }

    override fun allocTexImage(dc: DrawContext) = Unit // all allocation goes through uploadStep

    override fun release(dc: DrawContext) {
        super.release(dc)
        strips?.forEach { it?.recycle() }
        strips = null
        allocated = false
        complete = false
    }

    companion object {
        const val STRIP_ROWS = 256
        /** Textures with fewer pixels upload in one call, as a [BitmapTexture]. */
        const val MIN_STAGED_PIXELS = 1024 * 1024

        /** One texel for the allocation step's touch; GL thread only. */
        private val TOUCH_TEXEL: ByteBuffer = ByteBuffer.allocateDirect(4).order(ByteOrder.nativeOrder())

        /** Splits [bitmap] into [STRIP_ROWS]-row strip bitmaps and recycles it; null if not eligible. Call off the GL thread. */
        fun fromBitmap(bitmap: Bitmap): StagedBitmapTexture? {
            if (bitmap.config != Bitmap.Config.ARGB_8888 || bitmap.width * bitmap.height < MIN_STAGED_PIXELS) return null
            val count = (bitmap.height + STRIP_ROWS - 1) / STRIP_ROWS
            if (count < 2) return null // nothing to split; createBitmap could also return the source itself
            val strips = Array<Bitmap?>(count) { i ->
                val top = i * STRIP_ROWS
                Bitmap.createBitmap(bitmap, 0, top, bitmap.width, min(STRIP_ROWS, bitmap.height - top))
            }
            val texture = StagedBitmapTexture(bitmap.width, bitmap.height, strips)
            bitmap.recycle()
            return texture
        }
    }
}
