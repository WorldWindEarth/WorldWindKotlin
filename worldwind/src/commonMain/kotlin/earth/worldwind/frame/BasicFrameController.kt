package earth.worldwind.frame

import earth.worldwind.PickedObject.Companion.fromTerrain
import earth.worldwind.PickedObject.Companion.identifierToUniqueColor
import earth.worldwind.PickedObject.Companion.uniqueColorToIdentifier
import earth.worldwind.draw.DrawContext
import earth.worldwind.draw.DrawableSurfaceColor
import earth.worldwind.draw.DrawableSurfaceColor.Companion.obtain
import earth.worldwind.geom.*
import earth.worldwind.globe.Globe
import earth.worldwind.globe.terrain.Terrain
import earth.worldwind.render.Color
import earth.worldwind.render.RenderContext
import earth.worldwind.render.program.BasicShaderProgram
import earth.worldwind.render.oit.OitTargets
import earth.worldwind.render.program.OitCompositeProgram
import earth.worldwind.util.Logger.ERROR
import earth.worldwind.util.Logger.logMessage
import earth.worldwind.util.kgl.GL_BLEND
import earth.worldwind.util.kgl.GL_COLOR_ATTACHMENT0
import earth.worldwind.util.kgl.GL_COLOR_BUFFER_BIT
import earth.worldwind.util.kgl.GL_DEPTH_TEST
import earth.worldwind.util.kgl.GL_DEPTH_STENCIL_ATTACHMENT
import earth.worldwind.util.kgl.GL_DEPTH_BUFFER_BIT
import earth.worldwind.util.kgl.GL_FLOAT
import earth.worldwind.util.kgl.GL_FRAMEBUFFER
import earth.worldwind.util.kgl.GL_NEAREST
import earth.worldwind.util.kgl.GL_READ_FRAMEBUFFER
import earth.worldwind.util.kgl.GL_STENCIL_BUFFER_BIT
import earth.worldwind.util.kgl.GL_TEXTURE0
import earth.worldwind.util.kgl.GL_TRIANGLE_STRIP
import earth.worldwind.util.kgl.KglFramebuffer
import kotlin.math.roundToInt

open class BasicFrameController: FrameController {
    override val lastTerrains = mutableMapOf<Globe.Offset, Terrain>()
    private val pickColor = Color()
    private val pickPoint = Vec3()
    private val pickPos = Position()
    private val boundingBox = BoundingBox()
    private val fullSphere = Sector().setFullSphere()
    private val scratchPoint = Vec3()
    private val scratchRay = Line()
    private val invModelviewProjection = Matrix4()

    override fun renderFrame(rc: RenderContext) {
        if (!rc.isPickMode) lastTerrains.clear()
        if (rc.globe.is2D && rc.globe.isContinuous) {
            // Tessellate and render all visible globe offsets of 2D continuous terrain
            renderGlobeOffset(rc, Globe.Offset.Center)
            renderGlobeOffset(rc, Globe.Offset.Right)
            renderGlobeOffset(rc, Globe.Offset.Left)
            // Reset globe offset for correct projection calculations after frame rendered
            rc.globe.offset = Globe.Offset.Center
        } else {
            // Tessellate and render single 3D terrain
            renderGlobeOffset(rc, Globe.Offset.Center)
        }
        rc.sortDrawables()
    }

    protected open fun renderGlobeOffset(rc: RenderContext, globeOffset: Globe.Offset) {
        rc.globe.offset = globeOffset

        // Check if 2D globe offset intersects current frustum
        if (rc.globe.is2D && !boundingBox.setToSector(fullSphere, rc.globe, 0f, 0f).intersectsFrustum(rc.frustum)) return

        // Prepare terrain for specified globe offset
        rc.terrain = rc.terrainTessellator.tessellate(rc)

        // Compute viewing distance and pixel size based on available terrain
        if (!rc.globe.is2D) adjustViewingParameters(rc)

        // Render the terrain picked object or transparent terrain and remember the last terrain for future intersect operations
        if (rc.isPickMode) renderTerrainPickedObject(rc) else renderTerrain(rc).also { lastTerrains[globeOffset] = rc.terrain }

        // Render all layers on specified globe offset
        rc.layers.render(rc)
    }

