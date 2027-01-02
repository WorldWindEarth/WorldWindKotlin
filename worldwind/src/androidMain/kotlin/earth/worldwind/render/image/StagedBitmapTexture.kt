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
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.Volatile
import kotlin.math.min
import kotlin.time.TimeSource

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
 * texture. Memory is the same as a [BitmapTexture]'s: the decoded [Bitmap] (native memory) is
 * kept until the last strip, and each strip is copied out of it on the GL thread just before
 * its upload and freed right after, so a waiting upload never holds a second copy.
 *
 * **Shared GL contexts.** Windows that share a render resource cache share GL contexts, so two
 * GL threads can see this texture. The first [DrawContext] to step it owns the upload until it
 * ends ([canUploadStep] is false for the others), and steps never overlap [release], which any
 * GL thread may run. The last strip is flushed so other contexts see a complete texture. An
 * owner that makes no progress for [OWNER_STALL_NANOS] (its window paused, hidden or closed)
 * loses the upload to the next context that steps it, so the texture never stays stuck.
 * No mipmaps: 3D-tile textures never had any.
 */
class StagedBitmapTexture private constructor(
    width: Int, height: Int, private var source: Bitmap?,
) : Texture(width, height, GL_RGBA, GL_UNSIGNED_BYTE) {
    private val lock = Any()
    /** The draw context whose GL thread is uploading this texture; null before the first step and after the end. */
    private val owner = AtomicReference<DrawContext?>(null)
    /** When [owner] last ran a step, on [clockOrigin]. */
    @Volatile private var ownerStepNanos = 0L
    private var allocated = false
    private var nextStrip = 0
    private val stripCount = (height + STRIP_ROWS - 1) / STRIP_ROWS
    @Volatile private var complete = false

    init {
        coordTransform.setToVerticalFlip() // rows are top-first, as with GLUtils.texImage2D
    }

    override val isTextureCreated get() = complete && name.isValid()

    /** Done, failed or released: nothing left to upload. */
    override val isUploadComplete get() = complete || isUploadFailed || source == null

    private val isAllocated get() = allocated && name.isValid()

    override val nextUploadStepKey get() =
        if (!isAllocated) GpuUpload.uploadStepKey(GpuUpload.STEP_ALLOCATE, width, height)
        else GpuUpload.uploadStepKey(GpuUpload.STEP_STRIP, width, min(STRIP_ROWS, height - nextStrip * STRIP_ROWS))

    override fun canUploadStep(dc: DrawContext): Boolean {
        val current = owner.get()
        return current == null || current === dc || isOwnerStalled()
    }

    private fun isOwnerStalled() = now() - ownerStepNanos > OWNER_STALL_NANOS

    /** Makes [dc] the owner unless another context owns the upload and is still making progress. Under [lock]. */
    private fun claimUpload(dc: DrawContext): Boolean {
        val current = owner.get()
        if (current != null && current !== dc && !isOwnerStalled()) return false
        owner.set(dc)
        ownerStepNanos = now()
        return true
    }

    override fun uploadStep(dc: DrawContext): Boolean {
        synchronized(lock) { return lockedUploadStep(dc) }
    }

    private fun lockedUploadStep(dc: DrawContext): Boolean {
        if (isUploadComplete) return true
        if (!claimUpload(dc)) return false // another GL context is uploading it
        val source = source ?: return true
        val previous = dc.currentTexture
        try {
            if (!isAllocated) {
                allocated = true
                nextStrip = 0
                name = dc.gl.createTexture()
                if (!name.isValid()) {
                    // No texture object (no current context, driver failure): end the upload instead of retrying
                    // the allocation forever.
                    endUpload(failed = true)
                    return true
                }
                dc.gl.bindTexture(GL_TEXTURE_2D, name)
                GLES20.glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA, width, height, 0, GL_RGBA, GL_UNSIGNED_BYTE, null)
                val texel = ByteBuffer.allocateDirect(4).order(ByteOrder.nativeOrder()) // once per texture
                GLES20.glTexSubImage2D(GL_TEXTURE_2D, 0, 0, 0, 1, 1, GL_RGBA, GL_UNSIGNED_BYTE, texel)
                return false
            }
            dc.gl.bindTexture(GL_TEXTURE_2D, name)
            val top = nextStrip * STRIP_ROWS
            val strip = Bitmap.createBitmap(source, 0, top, width, min(STRIP_ROWS, height - top))
            try {
                GLUtils.texSubImage2D(GL_TEXTURE_2D, 0, 0, top, strip)
            } finally {
                if (strip !== source) strip.recycle()
            }
            if (++nextStrip < stripCount) return false
            setTexParameters(dc)
            GLES20.glFlush() // other GL contexts sharing this texture see it complete
            complete = true
            endUpload(failed = false)
            return true
        } finally {
            dc.gl.bindTexture(GL_TEXTURE_2D, previous)
        }
    }

    /** Frees the decoded pixels (the GPU copy is the only one now, or there will be none) and the ownership. */
    private fun endUpload(failed: Boolean) {
        if (failed) isUploadFailed = true
        source?.recycle()
        source = null
        owner.set(null)
    }

    override fun onUploadFailed() = synchronized(lock) {
        endUpload(failed = true)
    }

    /** Anything that binds before the steps finished completes them at once, unless another GL context owns them. */
    override fun createTexture(dc: DrawContext) {
        // Each step advances; a failed allocation ends the upload, and another context taking it ends the loop.
        while (canUploadStep(dc) && !uploadStep(dc)) { /* uploadStep does the work */ }
    }

    override fun bindTexture(dc: DrawContext): Boolean {
        if (!complete) {
            if (!isUploadComplete) createTextureCharged(dc)
            if (!complete) return false // never bind a partly uploaded texture
        }
        return super.bindTexture(dc)
    }

    override fun allocTexImage(dc: DrawContext) = Unit // all allocation goes through uploadStep

    override fun release(dc: DrawContext) = synchronized(lock) {
        super.release(dc)
        source?.recycle()
        source = null
        allocated = false
        complete = false
        owner.set(null)
    }

    companion object {
        const val STRIP_ROWS = 256
        /** Textures with fewer pixels upload in one call, as a [BitmapTexture]. */
        const val MIN_STAGED_PIXELS = 1024 * 1024
        /** How long an owner may make no progress before another GL context takes the upload over. */
        const val OWNER_STALL_NANOS = 500_000_000L

        private val clockOrigin = TimeSource.Monotonic.markNow()

        private fun now() = clockOrigin.elapsedNow().inWholeNanoseconds

        /** A staged texture for [bitmap], which it takes over; null if the bitmap is too small or not RGBA. */
        fun fromBitmap(bitmap: Bitmap): StagedBitmapTexture? {
            if (bitmap.config != Bitmap.Config.ARGB_8888 || bitmap.width * bitmap.height < MIN_STAGED_PIXELS) return null
            if (bitmap.height <= STRIP_ROWS) return null // nothing to split
            return StagedBitmapTexture(bitmap.width, bitmap.height, bitmap)
        }
    }
}
