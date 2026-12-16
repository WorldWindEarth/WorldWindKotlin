package earth.worldwind.draw

import earth.worldwind.geom.Matrix3
import earth.worldwind.geom.Matrix4
import earth.worldwind.geom.Vec3
import earth.worldwind.layer.shadow.ShadowCaster
import earth.worldwind.layer.shadow.ShadowMode
import earth.worldwind.layer.shadow.applyShadowReceiverUniforms
import earth.worldwind.render.Color
import earth.worldwind.render.RenderContext
import earth.worldwind.render.Texture
import earth.worldwind.render.buffer.BufferObject
import earth.worldwind.render.program.BasicTextureProgram
import earth.worldwind.util.kgl.*

class DrawableCollada : Drawable, SightlineOccluder, ShadowCaster {
    class EntityDrawState {
        var vertexByteOffset = 0
        var uvByteOffset = 0
        var normalByteOffset = 0
        var indexByteOffset = 0
        var indexCount = 0
        var indexType = GL_UNSIGNED_SHORT
        var indexed = false
        var vertexCount = 0
        var hasNormals = false
        var hasUvs = false
        var texture: Texture? = null
        val color = Color(1f, 1f, 1f, 1f)
        var opacity = 1f
        val nodeWorldMatrix = Matrix4()
        val nodeNormalMatrix = Matrix4()
        var useLocalTransforms = true
    }

    var program: BasicTextureProgram? = null
    var vertexBuffer: BufferObject? = null
    var indexBuffer: BufferObject? = null
    val transformationMatrix = Matrix4()
    val normalTransformMatrix = Matrix4()
    val texCoordMatrix = Matrix3(1.0, 0.0, 0.0, 0.0, -1.0, 1.0, 0.0, 0.0, 1.0) // unit Y-flip: v' = 1 - v
    var doubleSided = false
    /**
     * Cast/receive selector for cascaded sun shadows. Set per scene by
     * [earth.worldwind.formats.collada.ColladaScene] and [earth.worldwind.formats.gltf.GltfScene].
     * Default [ShadowMode.ENABLED] = both casts and receives.
     */
    var shadowMode: ShadowMode = ShadowMode.ENABLED
    val pickColor = Color()
    var layerOpacity = 1f
    val entities = mutableListOf<EntityDrawState>()

    /** World-space bounding sphere for [ShadowCaster] cascade culling. */
    val boundingCenter = Vec3()
    var boundingRadius: Double = 0.0
    override val shadowCasterCenter get() = if (boundingRadius > 0.0) boundingCenter else null
    override val shadowCasterRadius get() = boundingRadius

    private val mvpMatrix = Matrix4()
    private val normalMatrix = Matrix4()
    private val modelMatrix = Matrix4()
    private val eyeLightDirection = Vec3()
    private val eyeUpDirection = Vec3()

    companion object {
        val KEY = DrawableCollada::class
        /** The entities a draw takes: see [drawEntities]. */
        private const val ALL = 0
        private const val OPAQUE = 1
        private const val TRANSLUCENT = 2
    }

    override fun recycle() {
        program = null
        vertexBuffer = null
        indexBuffer = null
        entities.clear()
        isTranslucentInOit = false
    }

    /** Kept alive off-camera for the shadow/sightline depth passes; color draw skips. */
    var isOccluderOnly = false

    /**
     * True when the frame's order-independent transparency pass draws the translucent entities, through a
     * [DrawableColladaTranslucent]: [draw] then draws only the opaque ones.
     */
    internal var isTranslucentInOit = false
        private set

    private fun isTranslucent(entity: EntityDrawState) = entity.opacity * layerOpacity < 1f

    /**
     * Offers this drawable at [cameraDistanceSq], and its translucent entities, if any, to the frame's
     * order-independent transparency pass when it is active: drawn in the sorted queue, they would blend in the order
     * of whole models, and hide the translucent content drawn after them.
     */
    fun offer(rc: RenderContext, cameraDistanceSq: Double) {
        rc.offerShapeDrawable(this, cameraDistanceSq)
        if (isOccluderOnly || !rc.isOitActive || entities.none { isTranslucent(it) }) return
        isTranslucentInOit = rc.offerTranslucentDrawable(DrawableColladaTranslucent(this), cameraDistanceSq)
    }