    protected open fun adjustViewingParameters(rc: RenderContext) {
        scratchRay.origin.copy(rc.cameraPoint)
        rc.modelview.extractForwardVector(scratchRay.direction)
        rc.viewingDistance = if (rc.terrain.intersect(scratchRay, scratchPoint)) {
            rc.lookAtPosition = rc.globe.cartesianToGeographic(scratchPoint.x, scratchPoint.y, scratchPoint.z, Position())
            scratchPoint.distanceTo(rc.cameraPoint)
        } else rc.horizonDistance
        rc.pixelSize = rc.pixelSizeAtDistance(rc.viewingDistance)
    }

    protected open fun renderTerrain(rc: RenderContext) {
        if (rc.terrain.sector.isEmpty) return  // no terrain to pick

        // Enqueue drawable for processing on the OpenGL thread that displays terrain in the transparent color.
        // This is required to modify depth buffer and correctly cut the interior of 3D shapes by the terrain.
        val pool = rc.getDrawablePool(DrawableSurfaceColor.KEY)
        val drawable = obtain(pool)
        drawable.color.set(0f, 0f, 0f, 0f)
        drawable.opacity = 1.0f // Just to be sure to reset opacity
        drawable.program = rc.getShaderProgram { BasicShaderProgram() }
        rc.offerSurfaceDrawable(drawable, TERRAIN_DEPTH_SORT_KEY)
    }

    protected open fun renderTerrainPickedObject(rc: RenderContext) {
        if (rc.terrain.sector.isEmpty) return  // no terrain to pick

        // Acquire a unique picked object ID for terrain.
        val pickedObjectId = rc.nextPickedObjectId()

        val pool = rc.getDrawablePool(DrawableSurfaceColor.KEY)
        val drawable = obtain(pool)
        identifierToUniqueColor(pickedObjectId, drawable.color)
        drawable.opacity = 1.0f // Just to be sure to reset opacity
        drawable.program = rc.getShaderProgram { BasicShaderProgram() }
        rc.offerSurfaceDrawable(drawable, TERRAIN_DEPTH_SORT_KEY)

        // If the pick ray intersects the terrain, enqueue a picked object that associates the terrain drawable with its
        // picked object ID and the intersection position.
        val pickRay = rc.pickRay
        if (pickRay != null && rc.terrain.intersect(pickRay, pickPoint)) {
            rc.globe.cartesianToGeographic(pickPoint.x, pickPoint.y, pickPoint.z, pickPos)
            rc.offerPickedObject(fromTerrain(pickedObjectId, pickPos))
        }
    }

    override fun drawFrame(dc: DrawContext) {
        if (dc.isPickMode) {
            dc.ensurePickFramebuffer(dc.viewport.width, dc.viewport.height)
            dc.pickFramebuffer.bindFramebuffer(dc)
        }
        val isOitScene = !dc.isPickMode && dc.oitProgram != null && beginOitScene(dc)
        if (!dc.isPickMode) dc.oitTargets.noteFrame(dc, isOitScene)
        setViewport(dc)
        clearFrame(dc)
        uploadBuffers(dc)
        // Pre-bind the 1×1 default 2D texture to every unit any sampler2D in the codebase
        // could resolve to. macOS Core profile prints a one-shot UNSUPPORTED warning on
        // the first draw it sees with a sampler bound to an empty unit; the warning is
        // emitted once *per unit*, so we have to cover them all up front. Units in use:
        //   0       — diffuse textures (BasicShaderProgram et al.)
        //   1..4    — ShadowReceiver cascade depth samplers
        //   5       — Sightline receiver depth cube (a samplerCube unit; the 2D
        //             default bound below is still a valid non-empty binding for the
        //             warning check, and the sightline path re-binds its own cube).
        //   5..7    — SurfaceTextureProgram imagery composite batch units (2D target).
        // Subsequent drawables that bind their own texture overwrite the default; units
        // never sampled keep the default and silence the driver without further scatter.
        for (unit in 0..7) {
            dc.activeTextureUnit(GL_TEXTURE0 + unit)
            dc.defaultTexture.bindTexture(dc)
        }
        dc.activeTextureUnit(GL_TEXTURE0)
        // An OIT frame draws into the scene framebuffer's depth texture, not the window's depth buffer: drawables that
        // bias depth in steps of the buffer (DrawableQuadBatch) take its precision for this frame only.
        val windowDepthBits = dc.depthBits
        if (isOitScene) dc.depthBits = OitTargets.DEPTH_BITS
        try {
            drawDrawables(dc)
            if (isOitScene) endOitScene(dc)
        } finally {
            dc.depthBits = windowDepthBits
        }
        if (dc.isPickMode) {
            // Skip the depth-to-color blit when no shapes were drawn (most clicks on empty space).
            if (dc.pickedObjects?.count != 0) copyDepthToReadbackFramebuffer(dc)
            resolvePick(dc)
            dc.bindFramebuffer(KglFramebuffer.NONE)
        }
    }

