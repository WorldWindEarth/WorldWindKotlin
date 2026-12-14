package earth.worldwind.shape.analytic

import earth.worldwind.render.Color
import kotlin.jvm.JvmOverloads

/**
 * Drawing attributes of an [AnalyticSurface]. The surface reads them every frame, so changes
 * made in place show on the next frame.
 */
open class AnalyticSurfaceAttributes @JvmOverloads constructor(
    /** Draws the coloured grid. */
    var isDrawInterior: Boolean = true,
    /** Draws a line around the grid's border. */
    var isDrawOutline: Boolean = true,
    /** Draws the grid's shadow, black with each point's alpha, on the terrain under a raised surface. */
    var isDrawShadow: Boolean = true,
    /** Multiplies the alpha of every grid point's colour. */
    var interiorOpacity: Float = 1f,
    /** Colour of the border line. */
    var outlineColor: Color = Color(1f, 1f, 1f, 1f),
    /** Width of the border line, in pixels. */
    var outlineWidth: Float = 1f,
    /** Multiplies the alpha of the shadow. */
    var shadowOpacity: Float = 1f,
    /** Shades a raised surface by the scene's light direction. Costs a normals pass on each update. */
    var isLightingEnabled: Boolean = false,
    /** Hides a raised surface behind the terrain and other shapes. */
    var isDepthTest: Boolean = true,
) {
    constructor(attributes: AnalyticSurfaceAttributes) : this(
        attributes.isDrawInterior, attributes.isDrawOutline, attributes.isDrawShadow, attributes.interiorOpacity,
        Color(attributes.outlineColor), attributes.outlineWidth, attributes.shadowOpacity,
        attributes.isLightingEnabled, attributes.isDepthTest
    )
}
