package com.hypercapsule.xposed

import android.view.View
import de.robv.android.xposed.XposedHelpers
import java.lang.ref.WeakReference
import java.util.WeakHashMap

/**
 * Widens PhoneStatusBarView's `mCutoutSpace` spacer so the clock (start side) and the
 * status icons (end side) slide outward around the island, instead of the island just
 * covering them. SystemUI resets the spacer in updateCutoutLocation(); we re-apply after.
 */
object StatusBarBridge {
    private val views = mutableListOf<WeakReference<View>>()
    /** Width SystemUI itself last chose for the spacer, per status bar view. */
    private val systemWidth = WeakHashMap<View, Int>()

    /** Desired total spacer width in px (0 = leave SystemUI's choice). */
    @Volatile private var requested = 0

    fun register(statusBar: View) {
        // Only the built-in display has the punch-hole.
        if ((statusBar.display?.displayId ?: 0) != 0) return
        views.removeAll { it.get() == null || it.get() === statusBar }
        views += WeakReference(statusBar)
        onSystemLayout(statusBar)
    }

    fun onSystemLayout(statusBar: View) {
        val spacer = spacer(statusBar) ?: return
        systemWidth[statusBar] = spacer.layoutParams?.width ?: return
        apply(statusBar)
    }

    /** Called by the island (main thread) whenever its compact footprint changes. */
    fun request(widthPx: Int) {
        if (widthPx == requested) return
        requested = widthPx
        views.removeAll { it.get() == null }
        views.forEach { ref -> ref.get()?.let(::apply) }
    }

    private fun apply(statusBar: View) {
        val spacer = spacer(statusBar) ?: return
        if (spacer.visibility != View.VISIBLE) return
        val lp = spacer.layoutParams ?: return
        val base = systemWidth[statusBar] ?: lp.width
        val target = maxOf(base, requested)
        if (lp.width != target) {
            lp.width = target
            spacer.layoutParams = lp
        }
    }

    private fun spacer(statusBar: View): View? =
        runCatching { XposedHelpers.getObjectField(statusBar, "mCutoutSpace") as? View }.getOrNull()
}
