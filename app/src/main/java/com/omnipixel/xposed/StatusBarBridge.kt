package com.omnipixel.xposed

import android.view.View
import com.omnipixel.hypercapsule.Island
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
        val shrinking = leftPx < reachLeft || rightPx < reachRight
        reachLeft = leftPx
        reachRight = rightPx
        views.removeAll { it.get() == null }
        // Growing: make room at once (ahead of the pill). Shrinking: let the pill recede first,
        // then the icons come back into the space it left.
        val seq = ++requestSeq
        views.forEach { ref ->
            ref.get()?.let { sb ->
                if (shrinking) sb.postDelayed({ if (seq == requestSeq) apply(sb) }, RESTORE_DELAY_MS) else apply(sb)
            }
        }
    }

    private var requestSeq = 0
    private const val RESTORE_DELAY_MS = 150L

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
        // Only something that stays (the clock, chips) clashing pushes the side off; notification
        // icons are faded one by one above, nearest the island first.
        val clashing = leaves(start, skip = notif).filter { it.alpha > 0f && drawnLeft(it, start) + it.width * it.scaleX > left }
        Hooks.status["startTree"] = run {
            val out = StringBuilder()
            fun walk(v: View, d: Int) {
                if (d > 7) return
                out.append("${"  ".repeat(d)}${v.javaClass.simpleName}#${desc(v)} x=${layoutLeft(v).toInt()} w=${v.width} v=${v.visibility}; ")
                (v as? ViewGroup)?.let { g -> for (i in 0 until g.childCount) walk(g.getChildAt(i), d + 1) }
            }
            walk(start, 0); out.toString().take(1500)
        }
        Hooks.status["statusBarStart"] = "clash=" + clashing.joinToString { desc(it) + "@" + drawnLeft(it, start).toInt() }
        if (clashing.isNotEmpty()) pushSide(statusBar, start, toLeft = true) else unpushSide(start)
        // The start side may swing out as far as the left corner's curve allows (not the padding).
        leaves(start, skip = notif).minByOrNull { drawnLeft(it, start) }?.let { first ->
            val sl = drawnLeft(first, start)
            // The clock's glyphs sit like the right side's icons (centred in the bar).
            val glyphTop = if (iconTop > 0f) iconTop else statusBar.height * 0.3f
            val le = cornerEdge(statusBar, start, glyphTop, right = false)
            spring(start).minX = (le - sl).coerceAtMost(0f)
            Hooks.status["statusBarEdges"] = "leftEdge=${le.toInt()} clockX=${sl.toInt()}"
        }
        // End side: slides right only as far as its real slack (to the status bar's content edge,
        // inside its padding: the battery was being cut off there). If that's not enough, the
        // least important icons nearest the island fade out first (mute / DND, then signal,
        // then Wi-Fi); the battery always stays. Only if even that fails does the side slide off.
        val compose = leaves(end).firstOrNull { it.javaClass.name.contains("ComposeView") }
        val icons = compose?.let { composeIcons(it) }
        if (compose != null && icons != null && icons.isNotEmpty()) {
            // Android 17: the system icons are one Compose view. Its icons (from its accessibility
            // tree) hide nearest the island first by clipping the view at an icon boundary; the
            // battery (last) is never hidden and the side never moves past its slack.
            iconTop = icons.minOf { it.second.top }
            val edge = cornerEdge(statusBar, end, iconTop, right = true)
            val room = (edge - icons.last().second.right).coerceAtLeast(0f)
            var k = 0
            while (k < icons.size - 1 && right - icons[k].second.left > room) k++
            var need = (right - icons[k].second.left).coerceAtLeast(0f).coerceAtMost(room)
            // Keep a little outward travel for the follow motion: if the edge slack is tiny, use
            // the gap the hidden icon left next to the island instead.
            val want = 8 * d
            if (room - need < want) {
                val gap = (icons[k].second.left + need - right - 2 * d).coerceAtLeast(0f)
                need -= minOf(want - (room - need), gap)
            }
            unpushSide(end)
            slide(end, need, 320L)
            endSlack = room - need
            spring(end).maxX = need + endSlack
            clipTo(compose, if (k == 0) null else icons[k].second.left - 2 * d - layoutLeft(compose), k)
            endHiddenNames = icons.take(k).map { it.first }
            Hooks.status["statusBarEnd"] = "compose: edge=${edge.toInt()} room=${room.toInt()} hide=${endHiddenNames} keep=" + icons.drop(k).joinToString { it.first + "@" + it.second.left.toInt() }
            measure(statusBar, cx, left, right)
            return
        }
        val ls = leaves(end).sortedBy { drawnLeft(it, end) }
        val endRight = ls.maxOfOrNull { drawnLeft(it, end) + it.width }
        val edge = cornerEdge(statusBar, end, ls.minOfOrNull { it.top.toFloat() + (it.parent as? View)?.let { p -> layoutTop(p) }.orZero() } ?: 0f, right = true)
        val room = if (endRight != null) (edge - endRight).coerceAtLeast(0f) else 0f
        var k = 0
        while (k < ls.size - 1 && right - drawnLeft(ls[k], end) > room) k++
        val need = if (ls.isNotEmpty()) (right - drawnLeft(ls[k], end)).coerceAtLeast(0f) else 0f
        Hooks.status["statusBarEnd"] = "hide=" + ls.take(k).joinToString { desc(it) } + " keep=" + ls.drop(k).joinToString { desc(it) + "@" + drawnLeft(it, end).toInt() }
        if (need > room) {
            fadeEnd(ls, 0)
            slide(end, 0f, 280L)
            pushSide(statusBar, end, toLeft = false)
            endSlack = 0f
        } else {
            unpushSide(end)
            fadeEnd(ls, k)
            slide(end, need, 320L)
            endSlack = room - need
            spring(end).maxX = need + endSlack
        }
        measure(statusBar, cx, left, right)
    }

    @Volatile private var endHiddenNames: List<String> = emptyList()
    /** Top of the system icons' glyphs (window px), for the corner-curve limits. */
    @Volatile private var iconTop = 0f
    private val clipState = WeakHashMap<View, android.animation.ValueAnimator>()
    private val clipNow = WeakHashMap<View, Float>()

    /**
     * Icons of a Compose status-bar view, left to right: (label, bounds in window px), from its
     * accessibility node provider (public API; the icons carry content descriptions).
     */
    private fun composeIcons(host: View): List<Pair<String, android.graphics.RectF>>? = runCatching {
        // The provider is on the inner AndroidComposeView, not the ComposeView wrapper.
        val v = generateSequence(listOf(host)) { l -> l.flatMap { x -> (x as? ViewGroup)?.let { g -> (0 until g.childCount).map { g.getChildAt(it) } } ?: emptyList() }.takeIf { it.isNotEmpty() } }
            .flatten().firstOrNull { it.javaClass.name.endsWith("AndroidComposeView") } ?: host
        val provider = v.accessibilityNodeProvider ?: run { Hooks.status["statusBarA11y"] = "no provider"; return null }
        val root = provider.createAccessibilityNodeInfo(android.view.accessibility.AccessibilityNodeProvider.HOST_VIEW_ID) ?: return null
        val rootR = android.graphics.Rect(); root.getBoundsInScreen(rootR)
        // Icon x relative to the Compose view (same convention as its root node), placed at the
        // view's layout position: window x without any of our translations.
        val baseX = layoutLeft(v)
        val sbTop = run { val l = IntArray(2); (host.rootView ?: host).getLocationOnScreen(l); l[1] }
        val out = mutableListOf<Pair<String, android.graphics.RectF>>()
        fun walk(info: android.view.accessibility.AccessibilityNodeInfo, depth: Int) {
            val r = android.graphics.Rect(); info.getBoundsInScreen(r)
            val label = (info.contentDescription ?: info.text)?.toString()
            if (label != null && r.width() > 0 && r.width() < v.width * 0.6f) {
                out += label.take(18) to android.graphics.RectF(baseX + r.left - rootR.left, (r.top - sbTop).toFloat(),
                    baseX + r.right - rootR.left, (r.bottom - sbTop).toFloat())
            } else if (depth < 6) {
                val ids = runCatching {
                    // Children are virtual views: walk them through the provider.
                    val m = info.javaClass.getMethod("getChildNodeIds")
                    val arr = m.invoke(info)
                    val size = arr.javaClass.getMethod("size").invoke(arr) as Int
                    (0 until size).map { arr.javaClass.getMethod("get", Int::class.javaPrimitiveType).invoke(arr, it) as Long }
                }.getOrNull()
                ids?.forEach { id ->
                    val virt = (id shr 32).toInt()
                    provider.createAccessibilityNodeInfo(virt)?.let { walk(it, depth + 1) }
                }
            }
        }
        walk(root, 0)
        Hooks.status["statusBarA11y"] = "provider=${provider.javaClass.simpleName} root=${root.className} kids=${root.childCount} found=${out.size} " +
            runCatching { root.javaClass.getMethod("getChildNodeIds").invoke(root).toString().take(80) }.getOrElse { "ids: $it" }
        out.sortedBy { it.second.left }
    }.onFailure { Hooks.status["statusBarEnd"] = "compose icons: $it" }.getOrNull()

    /** Clip [v] from the left to [x] (view px; null = no clip), animated (~150 ms). */
    private fun clipTo(v: View, x: Float?, count: Int) {
        val target = x ?: 0f
        val from = clipNow[v] ?: 0f
        if (kotlin.math.abs(target - from) < 0.5f) return
        clipState.remove(v)?.cancel()
        val a = android.animation.ValueAnimator.ofFloat(from, target).setDuration(if (target > from) 90 else 260)
        a.interpolator = if (target > from) slideCurve else pushBack
        a.addUpdateListener { an ->
            val cx = an.animatedValue as Float
            clipNow[v] = cx
            v.clipBounds = if (cx <= 0.5f) null else android.graphics.Rect(cx.toInt(), -v.height, v.width, v.height * 2)
        }
        clipState[v] = a
        a.start()
    }

    /** Room left on the end side after the room slide (px), so nudges never push past the edge. */
    @Volatile private var endSlack = 0f
    private val endFaded = WeakHashMap<View, Boolean>()

    /**
     * How far right [side]'s content may be drawn: the screen's rounded corner, not the status
     * bar's padding. For content spanning [top]..[bottom] (window px), the curve's x at the
     * content's top (the corner is above), minus a small margin. Also turns off the padding /
     * children clipping along the chain so the sides can actually move into that space.
     */
    private fun cornerEdge(statusBar: View, side: View, top: Float, right: Boolean): Float {
        unclip(statusBar, side)
        val w = statusBar.width.toFloat()
        val margin = 8f
        val corner = runCatching {
            val disp = statusBar.display
            disp.getRoundedCorner(if (right) android.view.RoundedCorner.POSITION_TOP_RIGHT else android.view.RoundedCorner.POSITION_TOP_LEFT)
        }.getOrNull() ?: return if (right) contentEdge(statusBar, side) else 0f
        val r = corner.radius.toFloat()
        val c = corner.center
        val loc = IntArray(2); statusBar.getLocationOnScreen(loc)
        val cy = c.y - loc[1]; val cx = c.x - loc[0]
        val dy = cy - top
        return if (dy <= 0f) (if (right) w - margin else margin)
        else {
            val dx = kotlin.math.sqrt((r * r - dy * dy).coerceAtLeast(0f))
            if (right) cx + dx - margin else cx - dx + margin
        }
    }

    private val unclipped = java.util.Collections.newSetFromMap(WeakHashMap<View, Boolean>())

    private fun unclip(statusBar: View, side: View) {
        var v: View? = side
        while (v != null) {
            if (v is ViewGroup && unclipped.add(v)) { v.clipChildren = false; v.clipToPadding = false }
            if (v === statusBar) break
            v = v.parent as? View
        }
        (side as? ViewGroup)?.let { g -> for (i in 0 until g.childCount) (g.getChildAt(i) as? ViewGroup)?.let { if (unclipped.add(it)) { it.clipChildren = false; it.clipToPadding = false } } }
    }

    /** Right content edge for [side]: its parent's and the status bar's inner (padded) edge. */
    private fun contentEdge(statusBar: View, side: View): Float {
        var edge = (statusBar.width - statusBar.paddingRight).toFloat()
        var p = side.parent as? View
        while (p != null && p !== statusBar) {
            edge = minOf(edge, layoutLeft(p) + p.width - p.paddingRight)
            p = p.parent as? View
        }
        return edge
    }

    /** Fades the first [count] end-side icons (nearest the island), shows the rest. */
    private var restoreOrder = 0

    private fun fadeEnd(ls: List<View>, count: Int) {
        restoreOrder = 0
        // Restoring: iterate from the outermost (rightmost) so the nearest-the-island comes back last.
        ls.withIndex().sortedByDescending { if (it.index < count) -1 else it.index }.forEach { (i, v) ->
            // Scale, not alpha: StatusIconContainer resets its icons' alpha on every state pass.
            if (i < count) {
                if (endFaded.put(v, true) == null) {
                    RtAnim.animate(v, RtAnim.SCALE_X, 0f, 160, slideCurve); RtAnim.animate(v, RtAnim.SCALE_Y, 0f, 160, slideCurve)
                }
            } else if (endFaded.remove(v) == true) {
                // Back one at a time: the one nearest the island (hidden first) last.
                val delay = restoreOrder++ * 25L
                RtAnim.animate(v, RtAnim.SCALE_X, 1f, 260, pushBack, delay); RtAnim.animate(v, RtAnim.SCALE_Y, 1f, 260, pushBack, delay)
            }
        }
    }

    /**
     * Where [v] is drawn, without our own shift of [side]: layout plus the translations its
     * containers use for placement (StatusIconContainer and NotificationIconContainer place
     * their icons with translationX), excluding [side]'s and our transient item nudges.
     */
    private fun drawnLeft(v: View, side: View): Float {
        var x = layoutLeft(v)
        var cur: View? = v
        while (cur != null && cur !== side) {
            if (!pushed.containsKey(cur) && !endFaded.containsKey(cur)) x += cur.translationX
            cur = cur.parent as? View
        }
        return x
    }

    private fun desc(v: View): String = runCatching {
        (if (v.id != View.NO_ID) v.resources.getResourceEntryName(v.id) else null)
            ?: (v.contentDescription?.toString()?.take(14)) ?: v.javaClass.simpleName
    }.getOrDefault("?")

    private fun Float?.orZero() = this ?: 0f
    private fun layoutTop(v: View): Float {
        var y = 0f; var cur: View? = v
        while (cur != null) { y += cur.top; cur = cur.parent as? View }
        return y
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
            if (v.javaClass.name.endsWith("AndroidViewsHandler")) return
            if (v.javaClass.name.contains("ComposeView")) { out += v; return }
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
                    if (v.alpha < 0.5f || v.scaleX < 0.5f) return false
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
                    "start dx=${start.translationX.toInt()} end dx=${end.translationX.toInt()} pushed=${pushed.size} endSlack=${endSlack.toInt()} endHidden=${endFaded.size + endHiddenNames.size} ${endHiddenNames}"
            }
        }, 600)
    }

    private val slideCurve = android.view.animation.PathInterpolator(0.3f, 0f, 0.1f, 1f)

    /** Slides on the RenderThread (see RtAnim): no status bar frames on the main thread. */
    @Suppress("UNUSED_PARAMETER")
    private fun slide(v: View, to: Float, ms: Long) {
        lastShift[v] = to
        spring(v).retarget(to)
        Hooks.status["statusBarSlide"] = "springs"
    }

    private val springs = WeakHashMap<View, SideSpring>()
    private fun spring(v: View): SideSpring = springs.getOrPut(v) { SideSpring(v) }

    /**
     * The one owner of a side container's translationX: offset = room shift (+ lean), on a
     * retargetable spring (never restarted from a stale value); nudges are velocity kicks on the
     * same spring, so they overshoot and settle with it. Outward travel is kept inside [maxX]
     * (the end side's slack: nothing gets clipped). Re-applied before every draw, so a SystemUI
     * layout or recomposition can't leave it elsewhere or make it jump.
     */
    private class SideSpring(val v: View) : android.view.Choreographer.FrameCallback {
        var x = v.translationX
        var vel = 0f
        var target = x
        var lean = 0f
        var maxX = Float.MAX_VALUE
        var minX = -Float.MAX_VALUE
        private var running = false
        private var last = 0L
        private val k = 520f
        private val c = 2f * 0.62f * kotlin.math.sqrt(k)

        init {
            v.viewTreeObserver.addOnPreDrawListener { if (v.translationX != x) v.translationX = x; true }
        }

        fun retarget(t: Float) { target = t; start() }
        fun leanTo(px: Float) { lean = px; start() }
        /** A push of about [px] at its peak (outwards = sign of px). */
        fun kick(px: Float) { vel += px * kotlin.math.sqrt(k) * 1.7f; start() }
        fun snap(t: Float) { target = t; x = t; vel = 0f; lean = 0f; v.translationX = t }

        private fun start() {
            if (running) return
            running = true; last = 0L
            android.view.Choreographer.getInstance().postFrameCallback(this)
        }

        override fun doFrame(now: Long) {
            val dt = if (last == 0L) 1f / 120f else ((now - last) / 1e9f).coerceIn(0.001f, 0.033f)
            last = now
            val goal = target + lean
            val a = -k * (x - goal) - c * vel
            vel += a * dt
            x += vel * dt
            if (x > maxX) { x = maxX; if (vel > 0f) vel = 0f }
            if (x < minX) { x = minX; if (vel < 0f) vel = 0f }
            if (kotlin.math.abs(x - goal) < 0.15f && kotlin.math.abs(vel) < 4f) { x = goal; vel = 0f; running = false }
            v.translationX = x
            if (running) android.view.Choreographer.getInstance().postFrameCallback(this)
        }
    }

    // ------------------------------------------------------------ notification icons

    private val faded = WeakHashMap<View, Boolean>()

    private val iconClip = WeakHashMap<View, android.animation.ValueAnimator>()
    private val iconClipNow = WeakHashMap<View, Float>()
    private val TAG_WIDTH = 0x0e1a0001
    private val islandGone = java.util.Collections.newSetFromMap(WeakHashMap<View, Boolean>())
    private val watched = java.util.Collections.newSetFromMap(WeakHashMap<View, Boolean>())

    /** Notification key of a status bar icon view (StatusBarIconView.getNotification()). */
    private fun iconKey(v: View): String? = runCatching {
        (v.javaClass.getMethod("getNotification").invoke(v) as? android.service.notification.StatusBarNotification)?.key
    }.getOrNull() ?: runCatching { (XposedHelpers.getObjectField(v, "mNotification") as? android.service.notification.StatusBarNotification)?.key }.getOrNull()

    /**
     * Left side: (1) icons of notifications the island shows are GONE (the container packs the
     * rest next to the clock; the notification stays in the shade); (2) the icons the island
     * would cover (nearest it) are cut off by one clip on the container at an icon boundary.
     * Nothing per-icon is animated, so nothing can be left behind: earlier per-icon RenderNode
     * fades outlived the container's own alpha changes and left holes.
     */
    private fun fadeColliding(statusBar: View, limit: Float) {
        val res = statusBar.resources
        val id = res.getIdentifier("notificationIcons", "id", statusBar.context.packageName)
        val icons = (if (id != 0) statusBar.findViewById<View>(id) else null) as? ViewGroup
        if (icons == null) { Hooks.status["notifIcons"] = "container not found (id=$id)"; return }
        if (watched.add(icons)) {
            // Re-apply whenever the container's icons change (added, removed, re-sorted).
            icons.setOnHierarchyChangeListener(object : ViewGroup.OnHierarchyChangeListener {
                override fun onChildViewAdded(parent: View, child: View) { icons.post { refreshIcons() } }
                override fun onChildViewRemoved(parent: View, child: View) {
                    if (islandGone.remove(child)) {
                        (child.getTag(TAG_WIDTH) as? Int)?.let { w -> child.layoutParams = child.layoutParams?.also { it.width = w } }
                        child.visibility = View.VISIBLE
                    }
                    icons.post { refreshIcons() }
                }
            })
        }
        // Undo any per-icon fade an earlier version left on the RenderNode.
        faded.keys.toList().forEach { v -> RtAnim.cancel(v, RtAnim.ALPHA); v.alpha = 0.99f; v.alpha = 1f }
        faded.clear()
        // (1) Island activities' icons are taken out of the container's list itself (the
        // NotificationIconsViewData filter in Hooks): hiding the views here kept their slots
        // (gaps) or, at zero width, broke the container's measuring. Undo what older builds did.
        for (v in islandGone.toList()) {
            (v.getTag(TAG_WIDTH) as? Int)?.let { w -> v.layoutParams = v.layoutParams?.also { it.width = w } }
            v.visibility = View.VISIBLE
        }
        if (islandGone.isNotEmpty()) { islandGone.clear(); icons.requestLayout() }
        // (2) Clip off the icons the island would cover, at the left edge of the first one.
        val loc = IntArray(2)
        icons.getLocationInWindow(loc)
        val base = loc[0] - icons.translationX
        var clipAt: Float? = null
        var hidden = 0
        val visible = (0 until icons.childCount).map { icons.getChildAt(it) }.filter { it.visibility == View.VISIBLE && it.width > 0 }
            .sortedBy { it.left + it.translationX }
        for (v in visible) {
            val l = v.left + v.translationX
            if (base + l + v.width * v.scaleX > limit) { if (clipAt == null) clipAt = l; hidden++ }
        }
        clipIconsRight(icons, clipAt)
        Hooks.status["notifIcons"] = "${icons.childCount} icons, ${islandGone.size} island (gone), $hidden under the island (limit ${limit.toInt()}, clip ${clipAt?.toInt()}) w=${icons.width} kids=" +
            (0 until icons.childCount).joinToString(" ") { i -> icons.getChildAt(i).let { v -> "${v.left}+${v.translationX.toInt()}/${v.width}/v${v.visibility}/a${"%.1f".format(v.alpha)}" } }
    }

    /** Island activities changed: re-apply the icon filter now (not at SystemUI's next rebuild). */
    fun refreshIcons() {
        views.forEach { ref -> ref.get()?.let { sb -> runCatching {
            val id = sb.resources.getIdentifier("notificationIcons", "id", sb.context.packageName)
            if (id != 0) sb.findViewById<View>(id)?.let { it.requestLayout(); it.invalidate() }
            if (translateMode) applyTranslate(sb)
        } } }
    }

    /** Clip the icon container's right side at [x] (its px; null = none), quickly. */
    private fun clipIconsRight(v: View, x: Float?) {
        val target = x ?: (v.width + 4f * v.resources.displayMetrics.density)
        val from = iconClipNow[v] ?: v.width.toFloat() + 4f * v.resources.displayMetrics.density
        if (kotlin.math.abs(target - from) < 0.5f) return
        iconClip.remove(v)?.cancel()
        val a = android.animation.ValueAnimator.ofFloat(from, target).setDuration(if (target < from) 90 else 220)
        a.interpolator = slideCurve
        a.addUpdateListener { an ->
            val cx = an.animatedValue as Float
            iconClipNow[v] = cx
            v.clipBounds = if (cx >= v.width) null else android.graphics.Rect(-v.width, -v.height, cx.toInt(), v.height * 2)
        }
        iconClip[v] = a
        a.start()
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
            if (v.javaClass.name.contains("ComposeView")) return listOf(v)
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
    @Suppress("UNUSED_PARAMETER")
    fun nudge(px: Float, ms: Long, scale: Boolean = false) {
        if (!translateMode || hideStart || hideBattery || kotlin.math.abs(px) < 0.3f) return
        views.forEach { ref ->
            val sb = ref.get() ?: return@forEach
            runCatching {
                val (start, end) = sides(sb) ?: return@runCatching
                // Both sides get the same push (mirrored) on their one spring; the end side's
                // outward travel is capped by its slack inside the spring.
                spring(start).kick(-px)
                spring(end).kick(px)
                if (scale) {
                    items(start).maxByOrNull { layoutLeft(it) + it.width }?.let { bumpScale(it) }
                    items(end).minByOrNull { layoutLeft(it) }?.let { bumpScale(it) }
                }
            }
        }
    }

    private fun bumpScale(v: View) {
        if (pushed.containsKey(v) || endFaded.containsKey(v)) return
        RtAnim.animate(v, RtAnim.SCALE_X, 0.96f, 420, bump, 0L, from = 1f)
        RtAnim.animate(v, RtAnim.SCALE_Y, 0.96f, 420, bump, 0L, from = 1f)
    }

    /** Expanding into cards: the clock and icons dip and dim a little; back when they collapse. */
    fun dip(on: Boolean) {
        if (!translateMode) return
        views.forEach { ref ->
            val sb = ref.get() ?: return@forEach
            runCatching {
                val (start, end) = sides(sb) ?: return@runCatching
                val d = sb.resources.displayMetrics.density
                listOf(start, end).forEach { v ->
                    RtAnim.animate(v, RtAnim.ALPHA, if (on) 0.6f else 1f, if (on) 200 else 260, slideCurve)
                    RtAnim.animate(v, RtAnim.TRANSLATION_Y, if (on) 1.5f * d else 0f, if (on) 200 else 300, slideCurve)
                }
            }
        }
    }

    /** Pressing the pill: the icons next to it lean ≈ 2 px towards it (and back on release). */
    fun lean(on: Boolean) {
        if (!translateMode || hideStart || hideBattery) return
        views.forEach { ref ->
            val sb = ref.get() ?: return@forEach
            runCatching {
                val (start, end) = sides(sb) ?: return@runCatching
                val px = if (on) 2.5f * sb.resources.displayMetrics.density / 2.625f else 0f
                spring(start).leanTo(px)
                spring(end).leanTo(-px)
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
        spring(start).also { it.maxX = Float.MAX_VALUE }.snap(0f); spring(end).also { it.maxX = Float.MAX_VALUE }.snap(0f)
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
