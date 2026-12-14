package earth.worldwind.shape.analytic

import earth.worldwind.render.Color

/**
 * One point of an [AnalyticSurface] grid: the [value] that raises the point above the surface's
 * altitude, and the point's [color]. A NaN or infinite [value] leaves the point at the surface's altitude.
 */
data class GridPointAttributes(val value: Double, val color: Color)
