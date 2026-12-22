package earth.worldwind.layer.clouds

import earth.worldwind.draw.DrawContext
import earth.worldwind.draw.Drawable
import earth.worldwind.draw.OVER_CLOUDS_BIT
import earth.worldwind.draw.beginCloudStencil
import earth.worldwind.draw.endCloudStencil
import earth.worldwind.geom.Matrix4
import earth.worldwind.geom.Vec3
import earth.worldwind.layer.atmosphere.scattering.AtmosphereSpace
import earth.worldwind.layer.atmosphere.scattering.ScatteringProgram
import earth.worldwind.layer.atmosphere.scattering.ScatteringTable
import earth.worldwind.layer.atmosphere.scattering.ScatteringTables
import earth.worldwind.layer.atmosphere.scattering.ScatteringView
import earth.worldwind.util.Pool
import earth.worldwind.util.kgl.*

/**
 * Draws the clouds in two parts. At the end of the surface group, [draw] casts their shadows on the terrain, or draws the
 * next part of their noise texture while it is not ready, and clears [OVER_CLOUDS_BIT] for the shapes. After the shapes,
 * [drawComposite] marches the clouds into a target smaller than the viewport and blends it over the frame: whatever drew
 * before and lies behind a cloud is covered then, except where a drawable kept the clouds off ([OVER_CLOUDS_BIT]). The
 * march reads nothing of the frame, so it waits for the composite: every layer then marches into the one target of the
 * window and blends it before the next layer marches into it.
 */
internal class DrawableClouds private constructor() : Drawable {
    val view = ScatteringView()
    var program: CloudProgram? = null
    var terrainProgram: CloudTerrainProgram? = null
    var compositeProgram: CloudCompositeProgram? = null
    /** With [shadowCompositeProgram], or null when the clouds throw no shadows. */
    var shadowProgram: CloudShadowProgram? = null
    var shadowCompositeProgram: CloudShadowCompositeProgram? = null
    var tables: ScatteringTables? = null
    var noise: CloudNoise? = null
    /** Altitudes of the cloud shell in kilometers. */
    var bottom = 0f
    var top = 0f
    var coverage = 0f
    /** Extinction of the densest cloud, per kilometer. */
    var extinction = 0f
    /** The least brightness of the clouds. */
    var nightBrightness = 0f
    /** Whether the sky and the ground behind the clouds have the haze of the scattering tables. */
    var isHazy = true
    var quality = CloudLayer.Quality.MEDIUM
    /** The pixels of the viewport along each axis that share one ray. */
    var downscale = 1
    /** The turn of the globe against the clouds that the wind has carried away. */
    val drift = Matrix4()
    /** Whether [draw] cleared [OVER_CLOUDS_BIT] in this pass of the frame, so [drawComposite] may march and blend. */
    private var isStencilCleared = false
    private val eye = Vec3()
    private val mvpMatrix = Matrix4()
    private val inverseMvpMatrix = Matrix4()
    private var pool: Pool<DrawableClouds>? = null

    override fun recycle() {
        program = null
        terrainProgram = null
        compositeProgram = null
        shadowProgram = null
        shadowCompositeProgram = null
        tables = null
        noise = null
        isStencilCleared = false
        pool?.release(this)
        pool = null
    }

    override fun draw(dc: DrawContext) {
        // A window may draw a frame again: nothing of the pass before counts.
        isStencilCleared = false
        if (program == null || compositeProgram == null) return
        val terrainProgram = terrainProgram ?: return
        val tables = tables ?: return
        val noise = noise ?: return
        val space = view.space ?: return
        if (tables.state != ScatteringTables.State.READY) return
        if (!noise.isReady) {
            noise.generate(dc)
            return
        }
        val target = obtainTarget(dc) ?: return
        // The depth drawn for the shadows serves the march, unless another layer draws into the target in between.
        target.terrainDepthOwner = null
        if (shadowProgram != null && drawTerrainDepth(dc, terrainProgram, target)) {
            target.terrainDepthOwner = this
            if (castShadows(dc, tables, noise, space, target)) compositeShadows(dc, target)
            // The tables and the target took texture units the shadow cascades are bound to once a frame.
            dc.lastShadowTextureBindStamp = -1L
        }
        // The shapes that follow keep the clouds off the pixels they win, or give them back (see CloudStencil).
        dc.beginCloudStencil()
        isStencilCleared = true
    }

    /** The target of the viewport's size divided by [downscale], or null for an empty viewport. */
    private fun obtainTarget(dc: DrawContext): CloudTarget? {
        if (dc.viewport.width <= 0 || dc.viewport.height <= 0) return null
        val width = (dc.viewport.width + downscale - 1) / downscale
        val height = (dc.viewport.height + downscale - 1) / downscale
        return CloudTarget.obtain(dc, width, height)
    }

