package com.omnipixel.signatures

import android.animation.ValueAnimator
import android.app.Activity
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RadialGradient
import android.graphics.Shader
import android.graphics.drawable.Drawable
import android.view.SurfaceControl
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import java.lang.ref.WeakReference
import kotlin.math.pow

/**
 * Live viewfinder preview.
 *
 * Pixel Camera's viewfinder is zero-copy: its native code (libgcastartup) makes a child layer
 * ("buffer-flinger") on the viewfinder SurfaceView's window with ASurfaceControl_createFromWindow
 * and pushes frames to it with ASurfaceTransaction_setBuffer. No Surface carries those frames, so
 * nothing in Java can re-render them (a stand-in SurfaceTexture leaves the viewfinder black).
 * Instead SurfaceFlinger tints them: a per-layer colour transform (3x3 + offset, fitted to the
 * look's LUT) on the SurfaceView's own SurfaceControl, which its child layer inherits, plus the
 * look's vignette as an overlay. Fades in/out over ~280 ms. The still is graded with the full LUT.
 */
internal object Viewfinder {
    @Volatile var wanted = false
    /** Debug only: a plain gain on the viewfinder layer, to check SurfaceFlinger applies it (and in which space). */
    @Volatile var diagScale = 0f
    private var look: Look? = null
    private var targetMix = 0f
    private var mix = 0f
    private var anim: ValueAnimator? = null
    private var svRef: WeakReference<SurfaceView>? = null
    private var vignette: VignetteDrawable? = null
    private val fits = HashMap<String, Pair<FloatArray, FloatArray>>()
    private val setColorTransform by lazy {
        runCatching { SurfaceControl.Transaction::class.java.getDeclaredMethod("setColorTransform", SurfaceControl::class.java, FloatArray::class.java, FloatArray::class.java) }
            .onFailure { CamLog.w("no SurfaceControl colour transform on this build", it) }.getOrNull()
    }
    private val callback = object : SurfaceHolder.Callback {
        override fun surfaceCreated(h: SurfaceHolder) { apply() }
        override fun surfaceChanged(h: SurfaceHolder, f: Int, w: Int, hh: Int) { apply() }
        override fun surfaceDestroyed(h: SurfaceHolder) {}
    }

    /**
     * Main thread. Finds the SurfaceView in "viewfinder_frame". On a cold start the camera builds its
     * viewfinder after onResume, so keep looking for a few seconds until it exists.
     */
    fun attach(a: Activity, tries: Int = 40) {
        if (!tryAttach(a) && tries > 0 && !a.isFinishing && !a.isDestroyed)
            a.window?.decorView?.postDelayed({ attach(a, tries - 1) }, 100)
    }

    private fun tryAttach(a: Activity): Boolean {
        val id = a.resources.getIdentifier("viewfinder_frame", "id", a.packageName)
        val frame = (if (id != 0) a.findViewById<View>(id) else null) as? ViewGroup ?: return false
        val sv = findSv(frame) ?: return false
        if (svRef?.get() !== sv) {
            svRef?.get()?.holder?.removeCallback(callback)
            svRef = WeakReference(sv)
            sv.holder.addCallback(callback)
            vignette = VignetteDrawable().also { d -> frame.overlay.add(d); d.setBounds(0, 0, frame.width, frame.height) }
            frame.addOnLayoutChangeListener { v, _, _, _, _, _, _, _, _ -> vignette?.setBounds(0, 0, v.width, v.height) }
            CamLog.i("viewfinder attached")
        }
        apply()
        return true
    }

    private fun findSv(v: View): SurfaceView? {
        if (v is SurfaceView) return v
        if (v is ViewGroup) for (i in 0 until v.childCount) findSv(v.getChildAt(i))?.let { return it }
        return null
    }

    /** Main thread. [mix] 1 = look on, 0 = stock (fades). */
    fun setLook(l: Look?, m: Float) {
        val t = if (l == null || !wanted) 0f else m
        if (l != null) look = l
        if (t == targetMix && (l == null || l === look)) return
        targetMix = t
        CamLog.i("viewfinder ${look?.id ?: "none"} -> ${"%.2f".format(t)}${if (svRef?.get() == null) " (not attached yet)" else ""}")
        anim?.cancel()
        anim = ValueAnimator.ofFloat(mix, t).apply {
            duration = 280
            addUpdateListener { mix = it.animatedValue as Float; apply() }
            start()
        }
    }

    private fun apply() {
        val sv = svRef?.get() ?: return
        val l = look
        val diag = diagScale
        val (m, o) = if (diag > 0f) FloatArray(9) { if (it % 4 == 0) diag else 0f } to ZERO
        else if (l == null || mix <= 0.001f) IDENTITY to ZERO else {
            val (fm, fo) = fits.getOrPut(l.id + "@" + System.identityHashCode(l)) { fit(l) }
            val k = mix * l.fx.strength
            FloatArray(9) { IDENTITY[it] + (fm[it] - IDENTITY[it]) * k } to FloatArray(3) { fo[it] * k }
        }
        runCatching {
            val sc = sv.surfaceControl ?: return
            if (!sc.isValid) return
            val tx = SurfaceControl.Transaction()
            setColorTransform?.invoke(tx, sc, m, o) ?: return
            tx.apply()
        }.onFailure { CamLog.w("colour transform", it) }
        vignette?.update(if (l == null) 0f else l.fx.vignette * mix, l?.fx?.vigRadius ?: 0.8f, l?.fx?.vigSoftness ?: 0.6f)
    }

