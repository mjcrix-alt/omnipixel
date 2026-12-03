package com.omnipixel.hypercapsule

import android.content.Context
import android.content.ContextWrapper
import android.content.res.Resources
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.Region
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewTreeObserver
import android.view.WindowInsets
import android.view.WindowManager
import androidx.compose.ui.platform.ComposeView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.savedstate.SavedStateRegistry
import androidx.savedstate.SavedStateRegistryController
import androidx.savedstate.SavedStateRegistryOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import com.omnipixel.shared.IslandGeometry
import com.omnipixel.shared.Ipc
import com.omnipixel.xposed.Hooks
import java.lang.reflect.Proxy
import kotlin.math.roundToInt
import kotlinx.coroutines.launch

/**
 * A full-width, transparent window across the top of the screen, owned by SystemUI.
 * Only the island's own bounds are touchable (via the same internal-insets mechanism
 * SystemUI uses for its own overlays), so the rest of the strip passes touches through.
 */
class IslandWindow(private val ctx: Context, private val controller: IslandController) {
    /** The window's root: a guard frame holding the ComposeView. */
    var view: android.widget.FrameLayout? = null
        private set
    private var compose: ComposeView? = null
    private var recomposerJob: kotlinx.coroutines.Job? = null
    private val failures = ArrayDeque<Long>()
    private var disabled = false
    private val wm = ctx.getSystemService(WindowManager::class.java)
    private val owner = IslandOwner()
    private val touchRect = Rect()
    private var regionSupported = false

    fun attach() {
        val moduleCtx = moduleContext(ctx)
        val v = GuardFrame(moduleCtx) { where, t -> onIslandFailure(where, t) }.apply {
            setViewTreeLifecycleOwner(owner)
            setViewTreeSavedStateRegistryOwner(owner)
            // With FLAG_WATCH_OUTSIDE_TOUCH, a touch anywhere outside our touchable region
            // arrives as ACTION_OUTSIDE (then goes to whatever is under it as usual).
            setOnTouchListener { _, e ->
                if (e.actionMasked == MotionEvent.ACTION_OUTSIDE) {
                    runCatching { controller.onOutsideTouch() }.onFailure { controller.log("outside: $it") }
                    true
                } else false
            }
            setOnApplyWindowInsetsListener { _, insets ->
                runCatching { onInsets(insets) }.onFailure { controller.log("insets: $it") }
                insets
            }
        }
        view = v
        buildCompose(v)

        val density = ctx.resources.displayMetrics.density
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            (WINDOW_HEIGHT_DP * density).roundToInt(),
            TYPE_NAVIGATION_BAR_PANEL,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 0
            y = 0
            title = "HyperCapsule"
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            fitInsetsTypes = 0
            setTrustedOverlay()
            // We sit above the status bar in Z-order; without this, WM doesn't send us the
            // status bar's insets and we can't tell whether it's showing.
            setReceiveInsetsIgnoringZOrder()
        }

        regionSupported = installTouchRegion(v)
        if (!regionSupported) {
            // Without a touchable region the window would eat every touch in the strip.
            lp.flags = lp.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
            Hooks.status["touchRegion"] = "unavailable (island is display-only)"
        } else {
            Hooks.status["touchRegion"] = "ok"
        }