    private fun drawTerrainDepth(dc: DrawContext, program: CloudTerrainProgram, target: CloudTarget): Boolean {
        if (!program.useProgram(dc)) return false
        val framebuffer = dc.currentFramebuffer
        if (!target.bindTerrainFramebuffer(dc)) return false

        dc.gl.viewport(0, 0, target.width, target.height)
        dc.gl.clear(GL_DEPTH_BUFFER_BIT)
        drawTerrain(dc, program::loadModelviewProjection)

        // Restore the default WorldWind OpenGL state.
        dc.bindFramebuffer(framebuffer)
        dc.gl.viewport(dc.viewport.x, dc.viewport.y, dc.viewport.width, dc.viewport.height)
        return true
    }

    private inline fun drawTerrain(dc: DrawContext, loadModelviewProjection: (Matrix4) -> Unit) {
        for (idx in 0 until dc.drawableTerrainCount) {
            val terrain = dc.getDrawableTerrain(idx)
            if (!terrain.useVertexPointAttrib(dc, 0 /*vertexPoint*/)) continue // vertex buffer failed to bind
            val origin = terrain.vertexOrigin
            mvpMatrix.copy(dc.modelviewProjection)
            mvpMatrix.multiplyByTranslation(origin.x, origin.y, origin.z)
            loadModelviewProjection(mvpMatrix)
            terrain.drawTriangles(dc)
        }
    }

    private fun castShadows(
        dc: DrawContext, tables: ScatteringTables, noise: CloudNoise, space: AtmosphereSpace, target: CloudTarget
    ): Boolean {
        val program = shadowProgram ?: return false
        if (dc.drawableTerrainCount == 0 || !program.useProgram(dc) || !dc.unitSquareBuffer.bindBuffer(dc)) return false
        val framebuffer = dc.currentFramebuffer
        if (!target.bindShadowFramebuffer(dc)) return false

        loadClouds(dc, program, tables, noise, space, target)
        dc.gl.viewport(0, 0, target.width, target.height)
        dc.gl.clearColor(0f, 0f, 0f, 0f)
        dc.gl.clear(GL_COLOR_BUFFER_BIT)
        dc.gl.disable(GL_BLEND)
        dc.gl.drawArrays(GL_TRIANGLE_STRIP, 0, 4)

        // Restore the default WorldWind OpenGL state.
        dc.gl.enable(GL_BLEND)
        dc.bindFramebuffer(framebuffer)
        dc.gl.viewport(dc.viewport.x, dc.viewport.y, dc.viewport.width, dc.viewport.height)
        unbindClouds(dc, tables)
        return true
    }

    private fun compositeShadows(dc: DrawContext, target: CloudTarget) {
        val program = shadowCompositeProgram ?: return
        if (!program.useProgram(dc)) return
        dc.activeTextureUnit(GL_TEXTURE0 + CloudShadowCompositeProgram.DEPTH_UNIT)
        if (!target.terrainDepth.bindTexture(dc)) return
        dc.activeTextureUnit(GL_TEXTURE0 + CloudShadowCompositeProgram.SHADOW_UNIT)
        if (!target.shadow.bindTexture(dc)) return
        program.loadViewport(dc.viewport.x, dc.viewport.y, dc.viewport.width, dc.viewport.height)
        drawTerrain(dc, program::loadModelviewProjection)
    }

    private fun march(
        dc: DrawContext, program: CloudProgram, tables: ScatteringTables, noise: CloudNoise, space: AtmosphereSpace,
        target: CloudTarget
    ): Boolean {
        if (!program.useProgram(dc) || !dc.unitSquareBuffer.bindBuffer(dc)) return false
        val framebuffer = dc.currentFramebuffer
        if (!target.bindFramebuffer(dc)) return false

        loadClouds(dc, program, tables, noise, space, target)
        program.loadMarch(quality.steps, quality.shortestStep, quality.growthDistance)
        program.loadNightBrightness(nightBrightness)

        // The target keeps every cloud and its depth as marched: nothing of the frame is in it to blend or test with.
        dc.gl.viewport(0, 0, target.width, target.height)
        dc.gl.clearColor(0f, 0f, 0f, 0f)
        dc.gl.clear(GL_COLOR_BUFFER_BIT or GL_DEPTH_BUFFER_BIT)
        dc.gl.disable(GL_BLEND)
        dc.gl.depthFunc(GL_ALWAYS)
        dc.gl.drawArrays(GL_TRIANGLE_STRIP, 0, 4)

        // Restore the default WorldWind OpenGL state.
        dc.gl.enable(GL_BLEND)
        dc.gl.depthFunc(GL_LEQUAL)
        dc.bindFramebuffer(framebuffer)
        dc.gl.viewport(dc.viewport.x, dc.viewport.y, dc.viewport.width, dc.viewport.height)
        unbindClouds(dc, tables)
        return true
    }

