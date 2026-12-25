package app.clearview.gl

import android.opengl.GLES30
import androidx.media3.common.VideoFrameProcessingException
import java.nio.ByteBuffer
import java.nio.ByteOrder

private const val FULLSCREEN = """#version 300 es
out vec2 vUv;
void main() {
    vec2 p = vec2(float((gl_VertexID & 1) << 2), float((gl_VertexID & 2) << 1));
    vUv = p * 0.5;
    gl_Position = vec4(p - 1.0, 0.0, 1.0);
}"""

/** A fragment shader drawn over the whole viewport. */
class Shader(fragment: String) {
    private val id = GLES30.glCreateProgram()
    private val locations = HashMap<String, Int>()

    init {
        val v = compile(GLES30.GL_VERTEX_SHADER, FULLSCREEN)
        val f = compile(GLES30.GL_FRAGMENT_SHADER, "#version 300 es\nprecision highp float;\nprecision highp int;\nin vec2 vUv;\nout vec4 oColor;\n$fragment")
        GLES30.glAttachShader(id, v); GLES30.glAttachShader(id, f)
        GLES30.glLinkProgram(id)
        val ok = IntArray(1)
        GLES30.glGetProgramiv(id, GLES30.GL_LINK_STATUS, ok, 0)
        if (ok[0] == 0) throw VideoFrameProcessingException("Shader link failed: " + GLES30.glGetProgramInfoLog(id))
        GLES30.glDeleteShader(v); GLES30.glDeleteShader(f)
    }

    private fun compile(type: Int, source: String): Int {
        val s = GLES30.glCreateShader(type)
        GLES30.glShaderSource(s, source)
        GLES30.glCompileShader(s)
        val ok = IntArray(1)
        GLES30.glGetShaderiv(s, GLES30.GL_COMPILE_STATUS, ok, 0)
        if (ok[0] == 0) throw VideoFrameProcessingException("Shader compile failed: " + GLES30.glGetShaderInfoLog(s))
        return s
    }

    private fun loc(name: String) = locations.getOrPut(name) { GLES30.glGetUniformLocation(id, name) }

    fun use() = apply { GLES30.glUseProgram(id) }
    fun set(name: String, v: Float) = apply { GLES30.glUniform1f(loc(name), v) }
    fun set(name: String, x: Float, y: Float) = apply { GLES30.glUniform2f(loc(name), x, y) }
    fun set(name: String, v: Int) = apply { GLES30.glUniform1i(loc(name), v) }
    fun set(name: String, x: Int, y: Int) = apply { GLES30.glUniform2i(loc(name), x, y) }
    fun texture(name: String, tex: Int, unit: Int) = apply {
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0 + unit)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, tex)
        GLES30.glUniform1i(loc(name), unit)
    }

    fun draw() {
        // Media3's own programs leave client-side vertex arrays enabled; this one needs none.
        for (i in 0..3) GLES30.glDisableVertexAttribArray(i)
        GLES30.glDrawArrays(GLES30.GL_TRIANGLES, 0, 3)
        checkGl()
    }

    fun release() = GLES30.glDeleteProgram(id)
}

/** An 8-bit texture that can be drawn into and read back. */
class Canvas(val width: Int, val height: Int) {
    val texture: Int
    private val fbo: Int
    private var pixels: ByteBuffer? = null

    init {
        val a = IntArray(1)
        GLES30.glGenTextures(1, a, 0); texture = a[0]
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, texture)
        parameters(GLES30.GL_LINEAR)
        GLES30.glTexStorage2D(GLES30.GL_TEXTURE_2D, 1, GLES30.GL_RGBA8, width, height)
        GLES30.glGenFramebuffers(1, a, 0); fbo = a[0]
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fbo)
        GLES30.glFramebufferTexture2D(GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0, GLES30.GL_TEXTURE_2D, texture, 0)
        if (GLES30.glCheckFramebufferStatus(GLES30.GL_FRAMEBUFFER) != GLES30.GL_FRAMEBUFFER_COMPLETE)
            throw VideoFrameProcessingException("Cannot allocate a ${width}x$height frame buffer")
        checkGl()
    }

    fun target() {
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fbo)
        GLES30.glViewport(0, 0, width, height)
    }

    /** RGBA rows starting at y = 0. */
    fun read(into: ByteArray) {
        val b = pixels ?: ByteBuffer.allocateDirect(width * height * 4).order(ByteOrder.nativeOrder()).also { pixels = it }
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fbo)
        GLES30.glPixelStorei(GLES30.GL_PACK_ALIGNMENT, 4)
        b.rewind()
        GLES30.glReadPixels(0, 0, width, height, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, b)
        checkGl()
        b.rewind()
        b.get(into)
    }

    fun release() {
        GLES30.glDeleteFramebuffers(1, intArrayOf(fbo), 0)
        GLES30.glDeleteTextures(1, intArrayOf(texture), 0)
    }
}

/** A float RGB texture holding raw network output; read it with texelFetch. */
class FloatTexture(private val width: Int, private val height: Int) {
    val id: Int

    init {
        val a = IntArray(1)
        GLES30.glGenTextures(1, a, 0); id = a[0]
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, id)
        parameters(GLES30.GL_NEAREST)
        GLES30.glTexStorage2D(GLES30.GL_TEXTURE_2D, 1, GLES30.GL_RGB32F, width, height)
        checkGl()
    }

    fun upload(data: ByteBuffer) {
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, id)
        GLES30.glPixelStorei(GLES30.GL_UNPACK_ALIGNMENT, 4)
        GLES30.glTexSubImage2D(GLES30.GL_TEXTURE_2D, 0, 0, 0, width, height, GLES30.GL_RGB, GLES30.GL_FLOAT, data)
        checkGl()
    }

    fun release() = GLES30.glDeleteTextures(1, intArrayOf(id), 0)
}

/** Runs [block], then points drawing back at whatever frame buffer was active before. */
inline fun preservingTarget(block: () -> Unit) {
    val s = IntArray(5)
    GLES30.glGetIntegerv(GLES30.GL_FRAMEBUFFER_BINDING, s, 0)
    GLES30.glGetIntegerv(GLES30.GL_VIEWPORT, s, 1)
    block()
    GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, s[0])
    GLES30.glViewport(s[1], s[2], s[3], s[4])
}

fun maxTextureSize() = IntArray(1).also { GLES30.glGetIntegerv(GLES30.GL_MAX_TEXTURE_SIZE, it, 0) }[0]

private fun parameters(filter: Int) {
    GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, filter)
    GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, filter)
    GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
    GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
}

fun checkGl() {
    val e = GLES30.glGetError()
    if (e != GLES30.GL_NO_ERROR) throw VideoFrameProcessingException("OpenGL error 0x${Integer.toHexString(e)}")
}
