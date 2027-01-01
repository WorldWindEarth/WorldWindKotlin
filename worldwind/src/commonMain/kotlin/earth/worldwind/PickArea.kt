package earth.worldwind

import earth.worldwind.geom.Vec2
import earth.worldwind.geom.Viewport
import kotlin.math.ceil
import kotlin.math.floor

/**
 * The part of the WorldWindow that a pick reads, in OpenGL screen coordinates.
 */
internal class PickArea private constructor(
    /**
     * The pixels the pick reads, cut at the edges of the WorldWindow's viewport.
     */
    val viewport: Viewport,
    /**
     * The middle of the pixel the pick reads first: the one under the picked point or under the middle of the region.
     */
    val center: Vec2
) {
    companion object {
        /**
         * Callers place a region by subtracting half its side from a point, which can lose the last bits of a whole
         * coordinate. This part of a pixel keeps the middle of such a region in the pixel of that point.
         */
        private const val MIDDLE_TOLERANCE = 1.0 / 1024.0

        /**
         * Determines what a pick reads. Without a width or a height it is the pixel under the point and the pixels
         * around it.
         *
         * @param x        the X coordinate of the point or of the region's left edge, in WorldWindow coordinates
         * @param y        the Y coordinate of the point or of the region's top edge, in WorldWindow coordinates
         * @param width    the region's width
         * @param height   the region's height
         * @param viewport the WorldWindow's viewport
         *
         * @return the area, or null when it is outside the viewport
         */
        fun of(x: Double, y: Double, width: Double, height: Double, viewport: Viewport): PickArea? {
            val isRegion = width != 0.0 && height != 0.0
            val column = floor(if (isRegion) x + width / 2.0 + MIDDLE_TOLERANCE else x).toInt()
            val row = viewport.height - 1 - floor(if (isRegion) y + height / 2.0 + MIDDLE_TOLERANCE else y).toInt()

            val area = if (isRegion) Viewport(
                floor(x).toInt(), viewport.height - ceil(y + height).toInt(), ceil(width).toInt(), ceil(height).toInt()
            ) else Viewport(column - 1, row - 1, 3, 3)
            if (!area.intersect(viewport)) return null

            return PickArea(
                area,
                Vec2(
                    column.coerceIn(area.x, area.x + area.width - 1) + 0.5,
                    row.coerceIn(area.y, area.y + area.height - 1) + 0.5
                )
            )
        }
    }
}
