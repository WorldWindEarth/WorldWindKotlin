package earth.worldwind.draw

import earth.worldwind.WorldWind
import earth.worldwind.geom.Matrix3
import earth.worldwind.geom.Matrix4
import earth.worldwind.geom.Sector
import earth.worldwind.globe.Globe
import earth.worldwind.layer.shadow.applyShadowReceiverUniforms
import earth.worldwind.render.Color
import earth.worldwind.render.Texture
import earth.worldwind.render.program.TriangleShaderProgram
import earth.worldwind.util.Pool
import earth.worldwind.util.kgl.*
import kotlin.jvm.JvmStatic
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min

open class DrawableSurfaceShape protected constructor(): Drawable {
    var offset = Globe.Offset.Center
    val sector = Sector()
    val drawState = DrawShapeState()
    var version = 0
    var isDynamic = false
    /**
     * What a batch led by this shape is told apart by in the tile cache, with its number among such
     * batches: the hash of the layer that drew the shape, set as it is enqueued; 0 without one.
     */
    var batchGroup = 0
    private var hash = 0
    private var batch = 0
    private var pool: Pool<DrawableSurfaceShape>? = null
    private val mvpMatrix = Matrix4()
    private val textureMvpMatrix = Matrix4()
    private val modelMatrix = Matrix4()
    private val filteredShapes = ArrayList<DrawableSurfaceShape>()
    private val changedTiles = ArrayList<SurfaceTileTexture>()

    companion object {
        val KEY = DrawableSurfaceShape::class
        private val identityMatrix3 = Matrix3()
        private val color = Color()
        private var opacity = 1.0f

        @JvmStatic
        fun obtain(pool: Pool<DrawableSurfaceShape>): DrawableSurfaceShape {
            val instance = pool.acquire() ?: DrawableSurfaceShape()
            instance.pool = pool
            return instance
        }

        /**
         * Key of a terrain tile's composited texture in [DrawContext.surfaceShapeTiles], for one batch
         * of the frame's static shapes. Shapes are batched only while contiguous in the drawable queue,
         * so another drawable among them makes several batches, each with its own texture on a tile
         * they share: under the tile's key alone they would replace each other's on every frame.
         *
         * A batch is the [batch]-th of its [group] in the frame ([DrawContext.nextSurfaceShapeBatch]).
         * The tile is the key's high half; the low half is one to one with the group for a given
         * batch and offset, and with the batch and offset for a given group.
         */
        /**
         * The width the line program takes for a tile texture of [width] by [height] pixels over [sector]. The
         * texture maps degrees to pixels linearly, but a degree of longitude on the ground is the cosine of the
         * latitude of a degree of latitude: given the plain width, the program would offset lines and square their
         * dash ends at right angles in the texture, which are oblique on the ground, and draw lines along a meridian
         * thinner. Widths stay in the texture's vertical pixels.
         */
        internal fun groundScreenWidth(width: Int, height: Int, sector: Sector): Float {
            val groundDegreesPerPixelX = sector.deltaLongitude.inDegrees * cos(sector.centroidLatitude.inRadians) / width
            val degreesPerPixelY = sector.deltaLatitude.inDegrees / height
            return (width * groundDegreesPerPixelX / degreesPerPixelY).toFloat()
        }

        internal fun tileKey(sector: Sector, offset: Globe.Offset, group: Int, batch: Int) =
            (sector.hashCode().toLong() shl 32) or
                (((group * BATCH_SPAN + batch) * OFFSETS + offset.ordinal).toLong() and 0xFFFFFFFFL)

        /** Odd, so the group's part of the key is one to one; a group has far fewer batches than this. */
        private const val BATCH_SPAN = 8191
        private val OFFSETS = Globe.Offset.entries.size
        /** Part of a tile that may be uncovered: shapes reach a little over their vector tile's edge. */
        private const val COVERAGE_TOLERANCE = 0.001
        /** Most sectors a shape's cover is added up from, which bounds the cost of tiles with many small shapes. */
        internal const val MAX_COVERAGE = 64
    }

    override fun recycle() {
        drawState.reset()
        pool?.release(this)
        pool = null
        hash = 0
        batchGroup = 0
    }

