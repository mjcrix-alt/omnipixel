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
 * look's LUT by looks.py on real photo colours) on the SurfaceView's own SurfaceControl, which its
 * child layer inherits (7a: the hardware composer shows the camera layer with colorTr=1), plus the
 * look's vignette as an overlay. SurfaceFlinger applies it to linear light (see [defaultLinear]).
 * Fades in/out over ~280 ms. The still is graded with the full LUT; an affine transform can't show
 * tone curves (crushed shadows, shoulders) or grain, so the viewfinder stays an approximation.
 */
internal object Viewfinder {
    @Volatile var wanted = false
    /** Debug only: a plain gain on the viewfinder layer, to check SurfaceFlinger applies it (and in which space). */
    @Volatile var diagScale = 0f
    /** Debug only: which layers get the transform: "" = SurfaceView, "blast", "both", "root" (the window's own layer). */
    @Volatile var diagTarget = ""

    @android.annotation.SuppressLint("BlockedPrivateApi", "DiscouragedPrivateApi", "SoonBlockedPrivateApi")
    private fun blastOf(sv: SurfaceView): SurfaceControl? = runCatching {
        SurfaceView::class.java.getDeclaredField("mBlastSurfaceControl").apply { isAccessible = true }.get(sv) as? SurfaceControl
    }.getOrNull()

    @android.annotation.SuppressLint("BlockedPrivateApi", "DiscouragedPrivateApi", "SoonBlockedPrivateApi")
    private fun rootOf(sv: SurfaceView): SurfaceControl? = runCatching {
        val vri = View::class.java.getDeclaredMethod("getViewRootImpl").apply { isAccessible = true }.invoke(sv)
        vri?.javaClass?.getDeclaredMethod("getSurfaceControl")?.apply { isAccessible = true }?.invoke(vri) as? SurfaceControl
    }.getOrNull()

    private fun targets(sv: SurfaceView): List<SurfaceControl> = when (diagTarget) {
        "blast" -> listOfNotNull(blastOf(sv))
        "both" -> listOfNotNull(sv.surfaceControl, blastOf(sv))
        "root" -> listOfNotNull(rootOf(sv))
        else -> listOfNotNull(sv.surfaceControl)
    }.filter { it.isValid }
    private var look: Look? = null
    private var targetMix = 0f
    private var mix = 0f
    private var anim: ValueAnimator? = null
    private var svRef: WeakReference<SurfaceView>? = null
    private var vignette: VignetteDrawable? = null
    private val fits = HashMap<String, Pair<FloatArray, FloatArray>>()
    /**
     * Where SurfaceFlinger applies the layer colour transform on this device: true = linear light,
     * false = encoded values. Set from [spaceSetting] ("lin" / "enc"), else the device default.
     */
    @Volatile var linearSpace = defaultLinear()
        private set

    /** Settings.Global override, any build: "lin" or "enc" (anything else = device default). */
    const val SPACE_KEY = "omnipixel_photo_signatures_vfspace"

    fun setSpace(setting: String?) {
        val lin = when (setting?.trim()) { "lin" -> true; "enc" -> false; else -> defaultLinear() }
        if (lin == linearSpace) return
        linearSpace = lin
        CamLog.i("viewfinder colour transform space: ${if (lin) "linear" else "encoded"}${if (setting.isNullOrBlank()) " (device default)" else " (setting)"}")
        android.os.Handler(android.os.Looper.getMainLooper()).post { apply() }
    }

    /**
     * Linear on every device. Measured on the 7a (Android 17 DP11): a 0.5 gain made the viewfinder
     * 0.72x in encoded values (0.5^(1/2.2) = 0.73; encoded would be 0.5), RMS error 0.021 for linear vs
     * 0.119 for encoded. The encoded-space fit used before was therefore applied in linear light and
     * came out dark, crushed and grey-green ("looks nothing like the photo"). The 10 Pro runs the same
     * SurfaceFlinger build; [SPACE_KEY] = "enc" switches back if a device is found to differ.
     */
    private fun defaultLinear(): Boolean = true
    private val setColorTransform by lazy {
        runCatching { SurfaceControl.Transaction::class.java.getDeclaredMethod("setColorTransform", SurfaceControl::class.java, FloatArray::class.java, FloatArray::class.java) }
            .onFailure { CamLog.w("no SurfaceControl colour transform on this build", it) }.getOrNull()
    }
    private val callback = object : SurfaceHolder.Callback {
        override fun surfaceCreated(h: SurfaceHolder) { light(true); apply() }
        override fun surfaceChanged(h: SurfaceHolder, f: Int, w: Int, hh: Int) { apply() }
        override fun surfaceDestroyed(h: SurfaceHolder) { light(false) }
    }

