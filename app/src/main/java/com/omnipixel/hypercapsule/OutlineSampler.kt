package com.omnipixel.hypercapsule

import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.CompositionSamplingListener
import android.view.SurfaceControl
import android.view.View
import java.util.concurrent.Executor
import kotlin.math.abs

/**
 * Is what's around the island black? SurfaceFlinger region sampling (the hidden
 * CompositionSamplingListener SystemUI uses for the navigation handle's luminance): the median luma
 * of [area], composited from the layers *below* the island's own window (its surface is the stop
 * layer), so the black island never darkens its own sample.
 *
 * Hysteresis: dark below [DARK_ON], light again above [DARK_OFF] (no flicker on dark-grey content).
 * Any failure (hidden class or method missing on a build) turns sampling off for good and reports
 * "not dark": the outline then never shows in the on-black mode.
 *
 * Main thread only.
 */
internal class OutlineSampler(private val view: View, private val onDark: (Boolean) -> Unit) {
    private val main = Handler(Looper.getMainLooper())
    private var listener: CompositionSamplingListener? = null
    private var registered: Rect? = null
    private var registeredAt = 0L
    private var pending: Rect? = null
    private var dark = false
    private var broken = false
    private var regLogs = 0
    private var lumaLogs = 0
    @Volatile var lastLuma = -1f; private set

    private val applyPending = Runnable { pending?.let { pending = null; register(it) } }

    private fun stopLayer(): SurfaceControl? = runCatching {
        val root = View::class.java.getMethod("getViewRootImpl").invoke(view) ?: return null
        root.javaClass.getMethod("getSurfaceControl").invoke(root) as? SurfaceControl
    }.getOrNull()?.takeIf { it.isValid }

    /** Sample [area] (screen px), or stop sampling when null / empty. Re-registers at most every 150 ms. */
    fun update(area: Rect?) {
        if (broken) return
        if (area == null || area.isEmpty) { stop(); return }
        val r = registered
        if (r != null && near(r, area)) return
        val wait = 150L - (SystemClock.uptimeMillis() - registeredAt)
        if (wait > 0) {
            pending = Rect(area)
            main.removeCallbacks(applyPending); main.postDelayed(applyPending, wait)
            return
        }
        register(area)
    }

    private fun register(area: Rect) {
        runCatching {
            val sc = stopLayer() ?: run { if (++regLogs <= 6) android.util.Log.i("OmniPixel", "island outline: no stop layer yet"); return }
            val l = listener ?: object : CompositionSamplingListener(Executor { main.post(it) }) {
                override fun onSampleCollected(medianLuma: Float) = onLuma(medianLuma)
            }.also { listener = it }
            if (registered != null) CompositionSamplingListener.unregister(l)
            CompositionSamplingListener.register(l, view.display?.displayId ?: 0, sc, Rect(area))
            registered = Rect(area)
            registeredAt = SystemClock.uptimeMillis()
            if (++regLogs <= 6) android.util.Log.i("OmniPixel", "island outline: sampling $area (stop layer ok)")
        }.onFailure {
            broken = true
            android.util.Log.w("OmniPixel", "island outline sampling unavailable: $it")
            if (dark) { dark = false; onDark(false) }
        }
    }

    private fun onLuma(luma: Float) {
        lastLuma = luma
        if (++lumaLogs <= 8 || lumaLogs % 200 == 0) android.util.Log.i("OmniPixel", "island outline: luma=${"%.3f".format(luma)} dark=$dark")
        val d = if (dark) luma < DARK_OFF else luma < DARK_ON
        if (d != dark) { dark = d; runCatching { onDark(d) } }
    }

    /** Stops sampling; the last answer stays until the next sample. */
    fun stop() {
        main.removeCallbacks(applyPending); pending = null
        val l = listener ?: return
        if (registered != null) runCatching { CompositionSamplingListener.unregister(l) }
        registered = null
    }

    fun release() {
        stop()
        listener?.let { runCatching { it.destroy() } }
        listener = null
    }

    private fun near(a: Rect, b: Rect) =
        abs(a.left - b.left) <= SLOP && abs(a.top - b.top) <= SLOP && abs(a.right - b.right) <= SLOP && abs(a.bottom - b.bottom) <= SLOP

    companion object {
        /** Median luma (0..1) under which the surroundings count as black… */
        const val DARK_ON = 0.04f
        /** …and over which they stop counting as black. */
        const val DARK_OFF = 0.08f
        private const val SLOP = 12
    }
}