    /** What the march to the eye and the one to the sun both read: the light, the shape of the clouds and the terrain. */
    private fun loadClouds(
        dc: DrawContext, program: CloudProgram, tables: ScatteringTables, noise: CloudNoise, space: AtmosphereSpace,
        target: CloudTarget
    ) {
        // Meters from the eye, so the far plane's corners and the clouds' depths keep their precision in floats.
        mvpMatrix.copy(dc.modelviewProjection)
        mvpMatrix.multiplyByTranslation(dc.eyePoint.x, dc.eyePoint.y, dc.eyePoint.z)
        inverseMvpMatrix.invertMatrix(mvpMatrix)

        noise.bind(dc, GL_TEXTURE0 + CloudProgram.NOISE_UNIT)
        tables.bind(dc, GL_TEXTURE0 + ScatteringProgram.TRANSMITTANCE_UNIT, ScatteringTable.TRANSMITTANCE)
        tables.bind(dc, GL_TEXTURE0 + ScatteringProgram.TABLE_UNIT, ScatteringTable.SCATTERING)
        tables.bind(dc, GL_TEXTURE0 + CloudProgram.IRRADIANCE_UNIT, ScatteringTable.IRRADIANCE)
        dc.activeTextureUnit(GL_TEXTURE0 + CloudProgram.TERRAIN_UNIT)
        target.terrainDepth.bindTexture(dc)
        view.load(dc, program, space)
        program.loadDrift(drift, eye.copy(view.cameraPoint).multiplyByMatrix(drift), tables.parameters.bottomRadius)
        program.loadModelviewProjection(mvpMatrix)
        program.loadInverseModelviewProjection(inverseMvpMatrix)
        program.loadShell(bottom, top)
        program.loadShape(coverage, extinction)
        program.loadHaze(isHazy)
        dc.gl.vertexAttribPointer(0 /*vertexPoint*/, 2, GL_FLOAT, false, 0, 0)
    }

    private fun unbindClouds(dc: DrawContext, tables: ScatteringTables) {
        tables.unbind3D(dc, GL_TEXTURE0 + ScatteringProgram.TABLE_UNIT)
        tables.unbind3D(dc, GL_TEXTURE0 + CloudProgram.NOISE_UNIT)
        dc.activeTextureUnit(GL_TEXTURE0)
    }

    /**
     * Marches the clouds into the target and blends it over the frame, but not over the pixels a drawable marked with
     * [OVER_CLOUDS_BIT] since [draw]. Does nothing when [draw] did not clear the bit in this pass.
     */
    fun drawComposite(dc: DrawContext) {
        dc.endCloudStencil()
        if (!isStencilCleared) return
        isStencilCleared = false
        val program = program ?: return
        val terrainProgram = terrainProgram ?: return
        val compositeProgram = compositeProgram ?: return
        val tables = tables ?: return
        val noise = noise ?: return
        val space = view.space ?: return
        val target = obtainTarget(dc) ?: return
        val hasTerrainDepth = target.terrainDepthOwner === this || drawTerrainDepth(dc, terrainProgram, target)
        target.terrainDepthOwner = null
        if (hasTerrainDepth && march(dc, program, tables, noise, space, target)) {
            dc.gl.enable(GL_STENCIL_TEST)
            dc.gl.stencilFunc(GL_EQUAL, 0, OVER_CLOUDS_BIT)
            dc.gl.stencilMask(0x00)
            composite(dc, compositeProgram, target)
            // Restore the default WorldWind OpenGL state.
            dc.gl.disable(GL_STENCIL_TEST)
            dc.gl.stencilFunc(GL_ALWAYS, 0, 0xFF)
            dc.gl.stencilMask(0xFF)
        }
        // The tables, the target and the composite program took texture units the shadow cascades are bound to.
        dc.lastShadowTextureBindStamp = -1L
    }

    private fun composite(dc: DrawContext, program: CloudCompositeProgram, target: CloudTarget) {
        if (!program.useProgram(dc)) return
        dc.activeTextureUnit(GL_TEXTURE0 + CloudCompositeProgram.DEPTH_UNIT)
        if (!target.depth.bindTexture(dc)) return
        dc.activeTextureUnit(GL_TEXTURE0 + CloudCompositeProgram.COLOR_UNIT)
        if (!target.color.bindTexture(dc)) return
        program.loadTexel(target.width, target.height)
        if (!dc.unitSquareBuffer.bindBuffer(dc)) return
        dc.gl.vertexAttribPointer(0 /*vertexPoint*/, 2, GL_FLOAT, false, 0, 0)

        // Terrain nearer than the clouds hides them; the clouds hide nothing by depth, they blend.
        dc.gl.depthMask(false)
        dc.gl.drawArrays(GL_TRIANGLE_STRIP, 0, 4)

        // Restore the default WorldWind OpenGL state.
        dc.gl.depthMask(true)
    }

    companion object {
        val KEY = DrawableClouds::class

        fun obtain(pool: Pool<DrawableClouds>) = (pool.acquire() ?: DrawableClouds()).also { it.pool = pool }
    }
}
