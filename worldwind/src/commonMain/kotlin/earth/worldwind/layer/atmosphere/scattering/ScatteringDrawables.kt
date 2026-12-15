package earth.worldwind.layer.atmosphere.scattering

import earth.worldwind.draw.DrawContext
import earth.worldwind.draw.Drawable
import earth.worldwind.geom.Matrix3
import earth.worldwind.geom.Matrix4
import earth.worldwind.geom.Sector
import earth.worldwind.geom.Vec3
import earth.worldwind.render.Texture
import earth.worldwind.render.buffer.BufferObject
import earth.worldwind.util.Pool
import earth.worldwind.util.kgl.*
import kotlin.math.sqrt

/** Draws a frame's share of the tables' precomputation, ahead of everything that reads them. */
internal class DrawableScatteringPrecompute private constructor() : Drawable {
    var tables: ScatteringTables? = null
    private var pool: Pool<DrawableScatteringPrecompute>? = null

    override fun draw(dc: DrawContext) {
        tables?.precompute(dc)
    }

    override fun recycle() {
        tables = null
        pool?.release(this)
        pool = null
    }

    companion object {
        val KEY = DrawableScatteringPrecompute::class

        fun obtain(pool: Pool<DrawableScatteringPrecompute>) =
            (pool.acquire() ?: DrawableScatteringPrecompute()).also { it.pool = pool }
    }
}

/** The eye point and the sun direction of a frame in atmosphere space, shared by the sky and the ground. */
internal class ScatteringView {
    var space: AtmosphereSpace? = null
    /** Direction to the sun in the globe's Cartesian coordinates. */
    val lightDirection = Vec3()
    var exposure = 4f
    /** The eye point of the last [load] in atmosphere space. */
    val cameraPoint = Vec3()
    private val sunDirection = Vec3()

    fun load(dc: DrawContext, program: ScatteringProgram, space: AtmosphereSpace) {
        val e = space.equatorialScale
        val p = space.polarScale
        cameraPoint.set(dc.eyePoint.x * e, dc.eyePoint.y * p, dc.eyePoint.z * e)
        // The sun is far enough that scaling its direction as a displacement is the same as scaling its position.
        sunDirection.set(lightDirection.x * e, lightDirection.y * p, lightDirection.z * e)
        val length = sqrt(sunDirection.x * sunDirection.x + sunDirection.y * sunDirection.y + sunDirection.z * sunDirection.z)
        if (length > 0) sunDirection.set(sunDirection.x / length, sunDirection.y / length, sunDirection.z / length)

        program.loadAtmosphereScale(space)
        program.loadCamera(cameraPoint, sunDirection)
        program.loadExposure(exposure)
    }
}

/** Draws the inside of the sky dome from the scattering tables. */
internal class DrawableScatteringSky private constructor() : Drawable {
    val view = ScatteringView()
    var program: ScatteringSkyProgram? = null
    var tables: ScatteringTables? = null
    var vertexPoints: BufferObject? = null
    var triStripElements: BufferObject? = null
    private var pool: Pool<DrawableScatteringSky>? = null

    override fun recycle() {
        program = null
        tables = null
        vertexPoints = null
        triStripElements = null
        pool?.release(this)
        pool = null
    }

    override fun draw(dc: DrawContext) {
        val program = program ?: return
        val tables = tables ?: return
        val space = view.space ?: return
        val triStripElements = triStripElements ?: return
        if (tables.state != ScatteringTables.State.READY || !program.useProgram(dc)) return
        if (vertexPoints?.bindBuffer(dc) != true || !triStripElements.bindBuffer(dc)) return

        tables.bind(dc, GL_TEXTURE0 + ScatteringProgram.TRANSMITTANCE_UNIT, ScatteringTable.TRANSMITTANCE)
        tables.bind(dc, GL_TEXTURE0 + ScatteringProgram.TABLE_UNIT, ScatteringTable.SCATTERING)
        view.load(dc, program, space)
        program.loadEyePoint(dc.eyePoint)
        program.loadModelviewProjection(dc.modelviewProjection)
        dc.gl.vertexAttribPointer(0 /*vertexPoint*/, 3, GL_FLOAT, false, 0, 0)

        // Draw the inside of the sky without writing to the depth buffer.
        dc.gl.depthMask(false)
        dc.gl.frontFace(GL_CW)
        dc.gl.drawElements(GL_TRIANGLE_STRIP, triStripElements.byteCount / 2, GL_UNSIGNED_SHORT, 0)

        // Restore the default WorldWind OpenGL state.
        dc.gl.depthMask(true)
        dc.gl.frontFace(GL_CCW)
        tables.unbind3D(dc, GL_TEXTURE0 + ScatteringProgram.TABLE_UNIT)
        dc.activeTextureUnit(GL_TEXTURE0)
        // The tables took texture units the shadow cascades are bound to once a frame.
        dc.lastShadowTextureBindStamp = -1L
    }

