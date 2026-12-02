package com.omnipixel.signatures

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Gainmap
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.Typeface
import android.opengl.GLES30
import android.opengl.GLUtils
import android.os.Handler
import android.os.HandlerThread
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.Callable
import java.util.concurrent.FutureTask
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Grades a finished Pixel Camera photo on the GPU (offscreen GLES 3.0, own thread):
 *  - SDR base: decoded once, graded in full-width strips (~6 MP each): LUT in pass A, separable Gaussian (softening / unsharp mask) in 16-bit float, then grain,
 *    chroma noise and vignette; read back into one output bitmap.
 *  - Ultra HDR: Google's gainmap and the base (sampled to gainmap size) rebuild the HDR rendition;
 *    the same look grades HDR and SDR and a new gainmap is encoded with Google's metadata.
 *  - Encoded as JPEG/R (quality from the look, >= 97 for the HDR looks), then Google's EXIF and
 *    extended XMP are put back (JpegMeta.merge).
 * Sony T200: 8 MP downscale first, no gainmap, JPEG ~84.
 */
internal object Grader {
    class Result(val bytes: ByteArray, val gpuMs: Long, val totalMs: Long, val hdr: Boolean, val w: Int, val h: Int)

    private val thread = HandlerThread("OmniPixel-SignatureGL").apply { start() }
    private val handler = Handler(thread.looper)
    private var gl: Gl? = null
    private var progA: Prog? = null; private var progA2: Prog? = null
    private var progBlur: Prog? = null; private var progC: Prog? = null; private var progGain: Prog? = null
    private var lutTex = 0; private var lutFor: Look? = null
    /** This photo's colour strength and spatial-effect factor (dim scenes ease the look). */
    private var curMix = 1f; private var curFxK = 1f
    @Volatile var lastSceneEv: Float? = null; private set
    private var maxTex = 4096
    /** ns: region decode, upload, GPU passes + readback, copy into the output. */
    private val prof = LongArray(4)

    fun <T> onGl(task: () -> T): FutureTask<T> = FutureTask(Callable { task() }).also { handler.post(it) }

    private fun ensureGl() {
        if (gl != null) return
        gl = Gl(window = false)
        val mt = IntArray(1); GLES30.glGetIntegerv(GLES30.GL_MAX_TEXTURE_SIZE, mt, 0); maxTex = mt[0]
        progA = Prog(Shaders.VERT, Shaders.STILL_A.replace("%FINISH%", "1"))
        progA2 = Prog(Shaders.VERT, Shaders.STILL_A.replace("%FINISH%", "0"))
        progBlur = Prog(Shaders.VERT, Shaders.BLUR)
        progC = Prog(Shaders.VERT, Shaders.STILL_C)
        progGain = Prog(Shaders.VERT, Shaders.GAIN)
        CamLog.i("grader GL ready: ${GLES30.glGetString(GLES30.GL_RENDERER)} maxTex=$maxTex")
    }

