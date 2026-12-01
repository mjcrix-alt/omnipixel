package com.omnipixel.shared

import android.view.animation.Interpolator
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * OmniPixel's shared motion: the springs tuned in the ColorOS motion mockups, used by every
 * animation hook so the whole suite feels the same.
 */
object Motion {
    /** "App animations" switch (read in the launcher process from OmniPixel's settings). */
    @Volatile var appMotion = true

    /** App open: position settles quickly (~45 % of the launch)… */
    val openPosition = SpringCurve(omega = 13f, zeta = 0.92f)
    /**
     * …size more slowly, so a small app card reaches the middle first. Critically damped: ColorOS's
     * open has no overshoot (the card never grows past the screen edge and settles back).
     */
    val openSize = SpringCurve(omega = 7.6f, zeta = 1.0f)

    /** App close: softer position springs and a stiffer size spring make the window curve home. */
    const val CLOSE_POSITION_STIFFNESS = 0.7f
    const val CLOSE_SIZE_STIFFNESS = 1.8f
    /** Share of the swipe-up fling velocity the closing card keeps (the rest would fling it past its icon). */
    const val CLOSE_FLING_KEEP_X = 0.5f
    const val CLOSE_FLING_KEEP_Y = 0.25f
}

/**
 * A damped spring squeezed into the 0..1 progress of a fixed-length animation: [omega] is the
 * natural frequency in "per animation" units and [zeta] the damping ratio. It may overshoot 1
 * a little (zeta < 1) and always ends exactly at 1.
 */
class SpringCurve(private val omega: Float, private val zeta: Float) : Interpolator {
    override fun getInterpolation(t: Float): Float {
        if (t <= 0f) return 0f
        if (t >= 1f) return 1f
        val w = omega.toDouble(); val z = zeta.toDouble(); val x = t.toDouble()
        val v = if (z < 1) {
            val wd = w * sqrt(1 - z * z)
            1 - exp(-z * w * x) * (cos(wd * x) + (z * w / wd) * sin(wd * x))
        } else 1 - exp(-w * x) * (1 + w * x)
        // Blend the last 10 % so it lands exactly on 1 without a jump.
        val end = ((x - 0.9) / 0.1).coerceIn(0.0, 1.0)
        return (v * (1 - end) + end).toFloat()
    }
}