    /**
     * Binds the scene framebuffer of the order-independent transparency pass, so translucent drawables can be depth
     * tested against the opaque scene, and prepares the pass's per-frame weight parameters. Returns false, leaving the
     * window bound, when the targets cannot be made; the pass then draws its drawables directly.
     */
    protected open fun beginOitScene(dc: DrawContext): Boolean {
        val width = dc.viewport.width
        val height = dc.viewport.height
        if (width <= 0 || height <= 0 || !dc.capabilities.isOitSupported) return false
        if (!dc.oitTargets.ensure(dc, width, height)) return false
        if (dc.oitTargets.scene?.bindFramebuffer(dc) != true) return false
        val m = dc.projection.m
        val params = dc.oitDepthParams
        params[0] = m[10].toFloat()
        params[1] = m[11].toFloat()
        params[2] = if (m[15] == 1.0 && m[14] == 0.0) 1f else 0f
        params[3] = (1.0 / dc.oitReferenceDistance.coerceAtLeast(1.0)).toFloat()
        dc.oitStamp++
        return true
    }

    private var isOitCopyFailureLogged = false

    /** Copies the scene framebuffer to the window, colour and alpha as they are. */
    protected open fun endOitScene(dc: DrawContext) {
        val scene = dc.oitTargets.scene ?: return
        val program = dc.oitProgram
        dc.bindFramebuffer(KglFramebuffer.NONE)
        val color = scene.getAttachedTexture(GL_COLOR_ATTACHMENT0)
        dc.activeTextureUnit(GL_TEXTURE0)
        if (program == null || !program.useProgram(dc) || !color.bindTexture(dc) || !dc.unitSquareBuffer.bindBuffer(dc)) {
            // Never leave the window without the frame: blit instead (single-sample windows only).
            if (!isOitCopyFailureLogged) {
                isOitCopyFailureLogged = true
                logMessage(ERROR, "BasicFrameController", "endOitScene", "Scene copy fell back to a blit")
            }
            dc.gl.bindFramebuffer(GL_READ_FRAMEBUFFER, scene.getFramebufferName(dc))
            dc.gl.blitFramebuffer(
                0, 0, dc.viewport.width, dc.viewport.height, 0, 0, dc.viewport.width, dc.viewport.height,
                GL_COLOR_BUFFER_BIT, GL_NEAREST
            )
            // Raw bind: the draw context still has the window cached as bound.
            dc.gl.bindFramebuffer(GL_FRAMEBUFFER, KglFramebuffer.NONE)
            return
        }
        program.loadMode(OitCompositeProgram.MODE_COPY)
        program.loadTexScale(dc.viewport.width.toFloat() / color.width, dc.viewport.height.toFloat() / color.height)
        dc.gl.vertexAttribPointer(0 /*vertexPoint*/, 2, GL_FLOAT, false, 0, 0)
        dc.gl.disable(GL_DEPTH_TEST)
        dc.gl.disable(GL_BLEND)
        try {
            dc.gl.drawArrays(GL_TRIANGLE_STRIP, 0, 4)
        } finally {
            dc.gl.enable(GL_BLEND)
            dc.gl.enable(GL_DEPTH_TEST)
            // The next frame renders into the scene colour; do not leave it bound to a sampler unit.
            dc.defaultTexture.bindTexture(dc)
        }
    }

    protected open fun setViewport(dc: DrawContext) {
        // Set view port every frame to fix issues with shared EGL context
        dc.gl.viewport(0, 0, dc.viewport.width, dc.viewport.height)
    }

