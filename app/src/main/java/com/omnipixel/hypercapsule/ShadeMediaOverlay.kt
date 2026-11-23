package com.omnipixel.hypercapsule

import android.graphics.Rect
import android.os.SystemClock
import android.view.Choreographer
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityNodeProvider
import android.widget.FrameLayout
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import kotlinx.coroutines.launch
import java.lang.ref.WeakReference

/**
 * The Pixel's shade / QS / lock-screen media player drawn as HyperCapsule's ColorOS media card.
 *
 * Android 17's player is SystemUI's own Compose ("remedia"), which can't be restyled from
 * outside, and the old View player is compiled out. So our card is drawn in a view on top of the
 * shade window, kept exactly on each visible player page every frame. Pages are found through
 * the shade's accessibility tree (they carry the test id `qs_media_controls`, the title
 * `header_title`), so carousel paging and the shade's own motion are followed as they happen.
 * Taps are ours (buttons, tap → open the app); any drag is handed to the stock carousel / shade.
 * Sessions the island doesn't know stay stock. Any failure: the overlay goes away, stock shows.
 */
object ShadeMediaOverlay {
    @Volatile var enabled = true

    private class Page(val virtualId: Int, val rect: Rect, val title: String, val activityId: String?)

    private var root: WeakReference<ViewGroup>? = null
    private var host: Host? = null
    private var compose: ComposeView? = null
    private val pages = mutableStateListOf<PageState>()
    private var scanAt = 0L
    private var cached: List<Int> = emptyList()
    private var titles = mutableMapOf<Int, String>()
    private var fullW = 0
    private var running = false
    private var failures = 0
    private var slow = 0
    private var lastScanMs = 0L
    private var nodes = 0
    private var lost = false
    private var carouselId: Int? = null

    /** What the card composable draws: where, and which island activity. */
    class PageState(val left: Int, val top: Int, val w: Int, val h: Int, val clip: Rect, val activityId: String)

    /** Called while the shade is shown (or not); cheap when nothing changes. */
    fun onShade(visible: Boolean) {
        com.omnipixel.xposed.Hooks.status["shadeOverlayCall"] = "visible=$visible enabled=$enabled failures=$failures"
        if (!enabled || failures > 3) { detach(); return }
        if (visible) { attach(); start() } else { pages.clear(); host?.visibility = View.GONE }
    }

    private fun shadeRoot(): ViewGroup? = runCatching {
        val wmg = Class.forName("android.view.WindowManagerGlobal").getMethod("getInstance").invoke(null)
        val roots = wmg.javaClass.getDeclaredField("mRoots").apply { isAccessible = true }.get(wmg) as List<*>
        roots.firstNotNullOfOrNull { vri ->
            val v = vri?.javaClass?.getMethod("getView")?.invoke(vri) as? View ?: return@firstNotNullOfOrNull null
            val title = (v.layoutParams as? android.view.WindowManager.LayoutParams)?.title?.toString()
            if (title == "NotificationShade") v as? ViewGroup else null
        }
    }.getOrNull()

    private fun windowTitles(): String = runCatching {
        val wmg = Class.forName("android.view.WindowManagerGlobal").getMethod("getInstance").invoke(null)
        val roots = wmg.javaClass.getDeclaredField("mRoots").apply { isAccessible = true }.get(wmg) as List<*>
        roots.joinToString { vri -> ((vri?.javaClass?.getMethod("getView")?.invoke(vri) as? View)?.layoutParams as? android.view.WindowManager.LayoutParams)?.title?.toString() ?: "?" }
    }.getOrElse { "err $it" }

