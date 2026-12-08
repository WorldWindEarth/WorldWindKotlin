package earth.worldwind.draw

import earth.worldwind.geom.Matrix3
import earth.worldwind.geom.Vec3
import earth.worldwind.layer.shadow.ShadowMode
import earth.worldwind.render.Color
import earth.worldwind.render.Texture
import earth.worldwind.render.buffer.BufferObject
import earth.worldwind.render.program.AbstractShaderProgram
import earth.worldwind.util.kgl.GL_TRIANGLE_STRIP
import earth.worldwind.util.kgl.GL_UNSIGNED_INT

open class DrawShapeState internal constructor() {
    companion object {
        const val MAX_DRAW_ELEMENTS = 5
    }

    var program: AbstractShaderProgram? = null
    var vertexBuffer: BufferObject? = null
    var elementBuffer: BufferObject? = null
    val vertexOrigin = Vec3()
    var vertexStride = 0

    /**
     * World-space bounding sphere of this shape, used by the shadow cascade dispatcher to skip
     * cascades whose AABB doesn't intersect the shape. [boundingRadius] left at `0.0` opts out
     * of culling (the shape is rasterised into every cascade). Populated by shapes whose
     * `currentBoundindData.boundingBox` is meaningful.
     */
    val boundingCenter = Vec3()
    var boundingRadius: Double = 0.0
    var enableCullFace = true
    var enableDepthTest = true
    var enableDepthWrite = true
    var enableLighting = false
    var shadowMode: ShadowMode = ShadowMode.ENABLED
    var depthOffset = 0.0
    var isLine = false
    // True when the drawable is queued only for SightlineOccluder; main draw() short-circuits.
    var isOccluderOnly = false
    // False keeps the shape out of path probes (see earth.worldwind.shape.PathProbe).
    var isProbeObstacle = true
    val color = Color()
    var opacity = 1.0f
    var lineWidth = 1f
    var texture: Texture? = null
    var textureLod = 0
    val texCoordMatrix = Matrix3()
    val texCoordAttrib = VertexAttrib()
    internal var primCount = 0
    // Made as a shape first draws that many: most draw one or two, and pools keep every state. Batch drawables draw
    // one prim per run of shapes, so they grow past MAX_DRAW_ELEMENTS.
    internal val prims = ArrayList<DrawElements>(1)

    open fun copy(other: DrawShapeState) {
        program = other.program
        vertexBuffer = other.vertexBuffer
        elementBuffer = other.elementBuffer
        vertexOrigin.copy(other.vertexOrigin)
        boundingCenter.copy(other.boundingCenter)
        boundingRadius = other.boundingRadius
        vertexStride = other.vertexStride
        enableCullFace = other.enableCullFace
        enableDepthTest = other.enableDepthTest
        enableDepthWrite = other.enableDepthWrite
        enableLighting = other.enableLighting
        shadowMode = other.shadowMode
        isLine = other.isLine
        isOccluderOnly = other.isOccluderOnly
        isProbeObstacle = other.isProbeObstacle
        depthOffset = other.depthOffset
        color.copy(other.color)
        opacity = other.opacity
        lineWidth = other.lineWidth
        texture = other.texture
        textureLod = other.textureLod
        texCoordMatrix.copy(other.texCoordMatrix)
        texCoordAttrib.copy(other.texCoordAttrib)
        primCount = other.primCount
        for (i in 0 until other.primCount) {
            val src = other.prims[i]; val dst = nextPrim(i)
            dst.mode = src.mode; dst.count = src.count; dst.type = src.type; dst.offset = src.offset
            dst.color.copy(src.color); dst.opacity = src.opacity; dst.lineWidth = src.lineWidth
            dst.depthOffset = src.depthOffset; dst.texture = src.texture; dst.textureLod = src.textureLod
            if (src.texture != null) dst.texCoordMatrix.copy(src.texCoordMatrix)
            dst.texCoordAttrib.copy(src.texCoordAttrib)
        }
    }

    open fun reset() {
        program = null
        vertexBuffer = null
        elementBuffer = null
        vertexOrigin.set(0.0, 0.0, 0.0)
        boundingCenter.set(0.0, 0.0, 0.0)
        boundingRadius = 0.0
        vertexStride = 0
        enableCullFace = true
        enableDepthTest = true
        enableDepthWrite = true
        enableLighting = false
        shadowMode = ShadowMode.ENABLED
        isLine = false
        isOccluderOnly = false
        isProbeObstacle = true
        depthOffset = 0.0
        color.set(1f, 1f, 1f, 1f)
        opacity = 1.0f
        lineWidth = 1f
        texture = null
        textureLod = 0
        texCoordMatrix.setToIdentity()
        texCoordAttrib.size = 0
        texCoordAttrib.offset = 0
        primCount = 0
        for (idx in prims.indices) prims[idx].texture = null
    }

    open fun drawElements(mode: Int, count: Int, type: Int, offset: Int) {
        val prim = nextPrim(primCount++)
        prim.mode = mode
        prim.count = count
        prim.type = type
        prim.offset = offset
        prim.color.copy(color)
        prim.opacity = opacity
        prim.lineWidth = lineWidth
        prim.depthOffset = depthOffset
        prim.texture = texture
        prim.textureLod = textureLod
        if (texture != null) prim.texCoordMatrix.copy(texCoordMatrix)
        prim.texCoordAttrib.copy(texCoordAttrib)
    }

    private fun nextPrim(index: Int): DrawElements {
        if (index < prims.size) return prims[index]
        return DrawElements().also { prims.add(it) }
    }

    /**
     * Adds [count] [GL_UNSIGNED_INT] elements at byte [offset] drawn as [mode] with the current color, opacity and line
     * width, extending the last prim instead when it draws the same way and ends where these begin. Untextured only:
     * for batch drawables.
     */
    internal fun drawElementsMerged(mode: Int, count: Int, offset: Int) {
        if (primCount > 0) {
            val last = prims[primCount - 1]
            if (last.mode == mode && mode != GL_TRIANGLE_STRIP && last.texture == null &&
                last.offset + last.count * Int.SIZE_BYTES == offset && last.opacity == opacity &&
                last.lineWidth == lineWidth && last.color == color
            ) {
                last.count += count
                return
            }
        }
        drawElements(mode, count, GL_UNSIGNED_INT, offset)
    }

    internal open class DrawElements {
        var mode = 0
        var count = 0
        var type = 0
        var offset = 0
        val color = Color()
        var opacity = 1.0f
        var lineWidth = 0f
        var depthOffset = 0.0
        var texture: Texture? = null
        var textureLod = 0
        private var texCoordMatrixOrNull: Matrix3? = null
        // Read only for a textured element, so made on the first one: most shapes draw untextured
        val texCoordMatrix get() = texCoordMatrixOrNull ?: Matrix3().also { texCoordMatrixOrNull = it }
        val texCoordAttrib = VertexAttrib()
    }

    open class VertexAttrib {
        var size = 0
        var offset = 0

        fun copy(attrib: VertexAttrib) {
            size = attrib.size
            offset = attrib.offset
        }
    }
}