    override fun draw(dc: DrawContext) {
        val program = drawState.program ?: return // program unspecified
        if (!program.useProgram(dc)) return // program failed to build

        // Make multi-texture unit 0 active.
        dc.activeTextureUnit(GL_TEXTURE0)

        // Set up to use vertex tex coord attributes.
        dc.gl.enableVertexAttribArray(1 /*vertexTexCoord*/)
        dc.gl.enableVertexAttribArray(2 /*vertexTexCoord*/)
        dc.gl.enableVertexAttribArray(3 /*vertexTexCoord*/)

        // Accumulate shapes in the draw context's scratch list.
        // TODO accumulate in a geospatial quadtree
        val scratchList = dc.scratchList
        try {
            // Add this shape.
            scratchList.add(this)

            // Add all shapes that are contiguous in the drawable queue.
            while (true) {
                val next = dc.peekDrawable() ?: break
                // check if the drawable at the front of the queue can be batched
                if (next !is DrawableSurfaceShape || next.isDynamic != isDynamic) break
                dc.pollDrawable() // take it off the queue
                scratchList.add(next)
            }

            // Number the batches that use the tile cache among their group's, in the order the frame draws them.
            batch = if (!dc.isPickMode && !isDynamic) dc.nextSurfaceShapeBatch(batchGroup) else 0

            // Choose the tiles to update in this frame if there are more than it may.
            if (!dc.isPickMode && !isDynamic) deferTileUpdates(dc)

            // Draw the accumulated shapes on each drawable terrain.
            for (idx in 0 until dc.drawableTerrainCount) {
                // Get the drawable terrain associated with the draw context.
                val terrain = dc.getDrawableTerrain(idx)
                // Draw the accumulated surface shapes to a texture representing the terrain's sector.
                drawShapesToTexture(dc, terrain)?.let { texture ->
                    // Draw the texture containing the rasterized shapes onto the terrain geometry.
                    drawTextureToTerrain(dc, terrain, texture)
                    // Drape the same texture onto 3D-Tile meshes intersecting the terrain tile.
                    drawSurfaceOverlayOnMeshes(dc, terrain, texture)
                }
            }
        } finally {
            // Clear the accumulated shapes.
            scratchList.clear()
            // Restore the default WorldWind OpenGL state.
            dc.gl.disableVertexAttribArray(1 /*vertexTexCoord*/)
            dc.gl.disableVertexAttribArray(2 /*vertexTexCoord*/)
            dc.gl.disableVertexAttribArray(3 /*vertexTexCoord*/)
        }
    }

    /**
     * Of the terrain tiles whose shapes changed, picks those this frame composites again, at most
     * [DrawContext.maxSurfaceShapeUpdates] less those that cannot wait, and marks the others to keep their texture.
     */
    private fun deferTileUpdates(dc: DrawContext) {
        if (dc.maxSurfaceShapeUpdates == Int.MAX_VALUE) return // no tile waits, so there is nothing to choose
        var mustUpdate = 0
        val batchCount = dc.surfaceShapeBatchCount(batchGroup)
        changedTiles.clear()
        for (idx in 0 until dc.drawableTerrainCount) {
            val terrain = dc.getDrawableTerrain(idx)
            if (!filterShapes(dc, terrain)) continue
            val cached = dc.surfaceShapeTiles[tileKey(terrain.sector, terrain.offset, batchGroup, batch)]
            if (cached == null) { mustUpdate++; continue }
            cached.isDeferred = false
            if (cached.contentHash != contentHash()) {
                if (!areBuffersLoaded()) continue
                // When batches come or go, the others' numbers shift and the texture may be another batch's. A texture
                // with a hole where a shape is now would show what is under the shapes. One the last frame did not
                // draw comes back into view, and would show shapes that may have gone long ago.
                val wasDrawnLastFrame = cached.lastFrame >= dc.surfaceShapeFrame - 1
                if (wasDrawnLastFrame && cached.batchCount == batchCount && isCovered(terrain.sector, cached)) {
                    changedTiles.add(cached)
                } else mustUpdate++
            } else {
                cached.framesDeferred = 0
                cached.batchCount = batchCount
            }
        }
        filteredShapes.clear()
        val allowed = (dc.maxSurfaceShapeUpdates - dc.surfaceShapeUpdates - mustUpdate).coerceAtLeast(1)
        if (changedTiles.size > allowed) {
            changedTiles.sortByDescending { it.framesDeferred } // stable: the nearer tile first among equals
            for (idx in allowed until changedTiles.size) {
                val tile = changedTiles[idx]
                tile.isDeferred = true
                tile.framesDeferred++
            }
            WorldWind.requestRedraw() // the deferred tiles are due in the next frames
        }
        changedTiles.clear()
    }

