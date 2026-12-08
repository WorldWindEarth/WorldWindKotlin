package earth.worldwind.util.kgl

import com.jogamp.opengl.GL3ES3
import java.nio.ByteBuffer
import java.nio.FloatBuffer
import java.nio.IntBuffer
import java.nio.ShortBuffer

const val GL_PROGRAM_POINT_SIZE = 0x8642
const val GL_POINT_SPRITE = 0x8861

class JoglKgl(private val gl: GL3ES3) : Kgl {
    private val arrI = IntArray(16)
    private val arrF = FloatArray(16)

    override val hasMaliOOMBug = false
    // GL4ES3 forces a GL 4.0+ context on every JOGL host, so 330 core is always available.
    // macOS additionally requires it (Core profile rejects #version 120 outright). Legacy
    // GLSL 1.20 sources are translated at [shaderSource] time so they keep working under 330.
    override val glslVersion = "#version 330 core\n"

    override fun getParameteri(pname: Int): Int {
        gl.glGetIntegerv(pname, arrI, 0)
        return arrI[0]
    }

    override fun getParameterf(pname: Int): Float {
        gl.glGetFloatv(pname, arrF, 0)
        return arrF[0]
    }

    override fun getParameteriv(pname: Int): IntArray {
        gl.glGetIntegerv(pname, arrI, 0)
        return arrI
    }

    override fun getParameterfv(pname: Int): FloatArray {
        gl.glGetFloatv(pname, arrF, 0)
        return arrF
    }

    override fun createShader(type: Int) = KglShader(gl.glCreateShader(type))

    override fun shaderSource(shader: KglShader, source: String) {
        val translated = translateLegacyGlsl(shader, source)
        // JOGL forwards the Java String as UTF-8 bytes to glShaderSource's `length` array,
        // which the GL driver interprets as a BYTE count. Using `length` (UTF-16 code units)
        // truncates the tail of any source containing non-ASCII characters.
        arrI[0] = translated.encodeToByteArray().size
        gl.glShaderSource(shader.id, 1, arrayOf(translated), IntBuffer.wrap(arrI))
    }

    // Rewrite GLSL 1.20 syntax in-place so it compiles under #version 330 core. Mapping:
    //   attribute      -> in
    //   varying        -> out (vertex) / in (fragment)
    //   texture2D      -> texture
    //   textureCube    -> texture
    //   gl_FragColor   -> custom `out vec4` declared right after the #version line
    // Each replacement uses a trailing-space/open-paren anchor so identifiers like
    // `attributeFoo` aren't touched. Idempotent for shaders that already use modern
    // syntax (replacements simply find no matches).
    private fun translateLegacyGlsl(shader: KglShader, source: String): String {
        gl.glGetShaderiv(shader.id, GL_SHADER_TYPE, arrI, 0)
        val isVertex = arrI[0] == GL_VERTEX_SHADER
        var s = source
            .replace("attribute ", "in ")
            // Order matters: `texture2DProj(` must rewrite before `texture2D(` so the longer
            // legacy name routes to the modern projective overload, not to plain `texture(`.
            .replace("texture2DProj(", "textureProj(")
            .replace("textureCubeProj(", "textureProj(")
            .replace("texture2D(", "texture(")
            .replace("textureCube(", "texture(")
        s = if (isVertex) s.replace("varying ", "out ") else s.replace("varying ", "in ")
        if (!isVertex && "gl_FragColor" in s) {
            // Skip the version line and any leading #extension / blank lines — Core 330
            // requires #extension directives before any non-preprocessor token, so the
            // `out` declaration must come after them.
            var insertAt = s.indexOf('\n') + 1
            while (insertAt < s.length) {
                val lineEnd = s.indexOf('\n', insertAt).let { if (it < 0) s.length else it }
                val line = s.substring(insertAt, lineEnd).trimStart()
                if (line.isEmpty() || line.startsWith("#extension")) {
                    insertAt = if (lineEnd < s.length) lineEnd + 1 else s.length
                } else break
            }
            s = s.substring(0, insertAt) + "out vec4 _wwFragColor;\n" + s.substring(insertAt)
            s = s.replace("gl_FragColor", "_wwFragColor")
        }
        return s
    }

    override fun compileShader(shader: KglShader) = gl.glCompileShader(shader.id)

    override fun deleteShader(shader: KglShader) = gl.glDeleteShader(shader.id)

