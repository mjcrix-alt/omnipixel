package com.omnipixel.xposed

import android.animation.TimeInterpolator
import android.view.View
import java.util.WeakHashMap

/**
 * Property animations that run entirely on the RenderThread (SystemUI's own hidden
 * `android.view.RenderNodeAnimator`, reachable from inside SystemUI's process). Unlike
 * View.animate(), which ticks on the UI thread, these need no main-thread frames, so they stay
 * smooth while SystemUI's main thread is busy (shade opening) and don't make the status bar
 * window redraw every frame. The final value lands in the view's RenderNode (where View keeps
 * translation/scale), so the view reads it afterwards. Falls back to View.animate() if the class
 * isn't there.
 */
object RtAnim {
    // RenderNodeAnimator property ids.
    const val TRANSLATION_X = 0
    const val TRANSLATION_Y = 1
    const val SCALE_X = 3
    const val SCALE_Y = 4
    const val ALPHA = 11

    private val cls: Class<*>? by lazy { runCatching { Class.forName("android.view.RenderNodeAnimator") }.getOrNull() }
    private val ctor by lazy { runCatching { cls!!.getConstructor(Int::class.javaPrimitiveType, Float::class.javaPrimitiveType) }.getOrNull() }
    private val setTarget by lazy { runCatching { cls!!.getMethod("setTarget", View::class.java) }.getOrNull() }
    private val setDuration by lazy { runCatching { cls!!.getMethod("setDuration", Long::class.javaPrimitiveType) }.getOrNull() }
    private val setInterpolator by lazy { runCatching { cls!!.getMethod("setInterpolator", TimeInterpolator::class.java) }.getOrNull() }
    private val setStartDelay by lazy { runCatching { cls!!.getMethod("setStartDelay", Long::class.javaPrimitiveType) }.getOrNull() }
    private val setStartValue by lazy { runCatching { cls!!.getMethod("setStartValue", Float::class.javaPrimitiveType) }.getOrNull() }
    private val start by lazy { runCatching { cls!!.getMethod("start") }.getOrNull() }
    private val cancel by lazy { runCatching { cls!!.getMethod("cancel") }.getOrNull() }

    /** Running animator per (view, property), so a new target replaces the old one. */
    private val running = WeakHashMap<View, HashMap<Int, Any>>()

    @Volatile var status = "unused"; private set

    fun animate(v: View, property: Int, to: Float, ms: Long, interp: TimeInterpolator, delay: Long = 0, from: Float? = null): Boolean {
        val c = ctor
        if (c == null || setTarget == null || !v.isAttachedToWindow || !v.isHardwareAccelerated) {
            status = "fallback (no RenderNodeAnimator)"
            fallback(v, property, to, ms, interp, delay)
            return false
        }
        return runCatching {
            cancel(v, property)
            val a = c.newInstance(property, to)
            setDuration!!.invoke(a, ms)
            setInterpolator!!.invoke(a, interp)
            if (delay > 0) setStartDelay?.invoke(a, delay)
            if (from != null) setStartValue?.invoke(a, from)
            setTarget!!.invoke(a, v)
            start!!.invoke(a)
            running.getOrPut(v) { HashMap() }[property] = a
            status = "ok"
            true
        }.getOrElse {
            status = "fallback: $it"
            fallback(v, property, to, ms, interp, delay)
            false
        }
    }

    fun cancel(v: View, property: Int) {
        running[v]?.remove(property)?.let { a -> runCatching { cancel!!.invoke(a) } }
    }

    private fun fallback(v: View, property: Int, to: Float, ms: Long, interp: TimeInterpolator, delay: Long = 0) {
        val a = v.animate().setDuration(ms).setInterpolator(interp).setStartDelay(delay)
        when (property) {
            TRANSLATION_X -> a.translationX(to)
            TRANSLATION_Y -> a.translationY(to)
            SCALE_X -> a.scaleX(to)
            SCALE_Y -> a.scaleY(to)
            ALPHA -> a.alpha(to)
        }
        a.start()
    }
}
