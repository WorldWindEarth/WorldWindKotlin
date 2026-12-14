package earth.worldwind.shape.analytic

import earth.worldwind.draw.DrawShapeState
import earth.worldwind.geom.Angle.Companion.degrees
import earth.worldwind.geom.Vec3
import earth.worldwind.render.RenderContext
import earth.worldwind.shape.AbstractMesh
import earth.worldwind.shape.AbstractShape
import earth.worldwind.shape.ShapeAttributes
import earth.worldwind.util.kgl.GL_LINES
import earth.worldwind.util.kgl.GL_TRIANGLES
import earth.worldwind.util.kgl.GL_UNSIGNED_SHORT

/**
 * Rows [firstRow] to [lastRow] of a raised [AnalyticSurface], textured with the surface's grid
 * colours. A surface splits into several meshes when its grid exceeds the 16-bit index range;
 * neighbouring meshes share a row.
 */
internal class AnalyticSurfaceMesh(
    private val surface: AnalyticSurface, val firstRow: Int, val lastRow: Int
) : AbstractMesh(ShapeAttributes()) {
    private val rows = lastRow - firstRow + 1

    override val isInteriorTextured get() = true

    // see-through grid points must not hide what lies behind them
    override val interiorDepthAlpha get() = if (surface.hasTranslucentColors) 0f else super.interiorDepthAlpha

    /** Marks the geometry stale after the surface's grid changed. */
    fun invalidate() {
        referencePosition.setDegrees(
            surface.latitudeOf(firstRow), surface.longitudeOf(0), surface.altitudes[firstRow * surface.width]
        )
        reset()
    }

    fun applyAttributes(source: AnalyticSurfaceAttributes) = with(attributes) {
        isDrawInterior = source.isDrawInterior
        isDrawOutline = source.isDrawOutline
        interiorColor.set(1f, 1f, 1f, source.interiorOpacity)
        outlineColor.copy(source.outlineColor)
        outlineWidth = source.outlineWidth
        isLightingEnabled = source.isLightingEnabled
        isDepthTest = source.isDepthTest
    }

    override fun createSurfaceShape(): AbstractShape? = null

    override fun computeMeshPoints(rc: RenderContext): FloatArray {
        val width = surface.width
        val points = FloatArray(rows * width * VERTEX_STRIDE)
        val point = Vec3()
        var k = 0
        for (r in firstRow..lastRow) {
            val latitude = surface.latitudeOf(r).degrees
            for (c in 0 until width) {
                rc.geographicToCartesian(
                    latitude, surface.longitudeOf(c).degrees, surface.altitudes[r * width + c], altitudeMode, point
                )
                point.subtract(currentData.vertexOrigin)
                points[k++] = point.x.toFloat()
                points[k++] = point.y.toFloat()
                points[k++] = point.z.toFloat()
            }
        }
        return points
    }

    /** Sector texture coordinates, `t` from the south edge; the surface's matrix maps them onto texels. */
    public override fun computeTexCoords(): FloatArray {
        val width = surface.width
        val height = surface.height
        val texCoords = FloatArray(rows * width * 2)
        var k = 0
        for (r in firstRow..lastRow) {
            val t = 1.0 - r / (height - 1.0)
            for (c in 0 until width) {
                texCoords[k++] = (c / (width - 1.0)).toFloat()
                texCoords[k++] = t.toFloat()
            }
        }
        return texCoords
    }

    public override fun computeMeshIndices(): ShortArray {
        val width = surface.width
        val indices = ShortArray((rows - 1) * (width - 1) * 6)
        var i = 0
        for (r in 0 until rows - 1) for (c in 0 until width - 1) {
            val k = r * width + c
            indices[i++] = k.toShort()
            indices[i++] = (k + 1).toShort()
            indices[i++] = (k + width).toShort()
            indices[i++] = (k + 1).toShort()
            indices[i++] = (k + 1 + width).toShort()
            indices[i++] = (k + width).toShort()
        }
        return indices
    }

    /** Line segments, as index pairs, of the parts of the grid's border this mesh holds. */
    public override fun computeOutlineIndices(): ShortArray {
        val width = surface.width
        val segments = mutableListOf<Int>()
        for (r in 0 until rows - 1) {
            segments += r * width
            segments += (r + 1) * width
            segments += (r + 1) * width - 1
            segments += (r + 2) * width - 1
        }
        val edges = buildList {
            if (firstRow == 0) add(0)
            if (lastRow == surface.height - 1) add((rows - 1) * width)
        }
        for (start in edges) for (c in 0 until width - 1) {
            segments += start + c
            segments += start + c + 1
        }
        return ShortArray(segments.size) { segments[it].toShort() }
    }

    override fun drawInterior(rc: RenderContext, drawState: DrawShapeState) {
        drawState.color.copy(if (rc.isPickMode) pickColor else activeAttributes.interiorColor)
        drawState.opacity = if (rc.isPickMode) 1f else rc.currentLayer.opacity
        drawState.texture = if (rc.isPickMode) null else surface.gridTexture(rc, isShadow = false)
        drawState.texCoordMatrix.copy(surface.texCoordMatrix)
        drawState.drawElements(GL_TRIANGLES, currentData.meshIndices.size, GL_UNSIGNED_SHORT, offset = 0)
    }

    override fun drawOutline(rc: RenderContext, drawState: DrawShapeState) {
        drawState.texture = null
        drawState.depthOffset = -0.001 // keep the border in front of the interior
        drawState.color.copy(if (rc.isPickMode) pickColor else activeAttributes.outlineColor)
        drawState.opacity = if (rc.isPickMode) 1f else rc.currentLayer.opacity
        drawState.lineWidth = activeAttributes.outlineWidth
        drawState.drawElements(
            GL_LINES, currentData.meshOutlineIndices.size, GL_UNSIGNED_SHORT,
            offset = currentData.meshIndices.size * Short.SIZE_BYTES
        )
    }

    companion object {
        /** Positions one mesh can index with unsigned 16-bit indices. */
        const val MAX_POSITIONS = 65536
    }
}