    override fun getShaderParameteri(shader: KglShader, pname: Int): Int {
        gl.glGetShaderiv(shader.id, pname, arrI, 0)
        return arrI[0]
    }

    override fun getProgramInfoLog(program: KglProgram): String {
        val bufSize = 1024
        val buffer = ByteArray(bufSize)
        gl.glGetProgramInfoLog(program.id, bufSize, arrI, 0, buffer, 0)
        return buffer.decodeToString(0, arrI[0])
    }

    override fun getShaderInfoLog(shader: KglShader): String {
        val bufSize = 1024
        val buffer = ByteArray(bufSize)
        gl.glGetShaderInfoLog(shader.id, bufSize, arrI, 0, buffer, 0)
        return buffer.decodeToString(0, arrI[0])
    }

    override fun createProgram() = KglProgram(gl.glCreateProgram())

    override fun deleteProgram(program: KglProgram) = gl.glDeleteShader(program.id)

    override fun attachShader(program: KglProgram, shader: KglShader) = gl.glAttachShader(program.id, shader.id)

    override fun linkProgram(program: KglProgram) = gl.glLinkProgram(program.id)

    override fun useProgram(program: KglProgram) = gl.glUseProgram(program.id)

    override fun getProgramParameteri(program: KglProgram, pname: Int): Int {
        gl.glGetProgramiv(program.id, pname, arrI, 0)
        return arrI[0]
    }

    override fun getUniformLocation(program: KglProgram, name: String) =
        KglUniformLocation(gl.glGetUniformLocation(program.id, name))

    override fun bindAttribLocation(program: KglProgram, index: Int, name: String) =
        gl.glBindAttribLocation(program.id, index, name)

    override fun createBuffer(): KglBuffer {
        gl.glGenBuffers(1, arrI, 0)
        return KglBuffer(arrI[0])
    }

    override fun bindBuffer(target: Int, buffer: KglBuffer) = gl.glBindBuffer(target, buffer.id)

    override fun bufferData(target: Int, size: Int, sourceData: ShortArray?, usage: Int, offset: Int) =
        gl.glBufferData(target, size.toLong(), sourceData?.let { ShortBuffer.wrap(it, offset, sourceData.size - offset) }, usage)

    override fun bufferData(target: Int, size: Int, sourceData: IntArray?, usage: Int, offset: Int) =
        gl.glBufferData(target, size.toLong(), sourceData?.let { IntBuffer.wrap(it, offset, sourceData.size - offset) }, usage)

    override fun bufferData(target: Int, size: Int, sourceData: FloatArray?, usage: Int, offset: Int) =
        gl.glBufferData(target, size.toLong(), sourceData?.let { FloatBuffer.wrap(it, offset, sourceData.size - offset) }, usage)

    override fun bufferData(target: Int, size: Int, sourceData: ByteArray?, usage: Int, offset: Int) =
        gl.glBufferData(target, size.toLong(), sourceData?.let { ByteBuffer.wrap(it, offset, sourceData.size - offset) }, usage)

    override fun bufferData(target: Int, size: Int, usage: Int) =
        gl.glBufferData(target, size.toLong(), null, usage)

    override fun bufferSubData(target: Int, offset: Int, size: Int, sourceData: ShortArray) =
        gl.glBufferSubData(target, offset.toLong(), size.toLong(), ShortBuffer.wrap(sourceData, 0, size / 2))

    override fun bufferSubData(target: Int, offset: Int, size: Int, sourceData: IntArray) =
        gl.glBufferSubData(target, offset.toLong(), size.toLong(), IntBuffer.wrap(sourceData, 0, size / 4))

    override fun bufferSubData(target: Int, offset: Int, size: Int, sourceData: FloatArray) =
        gl.glBufferSubData(target, offset.toLong(), size.toLong(), FloatBuffer.wrap(sourceData, 0, size / 4))

    override fun bufferSubData(target: Int, offset: Int, size: Int, sourceData: ByteArray) =
        gl.glBufferSubData(target, offset.toLong(), size.toLong(), ByteBuffer.wrap(sourceData, 0, size))

