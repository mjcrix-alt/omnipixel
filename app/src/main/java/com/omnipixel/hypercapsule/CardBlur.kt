package com.omnipixel.hypercapsule

import android.graphics.drawable.Drawable
import android.view.View
import android.view.WindowManager
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import java.lang.reflect.Method
import java.util.WeakHashMap
import kotlin.math.roundToInt

/**
 * A soft blur of whatever is behind each expanded card (wallpaper, icons, the app), like the
 * ColorOS media card: one SystemUI BackgroundBlurDrawable per card (a window blur region with the
 * card's own rect and corner radius, the same mechanism the shade uses). The region follows the
 * card because the drawable is drawn in the card's place every frame the card moves.
 *
 * Hidden API, looked up by reflection (SystemUI may use it); any failure disables it and the cards
 * fall back to an opaque wash. Off whenever the system has cross-window blur off (setting, battery
 * saver, low-end), which [onEnabled] reports live.
 */
internal class CardBlur(private val view: View, private val onEnabled: (Boolean) -> Unit) {
    private val drawables = WeakHashMap<Any, Drawable>()
    private var broken = false
    private var setRadius: Method? = null
    private var setCorner: Method? = null
    private val wm = view.context.getSystemService(WindowManager::class.java)
    private val listener = java.util.function.Consumer<Boolean> { onEnabled(it) }

    init {
        runCatching {
            onEnabled(wm.isCrossWindowBlurEnabled)
            wm.addCrossWindowBlurEnabledListener(view.context.mainExecutor, listener)
        }.onFailure { onEnabled(false) }
    }

    fun release() {
        runCatching { wm.removeCrossWindowBlurEnabledListener(listener) }
        drawables.clear()
    }

    private fun drawable(key: Any): Drawable? {
        if (broken) return null
        drawables[key]?.let { return it }
        return runCatching {
            val root = View::class.java.getMethod("getViewRootImpl").invoke(view) ?: return null
            val d = root.javaClass.getMethod("createBackgroundBlurDrawable").invoke(root) as Drawable
            if (setRadius == null) {
                setRadius = d.javaClass.getMethod("setBlurRadius", Int::class.javaPrimitiveType)
                setCorner = d.javaClass.getMethod("setCornerRadius", Float::class.javaPrimitiveType)
            }
            drawables[key] = d
            d
        }.onFailure { broken = true; onEnabled(false); android.util.Log.w("OmniPixel", "card blur: $it") }.getOrNull()
    }

    /** Create the card's drawable ahead of its first frame (not mid-animation). */
    fun prepare(key: Any) { drawable(key) }

    private val lastRadius = WeakHashMap<Any, Int>()

    /** Drawables given a visible region this frame / still holding one from an earlier frame. */
    private val drawnNow = java.util.Collections.newSetFromMap(WeakHashMap<Any, Boolean>())
    private val live = java.util.Collections.newSetFromMap(WeakHashMap<Any, Boolean>())

    /**
     * After the frame's cards: a drawable that had a region but wasn't drawn this frame (its card closed,
     * faded below the cut-off or left the list) is drawn once more with alpha 0 and an empty rect, which
     * clears its blur region. On Beta 4 a region that simply stopped being drawn stayed on screen: a
     * blurred band where the last card had been, over home and lock screen alike (10 Pro, 2026-12-01).
     */
    fun endFrame(scope: DrawScope) {
        val stale = live.filter { it !in drawnNow }
        for (k in stale) {
            val d = drawables[k]
            if (d != null) runCatching {
                d.alpha = 0
                d.setBounds(0, 0, 0, 0)
                scope.drawIntoCanvas { d.draw(it.nativeCanvas) }
            }
            live.remove(k)
        }
        drawnNow.clear()
    }

    fun draw(scope: DrawScope, key: Any, l: Float, t: Float, r: Float, b: Float, corner: Float, radius: Int, alpha: Float) {
        if (radius <= 0 || alpha <= 0.01f) return
        val d = drawable(key) ?: return
        drawnNow += key; live += key
        runCatching {
            // The radius is set once (changing it re-uploads the blur region); only alpha and the
            // rect animate.
            if (lastRadius[key] != radius) { setRadius?.invoke(d, radius); lastRadius[key] = radius }
            setCorner?.invoke(d, corner)
            d.alpha = (alpha.coerceIn(0f, 1f) * 255).roundToInt()
            d.setBounds(l.roundToInt(), t.roundToInt(), r.roundToInt(), b.roundToInt())
            scope.drawIntoCanvas { d.draw(it.nativeCanvas) }
        }.onFailure { broken = true; onEnabled(false); android.util.Log.w("OmniPixel", "card blur draw: $it") }
    }
}
