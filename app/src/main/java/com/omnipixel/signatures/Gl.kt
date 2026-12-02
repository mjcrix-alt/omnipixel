package com.omnipixel.signatures

import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.opengl.GLES30
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer

/** A small EGL/GLES 3.0 context (offscreen pbuffer; optional window surfaces), one per thread. */
internal class Gl(window: Boolean) {
    val display: EGLDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
    val config: EGLConfig
    val context: EGLContext
    private val pbuffer: EGLSurface

    init {
        val v = IntArray(2)
        check(EGL14.eglInitialize(display, v, 0, v, 1)) { "eglInitialize" }
        val attrs = intArrayOf(
            EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, 0x40 /* EGL_OPENGL_ES3_BIT */,
            EGL14.EGL_SURFACE_TYPE, if (window) EGL14.EGL_WINDOW_BIT or EGL14.EGL_PBUFFER_BIT else EGL14.EGL_PBUFFER_BIT,
            EGL14.EGL_NONE)
        val cfgs = arrayOfNulls<EGLConfig>(1); val n = IntArray(1)
        check(EGL14.eglChooseConfig(display, attrs, 0, cfgs, 0, 1, n, 0) && n[0] > 0) { "eglChooseConfig" }
        config = cfgs[0]!!
        context = EGL14.eglCreateContext(display, config, EGL14.EGL_NO_CONTEXT, intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE), 0)
        check(context != EGL14.EGL_NO_CONTEXT) { "eglCreateContext 0x${Integer.toHexString(EGL14.eglGetError())}" }
        pbuffer = EGL14.eglCreatePbufferSurface(display, config, intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE), 0)
        makeCurrent(pbuffer)
    }

    fun makeCurrent(s: EGLSurface = pbuffer) = check(EGL14.eglMakeCurrent(display, s, s, context)) { "eglMakeCurrent 0x${Integer.toHexString(EGL14.eglGetError())}" }
    fun current() = makeCurrent(pbuffer)

    fun release() {
        runCatching {
            EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
            EGL14.eglDestroySurface(display, pbuffer)
            EGL14.eglDestroyContext(display, context)
        }
    }

    companion object {
        val QUAD: FloatBuffer = ByteBuffer.allocateDirect(32).order(ByteOrder.nativeOrder()).asFloatBuffer()
            .apply { put(floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f)); flip() }
        val IDENTITY = FloatArray(16).also { android.opengl.Matrix.setIdentityM(it, 0) }

        fun checkErr(what: String) {
            val e = GLES30.glGetError()
            check(e == GLES30.GL_NO_ERROR) { "$what: GL error 0x${Integer.toHexString(e)}" }
        }
    }
}

/** A linked program with cached uniform locations. */
internal class Prog(vs: String, fs: String) {
    val id: Int
    private val locs = HashMap<String, Int>()

    init {
        fun shader(type: Int, src: String): Int {
            val s = GLES30.glCreateShader(type)
            GLES30.glShaderSource(s, src); GLES30.glCompileShader(s)
            val ok = IntArray(1); GLES30.glGetShaderiv(s, GLES30.GL_COMPILE_STATUS, ok, 0)
            if (ok[0] == 0) { val log = GLES30.glGetShaderInfoLog(s); GLES30.glDeleteShader(s); error("shader: $log") }
            return s
        }
        val v = shader(GLES30.GL_VERTEX_SHADER, vs); val f = shader(GLES30.GL_FRAGMENT_SHADER, fs)
        id = GLES30.glCreateProgram()
        GLES30.glAttachShader(id, v); GLES30.glAttachShader(id, f)
        GLES30.glBindAttribLocation(id, 0, "aPos")
        GLES30.glLinkProgram(id)
        val ok = IntArray(1); GLES30.glGetProgramiv(id, GLES30.GL_LINK_STATUS, ok, 0)
        GLES30.glDeleteShader(v); GLES30.glDeleteShader(f)
        if (ok[0] == 0) error("link: ${GLES30.glGetProgramInfoLog(id)}")
    }

