package com.omnipixel.xposed

import android.view.View
import android.view.ViewGroup
import de.robv.android.xposed.XposedHelpers
import java.lang.ref.WeakReference
import java.util.WeakHashMap

/**
 * Widens PhoneStatusBarView's `mCutoutSpace` spacer so the clock (start side) and the
 * status icons (end side) slide outward around the island, instead of the island just
 * covering them. SystemUI resets the spacer in updateCutoutLocation(); we re-apply after.
 *
 * The spacer sits centred between the start and end containers, so it can only clear the
 * same distance on both sides. It is widened to the *smaller* side's reach; whatever one
 * side needs beyond that becomes extra padding on that side's container (the spacer's
 * neighbour), so a bubble on the right doesn't squeeze the clock and icons on the left.
 */
object StatusBarBridge {
    private val views = mutableListOf<WeakReference<View>>()
    /** Width SystemUI itself last chose for the spacer, per status bar view. */
    private val systemWidth = WeakHashMap<View, Int>()
    /** Padding (start, end) a container had before we added to it, and what we last set. */
    private val basePadding = WeakHashMap<View, IntArray>()
    private val ourPadding = WeakHashMap<View, IntArray>()

    /** How far the island reaches left/right of the camera's centre, in px (0 = nothing). */
    @Volatile private var reachLeft = 0
    @Volatile private var reachRight = 0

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
    fun request(leftPx: Int, rightPx: Int) {
        if (leftPx == reachLeft && rightPx == reachRight) return
        reachLeft = leftPx
        reachRight = rightPx
        views.removeAll { it.get() == null }
        views.forEach { ref -> ref.get()?.let(::apply) }
    }

    private fun apply(statusBar: View) {
        val spacer = spacer(statusBar) ?: return
        val lp = spacer.layoutParams ?: return
        val base = systemWidth[statusBar] ?: lp.width
        val active = spacer.visibility == View.VISIBLE && (reachLeft > 0 || reachRight > 0)

        // Symmetric part: enough for the smaller side.
        val target = if (active) maxOf(base, 2 * minOf(reachLeft, reachRight)) else base
        if (lp.width != target) {
            lp.width = target
            spacer.layoutParams = lp
        }

        // Asymmetric part: the wider side's container gives up the rest.
        val half = target / 2
        val extraStart = if (active) (reachLeft - half).coerceAtLeast(0) else 0
        val extraEnd = if (active) (reachRight - half).coerceAtLeast(0) else 0
        val parent = spacer.parent as? ViewGroup ?: return
        val i = parent.indexOfChild(spacer)
        parent.getChildAt(i - 1)?.let { addPadding(it, start = 0, end = extraStart) }
        parent.getChildAt(i + 1)?.let { addPadding(it, start = extraEnd, end = 0) }
    }

    /** Sets [v]'s relative padding to its own padding plus ours (restores it with 0, 0). */
    private fun addPadding(v: View, start: Int, end: Int) {
        val current = intArrayOf(v.paddingStart, v.paddingEnd)
        // If SystemUI changed the padding since we last touched it, that's the new baseline.
        if (!current.contentEquals(ourPadding[v])) basePadding[v] = current
        val b = basePadding.getOrPut(v) { current }
        val want = intArrayOf(b[0] + start, b[1] + end)
        if (!want.contentEquals(current)) {
            v.setPaddingRelative(want[0], v.paddingTop, want[1], v.paddingBottom)
        }
        ourPadding[v] = want
    }

    // ------------------------------------------------------------ OPPO charging capsule

    /** Battery icon hidden (the capsule shows the battery) / clock side pushed off screen. */
    @Volatile private var hideBattery = false
    @Volatile private var hideStart = false
    private var loggedTree = false
    private val batteryIds = listOf("battery", "battery_meter_view", "unified_battery", "battery_icon")

    /**
     * While the OPPO charging capsule shows, the status bar's battery icon goes (the other icons
     * close up), and for the wide "Fast charging" capsule the clock side slides off the left edge.
     * Only plain View properties of SystemUI's own views; restored when it ends.
     */
    fun setChargingChrome(battery: Boolean, start: Boolean) {
        if (battery == hideBattery && start == hideStart) return
        hideBattery = battery
        hideStart = start
        views.removeAll { it.get() == null }
        views.forEach { ref -> ref.get()?.let { runCatching { applyChrome(it) }.onFailure { e -> Hooks.log("chrome: $e") } } }
    }

    private fun applyChrome(statusBar: View) {
        findBattery(statusBar)?.let { b ->
            val want = if (hideBattery) View.GONE else View.VISIBLE
            if (hideBattery) {
                b.animate().alpha(0f).setDuration(120).withEndAction { if (hideBattery) b.visibility = View.GONE }.start()
            } else if (b.visibility == View.GONE || b.alpha < 1f) {
                b.visibility = want
                b.animate().alpha(1f).setDuration(220).start()
            }
            Hooks.status["batteryIcon"] = "ok (${b.javaClass.simpleName})"
        } ?: run { Hooks.status["batteryIcon"] = "not found" }
        val spacer = spacer(statusBar) ?: return
        val parent = spacer.parent as? ViewGroup ?: return
        val start = parent.getChildAt(parent.indexOfChild(spacer) - 1) ?: return
        val off = -(start.right + 24f * statusBar.resources.displayMetrics.density)
        start.animate().translationX(if (hideStart) off else 0f).setDuration(if (hideStart) 320 else 380)
            .setInterpolator(android.view.animation.PathInterpolator(0.3f, 0f, 0.1f, 1f)).start()
    }

    private fun findBattery(root: View): View? {
        val res = root.resources
        for (name in batteryIds) {
            val id = res.getIdentifier(name, "id", root.context.packageName)
            if (id != 0) root.findViewById<View>(id)?.let { return it }
        }
        // Android 17: the battery is a ComposeView (no id) after system_icons.
        val sysId = res.getIdentifier("system_icons", "id", root.context.packageName)
        val endId = res.getIdentifier("status_bar_end_side_content", "id", root.context.packageName)
        // The battery ComposeView sits in the end-side content, next to system_icons.
        val scope = (if (endId != 0) root.findViewById<View>(endId) else null)
            ?: (if (sysId != 0) root.findViewById<View>(sysId) else null)
        scope?.let { sys ->
            fun compose(v: View): View? {
                if (v.javaClass.name.endsWith(".ComposeView")) return v
                if (v is ViewGroup) for (i in 0 until v.childCount) compose(v.getChildAt(i))?.let { return it }
                return null
            }
            compose(sys)?.let { return it }
        }
        if (!loggedTree) {
            loggedTree = true
            fun dump(v: View, d: Int) {
                val name = runCatching { if (v.id != View.NO_ID) res.getResourceEntryName(v.id) else "-" }.getOrDefault("?")
                Hooks.log("sb: " + "  ".repeat(d) + v.javaClass.name + " #" + name)
                if (v is ViewGroup && d < 8) for (i in 0 until v.childCount) dump(v.getChildAt(i), d + 1)
            }
            Hooks.log("sb: system_icons=$sysId end=$endId scope=${scope?.javaClass?.name}")
            dump(root, 0)
        }
        fun walk(v: View): View? {
            if (v.javaClass.name.contains("Battery", ignoreCase = true)) return v
            if (v is ViewGroup) for (i in 0 until v.childCount) walk(v.getChildAt(i))?.let { return it }
            return null
        }
        return walk(root)
    }

    private fun spacer(statusBar: View): View? =
        runCatching { XposedHelpers.getObjectField(statusBar, "mCutoutSpace") as? View }.getOrNull()
}