    override fun mapAndCopyBufferRange(
        target: Int, offset: Int, length: Int, source: ByteArray, srcOffset: Int, access: Int
    ) {
        // glMapBufferRange returns a ByteBuffer that's a direct view of the GPU-mapped
        // staging memory (or driver-allocated rename memory when INVALIDATE+UNSYNCHRONIZED
        // are set). Falls back to glBufferSubData if mapping fails (driver out of memory,
        // unsupported access bits) — the visible upload result is the same.
        val mapped: ByteBuffer? = gl.glMapBufferRange(target, offset.toLong(), length.toLong(), access)
        if (mapped != null) {
            mapped.put(source, srcOffset, length)
            gl.glUnmapBuffer(target)
        } else {
            gl.glBufferSubData(target, offset.toLong(), length.toLong(),
                ByteBuffer.wrap(source, srcOffset, length))
        }
    }

    override fun deleteBuffer(buffer: KglBuffer) {
        arrI[0] = buffer.id
        gl.glDeleteBuffers(1, arrI, 0)
    }

    override fun vertexAttribPointer(
        location: Int, size: Int, type: Int, normalized: Boolean, stride: Int, offset: Int
    ) = gl.glVertexAttribPointer(location, size, type, normalized, stride, offset.toLong())

    override fun enableVertexAttribArray(location: Int) = gl.glEnableVertexAttribArray(location)

    override fun disableVertexAttribArray(location: Int) = gl.glDisableVertexAttribArray(location)

    override fun enable(cap: Int) = gl.glEnable(cap)

    override fun disable(cap: Int) = gl.glDisable(cap)

    override fun uniform1f(location: KglUniformLocation, f: Float) = gl.glUniform1f(location.id, f)

    override fun uniform1fv(location: KglUniformLocation, count: Int, value: FloatArray, offset: Int) = gl.glUniform1fv(location.id, count, value, offset)

    override fun uniform1i(location: KglUniformLocation, i: Int) = gl.glUniform1i(location.id, i)

    override fun uniform2f(location: KglUniformLocation, x: Float, y: Float) = gl.glUniform2f(location.id, x, y)

    override fun uniform2fv(location: KglUniformLocation, count: Int, value: FloatArray, offset: Int) = gl.glUniform2fv(location.id, count, value, offset)

    override fun uniform2i(location: KglUniformLocation, x: Int, y: Int) = gl.glUniform2i(location.id, x, y)

    override fun uniform3f(location: KglUniformLocation, x: Float, y: Float, z: Float) = gl.glUniform3f(location.id, x, y, z)

    override fun uniform3fv(location: KglUniformLocation, count: Int, value: FloatArray, offset: Int) = gl.glUniform3fv(location.id, count, value, offset)

    override fun uniform3i(location: KglUniformLocation, x: Int, y: Int, z: Int) = gl.glUniform3i(location.id, x, y, z)

    override fun uniform4f(location: KglUniformLocation, x: Float, y: Float, z: Float, w: Float) = gl.glUniform4f(location.id, x, y, z, w)

    override fun uniform4fv(location: KglUniformLocation, count: Int, value: FloatArray, offset: Int) = gl.glUniform4fv(location.id, count, value, offset)

    override fun uniform4i(location: KglUniformLocation, x: Int, y: Int, z: Int, w: Int) = gl.glUniform4i(location.id, x, y, z, w)

    override fun uniformMatrix3fv(location: KglUniformLocation, count: Int, transpose: Boolean, value: FloatArray, offset: Int) =
        gl.glUniformMatrix3fv(location.id, count, transpose, value, offset)

    override fun uniformMatrix4fv(location: KglUniformLocation, count: Int, transpose: Boolean, value: FloatArray, offset: Int) =
        gl.glUniformMatrix4fv(location.id, count, transpose, value, offset)

    override fun lineWidth(width: Float) = gl.glLineWidth(width)

    override fun polygonOffset(factor: Float, units: Float) = gl.glPolygonOffset(factor, units)

    override fun cullFace(mode: Int) = gl.glCullFace(mode)

    override fun frontFace(mode: Int) = gl.glFrontFace(mode)

    override fun depthFunc(func: Int) = gl.glDepthFunc(func)

    override fun depthMask(mask: Boolean) = gl.glDepthMask(mask)

    override fun stencilFunc(func: Int, ref: Int, mask: Int) = gl.glStencilFunc(func, ref, mask)

    override fun stencilOp(fail: Int, zFail: Int, zPass: Int) = gl.glStencilOp(fail, zFail, zPass)

    override fun stencilMask(mask: Int) = gl.glStencilMask(mask)

    override fun clearStencil(s: Int) = gl.glClearStencil(s)

    override fun blendFunc(sFactor: Int, dFactor: Int) = gl.glBlendFunc(sFactor, dFactor)