    private fun bindLut(look: Look) {
        if (lutFor !== look) {
            if (lutTex != 0) Tex.delete(lutTex)
            lutTex = Tex.lut3d(look); lutFor = look
        }
        GLES30.glActiveTexture(GLES30.GL_TEXTURE1)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, lutTex)
    }

    /** Runs on the GL thread. Throws on any failure (the caller keeps Google's photo). */
    fun grade(orig: ByteArray, look: Look?, seed: Int, stamp: Stamp.Spec?, cancelled: () -> Boolean): Result {
        val t0 = System.nanoTime()
        ensureGl(); gl!!.current()
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(orig, 0, orig.size, bounds)
        val W = bounds.outWidth; val H = bounds.outHeight
        require(W > 0 && H > 0) { "can't read size" }
        val cs = bounds.outColorSpace
        // Bitmaps live in native memory: check the system has room (else keep Google's photo).
        val free = runCatching { java.io.File("/proc/meminfo").readLines().first { it.startsWith("MemAvailable") }
            .filter { it.isDigit() }.toLong() * 1024 }.getOrDefault(Long.MAX_VALUE)
        val sony = look != null && look.fx.downscaleLong > 0
        val outW: Int; val outH: Int
        if (look != null && sony && max(W, H) > look.fx.downscaleLong) {
            val s = look.fx.downscaleLong.toFloat() / max(W, H)
            outW = (W * s).roundToInt(); outH = (H * s).roundToInt()
        } else { outW = W; outH = H }
        val need = W.toLong() * H * 4 + outW.toLong() * outH * 4 * 2 + 96L * 1024 * 1024
        require(free > need) { "not enough memory (${free shr 20} MB free, need ${need shr 20} MB)" }

        var gpuNs = 0L
        prof.fill(0)
        val ev = JpegMeta.sceneEv(orig); lastSceneEv = ev
        val k = look?.fx?.sceneK(ev) ?: 1f
        curMix = (look?.fx?.strength ?: 1f) * k; curFxK = k
        var ts = System.nanoTime()
        val decoded = BitmapFactory.decodeByteArray(orig, 0, orig.size, BitmapFactory.Options().apply {
            inPreferredConfig = Bitmap.Config.ARGB_8888; inMutable = true
        }) ?: error("decode failed")
        val googleGain = decoded.gainmap
        if (googleGain != null) decoded.gainmap = null
        val src = if (decoded.width == outW && decoded.height == outH) decoded
            else Bitmap.createScaledBitmap(decoded, outW, outH, true).also { decoded.recycle() }
        prof[0] += System.nanoTime() - ts
        // Every strip is read back into one buffer, copied into [src] in one go at the end.
        val pixels = ByteBuffer.allocateDirect(outW * outH * 4).order(ByteOrder.nativeOrder())
        var g0 = System.nanoTime()
        if (look != null) gradeStrips(look, seed, outW, outH, pixels, cancelled, keep = src) { r -> Bitmap.createBitmap(src, r.left, r.top, r.width(), r.height()) }
        gpuNs += System.nanoTime() - g0
        if (cancelled()) error("cancelled")

        // Ultra HDR: new gainmap from Google's (base sampled from the same decode, before it's overwritten).
        var hdrOut = false
        var newGain: Gainmap? = null
        if (look == null) newGain = googleGain     // date stamp only: Google's gainmap as is
        else if (look.hdr && !sony) {
            val gi = runCatching { JpegMeta.gainInfo(orig) }.onFailure { CamLog.w("gainmap metadata", it) }.getOrNull()
            if (gi != null) {
                g0 = System.nanoTime()
                newGain = gradeGainmap(orig, gi, look, src)
                gpuNs += System.nanoTime() - g0
            } else CamLog.i("no gainmap metadata in Google's photo${if (googleGain != null) " (decoder saw one)" else ""}: SDR only")
        }
        ts = System.nanoTime()
        if (look != null) { pixels.rewind(); src.copyPixelsFromBuffer(pixels) }
        prof[3] += System.nanoTime() - ts
        val out = src
        if (newGain != null) { out.gainmap = newGain; hdrOut = true }
        if (stamp != null) {
            val g = Stamp.draw(out, JpegMeta.orientation(orig), stamp, if (hdrOut) out.gainmap else null)
            if (g != null) out.gainmap = g
        }

        // Encode (JPEG/R when a gainmap is attached), then EXIF/XMP back from Google's file.
        val tEnc = System.nanoTime()
        val enc = ByteArrayOutputStream(orig.size * 2)
        check(out.compress(Bitmap.CompressFormat.JPEG, look?.fx?.jpegQuality ?: 97, enc)) { "compress failed" }
        val thumb = JpegMeta.exifThumbSize(orig)?.let { (tw, th) ->
            val tb = Bitmap.createScaledBitmap(out, tw, th, true)
            if (tb !== out) tb.gainmap = null   // the EXIF thumbnail stays a plain JPEG (the scaled copy kept the gainmap: a JPEG/R inside EXIF)
            ByteArrayOutputStream().also { s -> tb.compress(Bitmap.CompressFormat.JPEG, 85, s); tb.recycle() }.toByteArray()
        }
        out.recycle()
        val bytes = JpegMeta.merge(orig, enc.toByteArray(), outW, outH, thumb)
        val total = (System.nanoTime() - t0) / 1_000_000
        CamLog.i("grade profile: decode ${prof[0] / 1_000_000} upload ${prof[1] / 1_000_000} gpu+read ${prof[2] / 1_000_000} copy ${prof[3] / 1_000_000} ms; encode+meta ${(System.nanoTime() - tEnc) / 1_000_000} ms")
        return Result(bytes, gpuNs / 1_000_000, total, hdrOut, outW, outH)
    }

    /**
     * Full-width strips: [source] gives the strip (with blur margin) as a bitmap; each strip is graded
     * on the GPU and its core rows copied into [out].
     */
    private fun gradeStrips(look: Look, seed: Int, W: Int, H: Int, out: ByteBuffer, cancelled: () -> Boolean,
                            keep: Bitmap? = null, source: (Rect) -> Bitmap) {
        require(W <= maxTex) { "image wider ($W) than the GPU's max texture ($maxTex)" }
        val fx = look.fx
        val scale = min(W, H) / 1080f
        val sigma = fx.blurSigma * scale
        val blur = fx.needsBlur && sigma > 0.3f
        val caPx = fx.caPx * scale
        val margin = max(if (blur) ceil(sigma * 3f).toInt() + 2 else 0, if (caPx > 0f) ceil(caPx).toInt() + 2 else 0)
        val caK = if (caPx > 0f) caPx / (0.5f * kotlin.math.hypot(W.toFloat(), H.toFloat())) else 0f
        val stripH = min(H, max(256, (6_000_000 / W)))   // ~6 MP per strip
        val texH = min(stripH + 2 * margin, H)
        val src = Tex.new2d()
        val texA = Tex.target(W, texH, half = blur); val fboA = Tex.fbo(texA)
        var texB = 0; var fboB = 0; var texB2 = 0; var fboB2 = 0
        if (blur) { texB = Tex.target(W, texH, true); fboB = Tex.fbo(texB); texB2 = Tex.target(W, texH, true); fboB2 = Tex.fbo(texB2) }
        val texO = Tex.target(W, stripH, false); val fboO = Tex.fbo(texO)
        bindLut(look)
        try {
            var y = 0
            while (y < H) {
                if (cancelled()) error("cancelled")
                val core = min(stripH, H - y)
                val top = max(0, y - margin); val bot = min(H, y + core + margin)
                var ts = System.nanoTime()
                val bmp = source(Rect(0, top, W, bot))
                prof[0] += System.nanoTime() - ts; ts = System.nanoTime()
                val th = bot - top
                GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
                GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, src)
                GLUtils.texImage2D(GLES30.GL_TEXTURE_2D, 0, bmp, 0)
                if (bmp !== keep) bmp.recycle()
                prof[1] += System.nanoTime() - ts; ts = System.nanoTime()
                // GL textures are bottom-up; we keep image rows top-down: draw with a flipped texture matrix.
                val flipTex = floatArrayOf(1f, 0f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 0f, 1f)
                val coreOff = y - top
                // Pass A: graded strip (with margin), rows in source order.
                GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fboA)
                GLES30.glViewport(0, 0, W, th)
                val pa = if (blur) progA2!! else progA!!
                pa.use(); pa.m4("uTex", flipTex); pa.i("uSrc", 0)
                pa.lookUniforms(look, 1, W.toFloat() to H.toFloat(), scale, seed, still = true, mix = curMix, fxK = curFxK)
                pa.f2("uOrigin", 0f, top.toFloat()); pa.f("uCA", caK)
                pa.draw()
                if (blur) {
                    val sub = floatArrayOf(1f, 0f, 0f, 0f, 0f, th.toFloat() / texH, 0f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 0f, 1f)
                    // H blur A -> B, V blur B -> B2 (both cover the margin rows).
                    val pb = progBlur!!; pb.use(); pb.m4("uTex", sub); pb.i("uSrc", 0); pb.f("uSigma", sigma); pb.f("uMaxV", (th - 0.5f) / texH)
                    GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fboB); GLES30.glViewport(0, 0, W, th)
                    GLES30.glActiveTexture(GLES30.GL_TEXTURE0); GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, texA)
                    pb.f2("uDir", 1f / W, 0f); pb.draw()
                    GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fboB2); GLES30.glViewport(0, 0, W, th)
                    GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, texB)
                    pb.f2("uDir", 0f, 1f / texH); pb.draw()
                    // Combine + finish into the core rows only.
                    val coreM = floatArrayOf(1f, 0f, 0f, 0f, 0f, core.toFloat() / texH, 0f, 0f, 0f, 0f, 1f, 0f, 0f, coreOff.toFloat() / texH, 0f, 1f)
                    val pc = progC!!; pc.use(); pc.m4("uTex", coreM)
                    GLES30.glActiveTexture(GLES30.GL_TEXTURE0); GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, texA); pc.i("uSrc", 0)
                    GLES30.glActiveTexture(GLES30.GL_TEXTURE2); GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, texB2); pc.i("uBlur", 2)
                    pc.lookUniforms(look, 1, W.toFloat() to H.toFloat(), scale, seed, still = true, mix = curMix, fxK = curFxK)
                    val soft = fx.softenSigma > 0f && fx.softenAmount > 0f
                    pc.f("uSoften", if (soft) fx.softenAmount * curFxK else 0f); pc.f("uSharpen", if (soft) 0f else fx.sharpenAmount)
                    pc.f2("uOrigin", 0f, y.toFloat())
                    GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fboO); GLES30.glViewport(0, 0, W, core)
                    pc.draw()
                    GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fboO)
                } else {
                    GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fboA)
                }
                Gl.checkErr("strip")
                out.position(y * W * 4)
                GLES30.glReadPixels(0, if (blur) 0 else coreOff, W, core, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, out)
                Gl.checkErr("readPixels")
                prof[2] += System.nanoTime() - ts; ts = System.nanoTime()
                prof[3] += System.nanoTime() - ts
                y += core
            }
        } finally {
            out.position(0)
            Tex.deleteFbo(*listOf(fboA, fboB, fboB2, fboO).filter { it != 0 }.toIntArray())
            Tex.delete(*listOf(src, texA, texB, texB2, texO).filter { it != 0 }.toIntArray())
        }
    }

    /** New gainmap at Google's gainmap resolution, same metadata. Null = keep SDR only. */
    private fun gradeGainmap(orig: ByteArray, gi: JpegMeta.GainInfo, look: Look, base: Bitmap): Gainmap? {
        val single = run {
            val b = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(orig, gi.offset, gi.length, b)
            b.outConfig == Bitmap.Config.ALPHA_8 || b.outColorSpace == null || b.outColorSpace?.model == android.graphics.ColorSpace.Model.XYZ
        }
        val gmBmp = BitmapFactory.decodeByteArray(orig, gi.offset, gi.length, BitmapFactory.Options().apply {
            inPreferredConfig = Bitmap.Config.ARGB_8888; inPreferredColorSpace = null
        }) ?: return null
        // Google's map is single-channel (greyscale JPEG) when all three ranges are equal.
        val mono = single || (gi.logMin.distinct().size == 1 && gi.logMax.distinct().size == 1 && isGrey(gmBmp))
        val gw = gmBmp.width; val gh = gmBmp.height
        if (gi.logMax.zip(gi.logMin).all { (a, b) -> a - b < 1e-4f }) {
            // No HDR headroom in this scene: keep Google's (flat) gainmap so the file stays Ultra HDR.
            CamLog.i("gainmap is flat (no HDR in this scene): kept as is")
            val c = if (mono) gmBmp.extractAlpha().let { a -> Bitmap.createBitmap(gw, gh, Bitmap.Config.ALPHA_8).also { Canvas(it).drawColor(android.graphics.Color.BLACK, android.graphics.PorterDuff.Mode.SRC); gmBmp.recycle(); a.recycle() } } else gmBmp
            return metadata(Gainmap(c), gi)
        }
        val baseSmall = Bitmap.createScaledBitmap(base, gw, gh, true)
        val tb = Tex.new2d(); val tg = Tex.new2d()
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0); GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, tb); GLUtils.texImage2D(GLES30.GL_TEXTURE_2D, 0, baseSmall, 0)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE2); GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, tg); GLUtils.texImage2D(GLES30.GL_TEXTURE_2D, 0, gmBmp, 0)
        baseSmall.recycle(); gmBmp.recycle()
        val to = Tex.target(gw, gh, false); val fo = Tex.fbo(to)
        try {
            bindLut(look)
            val p = progGain!!; p.use()
            p.m4("uTex", floatArrayOf(1f, 0f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 0f, 1f))
            p.i("uBase", 0); p.i("uGain", 2); p.i("uGainAlpha", if (mono) 1 else 0)
            p.lookUniforms(look, 1, gw.toFloat() to gh.toFloat(), 1f, 0, still = false, mix = curMix)
            p.f("uVig", 0f)   // vignette scales SDR and HDR alike: the gain doesn't change
            p.f3("uLogMin", gi.logMin); p.f3("uLogMax", gi.logMax); p.f3("uGamma", gi.gamma)
            p.f3("uEpsSdr", gi.offSdr); p.f3("uEpsHdr", gi.offHdr)
            // Bind the inputs last: creating the target texture above changed the active unit's binding.
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fo)
            GLES30.glActiveTexture(GLES30.GL_TEXTURE0); GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, tb)
            GLES30.glActiveTexture(GLES30.GL_TEXTURE2); GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, tg)
            GLES30.glViewport(0, 0, gw, gh); p.draw()
            val buf = ByteBuffer.allocateDirect(gw * gh * 4).order(ByteOrder.nativeOrder())
            GLES30.glReadPixels(0, 0, gw, gh, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, buf)
            Gl.checkErr("gain pass"); buf.rewind()
            val rgba = Bitmap.createBitmap(gw, gh, Bitmap.Config.ARGB_8888)
            rgba.copyPixelsFromBuffer(buf)
            // Single channel: the shader wrote the gain to r, g, b and a, so the alpha plane is the map.
            val contents = if (mono) rgba.extractAlpha().also { rgba.recycle() } else rgba
            return metadata(Gainmap(contents), gi)
        } finally {
            Tex.deleteFbo(fo); Tex.delete(tb, tg, to)
        }
    }

    /** Google's gainmap metadata (log2 values in XMP -> linear ratios for the Gainmap API). */
    private fun metadata(g: Gainmap, gi: JpegMeta.GainInfo) = g.apply {
        fun lin(v: FloatArray) = FloatArray(3) { Math.pow(2.0, v[it].toDouble()).toFloat() }
        val mn = lin(gi.logMin); val mx = lin(gi.logMax)
        setRatioMin(mn[0], mn[1], mn[2]); setRatioMax(mx[0], mx[1], mx[2])
        setGamma(gi.gamma[0], gi.gamma[1], gi.gamma[2])
        setEpsilonSdr(gi.offSdr[0], gi.offSdr[1], gi.offSdr[2]); setEpsilonHdr(gi.offHdr[0], gi.offHdr[1], gi.offHdr[2])
        minDisplayRatioForHdrTransition = Math.pow(2.0, gi.capMin.toDouble()).toFloat()
        displayRatioForFullHdr = Math.pow(2.0, gi.capMax.toDouble()).toFloat().coerceAtLeast(minDisplayRatioForHdrTransition)
    }

    private fun isGrey(b: Bitmap): Boolean {
        val w = b.width; val h = b.height
        for (k in 0 until 64) {
            val c = b.getPixel((k * 37) % w, (k * 53) % h)
            if (((c shr 16) and 0xFF) != (c and 0xFF) || ((c shr 8) and 0xFF) != (c and 0xFF)) return false
        }
        return true
    }

}