    /**
     * Least-squares affine fit of the LUT on encoded values (measured on the 7a: SurfaceFlinger
     * applies the layer colour transform to the encoded signal), over a 9^3 subsample weighted
     * toward mid-tones.
     * Column-major 3x3 for SurfaceFlinger: out = M * in + o.
     */
    private fun fit(l: Look): Pair<FloatArray, FloatArray> {
        val n = l.lutSize; val buf = l.lut
        fun eotf(v: Float) = v   // encoded domain
        val ata = Array(4) { DoubleArray(4) }; val atb = Array(3) { DoubleArray(4) }
        val steps = 9
        for (bi in 0 until steps) for (gi in 0 until steps) for (ri in 0 until steps) {
            val r = ri * (n - 1) / (steps - 1); val g = gi * (n - 1) / (steps - 1); val b = bi * (n - 1) / (steps - 1)
            val inp = floatArrayOf(eotf(r / (n - 1f)), eotf(g / (n - 1f)), eotf(b / (n - 1f)))
            val base = ((b * n + g) * n + r) * 6
            val out = FloatArray(3) { k -> eotf(android.util.Half.toFloat(buf.getShort(base + k * 2)).coerceIn(0f, 1f)) }
            val y = 0.2126f * inp[0] + 0.7152f * inp[1] + 0.0722f * inp[2]
            val w = 0.25 + 4.0 * (y * (1 - y)).coerceAtLeast(0f)       // favour mid-tones
            val x = doubleArrayOf(inp[0].toDouble(), inp[1].toDouble(), inp[2].toDouble(), 1.0)
            for (i in 0..3) { for (j in 0..3) ata[i][j] += w * x[i] * x[j]; for (k in 0..2) atb[k][i] += w * x[i] * out[k] }
        }
        val m = FloatArray(9); val o = FloatArray(3)
        for (k in 0..2) {
            val c = solve4(ata.map { it.copyOf() }.toTypedArray(), atb[k].copyOf())
            // out_k = c0 r + c1 g + c2 b + c3 ; column-major: m[col*3 + row]
            m[0 * 3 + k] = c[0].toFloat(); m[1 * 3 + k] = c[1].toFloat(); m[2 * 3 + k] = c[2].toFloat(); o[k] = c[3].toFloat()
        }
        CamLog.i("viewfinder fit ${l.id}: m=${m.joinToString { "%.3f".format(it) }} o=${o.joinToString { "%.3f".format(it) }}")
        return m to o
    }

    private fun solve4(a: Array<DoubleArray>, b: DoubleArray): DoubleArray {
        val n = 4
        for (i in 0 until n) {
            var p = i; for (r in i + 1 until n) if (kotlin.math.abs(a[r][i]) > kotlin.math.abs(a[p][i])) p = r
            val t = a[i]; a[i] = a[p]; a[p] = t; val tb = b[i]; b[i] = b[p]; b[p] = tb
            val d = a[i][i].takeIf { kotlin.math.abs(it) > 1e-12 } ?: 1e-12
            for (r in i + 1 until n) { val f = a[r][i] / d; for (c in i until n) a[r][c] -= f * a[i][c]; b[r] -= f * b[i] }
        }
        val x = DoubleArray(n)
        for (i in n - 1 downTo 0) { var s = b[i]; for (c in i + 1 until n) s -= a[i][c] * x[c]; x[i] = s / a[i][i] }
        return x
    }

    private val IDENTITY = floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f)
    private val ZERO = floatArrayOf(0f, 0f, 0f)

    /** The look's vignette, drawn over the viewfinder (same falloff as the still shader). */
    private class VignetteDrawable : Drawable() {
        private var amt = 0f; private var radius = 0.8f; private var soft = 0.6f
        private val p = Paint(Paint.ANTI_ALIAS_FLAG)
        fun update(a: Float, r: Float, s: Float) {
            if (a == amt && r == radius && s == soft) return
            amt = a; radius = r; soft = s; p.shader = null; invalidateSelf()
        }
        override fun onBoundsChange(b: android.graphics.Rect) { p.shader = null }
        override fun draw(c: Canvas) {
            if (amt <= 0.003f) return
            val b = bounds; if (b.isEmpty) return
            if (p.shader == null) {
                val half = kotlin.math.hypot(b.width() / 2f, b.height() / 2f)
                val stops = FloatArray(12) { it / 11f }
                val colors = IntArray(12) { i ->
                    val r = stops[i]
                    val e = ((r - (radius - soft / 2)) / soft).coerceIn(0f, 1f); val s = e * e * (3 - 2 * e)
                    val keep = 1f - amt * s                     // linear-light multiplier
                    val alpha = (1f - keep.toDouble().pow(1 / 2.2).toFloat()).coerceIn(0f, 1f)
                    ((alpha * 255).toInt() shl 24)
                }
                p.shader = RadialGradient(b.exactCenterX(), b.exactCenterY(), half, colors, stops, Shader.TileMode.CLAMP)
            }
            c.drawRect(b, p)
        }
        override fun setAlpha(alpha: Int) {}
        override fun setColorFilter(cf: ColorFilter?) {}
        @Deprecated("") override fun getOpacity() = PixelFormat.TRANSLUCENT
    }
}