    override fun blendFuncSeparate(srcRgb: Int, dstRgb: Int, srcAlpha: Int, dstAlpha: Int) =
        gl.glBlendFuncSeparate(srcRgb, dstRgb, srcAlpha, dstAlpha)

    override fun colorMask(r: Boolean, g: Boolean, b: Boolean, a: Boolean) = gl.glColorMask(r, g, b, a)

    override fun viewport(x: Int, y: Int, width: Int, height: Int) = gl.glViewport(x, y, width, height)
    override fun scissor(x: Int, y: Int, width: Int, height: Int) = gl.glScissor(x, y, width, height)

    override fun clear(mask: Int) = gl.glClear(mask)

    override fun clearColor(r: Float, g: Float, b: Float, a: Float) = gl.glClearColor(r, g, b, a)

    override fun createTexture(): KglTexture {
        gl.glGenTextures(1, arrI, 0)
        return KglTexture(arrI[0])
    }

    override fun deleteTexture(texture: KglTexture) {
        arrI[0] = texture.id
        gl.glDeleteTextures(1, arrI, 0)
    }

    override fun texImage2D(
        target: Int, level: Int, internalFormat: Int, width: Int, height: Int, border: Int, format: Int, type: Int, buffer: ByteArray?
    ) = gl.glTexImage2D(target, level, internalFormat, width, height, border, format, type, buffer?.let { ByteBuffer.wrap(it) })

    override fun texImage2D(
        target: Int, level: Int, internalFormat: Int, width: Int, height: Int, border: Int, format: Int, type: Int, buffer: FloatArray?
    ) = gl.glTexImage2D(target, level, internalFormat, width, height, border, format, type, buffer?.let { FloatBuffer.wrap(it) })

    override fun texSubImage2D(
        target: Int, level: Int, xoffset: Int, yoffset: Int, width: Int, height: Int, format: Int, type: Int, buffer: ByteArray?
    ) = gl.glTexSubImage2D(target, level, xoffset, yoffset, width, height, format, type, buffer?.let { ByteBuffer.wrap(it) })

    override fun texSubImage2D(
        target: Int, level: Int, xoffset: Int, yoffset: Int, width: Int, height: Int, format: Int, type: Int, offset: Int
    ) = gl.glTexSubImage2D(target, level, xoffset, yoffset, width, height, format, type, offset.toLong())

    override fun activeTexture(texture: Int) = gl.glActiveTexture(texture)

    override fun bindTexture(target: Int, texture: KglTexture) = gl.glBindTexture(target, texture.id)

    override fun generateMipmap(target: Int) = gl.glGenerateMipmap(target)

    override fun texParameteri(target: Int, pname: Int, value: Int) = gl.glTexParameteri(target, pname, value)

    override fun drawArrays(mode: Int, first: Int, count: Int) = gl.glDrawArrays(mode, first, count)

    override fun drawElements(mode: Int, count: Int, type: Int, offset: Int) = gl.glDrawElements(mode, count, type, offset.toLong())

    override fun getError() = gl.glGetError()

    override fun finish() = gl.glFinish()

    override fun bindFramebuffer(target: Int, framebuffer: KglFramebuffer) = gl.glBindFramebuffer(target, framebuffer.id)

    override fun createFramebuffer(): KglFramebuffer {
        gl.glGenFramebuffers(1, arrI, 0)
        return KglFramebuffer(arrI[0])
    }

    override fun deleteFramebuffer(framebuffer: KglFramebuffer) {
        arrI[0] = framebuffer.id
        gl.glDeleteFramebuffers(1, arrI, 0)
    }

    override fun checkFramebufferStatus(target: Int) = gl.glCheckFramebufferStatus(target)

    override fun framebufferTexture2D(target: Int, attachment: Int, textarget: Int, texture: KglTexture, level: Int) =
        gl.glFramebufferTexture2D(target, attachment, textarget, texture.id, level)

