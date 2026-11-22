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

    /**
     * OPPO style: make room by sliding the two sides (translationX, animated on the RenderThread)
     * instead of resizing the cutout spacer. Resizing made the whole status bar re-measure for
     * ~16 frames at 15–30 ms each, right while the island was animating on the same main thread.
     */
    @Volatile var translateMode = false
        set(value) {
            if (field == value) return
            field = value
            views.forEach { ref -> ref.get()?.let { runCatching { if (value) clearSpacer(it) else clearTranslation(it); apply(it) } } }
        }

    fun register(statusBar: View) {
        // Only the built-in display has the punch-hole.
        if ((statusBar.display?.displayId ?: 0) != 0) return
        views.removeAll { it.get() == null || it.get() === statusBar }
        views += WeakReference(statusBar)
        // Notification icons come and go: re-check how far each side's content reaches.
        runCatching {
            statusBar.viewTreeObserver.addOnGlobalLayoutListener {
                if (translateMode && (reachLeft > 0 || reachRight > 0 || hideStart || hideBattery || faded.isNotEmpty() || pushed.isNotEmpty())) runCatching { applyTranslate(statusBar) }
            }
        }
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
        if (translateMode) { applyTranslate(statusBar); return }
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

    // ------------------------------------------------------------ translate mode

    private val lastShift = WeakHashMap<View, Float>()

    private fun sides(statusBar: View): Pair<View, View>? {
        val spacer = spacer(statusBar) ?: return null
        val parent = spacer.parent as? ViewGroup ?: return null
        val i = parent.indexOfChild(spacer)
        val start = parent.getChildAt(i - 1) ?: return null
        val end = parent.getChildAt(i + 1) ?: return null
        return start to end
    }

    private fun applyTranslate(statusBar: View) {
        val spacer = spacer(statusBar) ?: return
        val (start, end) = sides(statusBar) ?: return
        val active = spacer.visibility == View.VISIBLE
        val cx = layoutLeft(spacer) + spacer.width / 2f
        val d = statusBar.resources.displayMetrics.density
        // The start side never slides for the island's room; it's either in place or pushed off.
        slide(start, 0f, 300L)
        if (hideStart || hideBattery) {
            push(statusBar, start, end)
            measure(statusBar, cx, Float.MAX_VALUE, Float.MIN_VALUE)
            return
        }
        val left = if (active && reachLeft > 0) cx - reachLeft - 2 * d else Float.MAX_VALUE
        val right = if (active && reachRight > 0) cx + reachRight + 2 * d else Float.MIN_VALUE
        // Start side: notification icons under the island fade (fewer icons); if the clock or
        // anything else there would still be covered, the whole side slides off the left edge.
        fadeColliding(statusBar, left)
        val notif = notificationIcons(statusBar)
        val startClash = leaves(start, skip = notif).any { layoutLeft(it) + it.width > left }
        if (startClash) pushSide(statusBar, start, toLeft = true) else unpushSide(start)
        // End side: slides right as far as there's room; if that isn't enough, it slides off.
        val endLeft = leaves(end).minOfOrNull { layoutLeft(it) }
        val endRight = leaves(end).maxOfOrNull { layoutLeft(it) + it.width }
        val need = if (endLeft != null) (right - endLeft).coerceAtLeast(0f) else 0f
        val room = if (endRight != null) (statusBar.width - endRight - 2 * d).coerceAtLeast(0f) else 0f
        if (need > room) {
            slide(end, 0f, 280L)
            pushSide(statusBar, end, toLeft = false)
        } else {
            unpushSide(end)
            slide(end, need, 320L)
        }
        measure(statusBar, cx, left, right)
    }

    /** x of [v] in the status bar window from layout positions (ignores our translations). */
    private fun layoutLeft(v: View): Float {
        var x = 0f
        var cur: View? = v
        while (cur != null) {
            x += cur.left
            val p = cur.parent as? View ?: break
            x -= p.scrollX
            cur = p
        }
        return x
    }

    /** Visible leaf views of [root] (skipping the [skip] subtree). */
    private fun leaves(root: View, skip: View? = null): List<View> {
        val out = mutableListOf<View>()
        fun walk(v: View, depth: Int) {
            if (v === skip || v.visibility != View.VISIBLE || v.width <= 0) return
            val g = v as? ViewGroup
            if (g != null && depth < 8 && (0 until g.childCount).any { g.getChildAt(it).visibility == View.VISIBLE }) {
                for (i in 0 until g.childCount) walk(g.getChildAt(i), depth + 1)
            } else out += v
        }
        walk(root, 0)
        return out
    }

    private fun notificationIcons(statusBar: View): View? {
        val id = statusBar.resources.getIdentifier("notificationIcons", "id", statusBar.context.packageName)
        return if (id != 0) statusBar.findViewById(id) else null
    }

    /**
     * Measured on screen (what the user sees): visible items of either side that the island
     * still covers after this pass, for the status report.
     */
    private fun measure(statusBar: View, cx: Float, left: Float, right: Float) {
        statusBar.postDelayed({
            runCatching {
                val (start, end) = sides(statusBar) ?: return@runCatching
                val loc = IntArray(2)
                fun covered(v: View): Boolean {
                    if (v.alpha < 0.5f) return false
                    var a = 1f; var p: View? = v.parent as? View
                    while (p != null && p !== statusBar) { a *= p.alpha; p = p.parent as? View }
                    if (a < 0.5f) return false
                    v.getLocationInWindow(loc)
                    val l = loc[0].toFloat(); val r = l + v.width
                    return r > left && l < right && r > 0 && l < statusBar.width
                }
                val ls = leaves(start).count(::covered)
                val rs = leaves(end).count(::covered)
                Hooks.status["statusBarRoom"] = "island ${left.toInt()}..${right.toInt()} (cx ${cx.toInt()}); covered items: start=$ls end=$rs; " +
                    "start dx=${start.translationX.toInt()} end dx=${end.translationX.toInt()} pushed=${pushed.size}"
            }
        }, 600)
    }

    private val slideCurve = android.view.animation.PathInterpolator(0.3f, 0f, 0.1f, 1f)

    /** Slides on the RenderThread (see RtAnim): no status bar frames on the main thread. */
    private fun slide(v: View, to: Float, ms: Long) {
        if (lastShift[v] == to) return
        lastShift[v] = to
        RtAnim.animate(v, RtAnim.TRANSLATION_X, to, ms, slideCurve)
        Hooks.status["statusBarSlide"] = RtAnim.status
    }

    // ------------------------------------------------------------ notification icons

    private val faded = WeakHashMap<View, Boolean>()

    private fun fadeColliding(statusBar: View, limit: Float) {
        val res = statusBar.resources
        val id = res.getIdentifier("notificationIcons", "id", statusBar.context.packageName)
        val icons = (if (id != 0) statusBar.findViewById<View>(id) else null) as? ViewGroup
        if (icons == null) { Hooks.status["notifIcons"] = "container not found (id=$id)"; return }
        val loc = IntArray(2)
        var hidden = 0
        for (i in 0 until icons.childCount) {
            val v = icons.getChildAt(i)
            v.getLocationInWindow(loc)
            // Icons are placed by the container through translationX: their drawn position is it.
            val right = loc[0] + v.width * v.scaleX
            val hide = right > limit
            if (hide) hidden++
            if (hide && v.alpha > 0f) {
                faded[v] = true
                RtAnim.animate(v, RtAnim.ALPHA, 0f, 140, slideCurve)
            } else if (!hide && faded.remove(v) == true) {
                RtAnim.animate(v, RtAnim.ALPHA, 1f, 200, slideCurve)
            }
        }
        Hooks.status["notifIcons"] = "${icons.javaClass.simpleName} ${icons.childCount} icons, $hidden under the island (limit ${limit.toInt()})"
    }

    // ------------------------------------------------------------ push off (charging capsule)

    /** Views we pushed off the edges, with their order (for the stagger back). */
    private val pushed = WeakHashMap<View, Int>()
    private val pushOut = android.view.animation.PathInterpolator(0.4f, 0f, 0.2f, 1f)
    private val pushBack = android.view.animation.OvershootInterpolator(1.15f)

    /** The groups on one side (descending through single-child wrappers). */
    private fun items(root: View): List<View> {
        var v = root
        while (v is ViewGroup) {
            val kids = (0 until v.childCount).map { v.getChildAt(it) as View }.filter { it.visibility == View.VISIBLE && it.width > 0 }
            if (kids.size == 1 && kids[0] is ViewGroup) v = kids[0]
            else return if (kids.isEmpty() && v !== root) listOf(v) else kids
        }
        return listOf(v)
    }

    // ------------------------------------------------------------ nudge (OPPO)

    /** 0 → 1 quickly, then eases back to 0: the property returns to where it was. */
    private val bump = android.animation.TimeInterpolator { t ->
        val peak = 0.36f
        if (t < peak) { val x = t / peak; 1f - (1f - x) * (1f - x) }
        else { val x = (t - peak) / (1f - peak); 1f - x * x * (3f - 2f * x) }
    }

    /**
     * ColorOS nudges the status bar with the pill: when it overshoots wider, both sides lean out
     * by ~1 dp and settle back; when it breathes in, they lean in (measured in the owner's
     * owner-island-switching.mp4: ±2 px at 720 px, ≈350 ms). [px] > 0 = outwards. Runs on the
     * RenderThread on each side's inner groups (not the containers, which carry the room slide).
     */
    fun nudge(px: Float, ms: Long) {
        if (!translateMode || hideStart || hideBattery || pushed.isNotEmpty() || kotlin.math.abs(px) < 0.5f) return
        views.forEach { ref ->
            val sb = ref.get() ?: return@forEach
            runCatching {
                val (start, end) = sides(sb) ?: return@runCatching
                // The side containers themselves (what's drawn on every build), from where the
                // room-making left them, out and back to exactly there.
                val sBase = lastShift[start] ?: 0f
                val eBase = lastShift[end] ?: 0f
                RtAnim.animate(start, RtAnim.TRANSLATION_X, sBase - px, ms, bump, from = sBase)
                RtAnim.animate(end, RtAnim.TRANSLATION_X, eBase + px, ms, bump, from = eBase)
            }
        }
    }

    /**
     * Both sides slide off their edges (clock and notifications left, system icons and battery
     * right), the ones next to the island first, fading as they go.
     */
    private fun push(statusBar: View, start: View, end: View) {
        val d = statusBar.resources.displayMetrics.density
        val loc = IntArray(2)
        fun left(v: View): Float = layoutLeft(v)
        val startItems = items(start).ifEmpty { listOf(start) }.sortedByDescending { left(it) + it.width }
        val endItems = items(end).ifEmpty { listOf(end) }.sortedBy { left(it) }
        startItems.forEachIndexed { i, v ->
            if (pushed.containsKey(v)) return@forEachIndexed
            pushed[v] = i
            val to = -(left(v) + v.width + 16 * d)
            RtAnim.animate(v, RtAnim.TRANSLATION_X, to, 380, pushOut, i * 40L)
            RtAnim.animate(v, RtAnim.ALPHA, 0f, 300, pushOut, i * 40L + 60)
        }
        endItems.forEachIndexed { i, v ->
            if (pushed.containsKey(v)) return@forEachIndexed
            pushed[v] = i
            val to = statusBar.width - left(v) + 16 * d
            RtAnim.animate(v, RtAnim.TRANSLATION_X, to, 380, pushOut, i * 40L)
            RtAnim.animate(v, RtAnim.ALPHA, 0f, 300, pushOut, i * 40L + 60)
        }
        fun desc(v: View): String = runCatching {
            (if (v.id != View.NO_ID) v.resources.getResourceEntryName(v.id) else v.javaClass.simpleName) + "[w=${v.width} vis=${v.visibility}]"
        }.getOrDefault("?")
        Hooks.status["statusBarPush"] = "${startItems.size}+${endItems.size} items ${RtAnim.status}; end=" +
            (end as? ViewGroup)?.let { g -> (0 until g.childCount).joinToString { desc(g.getChildAt(it)) } }
    }

    /** One side slides off its edge (its groups staggered from the island outwards). */
    private fun pushSide(statusBar: View, side: View, toLeft: Boolean) {
        val d = statusBar.resources.displayMetrics.density
        val items = items(side).ifEmpty { listOf(side) }
            .let { l -> if (toLeft) l.sortedByDescending { layoutLeft(it) + it.width } else l.sortedBy { layoutLeft(it) } }
        items.forEachIndexed { i, v ->
            if (pushed.containsKey(v)) return@forEachIndexed
            pushed[v] = i
            val to = if (toLeft) -(layoutLeft(v) + v.width + 16 * d) else statusBar.width - layoutLeft(v) + 16 * d
            RtAnim.animate(v, RtAnim.TRANSLATION_X, to, 380, pushOut, i * 40L)
            RtAnim.animate(v, RtAnim.ALPHA, 0f, 300, pushOut, i * 40L + 60)
        }
    }

    /** Bring back what was pushed off on [side]. */
    private fun unpushSide(side: View) {
        val mine = pushed.keys.filter { v -> generateSequence(v) { it.parent as? View }.any { it === side } }
        mine.forEach { v ->
            val i = pushed.remove(v) ?: 0
            RtAnim.animate(v, RtAnim.TRANSLATION_X, 0f, 460, pushBack, i * 45L)
            RtAnim.animate(v, RtAnim.ALPHA, 1f, 260, slideCurve, i * 45L)
        }
    }

    /** Everything slides back in (outermost last) with a small overshoot. */
    private fun unpush() {
        if (pushed.isEmpty()) return
        pushed.forEach { (v, i) ->
            RtAnim.animate(v, RtAnim.TRANSLATION_X, 0f, 460, pushBack, i * 45L)
            RtAnim.animate(v, RtAnim.ALPHA, 1f, 260, slideCurve, i * 45L)
        }
        pushed.clear()
    }

    /** Right-most (or left-most) edge of the visible leaf views in [v], in window px. */
    private fun edge(v: View, right: Boolean): Float? {
        var best: Float? = null
        val loc = IntArray(2)
        fun walk(x: View, depth: Int) {
            if (x.visibility != View.VISIBLE || x.alpha <= 0.01f || x.width <= 0) return
            val group = x as? ViewGroup
            val hasKids = group != null && depth < 7 && (0 until group.childCount).any { group.getChildAt(it).visibility == View.VISIBLE }
            if (hasKids) { for (i in 0 until group!!.childCount) walk(group.getChildAt(i), depth + 1); return }
            x.getLocationInWindow(loc)
            val e = if (right) loc[0] + x.width * x.scaleX else loc[0].toFloat()
            best = best?.let { if (right) maxOf(it, e) else minOf(it, e) } ?: e
        }
        walk(v, 0)
        return best
    }

    private fun clearTranslation(statusBar: View) {
        val (start, end) = sides(statusBar) ?: return
        lastShift.remove(start); lastShift.remove(end)
        unpush()
        faded.keys.toList().forEach { RtAnim.animate(it, RtAnim.ALPHA, 1f, 150, slideCurve) }
        faded.clear()
        RtAnim.cancel(start, RtAnim.TRANSLATION_X); RtAnim.cancel(end, RtAnim.TRANSLATION_X)
        start.animate().cancel(); end.animate().cancel()
        start.translationX = 0f; end.translationX = 0f
    }

    private fun clearSpacer(statusBar: View) {
        val spacer = spacer(statusBar) ?: return
        val lp = spacer.layoutParams ?: return
        val base = systemWidth[statusBar] ?: lp.width
        if (lp.width != base) { lp.width = base; spacer.layoutParams = lp }
        val (start, end) = sides(statusBar) ?: return
        addPadding(start, 0, 0)
        addPadding(end, 0, 0)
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
        // OPPO style: the whole status bar is pushed off both edges instead (see push()).
        if (translateMode) { applyTranslate(statusBar); return }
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
