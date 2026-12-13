package earth.worldwind.render.image

import android.graphics.Bitmap
import android.opengl.GLES20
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
 * texture. The pixels are copied out of the decoded [Bitmap] on the decoding (background)
 * thread, so the GL thread never converts them. No mipmaps: 3D-tile textures never had any.
 */
class StagedBitmapTexture private constructor(
    width: Int, height: Int, private var pixels: ByteBuffer?,
) : Texture(width, height, GL_RGBA, GL_UNSIGNED_BYTE) {
    private var allocated = false
    private var nextRow = 0
    private var complete = false

    init {
        coordTransform.setToVerticalFlip() // rows are top-first, as with GLUtils.texImage2D
    }

    override val isTextureCreated get() = complete && name.isValid()

    private val isAllocated get() = allocated && name.isValid()

    override val nextUploadStepKey get() =
        if (!isAllocated) GpuUpload.uploadStepKey(GpuUpload.STEP_ALLOCATE, width, height)
        else GpuUpload.uploadStepKey(GpuUpload.STEP_STRIP, width, min(STRIP_ROWS, height - nextRow))

    override fun uploadStep(dc: DrawContext): Boolean {
        if (isTextureCreated) return true
        val px = pixels ?: return true // released, nothing left to upload
        val previous = dc.currentTexture
        try {
            if (!isAllocated) {
                allocated = true
                nextRow = 0
                name = dc.gl.createTexture()
                dc.gl.bindTexture(GL_TEXTURE_2D, name)
                GLES20.glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA, width, height, 0, GL_RGBA, GL_UNSIGNED_BYTE, null)
                px.position(0)
                GLES20.glTexSubImage2D(GL_TEXTURE_2D, 0, 0, 0, 1, 1, GL_RGBA, GL_UNSIGNED_BYTE, px)
                return false
            }
            dc.gl.bindTexture(GL_TEXTURE_2D, name)
            val rows = min(STRIP_ROWS, height - nextRow)
            px.position(nextRow * width * 4)
            GLES20.glTexSubImage2D(GL_TEXTURE_2D, 0, 0, nextRow, width, rows, GL_RGBA, GL_UNSIGNED_BYTE, px)
            nextRow += rows
            if (nextRow < height) return false
            setTexParameters(dc)
            complete = true
            pixels = null // the GPU copy is the only one now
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
        if (!complete && pixels != null) createTextureCharged(dc)
        return super.bindTexture(dc)
    }

    override fun allocTexImage(dc: DrawContext) = Unit // all allocation goes through uploadStep

    override fun release(dc: DrawContext) {
        super.release(dc)
        pixels = null
        allocated = false
        complete = false
    }

    companion object {
        const val STRIP_ROWS = 256
        /** Textures with fewer pixels upload in one call, as a [BitmapTexture]. */
        const val MIN_STAGED_PIXELS = 1024 * 1024

        /** Copies [bitmap]'s pixels (ARGB_8888 is stored as RGBA bytes) and recycles it; null if not eligible. */
        fun fromBitmap(bitmap: Bitmap): StagedBitmapTexture? {
            if (bitmap.config != Bitmap.Config.ARGB_8888 || bitmap.width * bitmap.height < MIN_STAGED_PIXELS) return null
            val buffer = ByteBuffer.allocateDirect(bitmap.byteCount).order(ByteOrder.nativeOrder())
            bitmap.copyPixelsToBuffer(buffer)
            buffer.position(0)
            val texture = StagedBitmapTexture(bitmap.width, bitmap.height, buffer)
            bitmap.recycle()
            return texture
        }
    }
}