    override val supportsTexture3D get() = true
    override fun texImage3D(
        target: Int, level: Int, internalFormat: Int, width: Int, height: Int, depth: Int,
        border: Int, format: Int, type: Int, buffer: ByteArray?
    ) = gl.glTexImage3D(
        target, level, internalFormat, width, height, depth, border, format, type,
        buffer?.let { ByteBuffer.wrap(it) }
    )
    override fun texImage3D(
        target: Int, level: Int, internalFormat: Int, width: Int, height: Int, depth: Int,
        border: Int, format: Int, type: Int, buffer: FloatArray?
    ) = gl.glTexImage3D(
        target, level, internalFormat, width, height, depth, border, format, type,
        buffer?.let { FloatBuffer.wrap(it) }
    )
    override fun texSubImage3D(
        target: Int, level: Int, xoffset: Int, yoffset: Int, zoffset: Int,
        width: Int, height: Int, depth: Int, format: Int, type: Int, buffer: ByteArray?
    ) = gl.glTexSubImage3D(
        target, level, xoffset, yoffset, zoffset, width, height, depth, format, type,
        buffer?.let { ByteBuffer.wrap(it) }
    )
    override fun framebufferTextureLayer(target: Int, attachment: Int, texture: KglTexture, level: Int, layer: Int) =
        gl.glFramebufferTextureLayer(target, attachment, texture.id, level, layer)

    override val supportsMultisampleFBO get() = true
    override val supportsSizedTextureFormats get() = true
    override val supportsHalfFloatColorBuffer get() = true
    override fun createRenderbuffer(): KglRenderbuffer {
        gl.glGenRenderbuffers(1, arrI, 0)
        return KglRenderbuffer(arrI[0])
    }
    override fun deleteRenderbuffer(renderbuffer: KglRenderbuffer) {
        arrI[0] = renderbuffer.id
        gl.glDeleteRenderbuffers(1, arrI, 0)
    }
    override fun bindRenderbuffer(target: Int, renderbuffer: KglRenderbuffer) =
        gl.glBindRenderbuffer(target, renderbuffer.id)
    override fun renderbufferStorageMultisample(target: Int, samples: Int, internalFormat: Int, width: Int, height: Int) =
        gl.glRenderbufferStorageMultisample(target, samples, internalFormat, width, height)
    override fun framebufferRenderbuffer(target: Int, attachment: Int, renderbufferTarget: Int, renderbuffer: KglRenderbuffer) =
        gl.glFramebufferRenderbuffer(target, attachment, renderbufferTarget, renderbuffer.id)
    override fun blitFramebuffer(
        srcX0: Int, srcY0: Int, srcX1: Int, srcY1: Int,
        dstX0: Int, dstY0: Int, dstX1: Int, dstY1: Int,
        mask: Int, filter: Int
    ) = gl.glBlitFramebuffer(srcX0, srcY0, srcX1, srcY1, dstX0, dstY0, dstX1, dstY1, mask, filter)

    override fun readPixels(
        x: Int, y: Int, width: Int, height: Int, format: Int, type: Int, buffer: ByteArray
    ) = gl.glReadPixels(x, y, width, height, format, type, ByteBuffer.wrap(buffer))

    // PBO-target readPixels: long offset overload writes into the bound GL_PIXEL_PACK_BUFFER.
    override fun readPixelsToBuffer(x: Int, y: Int, width: Int, height: Int, format: Int, type: Int, offset: Int) =
        gl.glReadPixels(x, y, width, height, format, type, offset.toLong())

    override fun getBufferSubData(target: Int, srcOffset: Int, dst: ByteArray) {
        // JOGL's GL3ES3 doesn't expose glGetBufferSubData (it lives on the GL3/GL4 surfaces).
        // Map the requested sub-range read-only, copy into the target ByteArray, then unmap -
        // same approach as AndroidKgl for the same reason.
        val mapped: ByteBuffer? = gl.glMapBufferRange(target, srcOffset.toLong(), dst.size.toLong(), GL_MAP_READ_BIT)
        if (mapped != null) {
            mapped.get(dst)
            gl.glUnmapBuffer(target)
        }
    }

    override fun fenceSync() = KglSync(gl.glFenceSync(GL_SYNC_GPU_COMMANDS_COMPLETE, 0))

    override fun isSyncSignalled(sync: KglSync): Boolean {
        if (!sync.isValid()) return false
        val result = gl.glClientWaitSync(sync.id, 0, 0)
        return result == GL_ALREADY_SIGNALED || result == GL_CONDITION_SATISFIED
    }

    override fun deleteSync(sync: KglSync) {
        if (sync.isValid()) gl.glDeleteSync(sync.id)
    }

    override fun pixelStorei(pname: Int, param: Int) = gl.glPixelStorei(pname, param)

    override fun drawBuffers(bufs: IntArray) = gl.glDrawBuffers(bufs.size, bufs, 0)

    override fun readBuffer(src: Int) = gl.glReadBuffer(src)
}