    private fun attach() {
        val r = root?.get()
        if (r != null && host?.parent === r) { host?.visibility = View.VISIBLE; return }
        val shade = shadeRoot() ?: run { com.omnipixel.xposed.Hooks.status["shadeOverlay"] = "no shade window: " + windowTitles(); return }
        runCatching {
            val c = Island.controller ?: return
            val ctx = c.windowRef.moduleContext(shade.context)
            val owner = IslandWindow.IslandOwner().also { it.resume() }
            val h = Host(ctx)
            h.setViewTreeLifecycleOwner(owner); h.setViewTreeSavedStateRegistryOwner(owner)
            val handler = kotlinx.coroutines.CoroutineExceptionHandler { _, t -> fail("composition", t) }
            val context = androidx.compose.ui.platform.AndroidUiDispatcher.Main + handler
            val recomposer = androidx.compose.runtime.Recomposer(context)
            kotlinx.coroutines.CoroutineScope(context).launch { recomposer.runRecomposeAndApplyChanges() }
            val cv = ComposeView(ctx).apply {
                setParentCompositionContext(recomposer)
                setContent { Cards(c) }
            }
            h.addView(cv, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            shade.addView(h, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            root = WeakReference(shade); host = h; compose = cv
            com.omnipixel.xposed.Hooks.status["shadeOverlay"] = "attached"
        }.onFailure { fail("attach", it) }
    }

    private fun detach() {
        running = false
        pages.clear()
        runCatching { host?.let { (it.parent as? ViewGroup)?.removeView(it) } }
        host = null; compose = null
    }

    private fun fail(where: String, t: Throwable) {
        failures++
        com.omnipixel.xposed.Hooks.status["shadeOverlay"] = "failed ($where): $t"
        com.omnipixel.xposed.Hooks.log("shade overlay $where: $t")
        android.os.Handler(android.os.Looper.getMainLooper()).post { detach() }
    }

    // ------------------------------------------------------------ tracking

    private val frame = object : Choreographer.FrameCallback {
        override fun doFrame(now: Long) {
            if (!running) return
            runCatching { track() }.onFailure { fail("track", it) }
            if (running) Choreographer.getInstance().postFrameCallback(this)
        }
    }

    private fun start() {
        if (running) return
        running = true
        Choreographer.getInstance().postFrameCallback(frame)
    }

    /** The shade's Compose host with an accessibility provider. */
    private fun provider(): Pair<View, AccessibilityNodeProvider>? {
        val r = root?.get() ?: return null
        fun find(v: View): View? {
            if (v === host) return null
            if (v.javaClass.name.endsWith("AndroidComposeView") && v.isShown) return v
            (v as? ViewGroup)?.let { g -> for (i in 0 until g.childCount) find(g.getChildAt(i))?.let { return it } }
            return null
        }
        val v = find(r) ?: return null
        return v to (v.accessibilityNodeProvider ?: return null)
    }

    private fun track() {
        val r = root?.get()
        if (r == null || !r.isShown) { pages.clear(); running = false; return }
        val (cv, p) = provider() ?: run { pages.clear(); return }
        val now = SystemClock.uptimeMillis()
        // Full scan only now and then (it walks the whole tree); bounds every frame.
        // Never more often than every 400 ms (1.5 s while nothing is found): it ran every frame
        // on the lock screen once and froze SystemUI.
        val every = if (cached.isEmpty()) 1500L else 2000L
        if (now - scanAt > every || (lost && now - scanAt > 32)) {
            lost = false
            scanAt = now
            val t0 = SystemClock.elapsedRealtimeNanos()
            scan(p)
            val ms = (SystemClock.elapsedRealtimeNanos() - t0) / 1_000_000
            lastScanMs = ms
            if (ms > 60) { slow++; if (slow >= 3) { fail("scan too slow (${ms} ms)", IllegalStateException("slow")); return } } else slow = 0
        }
        val c = Island.controller ?: return
        // Several sessions (a paging carousel): stock for now. Following the stock pages through a
        // swipe isn't reliable yet (pages came out blank after the settle).
        if (titles.values.distinct().size > 1 || cached.size > 2) {
            if (pages.isNotEmpty()) pages.clear()
            host?.cardRects = emptyList()
            com.omnipixel.xposed.Hooks.status["shadeOverlay"] = "stock (${titles.values.distinct().size} sessions)"
            return
        }
        val out = ArrayList<PageState>()
        val loc = IntArray(2); host?.getLocationOnScreen(loc)
        for (id in cached) {
            val n = p.createAccessibilityNodeInfo(id) ?: run { lost = true; null } ?: continue
            if (!n.isVisibleToUser) continue
            val b = Rect(); n.getBoundsInScreen(b)
            if (b.width() < 50 || b.height() < 100) continue
            fullW = maxOf(fullW, b.width())
            // A page sliding in that we haven't read yet: rescan now (cheap: carousel only).
            val title = titles[id] ?: run { lost = true; null } ?: continue
            val a = c.mediaByTitle(title) ?: continue
            // Clipped while paging: keep the full width, anchored to the edge that's still in view.
            val w = fullW
            val left = if (b.width() < fullW && b.left <= (r.width - b.right)) b.right - w else b.left
            // One page per place (the player and a wrapper can both carry the id).
            if (out.any { o -> kotlin.math.abs(o.clip.left - (b.left - loc[0])) < 8 && kotlin.math.abs(o.clip.top - (b.top - loc[1])) < 8 }) continue
            out += PageState(left - loc[0], b.top - loc[1], w, b.height(), Rect(b.left - loc[0], b.top - loc[1], b.right - loc[0], b.bottom - loc[1]), a.id)
        }
        if (out.map { listOf(it.left, it.top, it.w, it.h, it.activityId) } != pages.map { listOf(it.left, it.top, it.w, it.h, it.activityId) }) {
            pages.clear(); pages.addAll(out)
        }
        host?.cardRects = out.map { it.clip }
        com.omnipixel.xposed.Hooks.status["shadeOverlay"] = "pages=${out.size} (${cached.size} found, scan ${lastScanMs} ms / $nodes nodes)"
    }

    /** Finds the player pages and their titles. */
    private fun scan(p: AccessibilityNodeProvider) {
        val ids = ArrayList<Int>()
        val t = HashMap<Int, String>()
        fun children(n: AccessibilityNodeInfo): List<Int> = runCatching {
            val arr = n.javaClass.getMethod("getChildNodeIds").invoke(n)
            val size = arr.javaClass.getMethod("size").invoke(arr) as Int
            (0 until size).map { (arr.javaClass.getMethod("get", Int::class.javaPrimitiveType).invoke(arr, it) as Long).let { l -> (l shr 32).toInt() } }
        }.getOrDefault(emptyList())
        fun titleIn(id: Int, depth: Int): String? {
            val n = p.createAccessibilityNodeInfo(id) ?: return null
            if (n.viewIdResourceName?.endsWith("header_title") == true) return n.text?.toString()
            if (depth > 8) return null
            return children(n).firstNotNullOfOrNull { titleIn(it, depth + 1) }
        }
        nodes = 0
        var carousel: Int? = null
        fun walk(id: Int, depth: Int) {
            if (++nodes > 900) return
            val n = p.createAccessibilityNodeInfo(id) ?: return
            val rid = n.viewIdResourceName
            if (rid?.endsWith("media_carousel_scroller") == true && carousel == null) carousel = id
            if (rid != null && (rid.endsWith("qs_media_controls") || rid.endsWith("keyguard_media_controls") || rid.endsWith("media_controls"))) {
                ids += id
                titleIn(id, 0)?.let { t[id] = it }
                return
            }
            if (depth > 40) return
            children(n).forEach { walk(it, depth + 1) }
        }
        // Rescans only walk the carousel (the whole shade tree cost ~30 ms).
        val from = carouselId?.takeIf { cid -> p.createAccessibilityNodeInfo(cid)?.viewIdResourceName?.endsWith("media_carousel_scroller") == true }
        walk(from ?: AccessibilityNodeProvider.HOST_VIEW_ID, 0)
        if (from == null) carouselId = carousel
        cached = ids; titles = t
    }

    // ------------------------------------------------------------ drawing

    @androidx.compose.runtime.Composable
    private fun Cards(c: IslandController) {
        val ctx = androidx.compose.ui.platform.LocalContext.current
        val scheme = remember { Expressive.scheme(ctx) }
        CompositionLocalProvider(
            LocalScheme provides scheme,
            LocalHaptics provides c::haptic,
            LocalSliderHaptic provides c::sliderTick,
        ) {
            Box(Modifier.fillMaxSize()) {
                val d = LocalDensity.current
                pages.forEach { pg ->
                    val a = c.liveById(pg.activityId) ?: return@forEach
                    val m = a.media ?: return@forEach
                    val pal = m.palette
                    val base = pal?.let { Color(it.container) } ?: Color(0xFF3E3E39)
                    val wash = washOf(base)
                    Box(
                        Modifier
                            .offset { IntOffset(pg.left, pg.top) }
                            .size(with(d) { pg.w.toDp() }, with(d) { pg.h.toDp() })
                            .clip(RoundedCornerShape(28.dp))
                            .background(Brush.horizontalGradient(listOf(wash.first, wash.second)))
                            .clickable(remember { MutableInteractionSource() }, null) { a.open?.invoke() },
                    ) {
                        ExpandedCard(a, c, width = with(d) { pg.w.toDp() }, topPad = 18.dp, oppo = true)
                    }
                }
            }
        }
    }

    /** The island card's dark, desaturated art wash (left → right). */
    private fun washOf(c: Color): Pair<Color, Color> {
        val hsv = FloatArray(3)
        android.graphics.Color.colorToHSV(android.graphics.Color.argb(255, (c.red * 255).toInt(), (c.green * 255).toInt(), (c.blue * 255).toInt()), hsv)
        val s = if (hsv[1] < 0.08f) 0.04f else (hsv[1] * 0.7f).coerceIn(0.32f, 0.5f)
        fun hsvC(h: Float, s: Float, v: Float) = Color(android.graphics.Color.HSVToColor(floatArrayOf(((h % 360) + 360) % 360, s, v)))
        return hsvC(hsv[0], s * 1.1f, 0.36f) to hsvC(hsv[0] - 18f, s * 0.85f, 0.31f)
    }

    // ------------------------------------------------------------ touch

    /** Takes taps on our cards; hands any drag (paging, shade) to the views underneath. */
    private class Host(ctx: android.content.Context) : FrameLayout(ctx) {
        var cardRects: List<Rect> = emptyList()
        private var mine = false
        private var forwarding = false
        private var downX = 0f; private var downY = 0f
        private var down: MotionEvent? = null
        private val slop = ViewConfiguration.get(ctx).scaledTouchSlop

        private fun below(): View? {
            val p = parent as? ViewGroup ?: return null
            val i = p.indexOfChild(this)
            return (i - 1 downTo 0).map { p.getChildAt(it) }.firstOrNull { it.isShown }
        }

        override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    mine = cardRects.any { it.contains(ev.x.toInt(), ev.y.toInt()) }
                    forwarding = false
                    if (!mine) return false
                    downX = ev.x; downY = ev.y
                    down?.recycle(); down = MotionEvent.obtain(ev)
                    return super.dispatchTouchEvent(ev)
                }
            }
            if (!mine) return false
            if (!forwarding && ev.actionMasked == MotionEvent.ACTION_MOVE &&
                (kotlin.math.abs(ev.x - downX) > slop || kotlin.math.abs(ev.y - downY) > slop)) {
                // A drag: cancel ours, replay it to the stock carousel / shade.
                forwarding = true
                val cancel = MotionEvent.obtain(ev).apply { action = MotionEvent.ACTION_CANCEL }
                super.dispatchTouchEvent(cancel); cancel.recycle()
                down?.let { below()?.dispatchTouchEvent(it) }
            }
            if (forwarding) { below()?.dispatchTouchEvent(ev); return true }
            return super.dispatchTouchEvent(ev)
        }
    }
}