    protected open fun clearFrame(dc: DrawContext) {
        dc.gl.clear(GL_COLOR_BUFFER_BIT or GL_DEPTH_BUFFER_BIT or GL_STENCIL_BUFFER_BIT)
    }

    protected open fun uploadBuffers(dc: DrawContext) {
        dc.uploadBuffers()
    }

    protected open fun drawDrawables(dc: DrawContext) {
        dc.rewindDrawables()
        while (true) {
            val next = dc.pollDrawable() ?: break
            try {
                next.draw(dc)
            } catch (e: Exception) {
                logMessage(
                    ERROR, "BasicFrameController", "drawDrawables",
                    "Exception while drawing '$next'", e
                )
                // Keep going. Draw the remaining drawables.
            }
        }
    }

    /**
     * RG-packs the pick framebuffer's depth attachment into the readback framebuffer so its
     * 16-bit depth can be retrieved via `glReadPixels` (DEPTH_COMPONENT isn't portably readable
     * on WebGL1 / GLES2). No-op when the engine hasn't provided a
     * [earth.worldwind.render.program.DepthToColorProgram].
     */
    protected open fun copyDepthToReadbackFramebuffer(dc: DrawContext) {
        val program = dc.depthToColorProgram ?: return
        if (!program.useProgram(dc)) return
        if (!dc.unitSquareBuffer.bindBuffer(dc)) return

        dc.pickDepthReadbackFramebuffer.bindFramebuffer(dc)
        dc.gl.clear(GL_COLOR_BUFFER_BIT)

        dc.activeTextureUnit(GL_TEXTURE0)
        val depthTexture = dc.pickFramebuffer.getAttachedTexture(GL_DEPTH_STENCIL_ATTACHMENT)
        if (!depthTexture.bindTexture(dc)) return
        // Pick FBO grows monotonically in ensurePickFramebuffer, so after a viewport shrink the
        // depth texture is bigger than the rendered region — clamp UV to the rendered portion.
        program.loadUvScale(
            dc.viewport.width.toFloat() / depthTexture.width.toFloat(),
            dc.viewport.height.toFloat() / depthTexture.height.toFloat()
        )

        dc.gl.vertexAttribPointer(0, 2, GL_FLOAT, false, 0, 0)
        dc.gl.drawArrays(GL_TRIANGLE_STRIP, 0, 4)

        // Unbind the pick depth texture from unit 0. Back-to-back picks (e.g. drag) reuse the
        // same texture as [pickFramebuffer]'s depth attachment, and any next-pick drawable whose
        // program references unit 0 (e.g. [DrawableSurfaceColor] / [BasicShaderProgram] even
        // with `enableTexture=false`) trips a WebGL feedback loop on the still-bound sampler.
        dc.defaultTexture.bindTexture(dc)
    }

