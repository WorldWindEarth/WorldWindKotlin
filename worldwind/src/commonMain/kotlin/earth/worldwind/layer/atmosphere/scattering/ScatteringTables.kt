package earth.worldwind.layer.atmosphere.scattering

import earth.worldwind.draw.DrawContext
import earth.worldwind.layer.atmosphere.scattering.AtmosphereParameters.Companion.IRRADIANCE_HEIGHT
import earth.worldwind.layer.atmosphere.scattering.AtmosphereParameters.Companion.IRRADIANCE_WIDTH
import earth.worldwind.layer.atmosphere.scattering.AtmosphereParameters.Companion.SCATTERING_DEPTH
import earth.worldwind.layer.atmosphere.scattering.AtmosphereParameters.Companion.SCATTERING_HEIGHT
import earth.worldwind.layer.atmosphere.scattering.AtmosphereParameters.Companion.SCATTERING_WIDTH
import earth.worldwind.layer.atmosphere.scattering.AtmosphereParameters.Companion.TRANSMITTANCE_HEIGHT
import earth.worldwind.layer.atmosphere.scattering.AtmosphereParameters.Companion.TRANSMITTANCE_WIDTH
import earth.worldwind.render.RenderResource
import earth.worldwind.util.kgl.*
import kotlin.concurrent.Volatile

/**
 * One draw of the precomputation: [kernel] into [target], added to what the target holds when [isAdditive].
 * [cost] is the share of a frame's budget one layer of it takes.
 */
internal data class ScatteringPass(
    val kernel: ScatteringKernel, val target: ScatteringTable, val order: Int = 0,
    val isAdditive: Boolean = false, val cost: Double = LIGHT_COST
) {
    val layers get() = if (target.is3D) SCATTERING_DEPTH else 1

    companion object {
        /** Layers of the lighter kernels drawn in a frame: 16. */
        const val LIGHT_COST = 1.0 / 16
        /** The scattering density sums 512 directions a texel: 4 layers a frame. */
        const val DENSITY_COST = 1.0 / 4

        /**
         * The reference's precomputation as single-target draws. Each integral is drawn once into a scratch table and
         * a copy adds it to the table it accumulates in: ES 3.0 cannot blend one draw buffer and not another.
         */
        fun plan(scatteringOrders: Int): List<ScatteringPass> = buildList {
            add(ScatteringPass(ScatteringKernel.TRANSMITTANCE, ScatteringTable.TRANSMITTANCE))
            // The irradiance table holds the sky's light only: the sun's is added when the ground is drawn.
            add(ScatteringPass(ScatteringKernel.DIRECT_IRRADIANCE, ScatteringTable.DELTA_IRRADIANCE))
            add(ScatteringPass(ScatteringKernel.SINGLE_RAYLEIGH, ScatteringTable.DELTA_RAYLEIGH))
            add(ScatteringPass(ScatteringKernel.SINGLE_MIE, ScatteringTable.DELTA_MIE))
            add(ScatteringPass(ScatteringKernel.COPY_SINGLE, ScatteringTable.SCATTERING))

            for (order in 2..scatteringOrders) {
                // Reads the irradiance of the order before the last, so it runs before that is replaced.
                add(ScatteringPass(ScatteringKernel.SCATTERING_DENSITY, ScatteringTable.DELTA_DENSITY, order, cost = DENSITY_COST))
                add(ScatteringPass(ScatteringKernel.INDIRECT_IRRADIANCE, ScatteringTable.DELTA_IRRADIANCE, order - 1))
                add(ScatteringPass(ScatteringKernel.COPY_2D, ScatteringTable.IRRADIANCE, isAdditive = true))
                add(ScatteringPass(ScatteringKernel.MULTIPLE_SCATTERING, ScatteringTable.DELTA_MULTIPLE))
                add(ScatteringPass(ScatteringKernel.COPY_MULTIPLE, ScatteringTable.SCATTERING, isAdditive = true))
            }
        }
    }
}

/**
 * The precomputed scattering tables of one atmosphere, and the precomputation that fills them a few layers a frame so
 * no frame stalls. Until [state] is [State.READY] the atmosphere layer draws its analytic atmosphere.
 *
 * Needs 3D textures and rendering to half-float textures (GLES 3 with `EXT_color_buffer_half_float`, WebGL 2 with
 * `EXT_color_buffer_float`, GL 3.3); without them [state] becomes [State.UNSUPPORTED].
 */
internal class ScatteringTables(val parameters: AtmosphereParameters = AtmosphereParameters()) : RenderResource {
    enum class State { PENDING, READY, UNSUPPORTED }

    /** Written by the draw thread, read by the render thread a frame later. */
    @Volatile
    var state = State.PENDING
        private set

