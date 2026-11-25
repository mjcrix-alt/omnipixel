package com.omnipixel.lockscreen

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.drawable.Drawable
import android.os.SystemClock
import android.view.View
import kotlin.math.PI
import kotlin.math.sin

/**
 * Pass 9 extras: the lock screen's weather icon, gently animated by condition (rain falls under the
 * cloud, clouds drift, the sun breathes, snow drifts, a storm flickers). A small view of its own above
 * [LockLayer], so the animation never redraws the clock layer. Only on the awake lock screen: on AOD
 * (and while sleeping / waking) LockLayer draws the static icon and this view draws nothing and
 * schedules no frames. ~30 fps while it runs.
 */
@SuppressLint("ViewConstructor")
class WeatherAnim(ctx: Context) : View(ctx) {
    private class Slot(val r: Rect = Rect(), var alpha: Int = 0, var icon: Drawable? = null)
    private val slots = Array(3) { Slot() }
    private val next = Array(3) { Slot() }
    private var n = 0
    private var nNext = 0
    /** Condition text from smartspace ("Rain showers", "Partly cloudy night"…). */
    var condition: String? = null
    private val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeCap = Paint.Cap.ROUND }
    @Volatile var frames = 0L; private set
    private var running = false

    init { setWillNotDraw(false); isClickable = false; isFocusable = false; importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO }

    /** Animation allowed now (else LockLayer draws the icon itself). */
    fun wants(): Boolean = LockScreen.config.lockWeatherAnim && LockScreen.awakeLockShowing() && isAttachedToWindow

    // LockLayer, inside its draw: the icon slots of this frame.
    fun beginFrame() { nNext = 0 }
    fun slot(icon: Drawable, l: Int, t: Int, r: Int, b: Int, alpha: Int) {
        if (nNext >= next.size) return
        next[nNext].r.set(l, t, r, b); next[nNext].alpha = alpha; next[nNext].icon = icon; nNext++
    }
    fun endFrame() {
        var same = nNext == n
        if (same) for (i in 0 until n) if (slots[i].r != next[i].r || slots[i].alpha != next[i].alpha || slots[i].icon !== next[i].icon) { same = false; break }
        // Same slots and already running: nothing to do (the running loop redraws them).
        if (same && (n == 0 || running)) return
        for (i in 0 until nNext) { slots[i].r.set(next[i].r); slots[i].alpha = next[i].alpha; slots[i].icon = next[i].icon }
        n = nNext
        invalidate()
    }

    private enum class Kind { RAIN, SNOW, STORM, CLOUD, SUN, NIGHT, FOG, CALM }
    private fun kind(): Kind {
        val c = (condition ?: "").lowercase()
        return when {
            "thunder" in c || "storm" in c -> Kind.STORM
            "snow" in c || "sleet" in c || "flurr" in c || "hail" in c -> Kind.SNOW
            "rain" in c || "shower" in c || "drizzle" in c -> Kind.RAIN
            "fog" in c || "mist" in c || "haze" in c || "smoke" in c || "dust" in c -> Kind.FOG
            "cloud" in c || "overcast" in c -> Kind.CLOUD
            "clear" in c && "night" in c -> Kind.NIGHT
            "sun" in c || "clear" in c -> Kind.SUN
            else -> Kind.CALM
        }
    }

    override fun onDraw(c: Canvas) {
        try {
            if (n == 0 || !wants()) { running = false; return }
            running = true
            val now = SystemClock.uptimeMillis()
            val k = kind()
            for (i in 0 until n) drawSlot(c, slots[i], k, now)
            frames++
            postInvalidateDelayed(33L)
        } catch (t: Throwable) { LockScreen.fail("weatherAnim", t) }
    }

    private fun drawSlot(c: Canvas, s: Slot, k: Kind, now: Long) {
        val ic = s.icon ?: return
        if (s.alpha <= 2) return
        val r = s.r; val w = r.width().toFloat(); val h = r.height().toFloat()
        fun wave(periodMs: Long, phase: Float = 0f) = sin(((now % periodMs) / periodMs.toFloat() + phase) * 2f * PI.toFloat())
        c.save()
        var a = s.alpha
        when (k) {
            Kind.CLOUD, Kind.FOG -> c.translate(w * 0.06f * wave(4200), 0f)
            Kind.SUN -> { val sc = 1f + 0.05f * wave(3200); c.scale(sc, sc, r.exactCenterX(), r.exactCenterY()); c.rotate(6f * wave(9000), r.exactCenterX(), r.exactCenterY()) }
            Kind.NIGHT -> { val sc = 1f + 0.035f * wave(4000); c.scale(sc, sc, r.exactCenterX(), r.exactCenterY()) }
            Kind.RAIN, Kind.SNOW, Kind.STORM, Kind.CALM -> c.translate(0f, h * 0.025f * wave(2600))
        }
        if (k == Kind.STORM) {
            // A soft flicker every ~3.2 s (two quick pulses).
            val u = now % 3200L
            if (u in 0L..90L || u in 180L..250L) a = (a * 1.0f).toInt().coerceAtMost(255) else a = (a * 0.82f).toInt()
        }
        ic.setBounds(r); ic.alpha = a; ic.draw(c)
        c.restore()
        // Particles under / around the icon.
        when (k) {
            Kind.RAIN, Kind.STORM -> {
                p.strokeWidth = w * 0.045f
                for (j in 0 until 3) {
                    val u = ((now + j * 300L) % 900L) / 900f
                    val x = r.left + w * (0.3f + 0.2f * j) - w * 0.06f * u
                    val y0 = r.top + h * (0.72f + 0.38f * u)
                    p.color = Color.argb((s.alpha * 0.75f * (1f - u)).toInt().coerceIn(0, 255), 200, 225, 255)
                    c.drawLine(x, y0, x - w * 0.04f, y0 + h * 0.13f, p)
                }
            }
            Kind.SNOW -> {
                for (j in 0 until 3) {
                    val u = ((now + j * 700L) % 2100L) / 2100f
                    val x = r.left + w * (0.3f + 0.2f * j) + w * 0.05f * sin(u * 2f * PI.toFloat() * 2f + j)
                    val y = r.top + h * (0.75f + 0.4f * u)
                    p.color = Color.argb((s.alpha * 0.85f * (1f - u)).toInt().coerceIn(0, 255), 240, 246, 255)
                    c.drawCircle(x, y, w * 0.035f, p)
                }
            }
            else -> Unit
        }
    }

    fun debug() = "anim=${condition?.let { kind().name }} slots=$n frames=$frames wants=${runCatching { wants() }.getOrDefault(false)}"
}
