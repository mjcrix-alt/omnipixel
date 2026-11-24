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

    private fun touch(ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                val r = touchRect
                mine = r != null && r.contains(ev.x, ev.y)
                handedOff = false
                if (!mine) return false
                downX = ev.x; downY = ev.y
                downEvent?.recycle(); downEvent = MotionEvent.obtain(ev)
                return super.dispatchTouchEvent(ev)
            }
        }
        if (!mine) return false
        if (handedOff) {
            composeTarget()?.dispatchTouchEvent(ev)
            if (ev.actionMasked == MotionEvent.ACTION_UP || ev.actionMasked == MotionEvent.ACTION_CANCEL) mine = false
            return true
        }
        if (ev.actionMasked == MotionEvent.ACTION_MOVE) {
            val dx = ev.x - downX; val dy = ev.y - downY
            // Stack / player open: a clear vertical swipe still unlocks (or pulls the shade); ours closes.
            val need = if (expanded) slop * 3f else slop.toFloat()
            if (abs(dy) > need && abs(dy) > abs(dx) * 1.2f) {
                if (expanded) { LockScreen.collapseStack(); LockPlayer.close() }
                // Vertical: cancel ours, replay the gesture to the lock screen.
                val cancel = MotionEvent.obtain(ev).apply { action = MotionEvent.ACTION_CANCEL }
                super.dispatchTouchEvent(cancel); cancel.recycle()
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