        owner.resume()
        wm.addView(v, lp)
        params = lp
        v.viewTreeObserver.addOnDrawListener { lastDraw = android.os.SystemClock.uptimeMillis() }
        screenWidthFromWm()
    }

    // ------------------------------------------------------------ crash guard

    /**
     * The island's Compose UI runs under its own Recomposer whose coroutines have an exception
     * handler, inside a frame that catches measure / layout / draw failures. Whatever goes wrong
     * in the island, SystemUI keeps running: the ComposeView is rebuilt (fresh composition), and
     * after repeated failures within a minute the island turns itself off until SystemUI restarts.
     */
    private fun buildCompose(root: android.widget.FrameLayout) {
        runCatching { compose?.disposeComposition() }
        recomposerJob?.cancel()
        compose?.let { runCatching { root.removeView(it) } }
        compose = null
        if (disabled) return
        val handler = kotlinx.coroutines.CoroutineExceptionHandler { _, t -> onIslandFailure("composition", t) }
        val context = androidx.compose.ui.platform.AndroidUiDispatcher.Main + handler
        val recomposer = androidx.compose.runtime.Recomposer(context)
        recomposerJob = kotlinx.coroutines.CoroutineScope(context).launch { recomposer.runRecomposeAndApplyChanges() }
        val cv = ComposeView(root.context).apply {
            setParentCompositionContext(recomposer)
            setContent { IslandRoot(controller) }
        }
        root.addView(cv, android.widget.FrameLayout.LayoutParams(
            android.widget.FrameLayout.LayoutParams.MATCH_PARENT, android.widget.FrameLayout.LayoutParams.MATCH_PARENT))
        compose = cv
    }

    private fun onIslandFailure(where: String, t: Throwable) {
        val trace = t.stackTraceToString().lines().take(8).joinToString(" | ")
        controller.log("island $where failed, rebuilding: $trace")
        Hooks.status["islandError"] = "$where: $t"
        val now = android.os.SystemClock.uptimeMillis()
        failures.addLast(now)
        while (failures.isNotEmpty() && now - failures.first() > 60_000) failures.removeFirst()
        main.post {
            val root = view ?: return@post
            if (failures.size > MAX_FAILURES) {
                disabled = true
                Hooks.status["island"] = "turned off after ${failures.size} errors in a minute (restart SystemUI to retry)"
            }
            runCatching { buildCompose(root) }.onFailure { controller.log("rebuild failed: $it") }
        }
    }

    /** Root frame: a failure while measuring, laying out or drawing the island is caught here. */
    private class GuardFrame(ctx: Context, val onFailure: (String, Throwable) -> Unit) : android.widget.FrameLayout(ctx) {
        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            try { super.onMeasure(widthMeasureSpec, heightMeasureSpec) } catch (t: Throwable) {
                setMeasuredDimension(MeasureSpec.getSize(widthMeasureSpec), MeasureSpec.getSize(heightMeasureSpec))
                onFailure("measure", t)
            }
        }

        override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
            try { super.onLayout(changed, l, t, r, b) } catch (e: Throwable) { onFailure("layout", e) }
        }

        override fun dispatchDraw(canvas: android.graphics.Canvas) {
            val save = canvas.save()
            try { super.dispatchDraw(canvas) } catch (t: Throwable) {
                canvas.restoreToCount(save)
                onFailure("draw", t)
                return
            }
            canvas.restoreToCount(save)
        }
    }

    // ------------------------------------------------------------ health

    private var params: WindowManager.LayoutParams? = null
    @Volatile private var lastDraw = 0L
    private var heals = 0
    private var lastHeal = ""

    /** Whether the window's surface is usable (ViewRootImpl's Surface and SurfaceControl). */
    private fun surfaceState(v: View): Pair<Boolean?, Boolean?> = runCatching {
        val vri = View::class.java.getMethod("getViewRootImpl").invoke(v) ?: return@runCatching null to null
        val surface = runCatching {
            val f = vri.javaClass.getDeclaredField("mSurface").apply { isAccessible = true }
            (f.get(vri) as android.view.Surface).isValid
        }.getOrNull()
        val sc = runCatching {
            (vri.javaClass.getMethod("getSurfaceControl").invoke(vri) as android.view.SurfaceControl).isValid
        }.getOrNull()
        surface to sc
    }.getOrDefault(null to null)

    private fun renderNode(v: View): String = runCatching {
        val f = View::class.java.getDeclaredField("mRenderNode").apply { isAccessible = true }
        val n = f.get(v) as android.graphics.RenderNode
        "a=${n.alpha} s=${n.scaleX}/${n.scaleY}"
    }.getOrElse { "?" }

    /** One line for the status report. */
    fun health(): String {
        val v = view ?: return "no view"
        val (surface, sc) = surfaceState(v)
        val since = if (lastDraw == 0L) "never" else "${android.os.SystemClock.uptimeMillis() - lastDraw} ms ago"
        return "attached=${v.isAttachedToWindow} visibility=${v.windowVisibility} surface=$surface sc=$sc " +
            "lastFrame=$since heals=$heals${if (lastHeal.isNotEmpty()) " ($lastHeal)" else ""} " +
            "rtTucked=$rtTucked view(a=${v.alpha} s=${v.scaleX}) node(${renderNode(v)})"
    }

    /**
     * Self-heal: if the island should be drawing but its window isn't attached or its surface
     * isn't valid, re-add the window (a fresh ViewRootImpl and surface).
     */
    fun checkAndHeal(reason: String) {
        val v = view ?: return
        val (surface, sc) = surfaceState(v)
        val bad = !v.isAttachedToWindow || surface == false || sc == false
        if (!bad) return
        heals++
        lastHeal = "$reason: attached=${v.isAttachedToWindow} surface=$surface sc=$sc"
        controller.log("island window unhealthy, re-adding ($lastHeal)")
        runCatching {
            val lp = params ?: (v.layoutParams as? WindowManager.LayoutParams) ?: return
            runCatching { wm.removeViewImmediate(v) }
            wm.addView(v, lp)
        }.onFailure { controller.log("re-add failed: $it") }
    }

    private fun onInsets(insets: WindowInsets) {
        val cut = IslandGeometry.holeRect(insets.displayCutout)
        controller.cutout = cut
        val fromInsets = insets.getInsetsIgnoringVisibility(WindowInsets.Type.statusBars()).top
        // No status bar source in our insets at all means "unknown": assume it's showing rather
        // than hiding the island forever.
        controller.statusBarVisible = fromInsets == 0 || insets.isVisible(WindowInsets.Type.statusBars())
        val fromRes = runCatching {
            val sys = Resources.getSystem()
            val id = sys.getIdentifier("status_bar_height", "dimen", "android")
            if (id != 0) sys.getDimensionPixelSize(id) else 0
        }.getOrDefault(0)
        controller.statusBarHeight = if (fromInsets > 0) fromInsets else fromRes
        Hooks.status["cutout"] = cut?.let { "hole ${it.width()}x${it.height()} centre=(${it.centerX()},${it.centerY()}), statusBar=${controller.statusBarHeight}px" }
            ?: "none"
        Hooks.status["statusBarInsets"] = "top=$fromInsets visible=${controller.statusBarVisible}"
        screenWidthFromWm()
    }

    private fun screenWidthFromWm() {
        controller.screenWidth = wm.currentWindowMetrics.bounds.width()
    }

    private val main = android.os.Handler(android.os.Looper.getMainLooper())
    private val endBoost = Runnable { setBoost(false) }
    private var boosting = false

    /** Highest refresh rate the display supports (e.g. 120 on the Pixel 10 Pro). */
    private val maxRefreshRate: Float by lazy {
        @Suppress("DEPRECATION")
        runCatching { wm.defaultDisplay.supportedModes.maxOf { it.refreshRate } }.getOrDefault(0f)
    }

    /**
     * Vote for the display's top refresh rate for [ms], so island animations run at 120 Hz
     * instead of whatever the display has dropped to. Only while animating, to save power.
     */
    fun boostFrameRate(ms: Long) {
        runCatching {
            if (!boosting) setBoost(true)
            main.removeCallbacks(endBoost)
            main.postDelayed(endBoost, ms)
        }.onFailure { controller.log("boost: $it") }
    }

    private fun setBoost(on: Boolean) = runCatching {
        boosting = on
        val v = view ?: return@runCatching
        if (android.os.Build.VERSION.SDK_INT >= 35) {
            // The view-level vote is enough here; changing the window's preferred rate needs a
            // relayout, which cost a frame right at the start of every animation.
            v.requestedFrameRate = if (on) View.REQUESTED_FRAME_RATE_CATEGORY_HIGH else View.REQUESTED_FRAME_RATE_CATEGORY_DEFAULT
            return@runCatching
        }
        // Window-level vote too (honoured by WM/SurfaceFlinger on all versions).
        val lp = v.layoutParams as? WindowManager.LayoutParams ?: return@runCatching
        val rate = if (on) maxRefreshRate else 0f
        if (lp.preferredRefreshRate != rate && v.isAttachedToWindow) {
            lp.preferredRefreshRate = rate
            wm.updateViewLayout(v, lp)
        }
    }.onFailure { controller.log("boost: $it") }

    /**
     * Hide the whole window while the island can't show (shade open, AOD, bouncer, nothing to
     * show), so SurfaceFlinger doesn't composite a large transparent layer over the shade.
     */
    fun setShown(shown: Boolean) {
        runCatching {
            val v = view ?: return
            if (controller.config.oppo) {
                // OPPO style: the window stays VISIBLE and simply draws nothing when empty.
                // Toggling the root view's visibility made the ViewRootImpl relayout and swap its
                // surface every time the island hid; once in a while its layer ended up detached
                // (offscreen) and the island drew nowhere until SystemUI restarted.
                if (v.visibility != View.VISIBLE) v.visibility = View.VISIBLE
                if (shown) checkAndHeal("show")
                return
            }
            val vis = if (shown) View.VISIBLE else View.INVISIBLE
            if (v.visibility != vis) v.visibility = vis
        }.onFailure { controller.log("setShown: $it") }
    }

    /**
     * Shrink the whole island into the camera on the RenderThread (ViewPropertyAnimator), for when
     * SystemUI's main thread is busy (the shade opening): it stays smooth however late frames are.
     */
    fun tuck(px: Float, py: Float, sx: Float, sy: Float, ms: Long) {
        runCatching {
            val v = view ?: return
            v.animate().cancel()
            v.pivotX = px
            v.pivotY = py
            val curve = android.view.animation.PathInterpolator(0.4f, 0f, 1f, 1f)
            com.omnipixel.xposed.RtAnim.animate(v, com.omnipixel.xposed.RtAnim.SCALE_X, sx, ms, curve)
            com.omnipixel.xposed.RtAnim.animate(v, com.omnipixel.xposed.RtAnim.SCALE_Y, sy, ms, curve)
            com.omnipixel.xposed.RtAnim.animate(v, com.omnipixel.xposed.RtAnim.ALPHA, 0f, ms, curve)
            rtTucked = true
            Hooks.status["rtTuck"] = com.omnipixel.xposed.RtAnim.status
        }.onFailure { controller.log("tuck: $it") }
    }

    /** Tucked by a RenderNodeAnimator (the View's own properties don't show it). */
    @Volatile var rtTucked = false
        private set

    /** Sets the RenderNode's alpha / scale to 1 even if the View's fields already say 1. */
    private fun forceShown(v: View) {
        val rt = com.omnipixel.xposed.RtAnim
        rt.cancel(v, rt.SCALE_X); rt.cancel(v, rt.SCALE_Y); rt.cancel(v, rt.ALPHA)
        v.alpha = 0.99f; v.alpha = 1f
        v.scaleX = 0.99f; v.scaleX = 1f
        v.scaleY = 0.99f; v.scaleY = 1f
    }

    /** Self-check: tucked on the RenderThread while the island means to be shown → show it. */
    fun healTuck(shouldBeTucked: Boolean) {
        val v = view ?: return
        if (rtTucked && !shouldBeTucked) {
            controller.log("island tucked on the RenderThread while it should show: untucking")
            Hooks.status["tuckHeal"] = "healed at ${android.os.SystemClock.uptimeMillis()}"
            rtTucked = false
            forceShown(v)
        }
    }

    /** Undo [tuck]: at once (nothing visible yet) or animated from wherever it got to. */
    fun untuck(animated: Boolean) {
        runCatching {
            val v = view ?: return
            val rt = com.omnipixel.xposed.RtAnim
            // RenderNodeAnimators (tuck) change only the RenderNode: the View's own alpha / scale
            // still read 1 after a tuck, so they can't tell us whether it's tucked (checking them
            // left the island invisible after returning from an app). Track it ourselves.
            if (!rtTucked && v.scaleX == 1f && v.scaleY == 1f && v.alpha == 1f) return
            rtTucked = false
            v.animate().cancel()
            if (animated) {
                val curve = android.view.animation.PathInterpolator(0.2f, 0f, 0f, 1f)
                rt.animate(v, rt.SCALE_X, 1f, 180, curve); rt.animate(v, rt.SCALE_Y, 1f, 180, curve); rt.animate(v, rt.ALPHA, 1f, 180, curve)
            } else forceShown(v)
        }.onFailure { controller.log("untuck: $it") }
    }

    /**
     * Full screen height for a moment: an app launch from the island draws its growing shape in
     * this window (the launch container), which was cut off at the window's bottom edge.
     */
    fun fullHeightFor(ms: Long) {
        runCatching {
            val v = view ?: return
            val lp = v.layoutParams as? WindowManager.LayoutParams ?: return
            if (!v.isAttachedToWindow) return
            val full = v.resources.displayMetrics.heightPixels + 400
            // One restore with a deadline: a second call while already full height (an AOD flight right after an
            // island launch, or a second lock within 3.5 s) extends it. Before, it returned early and the first
            // call's timer shrank the window mid-flight, cutting the flying art off at the top strip.
            fullUntil = maxOf(fullUntil, android.os.SystemClock.uptimeMillis() + ms)
            if (lp.height < full) { fullRestoreHeight = lp.height; lp.height = full; wm.updateViewLayout(v, lp) }
            v.removeCallbacks(fullRestore)
            v.postDelayed(fullRestore, fullUntil - android.os.SystemClock.uptimeMillis())
        }.onFailure { controller.log("fullHeightFor: $it") }
    }
    private var fullUntil = 0L
    private var fullRestoreHeight = -1
    private val fullRestore = Runnable {
        runCatching {
            val v = view ?: return@runCatching
            val left = fullUntil - android.os.SystemClock.uptimeMillis()
            if (left > 0) { v.postDelayed(fullRestoreRef, left); return@runCatching }
            val l2 = v.layoutParams as? WindowManager.LayoutParams ?: return@runCatching
            val full = v.resources.displayMetrics.heightPixels + 400
            if (l2.height == full && fullRestoreHeight in 0 until full) { l2.height = fullRestoreHeight; wm.updateViewLayout(v, l2) }
            fullRestoreHeight = -1
        }
    }
    private val fullRestoreRef: Runnable get() = fullRestore

    /** Grow the window (never shrink) so a tall expanded card isn't cut off at the bottom. */
    fun ensureHeight(px: Int) {
        runCatching {
            val v = view ?: return
            val lp = v.layoutParams as? WindowManager.LayoutParams ?: return
            if (px > lp.height && v.isAttachedToWindow) {
                lp.height = px
                wm.updateViewLayout(v, lp)
            }
        }.onFailure { controller.log("ensureHeight: $it") }
    }

    /** Called by the UI with the island's bounds in window coordinates. */
    fun setTouchBounds(r: Rect?) {
        val next = r ?: Rect()
        if (next == touchRect) return
        touchRect.set(next)
        // Ask the view root to recompute internal insets (and so the touchable region).
        view?.requestLayout()
    }

    @Suppress("PrivateApi")
    private fun installTouchRegion(v: View): Boolean = runCatching {
        val iface = Class.forName("android.view.ViewTreeObserver\$OnComputeInternalInsetsListener")
        val infoCls = Class.forName("android.view.ViewTreeObserver\$InternalInsetsInfo")
        val setTouchable = infoCls.getMethod("setTouchableInsets", Int::class.javaPrimitiveType)
        val regionField = infoCls.getField("touchableRegion")
        val touchableRegionMode = infoCls.getField("TOUCHABLE_INSETS_REGION").getInt(null)
        val listener = Proxy.newProxyInstance(iface.classLoader, arrayOf(iface)) { proxy, method, args ->
            when (method.name) {
                "onComputeInternalInsets" -> {
                    val info = args!![0]
                    setTouchable.invoke(info, touchableRegionMode)
                    (regionField.get(info) as Region).set(touchRect)
                    null
                }
                "equals" -> proxy === args?.getOrNull(0)
                "hashCode" -> System.identityHashCode(proxy)
                "toString" -> "OmniPixelInsets"
                else -> null
            }
        }
        ViewTreeObserver::class.java.getMethod("addOnComputeInternalInsetsListener", iface)
            .invoke(v.viewTreeObserver, listener)
        true
    }.getOrElse {
        controller.log("touch region unavailable: $it")
        false
    }

    private fun WindowManager.LayoutParams.setReceiveInsetsIgnoringZOrder() {
        // Hidden API (used by SystemUI's own overlays).
        runCatching {
            javaClass.getMethod("setReceiveInsetsIgnoringZOrder", Boolean::class.javaPrimitiveType).invoke(this, true)
        }.onFailure { controller.log("receiveInsetsIgnoringZOrder unavailable: $it") }
    }

    private fun WindowManager.LayoutParams.setTrustedOverlay() {
        // Hidden API; SystemUI windows may be trusted overlays so touches aren't obscured-flagged.
        runCatching { javaClass.getMethod("setTrustedOverlay").invoke(this) }
    }

    /**
     * Compose (bundled in this module) looks up its own string/id resources through the
     * view's context. Hand it a context whose Resources are the module's, while everything
     * else (window manager, display, theme) still comes from SystemUI.
     */
    internal fun moduleContext(base: Context): Context {
        val res = runCatching {
            base.createPackageContext(Ipc.MODULE_PKG, Context.CONTEXT_IGNORE_SECURITY).resources
        }.getOrNull() ?: return base
        return object : ContextWrapper(base) {
            override fun getResources(): Resources = res
        }
    }

    internal class IslandOwner : LifecycleOwner, SavedStateRegistryOwner {
        private val registry = LifecycleRegistry(this)
        private val saved = SavedStateRegistryController.create(this)
        override val lifecycle: Lifecycle get() = registry
        override val savedStateRegistry: SavedStateRegistry get() = saved.savedStateRegistry

        init { saved.performRestore(null) }

        fun resume() {
            registry.currentState = Lifecycle.State.RESUMED
        }
    }

    companion object {
        /** WindowManager.LayoutParams.TYPE_NAVIGATION_BAR_PANEL (hidden): above the status bar. */
        private const val TYPE_NAVIGATION_BAR_PANEL = 2024
        private const val MAX_FAILURES = 3
        /** Tall enough for the expanded card; only the island itself is touchable. */
        private const val WINDOW_HEIGHT_DP = 320
    }
}