    /** Collects in [filteredShapes] the batch's shapes on the [terrain] tile; false if there are none. */
    private fun filterShapes(dc: DrawContext, terrain: DrawableTerrain): Boolean {
        filteredShapes.clear()
        for (idx in dc.scratchList.indices) {
            val shape = dc.scratchList[idx] as DrawableSurfaceShape
            if (shape.offset == terrain.offset && shape.sector.intersectsOrNextTo(terrain.sector)) filteredShapes.add(shape)
        }
        return filteredShapes.isNotEmpty()
    }

    /**
     * Whether what [cached] shows covers the parts of all [filteredShapes] on the [tile]. The sectors of a vector tile
     * layer do not overlap, which makes this exact; where they do overlap it may miss a gap, which then lasts a few
     * frames. With more than [MAX_COVERAGE] sectors it may find a gap where there is none, and the tile does not wait.
     */
    private fun isCovered(tile: Sector, cached: SurfaceTileTexture): Boolean {
        val coverage = cached.coverage
        val tolerance = tile.deltaLatitude.inDegrees * tile.deltaLongitude.inDegrees * COVERAGE_TOLERANCE
        for (idx in filteredShapes.indices) {
            val shape = filteredShapes[idx].sector
            if (cached.moreCoverage.isNotEmpty() && shape in cached.moreCoverage) continue
            var uncovered = overlapArea(shape, tile, tile)
            var i = 0
            while (uncovered > tolerance && i < coverage.size) uncovered -= overlapArea(shape, tile, coverage[i++])
            if (uncovered > tolerance) return false
        }
        return true
    }

    private fun overlapArea(a: Sector, b: Sector, c: Sector): Double {
        val height = min(min(a.maxLatitude.inDegrees, b.maxLatitude.inDegrees), c.maxLatitude.inDegrees) -
            max(max(a.minLatitude.inDegrees, b.minLatitude.inDegrees), c.minLatitude.inDegrees)
        val width = min(min(a.maxLongitude.inDegrees, b.maxLongitude.inDegrees), c.maxLongitude.inDegrees) -
            max(max(a.minLongitude.inDegrees, b.minLongitude.inDegrees), c.minLongitude.inDegrees)
        return if (height > 0.0 && width > 0.0) height * width else 0.0
    }

    /** Records the sectors of [filteredShapes] in the [tile], leaving out those inside another of its coverage. */
    private fun recordCoverage(tile: SurfaceTileTexture) {
        val coverage = tile.coverage
        for (idx in filteredShapes.indices) {
            val sector = filteredShapes[idx].sector
            var isInside = false
            for (i in coverage.indices) if (coverage[i].contains(sector)) { isInside = true; break }
            if (isInside) continue
            for (i in coverage.indices.reversed()) if (sector.contains(coverage[i])) coverage.removeAt(i)
            // Copied, as the drawable is recycled with its sector.
            if (coverage.size < MAX_COVERAGE) coverage.add(Sector(sector))
            else if (sector !in tile.moreCoverage) tile.moreCoverage.add(Sector(sector))
        }
    }

    private fun contentHash(): Int {
        var result = 0
        for (idx in filteredShapes.indices) result = 31 * result + filteredShapes[idx].textureHash()
        return result
    }

    /** Whether the geometry of all [filteredShapes] has uploaded; those not uploaded yet would be left out. */
    private fun areBuffersLoaded(): Boolean {
        for (idx in filteredShapes.indices) {
            val state = filteredShapes[idx].drawState
            if (state.vertexBuffer?.isLoaded() == false || state.elementBuffer?.isLoaded() == false) return false
        }
        return true
    }

    protected open fun textureHash(): Int {
        if (hash == 0) {
            hash = 31 * version + drawState.isLine.hashCode()
            for (i in 0 until drawState.primCount) {
                val prim = drawState.prims[i]
                hash = 31 * hash + prim.color.hashCode()
                hash = 31 * hash + prim.opacity.hashCode()
                hash = 31 * hash + prim.lineWidth.hashCode()
                hash = 31 * hash + prim.texture.hashCode()
                hash = 31 * hash + prim.textureLod
            }
        }
        return hash
    }

