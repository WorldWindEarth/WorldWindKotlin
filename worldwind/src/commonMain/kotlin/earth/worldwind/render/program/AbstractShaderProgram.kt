package earth.worldwind.render.program

import earth.worldwind.draw.DrawContext
import earth.worldwind.render.RenderResource
import earth.worldwind.render.oit.OitShader
import earth.worldwind.util.Logger.ERROR
import earth.worldwind.util.Logger.logMessage
import earth.worldwind.util.kgl.*

/**
 * Represents an OpenGL shading language (GLSL) shader program and provides methods for identifying and accessing shader
 * variables. Shader programs are configured by calling `setProgramSources` to specify the GLSL vertex
 * shader and fragment shader source code, then made current by calling `useProgram`.
 */
abstract class AbstractShaderProgram: RenderResource {
    companion object {
        protected const val VERTEX_SHADER = 0
        protected const val FRAGMENT_SHADER = 1
    }

    protected abstract var programSources: Array<String>
    protected abstract val attribBindings: Array<String>
    protected lateinit var gl : Kgl
        private set
    /**
     * Indicates the approximate size of the OpenGL resources referenced by this GPU program.
     */
    val programLength get() = programSources.sumOf{str -> str.length}

    /**
     * Indicates the OpenGL program object associated with this GPU program.
     */
    protected var program = KglProgram.NONE
    private var mustBuildProgram = true
    /**
     * True for the order-independent transparency variant of a program: its fragment shader writes the OIT targets
     * ([OitShader]). Set on the instance [createOitVariant] returns, before its first use.
     */
    internal var isOitVariant = false
        private set
    private var oitDepthLocation = KglUniformLocation.NONE
    private var oitDepthStamp = -1L
    /**
     * [DrawContext.oitStampOwner] of the context [oitDepthStamp] counts in: windows sharing a resource cache share this
     * program, and each counts its stamps from 0. The owner, not the context, so a closed window's context is not kept.
     */
    private var oitDepthOwner: Any? = null
    private var oitVariantCache: AbstractShaderProgram? = null

    override fun release(dc: DrawContext) {
        deleteProgram(dc)
        oitVariantCache?.release(dc)
        oitVariantCache = null
    }

    /**
     * A new instance of this program configured as this one is (same class and constructor arguments), whose
     * fragment shader writes premultiplied colour to `gl_FragColor`; null when the program has no OIT variant. Drawn
     * inside the OIT pass instead of this program (see [DrawContext.programFor]).
     */
    protected open fun createOitVariant(): AbstractShaderProgram? = null

    /** The OIT variant of this program, created on first use; null when it has none. */
    internal val oitVariant: AbstractShaderProgram?
        get() = oitVariantCache ?: createOitVariant()?.also {
            it.isOitVariant = true
            oitVariantCache = it
        }

    fun useProgram(dc: DrawContext): Boolean {
        if (mustBuildProgram) {
            // Clear the program's build dirty bit.
            mustBuildProgram = false

            // Remove any existing GLSL program.
            if (program.isValid()) deleteProgram(dc)

            // Compile and link the GLSL program sources.
            buildProgram(dc)

            // An OIT variant is built once: if it fails, the pass cannot draw on this context. Report it unsupported,
            // as OitTargets.ensure does, so the engine stops routing translucent drawables to the pass.
            if (isOitVariant && !program.isValid()) dc.capabilities = dc.capabilities.copy(isOitSupported = false)

            // Free memory, occupied by program sources
            programSources = emptyArray()

            // Give subclasses an opportunity to initialize default GLSL uniform values.
            if (program.isValid()) {
                val currentProgram = dc.currentProgram
                try {
                    dc.useProgram(program)
                    initProgram(dc)
                    if (isOitVariant) oitDepthLocation = gl.getUniformLocation(program, OitShader.DEPTH_UNIFORM)
                } finally {
                    dc.useProgram(currentProgram)
                }
            }
        }
        if (!program.isValid()) return false
        dc.useProgram(program)
        if (isOitVariant && (oitDepthStamp != dc.oitStamp || oitDepthOwner !== dc.oitStampOwner)) {
            oitDepthStamp = dc.oitStamp
            oitDepthOwner = dc.oitStampOwner
            val p = dc.oitDepthParams
            dc.gl.uniform4f(oitDepthLocation, p[0], p[1], p[2], p[3])
        }
        return true
    }

    /**
     * GLSL `#version` directive prepended to both vertex and fragment shader sources at build
     * time. Defaults to [Kgl.glslVersion] (legacy `#version 120` on JOGL, empty elsewhere).
     * Subclasses targeting GLES 3 / WebGL 2 / GL 3.3 core (e.g. shaders that use `texelFetch`
     * or sized float-format texture sampling) override this to return [Kgl.glslVersion3].
     */
    protected open fun glslVersion(dc: DrawContext): String = dc.gl.glslVersion

    protected open fun buildProgram(dc: DrawContext) {
        // The OIT variant's two fragment outputs need GLSL ES 3.00 / GLSL 3.30.
        val version = glslVersion(dc).let { v ->
            val gl3 = dc.gl.glslVersion3
            if (isOitVariant && !v.startsWith(gl3)) gl3 + v.removePrefix(dc.gl.glslVersion) else v
        }
        if (isOitVariant) {
            programSources = arrayOf(programSources[VERTEX_SHADER], OitShader.fragmentSource(programSources[FRAGMENT_SHADER]))
        }
        val vs = dc.gl.createShader(GL_VERTEX_SHADER)
        dc.gl.shaderSource(vs, version + programSources[VERTEX_SHADER])
        dc.gl.compileShader(vs)
        if (dc.gl.getShaderParameteri(vs, GL_COMPILE_STATUS) != GL_TRUE) {
            val msg = dc.gl.getShaderInfoLog(vs)
            dc.gl.deleteShader(vs)
            logMessage(
                ERROR, "ShaderProgram", "buildProgram", "Error compiling GL vertex shader \n$msg"
            )
            return
        }
        val fs = dc.gl.createShader(GL_FRAGMENT_SHADER)
        dc.gl.shaderSource(fs, version + programSources[FRAGMENT_SHADER])
        dc.gl.compileShader(fs)

        if (dc.gl.getShaderParameteri(fs, GL_COMPILE_STATUS) != GL_TRUE) {
            val msg = dc.gl.getShaderInfoLog(fs)
            dc.gl.deleteShader(vs)
            dc.gl.deleteShader(fs)
            logMessage(
                ERROR, "ShaderProgram", "buildProgram", "Error compiling GL fragment shader \n$msg"
            )
            return
        }
        val program = dc.gl.createProgram()
        dc.gl.attachShader(program, vs)
        dc.gl.attachShader(program, fs)
        for (i in attribBindings.indices) dc.gl.bindAttribLocation(program, i, attribBindings[i])
        dc.gl.linkProgram(program)
        dc.gl.deleteShader(vs)
        dc.gl.deleteShader(fs)
        if (dc.gl.getProgramParameteri(program, GL_LINK_STATUS) != GL_TRUE) {
            val msg = dc.gl.getProgramInfoLog(program)
            dc.gl.deleteProgram(program)
            logMessage(ERROR, "ShaderProgram", "buildProgram", "Error linking GL program \n$msg")
            return
        }
        this.program = program
    }

    protected open fun initProgram(dc: DrawContext) { gl = dc.gl }

    protected open fun deleteProgram(dc: DrawContext) {
        if (program.isValid()) {
            dc.gl.deleteProgram(program)
            program = KglProgram.NONE
        }
    }
}