    val transmittance get() = textures[ScatteringTable.TRANSMITTANCE.ordinal]
    val irradiance get() = textures[ScatteringTable.IRRADIANCE.ordinal]
    val scattering get() = textures[ScatteringTable.SCATTERING.ordinal]

    private val plan = ScatteringPass.plan(parameters.scatteringOrders)
    private val textures = Array(ScatteringTable.entries.size) { KglTexture.NONE }
    private val programs = arrayOfNulls<ScatteringKernelProgram>(ScatteringKernel.entries.size)
    private var framebuffer = KglFramebuffer.NONE
    private var savedFramebuffer = KglFramebuffer.NONE
    private var contextVersion = -1L
    private var passIndex = 0
    private var layerIndex = 0

    /**
     * Draws the next part of the precomputation, a frame's budget of it, and leaves the GL state as WorldWind expects
     * it. Call on the draw thread while [state] is [State.PENDING].
     */
    fun precompute(dc: DrawContext) {
        if (contextVersion != dc.contextVersion) forgetContext(dc)
        if (state != State.PENDING) return
        if (!dc.gl.supportsTexture3D || !begin(dc)) {
            fail(dc)
            return
        }

        var budget = 1.0
        while (budget > 0 && passIndex < plan.size) {
            val pass = plan[passIndex]
            if (!draw(dc, pass, layerIndex)) {
                end(dc)
                fail(dc)
                return
            }
            budget -= pass.cost
            if (++layerIndex == pass.layers) {
                layerIndex = 0
                passIndex++
            }
        }
        end(dc)

        if (passIndex == plan.size) {
            releaseScratch(dc)
            state = State.READY
        }
    }

    override fun release(dc: DrawContext) {
        for (table in ScatteringTable.entries) deleteTexture(dc, table)
        releaseScratch(dc)
        state = State.PENDING
        passIndex = 0
        layerIndex = 0
    }

    /** Binds [table] to [unit], through the draw context's cache for a 2D texture; the 3D target has none. */
    fun bind(dc: DrawContext, unit: Int, table: ScatteringTable) {
        dc.activeTextureUnit(unit)
        val texture = textures[table.ordinal]
        if (table.is3D) dc.gl.bindTexture(GL_TEXTURE_3D, texture) else dc.bindTexture(texture)
    }

    /** Leaves no 3D texture on [unit], so no later program finds one under a 2D sampler. */
    fun unbind3D(dc: DrawContext, unit: Int) {
        dc.activeTextureUnit(unit)
        dc.gl.bindTexture(GL_TEXTURE_3D, KglTexture.NONE)
    }

    /** A new GL context holds none of the old one's objects: start over without deleting anything. */
    private fun forgetContext(dc: DrawContext) {
        contextVersion = dc.contextVersion
        textures.fill(KglTexture.NONE)
        programs.fill(null)
        framebuffer = KglFramebuffer.NONE
        state = State.PENDING
        passIndex = 0
        layerIndex = 0
    }

    /** Creates what is missing and sets the state every pass draws with; false when the device cannot draw them. */
    private fun begin(dc: DrawContext): Boolean {
        val gl = dc.gl
        dc.activeTextureUnit(GL_TEXTURE0)
        for (table in ScatteringTable.entries) {
            if (!textures[table.ordinal].isValid()) textures[table.ordinal] = createTexture(dc, table)
        }
        if (!framebuffer.isValid()) framebuffer = gl.createFramebuffer()

        savedFramebuffer = dc.currentFramebuffer
        dc.bindFramebuffer(framebuffer)
        gl.framebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, transmittance, 0)
        if (gl.checkFramebufferStatus(GL_FRAMEBUFFER) != GL_FRAMEBUFFER_COMPLETE) {
            end(dc)
            return false
        }

