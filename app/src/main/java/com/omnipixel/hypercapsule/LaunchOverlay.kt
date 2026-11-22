package com.omnipixel.hypercapsule

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.animation.PathInterpolator
import kotlin.math.max
import kotlin.math.min

/**
 * "The app grows out of the island" (ColorOS island.md §7a). Launches from the island go through
 * Pixel Launcher's own transition (it ignores scale-up options from SystemUI), so instead a
 * full-screen, non-touchable overlay above the apps draws the opening window: it extrudes down out
 * of the pill (or card), travels to the middle as a portrait card while it grows, then fills the
 * screen (≈460 ms), changing from the island's black to the app's colour with its icon in the
 * middle (like its splash screen); then it fades away over the app that has opened underneath.
 * The window is GONE (not composited) when idle; drawing is a single rounded rect and an icon.
 */
class LaunchOverlay(private val ctx: Context, private val controller: IslandController) {
    private val wm = ctx.getSystemService(WindowManager::class.java)
    private var view: LaunchView? = null
    private var anim: ValueAnimator? = null

    fun attach() {
        runCatching {
            val v = LaunchView(ctx).apply { visibility = View.GONE }
            val lp = WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                2024, // TYPE_NAVIGATION_BAR_PANEL: above app windows
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                    WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
                PixelFormat.TRANSLUCENT,
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                title = "HyperCapsuleLaunch"
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                fitInsetsTypes = 0
                runCatching { javaClass.getMethod("setTrustedOverlay").invoke(this) }
            }
            wm.addView(v, lp)
            view = v
        }.onFailure { controller.log("launch overlay: $it") }
    }

    /**
     * Grow from [from] (screen px) into the app. [startColor] is what's there now (the pill's
     * black or the card's colour), [appColor] the app's, [icon] its launcher icon.
     */
    fun play(from: RectF, startColor: Int, appColor: Int, icon: Bitmap?) {
        val v = view ?: return
        runCatching {
            anim?.cancel()
            com.omnipixel.xposed.RtAnim.cancel(v, com.omnipixel.xposed.RtAnim.ALPHA)
            v.setup(from, startColor, appColor, icon)
            v.alpha = 1f
            v.visibility = View.VISIBLE
            anim = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = GROW_MS
                interpolator = PathInterpolator(0.32f, 0.02f, 0.12f, 1f)
                addUpdateListener { v.progress = it.animatedValue as Float; v.invalidate() }
                addListener(object : AnimatorListenerAdapter() {
                    override fun onAnimationEnd(a: Animator) {
                        // Hand over to the app: fade out (on the RenderThread).
                        com.omnipixel.xposed.RtAnim.animate(v, com.omnipixel.xposed.RtAnim.ALPHA, 0f, FADE_MS, PathInterpolator(0.4f, 0f, 1f, 1f))
                        v.postDelayed({ if (anim == this@apply) v.visibility = View.GONE }, FADE_MS + 40)
                    }
                })
                startDelay = 0
                start()
            }
        }.onFailure { controller.log("launch play: $it"); v.visibility = View.GONE }
    }

    private class LaunchView(ctx: Context) : View(ctx) {
        var progress = 0f
        private val from = RectF()
        private var c0 = 0
        private var c1 = 0
        private var icon: Bitmap? = null
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val iconPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        private val r = RectF()
        private val ir = RectF()
        private val corner = 34f * resources.displayMetrics.density

        fun setup(f: RectF, start: Int, app: Int, ic: Bitmap?) {
            from.set(f); c0 = start; c1 = app; icon = ic; progress = 0f
        }

        override fun onDraw(canvas: Canvas) {
            val w = width.toFloat(); val h = height.toFloat()
            if (w <= 0f || h <= 0f) return
            val e = progress
            // Quadratic Bézier through a portrait "card" in the upper middle: the window leaves
            // the pill downwards, reaches the middle as a card, then fills the screen.
            fun bez(a: Float, ctrl: Float, b: Float) = (1 - e) * (1 - e) * a + 2 * (1 - e) * e * ctrl + e * e * b
            val cx = bez(from.centerX(), w / 2, w / 2)
            val cy = bez(from.centerY(), h * 0.40f, h / 2)
            val ww = bez(from.width(), w * 0.30f, w)
            val hh = bez(from.height(), h * 0.44f, h)
            r.set(cx - ww / 2, cy - hh / 2, cx + ww / 2, cy + hh / 2)
            val start = min(from.width(), from.height()) / 2
            val rad = if (e < 0.5f) start + (corner - start) * (e / 0.5f) else corner * (1f - ((e - 0.85f) / 0.15f).coerceIn(0f, 1f) * 0.4f)
            paint.color = blend(c0, c1, ((e - 0.08f) / 0.3f).coerceIn(0f, 1f))
            canvas.drawRoundRect(r, rad, rad, paint)
            icon?.let { b ->
                val ia = ((e - 0.2f) / 0.25f).coerceIn(0f, 1f)
                if (ia > 0f) {
                    val s = min(min(ww, hh) * 0.28f, 72f * resources.displayMetrics.density)
                    ir.set(cx - s / 2, cy - s / 2, cx + s / 2, cy + s / 2)
                    iconPaint.alpha = (255 * ia).toInt()
                    canvas.drawBitmap(b, null, ir, iconPaint)
                }
            }
        }

        private fun blend(a: Int, b: Int, t: Float): Int {
            fun ch(s: Int) = (((a shr s) and 0xff) + (((b shr s) and 0xff) - ((a shr s) and 0xff)) * t).toInt().coerceIn(0, 255)
            return (0xff shl 24) or (ch(16) shl 16) or (ch(8) shl 8) or ch(0)
        }
    }

    companion object {
        const val GROW_MS = 460L
        const val FADE_MS = 170L
        @Suppress("unused") private fun keep() = max(0, 0)
    }
}
