package com.omnipixel.hypercapsule

import android.graphics.PixelFormat
import android.graphics.Rect
import android.os.SystemClock
import android.view.Choreographer
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.WindowManager
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityNodeProvider
import android.widget.FrameLayout
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import kotlinx.coroutines.launch
import java.lang.ref.WeakReference

/**
 * The shade's media player as HyperCapsule's ColorOS media card, in a pager we own.
 *
 * Android 17's player is SystemUI's own Compose and the View player is compiled out, so we don't
 * restyle it: a window of ours (above the shade) covers the stock carousel's slot and shows one
 * ColorOS card per media session from the island's media source, in our own pager (drag, spring
 * settle, dots). The slot is found through the shade's accessibility tree (the carousel carries the
 * test id `media_carousel_scroller`): a full scan once, then the one node's bounds each frame.
 * The window only shows while that slot holds still (not while the shade moves), so it never lags
 * behind. Vertical drags go back to the shade. Any failure: window removed, stock shows.
 */
object ShadeMediaOverlay {
    @Volatile var enabled = true

    private var shadeRoot: WeakReference<ViewGroup>? = null
    private var win: Root? = null
    private var params: WindowManager.LayoutParams? = null
    private val slot = mutableStateOf<Rect?>(null)
    private var carouselId: Int? = null
    private var scanAt = 0L
    private var running = false
    private var failures = 0
    private var stableFrames = 0
    private var lastRect: Rect? = null

    fun onShade(visible: Boolean) {
        com.omnipixel.xposed.Hooks.status["shadeOverlayCall"] = "visible=$visible enabled=$enabled failures=$failures"
        if (!enabled || failures > 3) { remove(); return }
        if (visible) start() else { hide(); running = false }
    }

    private fun findShade(): ViewGroup? = runCatching {
        val wmg = Class.forName("android.view.WindowManagerGlobal").getMethod("getInstance").invoke(null)
        val roots = wmg.javaClass.getDeclaredField("mRoots").apply { isAccessible = true }.get(wmg) as List<*>
        roots.firstNotNullOfOrNull { vri ->
            val v = vri?.javaClass?.getMethod("getView")?.invoke(vri) as? View ?: return@firstNotNullOfOrNull null
            if ((v.layoutParams as? WindowManager.LayoutParams)?.title?.toString() == "NotificationShade") v as? ViewGroup else null
        }
    }.getOrNull()

    // ------------------------------------------------------------ window

