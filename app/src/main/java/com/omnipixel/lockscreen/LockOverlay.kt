package com.omnipixel.lockscreen

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.RectF
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.widget.FrameLayout
import androidx.compose.ui.platform.ComposeView
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import com.omnipixel.hypercapsule.Island
import com.omnipixel.hypercapsule.IslandWindow
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlin.math.abs

/**
 * Our view in the NotificationShade window: [LockLayer] (canvas) + the bar's Compose content.
 * Touches are ours only inside the bar; everything else falls through to the lock screen. A
 * vertical drag that starts on the bar is handed to the lock screen (swipe up to unlock).
 */
@SuppressLint("ViewConstructor")
class LockOverlay(ctx: Context) : FrameLayout(ctx) {
    val layer = LockLayer(ctx)
    /** Pass 9: the animated weather icon (above the layer, below the bar's Compose content). */
    val weather = WeatherAnim(ctx)
    private var compose: ComposeView? = null
    private var recomposer: Job? = null
    private var rcRef: androidx.compose.runtime.Recomposer? = null
    var touchRect: RectF? = null
    /** Stack / player open: every touch is ours (tap outside closes), no hand-off to the lock screen. */
    var expanded = false
    var composeTarget: () -> View? = { null }
    private val slop = ViewConfiguration.get(ctx).scaledTouchSlop
    private var mine = false
    private var handedOff = false
    private var downX = 0f
    private var downY = 0f
    private var downEvent: MotionEvent? = null