        // New texture storage is undefined, and the sky's irradiance is accumulated from nothing.
        if (passIndex == 0 && layerIndex == 0) {
            gl.framebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, irradiance, 0)
            gl.clearColor(0f, 0f, 0f, 0f)
            gl.clear(GL_COLOR_BUFFER_BIT)
        }

        gl.disable(GL_DEPTH_TEST)
        gl.depthMask(false)
        gl.blendFunc(GL_ONE, GL_ONE)
        if (!dc.unitSquareBuffer.bindBuffer(dc)) {
            end(dc)
            return false
        }
        gl.vertexAttribPointer(0 /*vertexPoint*/, 2, GL_FLOAT, false, 0, 0)
        return true
    }

    private fun draw(dc: DrawContext, pass: ScatteringPass, layer: Int): Boolean {
        val gl = dc.gl
        val program = programs[pass.kernel.ordinal]
            ?: ScatteringKernelProgram(pass.kernel, parameters).also { programs[pass.kernel.ordinal] = it }
        if (!program.useProgram(dc)) return false

        pass.kernel.inputs.forEachIndexed { unit, table -> bind(dc, GL_TEXTURE0 + unit, table) }
        program.loadLayer(layer)
        program.loadOrder(pass.order)

        val target = textures[pass.target.ordinal]
        if (pass.target.is3D) {
            gl.framebufferTextureLayer(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, target, 0, layer)
            gl.viewport(0, 0, SCATTERING_WIDTH, SCATTERING_HEIGHT)
        } else {
            gl.framebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, target, 0)
            gl.viewport(0, 0, width(pass.target), height(pass.target))
        }
        if (pass.isAdditive) gl.enable(GL_BLEND) else gl.disable(GL_BLEND)
        gl.drawArrays(GL_TRIANGLE_STRIP, 0, 4)

        pass.kernel.inputs.forEachIndexed { unit, table -> if (table.is3D) unbind3D(dc, GL_TEXTURE0 + unit) }
        return true
    }

    /** Restores the default WorldWind OpenGL state, which is set once a context and not once a frame. */
    private fun end(dc: DrawContext) {
        val gl = dc.gl
        gl.framebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, KglTexture.NONE, 0)
        dc.bindFramebuffer(savedFramebuffer)
        gl.viewport(dc.viewport.x, dc.viewport.y, dc.viewport.width, dc.viewport.height)
        gl.enable(GL_BLEND)
        gl.blendFunc(GL_ONE, GL_ONE_MINUS_SRC_ALPHA)
        gl.enable(GL_DEPTH_TEST)
        gl.depthMask(true)
        dc.activeTextureUnit(GL_TEXTURE0)
    }

    private fun fail(dc: DrawContext) {
        release(dc)
        state = State.UNSUPPORTED
    }

    private fun releaseScratch(dc: DrawContext) {
        for (table in ScatteringTable.entries) if (table.isScratch) deleteTexture(dc, table)
        for (i in programs.indices) {
            programs[i]?.release(dc)
            programs[i] = null
        }
        if (framebuffer.isValid()) dc.gl.deleteFramebuffer(framebuffer)
        framebuffer = KglFramebuffer.NONE
    }

    private fun deleteTexture(dc: DrawContext, table: ScatteringTable) {
        val texture = textures[table.ordinal]
        if (!texture.isValid()) return
        dc.gl.deleteTexture(texture)
        dc.textureDeleted(texture)
        textures[table.ordinal] = KglTexture.NONE
    }

    /** RGBA16F: the float format every GLES 3 device that renders to floats at all can render to. */
    private fun createTexture(dc: DrawContext, table: ScatteringTable): KglTexture {
        val gl = dc.gl
        val texture = gl.createTexture()
        val target = if (table.is3D) GL_TEXTURE_3D else GL_TEXTURE_2D
        if (table.is3D) {
            gl.bindTexture(GL_TEXTURE_3D, texture)
            gl.texImage3D(
                GL_TEXTURE_3D, 0, GL_RGBA16F, SCATTERING_WIDTH, SCATTERING_HEIGHT, SCATTERING_DEPTH, 0,
                GL_RGBA, GL_HALF_FLOAT, null as ByteArray?
            )
            gl.texParameteri(GL_TEXTURE_3D, GL_TEXTURE_WRAP_R, GL_CLAMP_TO_EDGE)
        } else {
            dc.bindTexture(texture)
            gl.texImage2D(
                GL_TEXTURE_2D, 0, GL_RGBA16F, width(table), height(table), 0, GL_RGBA, GL_HALF_FLOAT, null as ByteArray?
            )
        }
        gl.texParameteri(target, GL_TEXTURE_MIN_FILTER, GL_LINEAR)
        gl.texParameteri(target, GL_TEXTURE_MAG_FILTER, GL_LINEAR)
        gl.texParameteri(target, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE)
        gl.texParameteri(target, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE)
        if (table.is3D) gl.bindTexture(GL_TEXTURE_3D, KglTexture.NONE)
        return texture
    }

    private fun width(table: ScatteringTable) = if (table == ScatteringTable.TRANSMITTANCE) TRANSMITTANCE_WIDTH else IRRADIANCE_WIDTH

    private fun height(table: ScatteringTable) = if (table == ScatteringTable.TRANSMITTANCE) TRANSMITTANCE_HEIGHT else IRRADIANCE_HEIGHT

    companion object {
        val KEY = ScatteringTables::class
        /** What the three kept tables take, for the resource cache: the scattering table is nearly all of it. */
        const val BYTE_COUNT = SCATTERING_WIDTH * SCATTERING_HEIGHT * SCATTERING_DEPTH * 8 +
            (TRANSMITTANCE_WIDTH * TRANSMITTANCE_HEIGHT + IRRADIANCE_WIDTH * IRRADIANCE_HEIGHT) * 8
    }
}