    protected open fun drawShapesToTexture(dc: DrawContext, terrain: DrawableTerrain): Texture? {
        val program = drawState.program as? TriangleShaderProgram ?: return null

        // The terrain's sector defines the geographic region in which to draw.
        val terrainSector = terrain.sector

        // Filter shapes that intersect current terrain tile and globe offset
        val scratchList = filteredShapes
        if (!filterShapes(dc, terrain)) return null // Nothing to draw

        // Whether every intersecting shape's geometry buffer has uploaded (a not-yet-uploaded shape is
        // skipped by the draw loop below, leaving the base layer showing through where it should paint).
        val allBuffersLoaded = areBuffersLoaded()

        // Per-terrain-tile RTT cache, keyed by the tile (sector + globe offset) and the batch's place among
        // its group's batches in the frame, NOT by tile+shapes, and
        // bounded by bytes ([DrawContext.surfaceShapeTiles]). A tile reuses its last fully-composited
        // texture while its shapes reassemble — retain-last-good, the draping analog of MapLibre's
        // findLoadedParent — so a pan never flashes the base layer through, and the cache holds one texture
        // per visible tile instead of churning a new 4 MB texture per shape-set change (which filled the
        // old count-bounded cache and OOM'd).
        val useCache = !dc.isPickMode && !isDynamic
        val tileKey = tileKey(terrainSector, terrain.offset, batchGroup, batch)
        var contentHash = 0
        if (useCache) {
            contentHash = contentHash()
            dc.surfaceShapeTiles[tileKey]?.let { cached ->
                val isKept = cached.contentHash == contentHash // up to date for this tile
                    || !allBuffersLoaded // reassembling → keep last good
                    || cached.isDeferred && dc.maxSurfaceShapeUpdates != Int.MAX_VALUE // updated in a later frame
                if (isKept) {
                    cached.lastFrame = dc.surfaceShapeFrame
                    return cached.texture
                }
            }
        }
        // Only a complete render (all buffers uploaded) yields a storable texture; pick / dynamic / partial
        // renders go through the shared scratch attachment and are not cached.
        val cacheable = useCache && allBuffersLoaded

        // Redraw shapes to texture and put in cache if required
        val framebuffer = dc.scratchFramebuffer
        // Render into MSAA when available (GLES3+/GL3+/WebGL2), then resolve into the
        // single-sample texture below. `null` means single-sample fallback (WebGL1).
        val multisampleFramebuffer = if (dc.isPickMode) null else dc.multisampleFramebuffer
        val colorAttachment = framebuffer.getAttachedTexture(GL_COLOR_ATTACHMENT0)
        val texture = if (!cacheable) colorAttachment
        else Texture(colorAttachment.width, colorAttachment.height, GL_RGBA, GL_UNSIGNED_BYTE, true)
        // Restore the caller's binding after the offscreen pass, not always NONE — pick mode
        // expects the pick FBO to remain bound between drawables.
        val previousFramebuffer = dc.currentFramebuffer
        try {
            // Attach the cache texture as the resolve target before binding the draw FBO.
            if (cacheable) framebuffer.attachTexture(dc, texture, GL_COLOR_ATTACHMENT0)
            val drawFramebuffer = multisampleFramebuffer ?: framebuffer
            if (!drawFramebuffer.bindFramebuffer(dc)) return null // framebuffer failed to bind

            // Clear the framebuffer and disable the depth test.
            dc.gl.viewport(0, 0, colorAttachment.width, colorAttachment.height)
            dc.gl.clear(GL_COLOR_BUFFER_BIT)
            dc.gl.disable(GL_DEPTH_TEST)

            // Use the draw context's pick mode.
            program.enablePickMode(dc.isPickMode)
            // Surface shapes are flat top-down rasterizations — Lambert shading is
            // meaningless here (no real surface normal to drive it; dFdx/dFdy in a
            // texture-space orthographic projection lights backwards). Always-off.
            // Without this, [TriangleShaderProgram.enableLighting]'s "skip-if-unchanged"
            // cache lets a previous lit-shape draw (e.g. [OsmBuildingsLayer]) leave
            // lighting enabled, dimming every subsequent surface line/poly to ~35%
            // intensity — visually reads as "all lines black" in MVT vector layers.
            program.enableLighting(false)
            // The rasterize-to-texture pass uses a texture-space orthographic [mvpMatrix],
            // so `gl_Position.w == 1` and [viewDepth] / [worldPos] aren't meaningful for a
            // shadow lookup. Surface shapes pick up shadow attenuation in the composite pass
            // ([drawTextureToTerrain]) where the terrain's vertex position drives the
            // receiver, not here. Route through the helper so its upload-stamp cache stays in
            // sync with [applyShadowId]; calling [loadShadowDisabled] directly desyncs it.
            dc.applyShadowReceiverUniforms(program, applyShadow = false)

            // Compute the tile common matrix that transforms geographic coordinates to texture fragments appropriate
            // for the terrain sector.
            // TODO capture this in a method on Matrix4
            textureMvpMatrix.setToIdentity()
            textureMvpMatrix.multiplyByTranslation(-1.0, -1.0, 0.0)
            textureMvpMatrix.multiplyByScale(
                2.0 / terrainSector.deltaLongitude.inDegrees,
                2.0 / terrainSector.deltaLatitude.inDegrees,
                0.0
            )
            textureMvpMatrix.multiplyByTranslation(
                -terrainSector.minLongitude.inDegrees,
                -terrainSector.minLatitude.inDegrees,
                0.0
            )
            program.loadClipDistance((textureMvpMatrix.m[11] / (textureMvpMatrix.m[10] - 1.0)).toFloat() / 2.0f) // set value here, but matrix is orthographic and shader clipping won't work as vertices projected orthographically always have .w == 1
            // Lines are offset and their dashes squared in ground proportions, not the texture's
            program.loadScreen(
                groundScreenWidth(colorAttachment.width, colorAttachment.height, terrainSector),
                colorAttachment.height.toFloat()
            )
            for (idx in scratchList.indices) {
                val shape = scratchList[idx]
                if (shape.drawState.vertexBuffer?.bindBuffer(dc) != true) continue  // vertex buffer unspecified or failed to bind
                if (shape.drawState.elementBuffer?.bindBuffer(dc) != true) continue  // element buffer unspecified or failed to bind

                // Transform local shape coordinates to texture fragments appropriate for the terrain sector.
                mvpMatrix.copy(textureMvpMatrix)
                mvpMatrix.multiplyByTranslation(
                    shape.drawState.vertexOrigin.x,
                    shape.drawState.vertexOrigin.y,
                    shape.drawState.vertexOrigin.z
                )
                program.loadModelviewProjection(mvpMatrix)
                program.enableOneVertexMode(!shape.drawState.isLine)
                if (shape.drawState.isLine) {
                    dc.gl.vertexAttribPointer(0 /*pointA*/, 4, GL_FLOAT, false, 20, 0)
                    dc.gl.vertexAttribPointer(1 /*pointB*/, 4, GL_FLOAT, false, 20, 80)
                    dc.gl.vertexAttribPointer(2 /*pointC*/, 4, GL_FLOAT, false, 20, 160)
                    dc.gl.vertexAttribPointer(3 /*vertexTexCoord*/, 1, GL_FLOAT, false, 20, 96)
                } else {
                    // Use the shape's vertex point attribute.
                    dc.gl.vertexAttribPointer(0 /*vertexPoint*/, 3, GL_FLOAT, false, shape.drawState.vertexStride, 0)
                    dc.gl.vertexAttribPointer(1 /*vertexPoint*/, 3, GL_FLOAT, false, shape.drawState.vertexStride, 0)
                    dc.gl.vertexAttribPointer(2 /*vertexPoint*/, 3, GL_FLOAT, false, shape.drawState.vertexStride, 0)
                }
                // Draw the specified primitives to the framebuffer texture.
                for (primIdx in 0 until shape.drawState.primCount) {
                    val prim = shape.drawState.prims[primIdx]
                    program.loadColor(prim.color)
                    program.loadOpacity(prim.opacity)
                    if (prim.texture?.bindTexture(dc) == true) {
                        program.loadTexCoordMatrix(prim.texCoordMatrix)
                        program.enableTexture(true)
                    } else {
                        program.enableTexture(false)
                        // prevent "RENDER WARNING: there is no texture bound to unit 0"
                        dc.defaultTexture.bindTexture(dc)
                    }
                    if (shape.drawState.isLine) {
                        program.loadLineWidth(prim.lineWidth)
                    } else {
                        dc.gl.vertexAttribPointer(
                            3 /*vertexTexCoord*/,
                            prim.texCoordAttrib.size,
                            GL_FLOAT,
                            false,
                            shape.drawState.vertexStride,
                            prim.texCoordAttrib.offset
                        )
                    }
                    dc.gl.drawElements(prim.mode, prim.count, prim.type, prim.offset)
                }
            }
            // Resolve MSAA into the single-sample texture the terrain sampler reads from.
            // No-op on the WebGL1 fallback (we already drew into `framebuffer` directly).
            multisampleFramebuffer?.resolveTo(dc, framebuffer)
            if (cacheable) {
                val tile = SurfaceTileTexture(texture, contentHash)
                tile.batchCount = dc.surfaceShapeBatchCount(batchGroup)
                tile.lastFrame = dc.surfaceShapeFrame
                recordCoverage(tile)
                dc.surfaceShapeTiles.put(tileKey, tile, texture.byteCount)
                dc.surfaceShapeUpdates++
            }
        } finally {
            if (cacheable) framebuffer.attachTexture(dc, colorAttachment, GL_COLOR_ATTACHMENT0)
            dc.bindFramebuffer(previousFramebuffer)
            dc.gl.viewport(dc.viewport.x, dc.viewport.y, dc.viewport.width, dc.viewport.height)
            dc.gl.enable(GL_DEPTH_TEST)
        }
        return texture
    }