    private fun ensureWindow(): Root? {
        win?.let { return it }
        val c = Island.controller ?: return null
        val shade = shadeRoot?.get() ?: return null
        return runCatching {
            val ctx = c.windowRef.moduleContext(shade.context)
            val owner = IslandWindow.IslandOwner().also { it.resume() }
            val r = Root(ctx)
            r.setViewTreeLifecycleOwner(owner); r.setViewTreeSavedStateRegistryOwner(owner)
            val handler = kotlinx.coroutines.CoroutineExceptionHandler { _, t -> fail("composition", t) }
            val context = androidx.compose.ui.platform.AndroidUiDispatcher.Main + handler
            val recomposer = androidx.compose.runtime.Recomposer(context)
            kotlinx.coroutines.CoroutineScope(context).launch { recomposer.runRecomposeAndApplyChanges() }
            val cv = ComposeView(ctx).apply { setParentCompositionContext(recomposer); setContent { Pager(c) } }
            r.addView(cv, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            val lp = WindowManager.LayoutParams(1, 1, 2024 /* TYPE_NAVIGATION_BAR_PANEL: above the shade */,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                    WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED, PixelFormat.TRANSLUCENT)
            lp.gravity = Gravity.TOP or Gravity.START
            lp.title = "OmniPixelShadeMedia"
            lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            r.visibility = View.GONE
            shade.context.getSystemService(WindowManager::class.java).addView(r, lp)
            win = r; params = lp
            r
        }.onFailure { fail("window", it) }.getOrNull()
    }

    private fun place(rect: Rect) {
        val r = ensureWindow() ?: return
        val lp = params ?: return
        if (lp.x != rect.left || lp.y != rect.top || lp.width != rect.width() || lp.height != rect.height()) {
            lp.x = rect.left; lp.y = rect.top; lp.width = rect.width(); lp.height = rect.height()
            runCatching { r.context.getSystemService(WindowManager::class.java).updateViewLayout(r, lp) }
        }
        if (r.visibility != View.VISIBLE) r.visibility = View.VISIBLE
        if (slot.value != rect) slot.value = Rect(rect)
    }

    private fun hide() { if (win?.visibility == View.VISIBLE) win?.visibility = View.GONE; stableFrames = 0 }

    private fun remove() {
        running = false
        val r = win ?: return
        runCatching { r.context.getSystemService(WindowManager::class.java).removeViewImmediate(r) }
        win = null; params = null; slot.value = null
    }

    private fun fail(where: String, t: Throwable) {
        failures++
        com.omnipixel.xposed.Hooks.status["shadeOverlay"] = "failed ($where): $t"
        com.omnipixel.xposed.Hooks.log("shade overlay $where: $t")
        android.os.Handler(android.os.Looper.getMainLooper()).post { remove() }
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
        if (shadeRoot?.get() == null) shadeRoot = WeakReference(findShade() ?: return)
        running = true
        Choreographer.getInstance().postFrameCallback(frame)
    }

    private fun provider(): AccessibilityNodeProvider? {
        val r = shadeRoot?.get() ?: return null
        fun find(v: View): View? {
            if (v.javaClass.name.endsWith("AndroidComposeView") && v.isShown) return v
            (v as? ViewGroup)?.let { g -> for (i in 0 until g.childCount) find(g.getChildAt(i))?.let { return it } }
            return null
        }
        return find(r)?.accessibilityNodeProvider
    }

    private fun track() {
        val shade = shadeRoot?.get()
        val c = Island.controller
        if (shade == null || !shade.isShown || c == null || c.mediaSessions().isEmpty()) { hide(); return }
        val p = provider() ?: run { hide(); return }
        val now = SystemClock.uptimeMillis()
        var n = carouselId?.let { p.createAccessibilityNodeInfo(it) }
        if (n == null || n.viewIdResourceName?.endsWith("media_carousel_scroller") != true) {
            // Lost it: full scan, at most every 1.5 s (a scan per frame froze SystemUI once).
            hide()
            if (now - scanAt < 1500) return
            scanAt = now
            carouselId = scan(p)
            n = carouselId?.let { p.createAccessibilityNodeInfo(it) } ?: return
        }
        if (!n.isVisibleToUser) { hide(); return }
        val b = Rect(); n.getBoundsInScreen(b)
        if (b.width() < 100 || b.height() < 100) { hide(); return }
        // Only while the slot holds still (the shade isn't moving): no lag, no mis-placement.
        stableFrames = if (b == lastRect) stableFrames + 1 else 0
        lastRect = b
        if (stableFrames >= 2) place(b) else if (slot.value != b && win?.visibility == View.VISIBLE) win?.visibility = View.GONE
        com.omnipixel.xposed.Hooks.status["shadeOverlay"] = "slot=${b.toShortString()} sessions=${c.mediaSessions().size} shown=${win?.visibility == View.VISIBLE} stable=$stableFrames win=${win != null} attached=${win?.isAttachedToWindow}"
    }

    /** The carousel node, scanning at most ~900 nodes. */
    private fun scan(p: AccessibilityNodeProvider): Int? {
        var count = 0
        fun children(n: AccessibilityNodeInfo): List<Int> = runCatching {
            val arr = n.javaClass.getMethod("getChildNodeIds").invoke(n)
            val size = arr.javaClass.getMethod("size").invoke(arr) as Int
            (0 until size).map { (arr.javaClass.getMethod("get", Int::class.javaPrimitiveType).invoke(arr, it) as Long).let { l -> (l shr 32).toInt() } }
        }.getOrDefault(emptyList())
        fun walk(id: Int, depth: Int): Int? {
            if (++count > 900 || depth > 40) return null
            val n = p.createAccessibilityNodeInfo(id) ?: return null
            if (n.viewIdResourceName?.endsWith("media_carousel_scroller") == true) return id
            return children(n).firstNotNullOfOrNull { walk(it, depth + 1) }
        }
        return walk(AccessibilityNodeProvider.HOST_VIEW_ID, 0)
    }

    // ------------------------------------------------------------ pager

    @Composable
    private fun Pager(c: IslandController) {
        val ctx = androidx.compose.ui.platform.LocalContext.current
        val scheme = remember { Expressive.scheme(ctx) }
        val rect = slot.value ?: return
        val sessions = c.mediaSessions()
        if (sessions.isEmpty()) return
        val d = LocalDensity.current
        CompositionLocalProvider(LocalScheme provides scheme, LocalHaptics provides c::haptic, LocalSliderHaptic provides c::sliderTick) {
            val state = rememberPagerState { sessions.size }
            Box(Modifier.fillMaxSize()) {
                HorizontalPager(state, Modifier.fillMaxSize(), pageSpacing = 12.dp, key = { sessions.getOrNull(it)?.id ?: it }) { i ->
                    val a = sessions.getOrNull(i) ?: return@HorizontalPager
                    val m = a.media ?: return@HorizontalPager
                    val wash = washOf(m.palette?.let { Color(it.container) } ?: Color(0xFF3E3E39))
                    Box(
                        Modifier.fillMaxSize().clip(RoundedCornerShape(28.dp))
                            .background(Brush.horizontalGradient(listOf(wash.first, wash.second)))
                            .clickable(remember { MutableInteractionSource() }, null) {
                                // The island's reveal: the app grows out of this card.
                                IslandLaunch.source = Rect(rect); IslandLaunch.sourceRadius = 28 * d.density
                                IslandLaunch.view = win
                                c.collapse(); a.open?.invoke(); c.closeShade()
                            },
                    ) {
                        ExpandedCard(a, c, width = with(d) { rect.width().toDp() }, topPad = 18.dp, oppo = true)
                    }
                }
                if (sessions.size > 1) Row(
                    Modifier.align(Alignment.BottomCenter).padding(bottom = 6.dp),
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                ) {
                    repeat(sessions.size) { k ->
                        val on = k == state.currentPage
                        Box(Modifier.size(if (on) 14.dp else 5.dp, 5.dp).clip(CircleShape).background(Color.White.copy(alpha = if (on) 0.9f else 0.4f)))
                    }
                }
            }
        }
    }

    private fun washOf(c: Color): Pair<Color, Color> {
        val hsv = FloatArray(3)
        android.graphics.Color.colorToHSV(android.graphics.Color.argb(255, (c.red * 255).toInt(), (c.green * 255).toInt(), (c.blue * 255).toInt()), hsv)
        val s = if (hsv[1] < 0.08f) 0.04f else (hsv[1] * 0.7f).coerceIn(0.32f, 0.5f)
        fun hsvC(h: Float, s: Float, v: Float) = Color(android.graphics.Color.HSVToColor(floatArrayOf(((h % 360) + 360) % 360, s, v)))
        return hsvC(hsv[0], s * 1.1f, 0.36f) to hsvC(hsv[0] - 18f, s * 0.85f, 0.31f)
    }

    // ------------------------------------------------------------ touch

    /** Our pager gets taps and sideways drags; a vertical drag goes back to the shade. */
    private class Root(ctx: android.content.Context) : FrameLayout(ctx) {
        private var downX = 0f; private var downY = 0f
        private var down: MotionEvent? = null
        private var toShade = false
        private var decided = false
        private val slop = ViewConfiguration.get(ctx).scaledTouchSlop

        private fun shadeEvent(ev: MotionEvent): MotionEvent {
            val e = MotionEvent.obtain(ev)
            val lp = params
            e.offsetLocation((lp?.x ?: 0).toFloat(), (lp?.y ?: 0).toFloat())
            return e
        }

        override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
            if (ev.actionMasked == MotionEvent.ACTION_DOWN) {
                downX = ev.x; downY = ev.y; toShade = false; decided = false
                down?.recycle(); down = MotionEvent.obtain(ev)
                return super.dispatchTouchEvent(ev)
            }
            if (!decided && ev.actionMasked == MotionEvent.ACTION_MOVE) {
                val dx = kotlin.math.abs(ev.x - downX); val dy = kotlin.math.abs(ev.y - downY)
                if (dy > slop && dy > dx) {
                    decided = true; toShade = true
                    val cancel = MotionEvent.obtain(ev).apply { action = MotionEvent.ACTION_CANCEL }
                    super.dispatchTouchEvent(cancel); cancel.recycle()
                    down?.let { d0 -> val e = shadeEvent(d0); shadeRoot?.get()?.dispatchTouchEvent(e); e.recycle() }
                } else if (dx > slop) decided = true
            }
            if (toShade) {
                val e = shadeEvent(ev); shadeRoot?.get()?.dispatchTouchEvent(e); e.recycle()
                return true
            }
            return super.dispatchTouchEvent(ev)
        }
    }
}
