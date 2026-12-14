package earth.worldwind.layer.ogc3d.content

import android.graphics.BitmapFactory
import earth.worldwind.render.Texture
import earth.worldwind.render.image.BitmapTexture
import earth.worldwind.render.image.StagedBitmapTexture

internal actual suspend fun decodeTileTexture(bytes: ByteArray): Texture? {
    val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return null
    // Large textures upload in steps (allocation, then strips) so no frame takes a whole one.
    return StagedBitmapTexture.fromBitmap(bitmap) ?: BitmapTexture(bitmap)
}