    /**
     * Scene brightness for the looks that ease off indoors (DirtyArse, Kodachrome: [SignatureFx.sceneK]).
     * The still uses the photo's EXIF EV; the viewfinder has no exposure data, so it estimates EV100
     * from the ambient light sensor (EV100 ~ log2(lux / 2.5)). Null = unknown (full look).
     */
    @Volatile private var sceneEv: Float? = null
    private var sensors: android.hardware.SensorManager? = null
    private val lightListener = object : android.hardware.SensorEventListener {
        override fun onSensorChanged(e: android.hardware.SensorEvent) {
            val ev = kotlin.math.ln(e.values[0].coerceAtLeast(0.1f) / 2.5f) / kotlin.math.ln(2f)
            val old = sceneEv
            val l = look
            if (old == null || l == null || kotlin.math.abs(l.fx.sceneK(ev) - l.fx.sceneK(old)) > 0.04f || kotlin.math.abs(ev - old) > 1f) {
                sceneEv = ev; apply()
            }
        }
        override fun onAccuracyChanged(s: android.hardware.Sensor?, a: Int) {}
    }

    private fun light(on: Boolean) {
        runCatching {
            val sm = sensors ?: return
            if (on) sm.getDefaultSensor(android.hardware.Sensor.TYPE_LIGHT)?.let { sm.registerListener(lightListener, it, android.hardware.SensorManager.SENSOR_DELAY_NORMAL) }
            else { sm.unregisterListener(lightListener); sceneEv = null }
        }.onFailure { CamLog.w("light sensor", it) }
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
            if (sensors == null) sensors = a.applicationContext.getSystemService(android.hardware.SensorManager::class.java)
            light(true)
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
            val lin = linearSpace
            val (fm, fo) = fits.getOrPut(l.id + "@" + System.identityHashCode(l) + if (lin) "L" else "E") { transformFor(l, lin) }
            val k = mix * l.fx.strength * l.fx.sceneK(sceneEv)
            FloatArray(9) { IDENTITY[it] + (fm[it] - IDENTITY[it]) * k } to FloatArray(3) { fo[it] * k }
        }
        runCatching {
            val scs = targets(sv)
            if (scs.isEmpty()) return@runCatching
            val tx = SurfaceControl.Transaction()
            for (sc in scs) setColorTransform?.invoke(tx, sc, m, o) ?: return@runCatching
            tx.apply()
            if (diagTarget.isNotEmpty()) CamLog.i("diag transform on ${scs.joinToString { it.toString() }}: m0=${m[0]} o0=${o[0]}")
        }.onFailure { CamLog.w("colour transform", it) }
        vignette?.update(if (l == null) 0f else l.fx.vignette * mix, l?.fx?.vigRadius ?: 0.8f, l?.fx?.vigSoftness ?: 0.6f)
    }

    /**
     * The look's colour transform for SurfaceFlinger (column-major 3x3 + offset: out = M * in + o) in
     * the given space: looks.py's offline fit (OKLab error over the colours of real photos) when the
     * look has one, else a fit made here.
     */
    private fun transformFor(l: Look, lin: Boolean): Pair<FloatArray, FloatArray> {
        val pre = if (lin) l.vfLin else l.vfEnc
        val r = if (pre != null) {
            val m = FloatArray(9); val o = FloatArray(3)
            for (row in 0..2) { for (col in 0..2) m[col * 3 + row] = pre[row * 3 + col]; o[row] = pre[9 + row] }
            m to o
        } else fit(l, lin)
        CamLog.i("viewfinder ${l.id} (${if (lin) "linear" else "encoded"}, ${if (pre != null) "looks.py fit" else "fitted here"}): " +
            "m=${r.first.joinToString { "%.3f".format(it) }} o=${r.second.joinToString { "%.3f".format(it) }}")
        return r
    }

    /**
     * Fallback for override .cube looks: least-squares affine fit of the LUT over a 9^3 subsample
     * weighted toward mid-tones, in encoded or linear values.
     * Column-major 3x3 for SurfaceFlinger: out = M * in + o.
     */
    private fun fit(l: Look, lin: Boolean): Pair<FloatArray, FloatArray> {
        val n = l.lutSize; val buf = l.lut
        fun eotf(v: Float) = if (!lin) v else if (v <= 0.04045f) v / 12.92f else ((v + 0.055f) / 1.055f).pow(2.4f)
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