    override fun draw(dc: DrawContext) {
        if (isOccluderOnly) return // queued only for the depth passes
        drawEntities(dc, program ?: return, if (isTranslucentInOit && !dc.isPickMode) OPAQUE else ALL)
    }

    /** Draws the translucent entities, in the order-independent transparency pass (see [isTranslucentInOit]). */
    internal fun drawTranslucent(dc: DrawContext) {
        drawEntities(dc, dc.programFor(program ?: return), TRANSLUCENT)
    }

    private fun drawEntities(dc: DrawContext, prog: BasicTextureProgram, part: Int) {
        if (!prog.useProgram(dc)) return
        if (vertexBuffer?.bindBuffer(dc) != true) return

        if (indexBuffer != null) indexBuffer?.bindBuffer(dc)

        prog.loadModulateColor(dc.isPickMode)
        prog.loadTextureEnabled(false)
        dc.gl.enableVertexAttribArray(0) // vertexPoint

        // Eye-space light direction is shared across all entities in this draw.
        eyeLightDirection.copy(dc.lightDirection).multiplyByMatrix(dc.modelviewNormalTransform).normalize()
        prog.loadLightDirection(eyeLightDirection)
        eyeUpDirection.copy(dc.upDirection).multiplyByMatrix(dc.modelviewNormalTransform).normalize()
        prog.loadUpDirection(eyeUpDirection)

        // Bind cascade shadow textures and load receiver uniforms once per draw. Picks bypass
        // shadow application so pick IDs aren't darkened. RECEIVE_ONLY/DISABLED skips here.
        dc.applyShadowReceiverUniforms(prog, shadowMode.receivesShadows)

        if (doubleSided) dc.gl.disable(GL_CULL_FACE)

        for (entity in entities) {
            if (part == ALL || (part == TRANSLUCENT) == isTranslucent(entity)) drawEntity(dc, prog, entity)
        }

        if (doubleSided) dc.gl.enable(GL_CULL_FACE)
        // [drawEntity] disables depth write for translucent entities and never restores it.
        dc.gl.depthMask(true)
        prog.loadTextureEnabled(false)
        prog.loadApplyLighting(false)
        dc.gl.disableVertexAttribArray(1) // normalVector
        dc.gl.disableVertexAttribArray(2) // vertexTexCoord
    }

    private fun drawEntity(dc: DrawContext, prog: BasicTextureProgram, entity: EntityDrawState) {
        val opacity = entity.opacity * layerOpacity
        if (dc.isPickMode) {
            prog.loadColor(pickColor)
            prog.loadOpacity(if (opacity > 0) 1f else 0f)
        } else {
            prog.loadColor(entity.color)
            prog.loadOpacity(opacity)
        }
        val depthWrite = opacity >= 1f || dc.isPickMode
        dc.gl.depthMask(depthWrite)
        // A translucent entity hides nothing behind it, so it leaves the over-clouds bit alone (CloudStencil.KEEP).
        if (dc.isCloudStencilActive) dc.gl.stencilMask(if (depthWrite) OVER_CLOUDS_BIT else 0x00)

        // Texture
        var textureEnabled = false
        if (entity.hasUvs && entity.texture != null && !dc.isPickMode) {
            if (entity.texture!!.bindTexture(dc)) {
                textureEnabled = true
                prog.loadTextureEnabled(true)
                prog.loadTextureMatrix(texCoordMatrix)
                dc.gl.enableVertexAttribArray(2)
                dc.gl.vertexAttribPointer(2, 2, GL_FLOAT, false, 0, entity.uvByteOffset)
            }
        }
        if (!textureEnabled) {
            prog.loadTextureEnabled(false)
            dc.gl.disableVertexAttribArray(2)
        }

        // Lighting/normals
        var lightingEnabled = false
        if (entity.hasNormals && !dc.isPickMode && !doubleSided) {
            lightingEnabled = true
            prog.loadApplyLighting(true)
            dc.gl.enableVertexAttribArray(1)
            dc.gl.vertexAttribPointer(1, 3, GL_FLOAT, false, 0, entity.normalByteOffset)
            normalMatrix.copy(dc.modelviewNormalTransform)
            normalMatrix.multiplyByMatrix(normalTransformMatrix)
            if (entity.useLocalTransforms) normalMatrix.multiplyByMatrix(entity.nodeNormalMatrix)
            prog.loadModelviewInverse(normalMatrix)
        } else {
            prog.loadApplyLighting(false)
            dc.gl.disableVertexAttribArray(1)
        }

        // MVP
        mvpMatrix.copy(dc.modelviewProjection)
        mvpMatrix.multiplyByMatrix(transformationMatrix)
        if (entity.useLocalTransforms) mvpMatrix.multiplyByMatrix(entity.nodeWorldMatrix)
        prog.loadModelviewProjection(mvpMatrix)

        // Camera-relative model transform for the shadow-receiver pass (see ShadowReceiverGlsl
        // for the float32 precision rationale). Skipped on no-shadow frames.
        if (dc.shadowState != null) {
            modelMatrix.copy(transformationMatrix)
            if (entity.useLocalTransforms) modelMatrix.multiplyByMatrix(entity.nodeWorldMatrix)
            modelMatrix.m[3] -= dc.eyePoint.x
            modelMatrix.m[7] -= dc.eyePoint.y
            modelMatrix.m[11] -= dc.eyePoint.z
            prog.loadModelMatrix(modelMatrix)
        }

        // Vertex positions
        dc.gl.vertexAttribPointer(0, 3, GL_FLOAT, false, 0, entity.vertexByteOffset)

        if (entity.indexed) {
            dc.gl.drawElements(GL_TRIANGLES, entity.indexCount, entity.indexType, entity.indexByteOffset)
        } else {
            dc.gl.drawArrays(GL_TRIANGLES, 0, entity.vertexCount)
        }

        if (lightingEnabled) {
            prog.loadApplyLighting(false)
            dc.gl.disableVertexAttribArray(1)
        }
        if (textureEnabled) {
            prog.loadTextureEnabled(false)
            dc.gl.disableVertexAttribArray(2)
        }
    }

