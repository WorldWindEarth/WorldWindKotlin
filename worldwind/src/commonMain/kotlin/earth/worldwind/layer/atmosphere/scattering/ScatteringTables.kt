package earth.worldwind.layer.atmosphere.scattering

import earth.worldwind.draw.DrawContext
import earth.worldwind.layer.atmosphere.scattering.AtmosphereParameters.Companion.IRRADIANCE_HEIGHT
import earth.worldwind.layer.atmosphere.scattering.AtmosphereParameters.Companion.IRRADIANCE_WIDTH
import earth.worldwind.layer.atmosphere.scattering.AtmosphereParameters.Companion.SCATTERING_DEPTH
import earth.worldwind.layer.atmosphere.scattering.AtmosphereParameters.Companion.SCATTERING_HEIGHT
import earth.worldwind.layer.atmosphere.scattering.AtmosphereParameters.Companion.SCATTERING_WIDTH
import earth.worldwind.layer.atmosphere.scattering.AtmosphereParameters.Companion.TRANSMITTANCE_HEIGHT
import earth.worldwind.layer.atmosphere.scattering.AtmosphereParameters.Companion.TRANSMITTANCE_WIDTH
import earth.worldwind.render.RenderContext
import earth.worldwind.render.RenderResource
import earth.worldwind.util.kgl.*
import kotlin.concurrent.Volatile
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeSource

/**
 * One pass of the precomputation: [kernel] into [target], added to what the target holds when [isAdditive]. A layer
 * is drawn in [strips] bands of rows, each one step; [cost] is the share of a frame's budget a step takes.
 */
internal data class ScatteringPass(
    val kernel: ScatteringKernel, val target: ScatteringTable, val order: Int = 0,
    val isAdditive: Boolean = false, val strips: Int = 1, val cost: Double = LIGHT_COST
) {
    val layers get() = if (target.is3D) SCATTERING_DEPTH else 1
    val steps get() = layers * strips

    companion object {
        /** Layers of the lighter kernels drawn in a frame: 16. */
        const val LIGHT_COST = 1.0 / 16
        /** The scattering density sums 192 directions a texel: a layer in 8 bands, 8 layers a frame at most. */
        const val DENSITY_STRIPS = 8
        const val DENSITY_COST = 1.0 / (8 * DENSITY_STRIPS)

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
                add(ScatteringPass(ScatteringKernel.SCATTERING_DENSITY, ScatteringTable.DELTA_DENSITY, order, strips = DENSITY_STRIPS, cost = DENSITY_COST))
                add(ScatteringPass(ScatteringKernel.INDIRECT_IRRADIANCE, ScatteringTable.DELTA_IRRADIANCE, order - 1))
                add(ScatteringPass(ScatteringKernel.COPY_2D, ScatteringTable.IRRADIANCE, isAdditive = true))
                add(ScatteringPass(ScatteringKernel.MULTIPLE_SCATTERING, ScatteringTable.DELTA_MULTIPLE))
                add(ScatteringPass(ScatteringKernel.COPY_MULTIPLE, ScatteringTable.SCATTERING, isAdditive = true))
            }
        }
    }
}

/**
 * The precomputed scattering tables of one atmosphere, and the precomputation that fills them a few steps a frame so
 * no frame stalls: a frame stops at [TIME_BUDGET], or at its count of steps where the driver does not wait in
 * `finish`. Until [state] is [State.READY] the atmosphere layer draws its analytic atmosphere.
 *
 * Windows that share a resource cache share the tables. The first to draw computes them: a framebuffer belongs to one
 * context, and the others draw the analytic atmosphere until it is done.
 *
 * Needs 3D textures and rendering to half-float textures (GLES 3 with `EXT_color_buffer_half_float`, WebGL 2 with
 * `EXT_color_buffer_float`, GL 3.3); without them [state] becomes [State.UNSUPPORTED].
 */