    init {
        clipChildren = false
        addView(layer, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        addView(weather, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        layer.weatherAnim = weather
        ensureCompose()
    }

    /** The bar's Compose content needs the island's controller (sources, theme); built once it exists. */
    fun ensureCompose() {
        if (compose != null || Island.controller == null) return
        runCatching { buildCompose() }.onFailure { LockScreen.fail("compose", it) }
    }

    private fun buildCompose() {
        val c = Island.controller ?: return
        val mctx = c.windowRef.moduleContext(context)
        val owner = IslandWindow.IslandOwner().also { it.resume() }
        setViewTreeLifecycleOwner(owner); setViewTreeSavedStateRegistryOwner(owner)
        val handler = kotlinx.coroutines.CoroutineExceptionHandler { _, t -> LockScreen.fail("bar composition", t) }
        val context = androidx.compose.ui.platform.AndroidUiDispatcher.Main + handler
        val rc = androidx.compose.runtime.Recomposer(context)
        rcRef = rc
        recomposer = CoroutineScope(context).launch { rc.runRecomposeAndApplyChanges() }
        val cv = ComposeView(mctx).apply {
            setParentCompositionContext(rc)
            setContent { LockBar(c) }
        }
        addView(cv, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        compose = cv
    }

    fun composeState() = compose?.let { "attached=${it.isAttachedToWindow} w=${it.width} hasComp=${it.hasComposition} ctl=${Island.controller != null} rc=${rcRef?.currentState?.value} job=${recomposer?.isActive} barVis=${LockScreen.barVisible.value} btn=${LockScreen.buttonsShown.value}" } ?: "none"

    fun dispose() {
        runCatching { compose?.disposeComposition() }
        recomposer?.cancel()
    }

    /** Back key (windows without the back callback path): closes the stack / player. */
    override fun dispatchKeyEvent(event: android.view.KeyEvent): Boolean {
        if (expanded && event.keyCode == android.view.KeyEvent.KEYCODE_BACK) {
            if (event.action == android.view.KeyEvent.ACTION_UP) { LockScreen.collapseStack(); LockPlayer.close() }
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        return try { touch(ev) } catch (t: Throwable) { LockScreen.fail("touch", t); false }
    }

    /** Stack / player open and the finger went vertical: the drag is ours (pull to close), never the shade's. */
    private var pulling = false
    private var pullStartY = 0f
    private var vt: android.view.VelocityTracker? = null
    private var lastPullDy = 0f

    private fun touch(ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                // Every touch passes here first (we're above the Compose lock screen): note presses on
                // the torch / camera, whose stock buttons still take them but no longer draw.
                LockScreen.onScreenDown(ev.x, ev.y)
                val r = touchRect
                mine = r != null && r.contains(ev.x, ev.y)
                handedOff = false; pulling = false
                if (!mine) { LockScreen.onEmptyDown(ev.x, ev.y); return false }
                downX = ev.x; downY = ev.y
                downEvent?.recycle(); downEvent = MotionEvent.obtain(ev)
                vt?.recycle(); vt = android.view.VelocityTracker.obtain().also { it.addMovement(ev) }
                // Stack / player open: the window root's own gesture handling (shade pull, bouncer swipe)
                // must not steal this touch from us halfway (it did: the drag came back as CANCEL).
                if (expanded) parent?.requestDisallowInterceptTouchEvent(true)
                lastPullDy = 0f
                val took = super.dispatchTouchEvent(ev)
                // Open: the touch is ours wherever it lands (else a DOWN no child consumed went on to the
                // Compose lock screen under us, and that whole drag pulled the shade down).
                if (expanded && !took) com.omnipixel.xposed.Hooks.log("lock: expanded down not consumed by a child at ${ev.y.toInt()}: kept")
                return took || expanded
            }
        }
        if (!mine) return false
        vt?.addMovement(ev)
        if (handedOff) {
            composeTarget()?.dispatchTouchEvent(ev)
            if (ev.actionMasked == MotionEvent.ACTION_UP || ev.actionMasked == MotionEvent.ACTION_CANCEL) mine = false
            return true
        }
        if (pulling) {
            // A CANCEL (someone took the touch after all) ends like a release where the finger last was.
            val dy = if (ev.actionMasked == MotionEvent.ACTION_CANCEL) lastPullDy else ev.y - pullStartY
            when (ev.actionMasked) {
                MotionEvent.ACTION_MOVE -> { lastPullDy = dy; if (LockScreen.stackOpen.value) LockScreen.stackPull(dy) else if (LockPlayer.open.value) LockPlayer.pull(dy) }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    vt?.computeCurrentVelocity(1000)
                    val vy = vt?.yVelocity ?: 0f
                    com.omnipixel.xposed.Hooks.log("lock: pull end ${if (ev.actionMasked == MotionEvent.ACTION_UP) "up" else "cancel"} dy=${dy.toInt()} vy=${vy.toInt()}")
                    if (LockScreen.stackOpen.value) LockScreen.stackPullEnd(dy, vy)
                    else if (LockPlayer.open.value) LockPlayer.pullEnd(dy, vy)
                    mine = false; pulling = false
                }
            }
            return true
        }
        if (ev.actionMasked == MotionEvent.ACTION_MOVE) {
            val dx = ev.x - downX; val dy = ev.y - downY
            val need = if (expanded) slop * 1.5f else slop.toFloat()
            if (abs(dy) > need && abs(dy) > abs(dx) * 1.2f) {
                val cancel = MotionEvent.obtain(ev).apply { action = MotionEvent.ACTION_CANCEL }
                super.dispatchTouchEvent(cancel); cancel.recycle()
                if (expanded) {
                    // Stack / player open: the whole drag is ours. Down follows the finger and closes
                    // (ColorOS); up closes too. Nothing reaches the keyguard (no shade, no bouncer).
                    pulling = true
                    pullStartY = ev.y
                    parent?.requestDisallowInterceptTouchEvent(true)
                    return true
                }
                // Bar (closed): cancel ours, replay the gesture to the lock screen (swipe up to unlock).
                handedOff = true
                composeTarget()?.let { t -> downEvent?.let { t.dispatchTouchEvent(it) }; t.dispatchTouchEvent(ev) }
                return true
            }
        }
        val r = super.dispatchTouchEvent(ev)
        if (ev.actionMasked == MotionEvent.ACTION_UP || ev.actionMasked == MotionEvent.ACTION_CANCEL) mine = false
        return r || true
    }
}