    protected open fun resolvePick(dc: DrawContext) {
        val pickedObjects = dc.pickedObjects ?: return
        if (pickedObjects.count == 0) return  // no eligible objects; avoid expensive calls to glReadPixels
        val pickViewport = dc.pickViewport ?: return
        val pickPointOnly = dc.pickPoint != null && pickViewport.width <= 3 && pickViewport.height <= 3
        var objectFound = false

        dc.pickPoint?.let { pickPoint ->
            val px = pickPoint.x.roundToInt()
            val py = pickPoint.y.roundToInt()

            dc.pickFramebuffer.bindFramebuffer(dc)
            dc.readPixelColor(px, py, pickColor)
            val topObjectId = uniqueColorToIdentifier(pickColor)
            val topObject = if (topObjectId != 0) pickedObjects.pickedObjectWithId(topObjectId) else null

            if (topObject == null) {
                if (pickPointOnly) pickedObjects.clearPickedObjects()
                return@let
            }
            if (!topObject.isTerrain) {
                objectFound = true
                // Surface shapes skip the unprojection (depth-readback drift can land the
                // recovered point on the antipode); SelectDragDetector falls back to the
                // terrain pick's terrainPosition.
                if (!topObject.useTerrainPosition) {
                    // Reconstruct the Cartesian point only when a non-terrain shape was actually hit;
                    // a 4x4 invert is wasted on terrain-only picks and on misses.
                    invModelviewProjection.copy(dc.modelviewProjection).invert()
                    dc.pickDepthReadbackFramebuffer.bindFramebuffer(dc)
                    val depth = dc.readPixelDepth(px, py)
                    // Skip depths at / next to the far clipping plane. Hyperbolic projection
                    // squeezes any pixel beyond a few percent of the far plane into the top
                    // depth-quantization step; unprojecting such a value lands the recovered
                    // point on the far plane (Earth-scale: antipode / under-ground).
                    // [SelectDragDetector] interprets a null cartesianPoint as "fall back to
                    // the terrain pick's terrainPosition".
                    if (depth < FAR_DEPTH_THRESHOLD) {
                        topObject.cartesianPoint = Vec3().also {
                            invModelviewProjection.unProject(pickPoint.x, pickPoint.y, depth.toDouble(), dc.viewport, it)
                        }
                    }
                }
            }
            if (pickPointOnly || objectFound) {
                topObject.markOnTop()
                // Remove non-top non-terrain picks. clearPickedObjects + two offers is faster
                // than keepTopAndTerrainObjects.
                val terrainObject = pickedObjects.terrainPickedObject
                pickedObjects.clearPickedObjects()
                pickedObjects.offerPickedObject(topObject)
                if (terrainObject != null) pickedObjects.offerPickedObject(terrainObject)
            }
        }

        if (pickPointOnly || objectFound) return

        // Rect path: pair each pixel's color with its depth at the same index.
        dc.pickDepthReadbackFramebuffer.bindFramebuffer(dc)
        val pickDepths = dc.readPixelDepths(pickViewport.x, pickViewport.y, pickViewport.width, pickViewport.height)
        dc.pickFramebuffer.bindFramebuffer(dc)
        val pickColors = dc.readPixelColorList(pickViewport.x, pickViewport.y, pickViewport.width, pickViewport.height)
        var invMVPReady = false

        for (i in pickColors.indices) {
            val topObjectId = uniqueColorToIdentifier(pickColors[i])
            if (topObjectId == 0) continue
            val topObject = pickedObjects.pickedObjectWithId(topObjectId) ?: continue
            if (topObject.isTerrain) continue
            topObject.markOnTop()
            // Set the Cartesian point on the first pixel that hits each object.
            if (topObject.cartesianPoint != null || topObject.useTerrainPosition) continue
            if (!invMVPReady) {
                invModelviewProjection.copy(dc.modelviewProjection).invert()
                invMVPReady = true
            }
            val px = pickViewport.x + (i % pickViewport.width)
            val py = pickViewport.y + (i / pickViewport.width)
            // Same far-plane guard as the pickPoint path above — reject pixels whose recovered
            // depth has fallen off the precision cliff.
            if (pickDepths[i] >= FAR_DEPTH_THRESHOLD) continue
            topObject.cartesianPoint = Vec3().also {
                invModelviewProjection.unProject(
                    px.toDouble(), py.toDouble(), pickDepths[i].toDouble(), dc.viewport, it
                )
            }
        }
    }

    companion object {
        /**
         * Depth-readback values at or above this threshold are treated as "fell off the precision
         * cliff" and discarded. Hyperbolic perspective collapses everything past a few percent of
         * the far clipping plane into the top quantization step; unprojecting such a depth lands
         * on the far plane, which on Earth-scale views maps to the antipode or under terrain.
         * 0.9999 is conservative for DEPTH24 (the configured pick FBO attachment) and still trusts
         * the vast majority of meaningful depths. Trade-off: very-distant shape picks fall back
         * to the terrain pick instead of producing a (probably wrong) shape-surface point.
         */
        private const val FAR_DEPTH_THRESHOLD = 0.9999f

        /** SURFACE-group sort key for the terrain depth-only quad. `Double.NEGATIVE_INFINITY`
         *  is reserved for 3D-Tile mesh content so it draws before terrain (its
         *  GROUND_COVERED_BIT stencil writes must be in place when terrain reads them).
         *  `-Double.MAX_VALUE` sorts immediately after — no other drawable uses it. */
        const val TERRAIN_DEPTH_SORT_KEY = -Double.MAX_VALUE
    }
}