internal class ScatteringTables(
    val parameters: AtmosphereParameters = AtmosphereParameters(), private val timeSource: TimeSource = TimeSource.Monotonic
) : RenderResource {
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
    private val window = ComputingWindow()
    private var passIndex = 0
    private var stepIndex = 0

    /**
     * Draws the next part of the precomputation, a frame's budget of it, and leaves the GL state as WorldWind expects
     * it. Call on the draw thread while [state] is [State.PENDING].
     */
    fun precompute(dc: DrawContext) {
        if (state != State.PENDING || !window.claim(dc) { framebuffer = KglFramebuffer.NONE }) return
        if (!dc.gl.supportsTexture3D || !begin(dc)) {
            fail(dc)
            return
        }

        val start = timeSource.markNow()
        var budget = 1.0
        do {
            val pass = plan[passIndex]
            if (!draw(dc, pass, stepIndex)) {
                end(dc)
                fail(dc)
                return
            }
            dc.gl.finish() // so the time taken is the GPU's, not that of queueing the draw
            budget -= pass.cost
            if (++stepIndex == pass.steps) {
                stepIndex = 0
                passIndex++
            }
        } while (budget > 0 && passIndex < plan.size && start.elapsedNow() < TIME_BUDGET)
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
        window.clear()
        passIndex = 0
        stepIndex = 0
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
        if (passIndex == 0 && stepIndex == 0) {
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

    private fun draw(dc: DrawContext, pass: ScatteringPass, step: Int): Boolean {
        val gl = dc.gl
        val layer = step / pass.strips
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
        if (pass.strips > 1) {
            val rows = SCATTERING_HEIGHT / pass.strips
            gl.enable(GL_SCISSOR_TEST)
            gl.scissor(0, step % pass.strips * rows, SCATTERING_WIDTH, rows)
        }
        gl.drawArrays(GL_TRIANGLE_STRIP, 0, 4)
        if (pass.strips > 1) gl.disable(GL_SCISSOR_TEST)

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
        // The kernels' inputs took texture units the shadow cascades are bound to once a frame.
        dc.lastShadowTextureBindStamp = -1L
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
        // In another window's context the name is not this framebuffer, and may be one of that window's own.
        if (framebuffer.isValid() && window.isHeldBy(dc)) dc.gl.deleteFramebuffer(framebuffer)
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

        /**
         * The tables of [rc]'s resource cache once computed; while they are not, queues the next share of their
         * computation ahead of the frame's other drawables and returns null.
         */
        fun ready(rc: RenderContext): ScatteringTables? {
            val cache = rc.renderResourceCache
            val tables = cache[KEY] as? ScatteringTables ?: ScatteringTables().also { cache.put(KEY, it, BYTE_COUNT) }
            if (tables.state == State.PENDING && !rc.isPickMode) {
                // Once a frame of each window, whichever layers ask: each drawable spends a whole time budget.
                if (!rc.hasUserProperty(KEY)) {
                    rc.putUserProperty(KEY, tables)
                    val drawable = DrawableScatteringPrecompute.obtain(rc.getDrawablePool(DrawableScatteringPrecompute.KEY))
                    drawable.tables = tables
                    rc.offerSurfaceDrawable(drawable, Double.NEGATIVE_INFINITY)
                }
                rc.requestRedraw() // the computation goes on only while frames are drawn
            }
            return tables.takeIf { it.state == State.READY }
        }
        /** The time a frame gives the precomputation; it always draws one step. */
        val TIME_BUDGET = 24.milliseconds
        /** What the three kept tables take, for the resource cache: the scattering table is nearly all of it. */
        const val BYTE_COUNT = SCATTERING_WIDTH * SCATTERING_HEIGHT * SCATTERING_DEPTH * 8 +
            (TRANSMITTANCE_WIDTH * TRANSMITTANCE_HEIGHT + IRRADIANCE_WIDTH * IRRADIANCE_HEIGHT) * 8
    }
}