    protected open fun drawTextureToTerrain(dc: DrawContext, terrain: DrawableTerrain, texture: Texture) {
        val program = drawState.program as? TriangleShaderProgram ?: return
        try {
            if (!terrain.useVertexPointAttrib(dc, 0 /*vertexPoint*/)) return // terrain vertex attribute failed to bind
            if (!terrain.useVertexPointAttrib(dc, 1 /*vertexPoint*/)) return // terrain vertex attribute failed to bind
            if (!terrain.useVertexPointAttrib(dc, 2 /*vertexPoint*/)) return // terrain vertex attribute failed to bind
            if (!terrain.useVertexTexCoordAttrib(dc, 3 /*vertexTexCoord*/)) return // terrain vertex attribute failed to bind
            if (!texture.bindTexture(dc)) return // texture failed to bind

            // Configure the program to draw texture fragments unmodified and aligned with the terrain.
            // TODO consolidate pickMode and enableTexture into a single textureMode
            // TODO it's confusing that pickMode must be disabled during surface shape render-to-texture
            program.enableOneVertexMode(true)
            program.enablePickMode(false)
            program.enableTexture(true)
            val lightingActive = drawState.enableLighting && !drawState.isLine && !dc.isPickMode
            program.enableLighting(lightingActive)
            if (lightingActive) {
                program.loadLightDirection(dc.lightDirection)
                program.loadUpDirection(dc.upDirection)
            }
            program.loadTexCoordMatrix(identityMatrix3)
            program.loadColor(color)
            program.loadOpacity(opacity)
            program.loadScreen(dc.viewport.width.toFloat(), dc.viewport.height.toFloat())

            // Use the draw context's modelview projection matrix, transformed to terrain local coordinates.
            val terrainOrigin = terrain.vertexOrigin
            mvpMatrix.copy(dc.modelviewProjection)
            mvpMatrix.multiplyByTranslation(terrainOrigin.x, terrainOrigin.y, terrainOrigin.z)
            program.loadModelviewProjection(mvpMatrix)
            program.loadClipDistance(0.0f)

            // Apply shadow attenuation in the composite-to-terrain pass so surface shapes pick
            // up the 3D-caster shadows the terrain underneath received. modelMatrix is only
            // sampled by the shadow-receiver path; skipped on no-shadow frames.
            dc.applyShadowReceiverUniforms(program)
            val shadowState = dc.shadowState
            if (shadowState != null) {
                modelMatrix.setToTranslation(
                    terrainOrigin.x - dc.eyePoint.x,
                    terrainOrigin.y - dc.eyePoint.y,
                    terrainOrigin.z - dc.eyePoint.z,
                )
                program.loadModelMatrix(modelMatrix)
            }
            // Terrain relief rides this pass (the rasterized geometry is the terrain mesh);
            // no isReady gate - relief is cascade-independent.
            val reliefActive = shadowState != null && !dc.isPickMode && shadowState.terrainLambert > 0f
            program.loadTerrainRelief(if (reliefActive) shadowState.terrainLambert else 0f, shadowState?.lightDirection)
            if (reliefActive && terrain.useVertexNormalAttrib(dc, 4 /*vertexNormal*/)) dc.gl.enableVertexAttribArray(4)

            // Draw the terrain as triangles.
            terrain.drawTriangles(dc)
        } finally {
            // Reset so subsequent shape draws with this shared program stay unshaded.
            program.loadTerrainRelief(0f, null)
            dc.gl.disableVertexAttribArray(4)
            // Unbind color attachment texture to avoid feedback loop
            dc.defaultTexture.bindTexture(dc)
        }
    }
}