    companion object {
        val KEY = DrawableScatteringSky::class

        fun obtain(pool: Pool<DrawableScatteringSky>) = (pool.acquire() ?: DrawableScatteringSky()).also { it.pool = pool }
    }
}

/** Draws the atmosphere over the terrain: the light pass multiplied into the imagery, then the haze pass screened over it. */
internal class DrawableScatteringGround private constructor() : Drawable {
    val view = ScatteringView()
    var lightProgram: ScatteringLightProgram? = null
    var hazeProgram: ScatteringHazeProgram? = null
    var tables: ScatteringTables? = null
    var nightTexture: Texture? = null
    /** 1 when the light is the sun at a time of day, 0 for any other light: then nothing dims the ground. */
    var lightStrength = 1f
    /** The least brightness of the imagery on the night side. */
    var nightBrightness = 0f
    private val mvpMatrix = Matrix4()
    private val texCoordMatrix = Matrix3()
    private val fullSphereSector = Sector().setFullSphere()
    private var pool: Pool<DrawableScatteringGround>? = null

    override fun recycle() {
        lightProgram = null
        hazeProgram = null
        tables = null
        nightTexture = null
        pool?.release(this)
        pool = null
    }

    override fun draw(dc: DrawContext) {
        val lightProgram = lightProgram ?: return
        val hazeProgram = hazeProgram ?: return
        val tables = tables ?: return
        val space = view.space ?: return
        if (tables.state != ScatteringTables.State.READY) return

        dc.gl.enableVertexAttribArray(1 /*vertexTexCoord*/)
        tables.bind(dc, GL_TEXTURE0 + ScatteringProgram.TRANSMITTANCE_UNIT, ScatteringTable.TRANSMITTANCE)

        if (lightProgram.useProgram(dc)) {
            tables.bind(dc, GL_TEXTURE0 + ScatteringProgram.TABLE_UNIT, ScatteringTable.IRRADIANCE)
            view.load(dc, lightProgram, space)
            lightProgram.loadLightStrength(lightStrength)
            lightProgram.loadNightBrightness(nightBrightness)
            dc.gl.blendFunc(GL_DST_COLOR, GL_ZERO)
            drawTerrain(dc, lightProgram, null)
        }

        if (hazeProgram.useProgram(dc)) {
            tables.bind(dc, GL_TEXTURE0 + ScatteringProgram.TABLE_UNIT, ScatteringTable.SCATTERING)
            view.load(dc, hazeProgram, space)
            dc.activeTextureUnit(GL_TEXTURE0)
            val nightTexture = nightTexture?.takeIf { it.bindTexture(dc) }
            // prevent "RENDER WARNING: there is no texture bound to unit 0"
            if (nightTexture == null) dc.defaultTexture.bindTexture(dc)
            hazeProgram.loadNightStrength(if (nightTexture != null) 1f else 0f)
            dc.gl.blendFunc(GL_ONE, GL_ONE_MINUS_SRC_COLOR)
            drawTerrain(dc, hazeProgram, nightTexture)
            tables.unbind3D(dc, GL_TEXTURE0 + ScatteringProgram.TABLE_UNIT)
        }

        // Restore the default WorldWind OpenGL state.
        dc.gl.blendFunc(GL_ONE, GL_ONE_MINUS_SRC_ALPHA)
        dc.gl.disableVertexAttribArray(1 /*vertexTexCoord*/)
        dc.activeTextureUnit(GL_TEXTURE0)
        // The tables took texture units the shadow cascades are bound to once a frame.
        dc.lastShadowTextureBindStamp = -1L
    }

    private fun drawTerrain(dc: DrawContext, program: ScatteringGroundProgram, nightTexture: Texture?) {
        for (idx in 0 until dc.drawableTerrainCount) {
            val terrain = dc.getDrawableTerrain(idx)
            if (!terrain.useVertexPointAttrib(dc, 0 /*vertexPoint*/) ||
                !terrain.useVertexTexCoordAttrib(dc, 1 /*vertexTexCoord*/)
            ) continue // vertex buffer failed to bind

            val origin = terrain.vertexOrigin
            program.loadEyeRelativeOrigin(origin.x - dc.eyePoint.x, origin.y - dc.eyePoint.y, origin.z - dc.eyePoint.z)
            mvpMatrix.copy(dc.modelviewProjection)
            mvpMatrix.multiplyByTranslation(origin.x, origin.y, origin.z)
            program.loadModelviewProjection(mvpMatrix)

            if (nightTexture != null) {
                texCoordMatrix.copy(nightTexture.coordTransform)
                texCoordMatrix.multiplyByTileTransform(terrain.sector, fullSphereSector)
                program.loadTexCoordMatrix(texCoordMatrix)
            }
            terrain.drawTriangles(dc)
        }
    }

    companion object {
        val KEY = DrawableScatteringGround::class

        fun obtain(pool: Pool<DrawableScatteringGround>) = (pool.acquire() ?: DrawableScatteringGround()).also { it.pool = pool }
    }
}