    override fun drawSightlineDepth(dc: DrawContext, sightline: DrawableSightline) {
        if (vertexBuffer?.bindBuffer(dc) != true) return
        indexBuffer?.bindBuffer(dc)

        if (doubleSided) dc.gl.disable(GL_CULL_FACE)
        for (entity in entities) {
            // Compose the model matrix (transformation x optional node-local) and let the
            // sightline wrap it with its own projection x view via loadOccluderMatrix.
            // Reuses [mvpMatrix] as scratch — its regular-draw value gets rewritten on the
            // next frame anyway.
            mvpMatrix.copy(transformationMatrix)
            if (entity.useLocalTransforms) mvpMatrix.multiplyByMatrix(entity.nodeWorldMatrix)
            sightline.loadOccluderMatrix(mvpMatrix)

            dc.gl.vertexAttribPointer(0 /*vertexPoint*/, 3, GL_FLOAT, false, 0, entity.vertexByteOffset)

            if (entity.indexed) {
                dc.gl.drawElements(GL_TRIANGLES, entity.indexCount, entity.indexType, entity.indexByteOffset)
            } else {
                dc.gl.drawArrays(GL_TRIANGLES, 0, entity.vertexCount)
            }
        }
        if (doubleSided) dc.gl.enable(GL_CULL_FACE)
    }

    override fun drawShadowDepth(dc: DrawContext, shadow: DrawableShadow) {
        // Same per-entity model matrix dispatch as the sightline path, but routed through
        // the active shadow cascade's lightView via [DrawableShadow.loadCasterMatrix].
        // RECEIVE_ONLY/DISABLED skips the depth pass — model still receives but doesn't
        // project onto the ground (typical for HUD-style or self-lit glTFs).
        if (!shadowMode.castsShadows) return
        if (vertexBuffer?.bindBuffer(dc) != true) return
        indexBuffer?.bindBuffer(dc)

        if (doubleSided) dc.gl.disable(GL_CULL_FACE)
        for (entity in entities) {
            mvpMatrix.copy(transformationMatrix)
            if (entity.useLocalTransforms) mvpMatrix.multiplyByMatrix(entity.nodeWorldMatrix)
            shadow.loadCasterMatrix(mvpMatrix)

            dc.gl.vertexAttribPointer(0 /*vertexPoint*/, 3, GL_FLOAT, false, 0, entity.vertexByteOffset)

            if (entity.indexed) {
                dc.gl.drawElements(GL_TRIANGLES, entity.indexCount, entity.indexType, entity.indexByteOffset)
            } else {
                dc.gl.drawArrays(GL_TRIANGLES, 0, entity.vertexCount)
            }
        }
        if (doubleSided) dc.gl.enable(GL_CULL_FACE)
    }
}