    fun loc(n: String) = locs.getOrPut(n) { GLES30.glGetUniformLocation(id, n) }
    fun use() = GLES30.glUseProgram(id)
    fun f(n: String, v: Float) { loc(n).takeIf { it >= 0 }?.let { GLES30.glUniform1f(it, v) } }
    fun f2(n: String, a: Float, b: Float) { loc(n).takeIf { it >= 0 }?.let { GLES30.glUniform2f(it, a, b) } }
    fun f3(n: String, v: FloatArray) { loc(n).takeIf { it >= 0 }?.let { GLES30.glUniform3f(it, v[0], v[1], v[2]) } }
    fun i(n: String, v: Int) { loc(n).takeIf { it >= 0 }?.let { GLES30.glUniform1i(it, v) } }
    fun u(n: String, v: Int) { loc(n).takeIf { it >= 0 }?.let { GLES30.glUniform1ui(it, v) } }
    fun m4(n: String, m: FloatArray) { loc(n).takeIf { it >= 0 }?.let { GLES30.glUniformMatrix4fv(it, 1, false, m, 0) } }

    /** Draws the full-screen quad (attribute 0). */
    fun draw() {
        GLES30.glEnableVertexAttribArray(0)
        GLES30.glVertexAttribPointer(0, 2, GLES30.GL_FLOAT, false, 0, Gl.QUAD)
        GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
    }

    fun release() = GLES30.glDeleteProgram(id)
}

/** Texture + framebuffer helpers. */
internal object Tex {
    fun new2d(filter: Int = GLES30.GL_LINEAR): Int {
        val t = IntArray(1); GLES30.glGenTextures(1, t, 0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, t[0])
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, filter)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, filter)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
        return t[0]
    }

    /** RGBA16F (or RGBA8) render target texture of w x h. */
    fun target(w: Int, h: Int, half: Boolean): Int {
        val t = new2d()
        if (half) GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA16F, w, h, 0, GLES30.GL_RGBA, GLES30.GL_HALF_FLOAT, null)
        else GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA8, w, h, 0, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, null)
        return t
    }

    fun fbo(tex: Int): Int {
        val f = IntArray(1); GLES30.glGenFramebuffers(1, f, 0)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, f[0])
        GLES30.glFramebufferTexture2D(GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0, GLES30.GL_TEXTURE_2D, tex, 0)
        val st = GLES30.glCheckFramebufferStatus(GLES30.GL_FRAMEBUFFER)
        check(st == GLES30.GL_FRAMEBUFFER_COMPLETE) { "fbo incomplete 0x${Integer.toHexString(st)}" }
        return f[0]
    }

    fun lut3d(look: Look): Int {
        val t = IntArray(1); GLES30.glGenTextures(1, t, 0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, t[0])
        for (p in intArrayOf(GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_TEXTURE_WRAP_R))
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, p, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glPixelStorei(GLES30.GL_UNPACK_ALIGNMENT, 2)
        look.lut.position(0)
        GLES30.glTexImage3D(GLES30.GL_TEXTURE_3D, 0, GLES30.GL_RGB16F, look.lutSize, look.lutSize, look.lutSize, 0,
            GLES30.GL_RGB, GLES30.GL_HALF_FLOAT, look.lut)
        GLES30.glPixelStorei(GLES30.GL_UNPACK_ALIGNMENT, 4)
        Gl.checkErr("lut upload")
        return t[0]
    }

    fun delete(vararg t: Int) { if (t.isNotEmpty()) GLES30.glDeleteTextures(t.size, t, 0) }
    fun deleteFbo(vararg f: Int) { if (f.isNotEmpty()) GLES30.glDeleteFramebuffers(f.size, f, 0) }
}

/** Uniforms of [Shaders.CORE] for a look. [scale] = image short side / 1080. */
internal fun Prog.lookUniforms(look: Look, lutUnit: Int, full: Pair<Float, Float>, scale: Float, seed: Int, still: Boolean,
                                mix: Float = look.fx.strength, fxK: Float = 1f) {
    val fx = look.fx
    i("uLut", lutUnit); f("uLutN", look.lutSize.toFloat()); f("uMix", mix)
    f("uSeedF", (seed and 1023).toFloat())
    f("uGrain", if (still) fx.grain * fxK else 0f)
    f("uGrainScale", fx.grainSize * scale)
    f("uChroma", if (still) fx.chromaNoise * fxK else 0f)
    f("uChromaScale", fx.chromaSize)
    f("uChromaPivot", fx.chromaPivot)
    f("uVig", fx.vignette * fxK); f("uVigRadius", fx.vigRadius); f("uVigSoft", fx.vigSoftness)
    f2("uFull", full.first, full.second)
}
