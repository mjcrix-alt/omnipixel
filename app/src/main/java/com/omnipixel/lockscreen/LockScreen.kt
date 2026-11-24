package com.omnipixel.lockscreen

import android.app.AlarmManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.RectF
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.view.WindowManager
import androidx.compose.runtime.mutableStateOf
import com.omnipixel.hypercapsule.Island
import com.omnipixel.hypercapsule.IslandController
import com.omnipixel.hypercapsule.LiveActivity
import com.omnipixel.shared.ActivityKind
import com.omnipixel.shared.Config
import com.omnipixel.xposed.Hooks
import java.lang.ref.WeakReference

/**
 * OmniPixel "Lock screen" (runs inside SystemUI, main thread only). Owns our overlay in the
 * NotificationShade window (above the Compose lock screen, below the notifications), hides the
 * stock clock / At a Glance / fingerprint icon / now-playing line, feeds the bar, and keeps the
 * notification sheet in step with the stack. Nothing here may throw into SystemUI: entry points
 * are wrapped, failures counted, and after repeated failures the feature turns itself off.
 */
object LockScreen {
    private val main = Handler(Looper.getMainLooper())
    @Volatile var config: Config = Config(); private set
    val active: Boolean get() = config.lockScreen && !broken && !debugOff
    @Volatile private var debugOff = false

    // System state (from the shadeState hook).
    @Volatile var keyguard = false; private set
    @Volatile var dozing = false; private set
    private var bouncer = false
    private var shadeOpen = false

    private var overlay: LockOverlay? = null
    private var rootRef: WeakReference<ViewGroup>? = null
    private var composeRootRef: WeakReference<View>? = null
    private var nsslRef: WeakReference<ViewGroup>? = null
    private var handlerRef: WeakReference<ViewGroup>? = null
    /** Stock views we keep hidden (alpha 0) while active. */
    private val hidden = java.util.WeakHashMap<View, Unit>()
    /** Stock "now playing" line: hidden while the bar shows media. */
    private var ambientRef: WeakReference<View>? = null
    private var indicationRef: WeakReference<View>? = null
    private var aodIconsRef: WeakReference<View>? = null
    /** AndroidView holders measured to 0 height (At a Glance) so the stack moves up. */
    val collapsed: MutableSet<View> = java.util.Collections.newSetFromMap(java.util.WeakHashMap())
    /** The small clock's holder, measured this much shorter (px) so the stack starts under our compact clock. */
    val shrunk: MutableMap<View, Int> = java.util.WeakHashMap()
    private var lastScan = 0L
    private var failures = 0
    @Volatile private var broken = false
    private var ctx: Context? = null
    private var started = false

    // Bar (read by the Compose bar).
    val items = mutableStateOf<List<BarItem>>(emptyList())
    val barIndex = mutableStateOf(0)
    val barDozing = mutableStateOf(false)
    val barVisible = mutableStateOf(false)
    val barRectState = mutableStateOf<RectF?>(null)
    /** Bar shown (0..1, linear in time): the capsule and its content fade / scale in and out together. */
    val barShow = androidx.compose.runtime.mutableFloatStateOf(0f)
    private var barShowAnim: android.animation.ValueAnimator? = null
    private var barShowTo = 0f
    val chargeState = mutableStateOf<BarItem.Charge?>(null)
    /** AOD burn-in offset (px) for the bar's content. */
    val burnState = mutableStateOf(0f to 0f)
    val buttonsShown = mutableStateOf(false)
    val torchState = mutableStateOf(false)
    val screenW = mutableStateOf(1080)
    /** Goo swipe: the camera / torch button's push (px, signed). */
    val nudge = androidx.compose.runtime.mutableFloatStateOf(0f)

    // Stage 2: tap the bar -> its activities as a stack of cards (0 = bar, 1 = stack).
    val stackOpen = mutableStateOf(false)
    val stackT = androidx.compose.runtime.mutableFloatStateOf(0f)
    private var stackAnim: android.animation.ValueAnimator? = null
    /** This collapse started from the fully open stack: cards decelerate into the bar (see LockPlayer.cleanClose). */
    val stackCleanClose = mutableStateOf(false)
    /** shared_notification_container: faded (transitionAlpha, which SystemUI doesn't use) while the stack / player shows. */
    private var notifContainerRef: WeakReference<View>? = null

    @Volatile var status = "idle"
    @Volatile var composeInfo = "never"
    @Volatile var composeInfo2 = "never"

    // ---------------------------------------------------------------- entry points

    fun start(ctx: Context) {
        if (started) return
        started = true
        this.ctx = ctx
        guard("start") {
            Charging.start(ctx) { onItemsChanged() }
            registerTime(ctx)
            // Testing: `am broadcast -a com.omnipixel.LOCK_DEBUG -p com.android.systemui --es mode off|on|npoffer|npclear|fakemedia|fakemediaoff|big|compact|auto`
            ctx.registerReceiver(object : BroadcastReceiver() {
                override fun onReceive(c: Context, i: Intent) = guard("debug") {
                    val mode = i.getStringExtra("mode")
                    Hooks.log("lock: debug mode=$mode amb=${ambientRef?.get() != null}")
                    // Now Playing test: drive the real AmbientIndicationContainer with a "See what's
                    // playing" offer whose intent only logs (checks the bar item and auto-identify).
                    if (mode == "npoffer" || mode == "npclear") { NowPlaying.debugOffer(c, ambientRef?.get(), mode == "npoffer"); return@guard }
                    // Player / bar test without sound: a silent MediaSession (no audio at all) that claims to play.
                    if (mode == "fakemedia" || mode == "fakemediaoff") { TestMedia.set(c, mode == "fakemedia"); return@guard }
                    // Clock form test: force big / compact (the notifications stay as they are), auto = normal.
                    if (mode == "big" || mode == "compact" || mode == "auto") {
                        forceCompact = when (mode) { "big" -> false; "compact" -> true; else -> null }
                        forceCompact?.let { lastCompact = it; overlay?.layer?.setCompact(it, animate = true) }
                        overlay?.layer?.invalidate()
                        return@guard
                    }
                    if (mode == "trace") { traceUntil = SystemClock.uptimeMillis() + 30_000L; return@guard }
                    debugOff = mode == "off"
                    if (debugOff) detach() else ensureAttached()
                    update()
                }
            // Senders need DUMP (adb shell has it, apps don't): test hooks only.
            }, IntentFilter("com.omnipixel.LOCK_DEBUG"), android.Manifest.permission.DUMP, null, Context.RECEIVER_EXPORTED)
            Thread { Digits.load(ctx)?.let { d -> main.post { overlay?.layer?.digits = d } } }.start()
            WallBlur.addListener { overlay?.layer?.invalidate() }
        }
    }

    fun onConfig(c: Config): Unit = guard("config") {
        val was = active
        config = c
        if (was && !active) detach()
        refilterNotifications()
        update()
    }

    fun onShadeState(shadeOpen: Boolean, keyguard: Boolean, dozing: Boolean, bouncer: Boolean): Unit = guard("state") {
        val dozeChanged = dozing != this.dozing
        val kgChanged = keyguard != this.keyguard
        if (SystemClock.uptimeMillis() < traceUntil && (dozeChanged || kgChanged || bouncer != this.bouncer)) Hooks.log("lock: tr state kg=$keyguard doze=$dozing bouncer=$bouncer shade=$shadeOpen t=${SystemClock.uptimeMillis() % 100000}")
        this.shadeOpen = shadeOpen; this.keyguard = keyguard; this.bouncer = bouncer; this.dozing = dozing
        if (!active) return@guard
        if (kgChanged && keyguard && leaving) endLeave()
        if (keyguard || dozing) ensureAttached()
        overlay?.layer?.let { l ->
            if (dozeChanged && !leaving) l.setDozing(dozing, animate = true)
            l.checkTime()
        }
        if (dozeChanged) { scheduleMinute(); updateBurnIn(); if (!dozing) wokeAt = SystemClock.uptimeMillis() else { dozedAt = SystemClock.uptimeMillis(); main.postDelayed({ guard("dozeSettle") { overlay?.layer?.invalidate() } }, 1300L) } }
        // The stack / player only live on the awake lock screen.
        if (dozing || !keyguard || bouncer || shadeOpen) { collapseStack(animate = false); LockPlayer.close(animate = false); gooFinish() }
        if ((keyguard || dozing) && (dozeChanged || kgChanged)) Charging.schedule()
        update()
    }

    /** LOCK_DEBUG trace: log every keyguard transition step (and our state) until then. */
    @Volatile private var traceUntil = 0L
    @Volatile var transition = "none"; private set

    /** A keyguard transition step (KeyguardTransitionRepositoryImpl.emitTransition). */
    fun onTransition(from: String, to: String, value: Float, state: String): Unit = guard("transition") {
        transition = "$from>$to ${"%.3f".format(value)} $state"
        if (SystemClock.uptimeMillis() < traceUntil) Hooks.log("lock: tr $transition kg=$keyguard doze=$dozing t=${SystemClock.uptimeMillis() % 100000}")
        if (!active) return@guard
        val goingAway = (to == "UNDEFINED" || to == "GONE") && from != "UNDEFINED" && from != "GONE" && from != "OCCLUDED"
        when (state) {
            "STARTED" -> when {
                goingAway -> startLeave("$from>$to")
                // Sleep / wake: our clock, bar and card material start with the stock transition (the
                // shade's dozing flag comes ~75 ms into a sleep), so the morph runs alongside its fades.
                // (In a dark room the Pixel pauses AOD: the screen just goes off and the shade's dozing
                // flag never changes, so these transitions are the only sleep / wake signal there.)
                from == "LOCKSCREEN" && (to == "AOD" || to == "DOZING") -> { overlay?.layer?.setDozing(true, animate = true); dozedAt = SystemClock.uptimeMillis(); update() }
                (from == "AOD" || from == "DOZING") && to == "LOCKSCREEN" && !leaving -> { overlay?.layer?.setDozing(false, animate = true); wokeAt = SystemClock.uptimeMillis(); update() }
            }
            "CANCELED" -> if (goingAway) endLeave()
        }
    }

    // ---------------------------------------------------------------- leaving (unlock)

    /** Unlock in progress: the whole overlay fades / shrinks with the keyguard, then goes away. */
    @Volatile var leaving = false; private set
    private var leaveDone = false
    private var leaveAt = 0L
    private const val LEAVE_MS = 240L

    /** The keyguard is going away (fingerprint / face wake-and-unlock, unlock collapsing, bouncer done). */
    private fun startLeave(why: String) {
        if (leaving) return
        val o = overlay ?: return
        if (o.visibility != View.VISIBLE) return
        leaving = true; leaveDone = false; leaveAt = SystemClock.uptimeMillis()
        if (SystemClock.uptimeMillis() < traceUntil) Hooks.log("lock: leave ($why) t=${SystemClock.uptimeMillis() % 100000}")
        collapseStack(animate = false); LockPlayer.close(animate = false); gooFinish()
        leaveAnim?.cancel()
        leaveAnim = android.animation.ValueAnimator.ofFloat(0f, 1f).apply {
            duration = LEAVE_MS
            interpolator = android.view.animation.LinearInterpolator()
            addUpdateListener { a -> guard("leave") { setLeave(a.animatedValue as Float) } }
            addListener(object : android.animation.AnimatorListenerAdapter() {
                private var cancelled = false
                override fun onAnimationCancel(animation: android.animation.Animator) { cancelled = true }
                override fun onAnimationEnd(animation: android.animation.Animator) { if (!cancelled) guard("leaveEnd") { leaveDone = true; update() } }
            })
            start()
        }
    }
    private var leaveAnim: android.animation.ValueAnimator? = null
    /** Leaving: clock / date / bar alpha (gone in ~170 ms, like the stock lock-screen content). */
    val leaveMain = androidx.compose.runtime.mutableFloatStateOf(1f)
    /**
     * Leaving: our torch / camera discs. Stock's own shortcut buttons (Compose, under ours) fade
     * and slide away over ~130 ms: ours cover them until then, then go (else they peek through).
     */
    val leaveDisc = androidx.compose.runtime.mutableFloatStateOf(1f)
    private fun setLeave(t: Float) {
        val m = (t / 0.7f).coerceIn(0f, 1f)
        leaveMain.floatValue = 1f - (1f - (1f - m) * (1f - m) * (1f - m))
        val d = ((t - 0.3f) / 0.4f).coerceIn(0f, 1f)
        leaveDisc.floatValue = 1f - d * d * (3f - 2f * d)
        overlay?.layer?.invalidate()
        androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
    }

    /** Back on the keyguard (relocked / unlock cancelled): the overlay is whole again. */
    private fun endLeave() {
        if (!leaving) return
        leaving = false; leaveDone = false
        leaveAnim?.cancel(); leaveAnim = null
        setLeave(0f)
        overlay?.layer?.setDozing(dozing, animate = false)
        update()
    }

    @Volatile var bioController: Any? = null

    /**
     * BiometricUnlockController.startWakeAndUnlock(mode, source): 1 = wake and unlock (AOD / screen
     * off), 2 = … while pulsing, 5 = unlock collapsing (awake lock screen), 6 = from a dream,
     * 3 = show the bouncer, 7 = dismiss the bouncer.
     */
    fun onBioUnlock(mode: Int, source: String): Unit = guard("bioUnlock") {
        Hooks.log("lock: bio unlock mode=$mode source=$source kg=$keyguard doze=$dozing t=${SystemClock.uptimeMillis() % 100000}")
        // 1 wake-and-unlock, 2 … pulsing, 5 unlock collapsing, 6 from a dream: the keyguard leaves now.
        if (active && mode in intArrayOf(1, 2, 5, 6)) startLeave("bio mode $mode")
    }

    /** The island controller exists: the bar can be built and fed. */
    fun onIslandReady(): Unit = guard("islandReady") { overlay?.ensureCompose(); rebuildItems(); update() }

    /**
     * A Compose AndroidView holder was measured (before its first frame): hide the stock lock
     * screen pieces right away, so they never flash after a SystemUI start.
     */
    fun onHolderMeasured(holder: ViewGroup) {
        if (!active || holder in classified) return
        val v = holder.getChildAt(0) ?: return
        classified += holder
        val inner = if (v is ViewGroup && v.childCount > 0) v.getChildAt(0) else null
        val name = v.javaClass.name
        val c = config
        when {
            ".clocks." in name || ".clocks." in (inner?.javaClass?.name ?: "") -> if (c.lockClock) hide(v)
            name.endsWith("BcSmartspaceView") || name.endsWith("DateSmartspaceView") -> if (c.lockClock) { hide(v); collapsed += holder }
            name.endsWith("DeviceEntryIconView") -> if (c.lockHideFingerprint) hide(v)
        }
    }
    private val classified: MutableSet<View> = java.util.Collections.newSetFromMap(java.util.WeakHashMap())

    /** An island pop-up (Bluetooth connected, …) while locked: a brief message in the bar. */
    private var event: com.omnipixel.hypercapsule.IslandEvent? = null
    private val clearEvent = Runnable { guard("eventEnd") { event = null; rebuildItems(); update() } }
    fun onEvent(e: com.omnipixel.hypercapsule.IslandEvent): Unit = guard("event") {
        if (!active || !config.lockBar) return@guard
        event = e
        main.removeCallbacks(clearEvent); main.postDelayed(clearEvent, e.durationMs ?: 2500L)
        rebuildItems(); update()
    }

    /** Island activities changed (upsert / remove). */
    fun onItemsChanged(): Unit = guard("items") { rebuildItems(); update() }

    // ---------------------------------------------------------------- attach

    private fun shadeRoot(): ViewGroup? = runCatching {
        val wmg = Class.forName("android.view.WindowManagerGlobal").getMethod("getInstance").invoke(null)
        val roots = wmg.javaClass.getDeclaredField("mRoots").apply { isAccessible = true }.get(wmg) as List<*>
        roots.firstNotNullOfOrNull { vri ->
            val v = vri?.javaClass?.getMethod("getView")?.invoke(vri) as? View ?: return@firstNotNullOfOrNull null
            if ((v.layoutParams as? WindowManager.LayoutParams)?.title?.toString() == "NotificationShade") v as? ViewGroup else null
        }
    }.getOrNull()

    private fun idName(v: View): String? = if (v.id == View.NO_ID) null else runCatching { v.resources.getResourceEntryName(v.id) }.getOrNull()

    private fun ensureAttached() {
        val ov = overlay
        if (ov != null && ov.isAttachedToWindow && rootRef?.get() != null) return
        if (!started) return
        val root = shadeRoot() ?: run { status = "no shade root"; return }
        // SceneWindowRootView: [legacy root (gone), scene_container_root_composable, shared_notification_container].
        var composeIdx = -1; var notifIdx = -1
        for (i in 0 until root.childCount) {
            when (idName(root.getChildAt(i))) {
                "scene_container_root_composable" -> composeIdx = i
                "shared_notification_container" -> notifIdx = i
            }
        }
        if (composeIdx < 0 || notifIdx < 0) { status = "unexpected shade tree (compose=$composeIdx notif=$notifIdx)"; return }
        detach()
        val o = LockOverlay(root.context)
        root.addView(o, composeIdx + 1, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        overlay = o
        rootRef = WeakReference(root)
        composeRootRef = WeakReference(root.getChildAt(composeIdx))
        o.composeTarget = { composeRootRef?.get() }
        val notif = root.getChildAt(notifIdx + 1) as? ViewGroup
        notifContainerRef = notif?.let { WeakReference(it) }
        nsslRef = notif?.let { n -> (0 until n.childCount).map { n.getChildAt(it) }.firstOrNull { idName(it) == "notification_stack_scroller" } as? ViewGroup }?.let { WeakReference(it) }
        // Never build the glyphs here (main thread, ~20 Path.op unions): start()'s thread sets them when ready.
        Digits.loaded()?.let { o.layer.digits = it }
        WallBlur.start(root.context, root.width.takeIf { it > 0 } ?: 1080, root.height.takeIf { it > 0 } ?: 2410)
        o.layer.setDozing(dozing, animate = false)
        weather?.let { w -> o.layer.weatherTemp = w.first; o.layer.weatherCond = w.second; o.layer.weatherIcon = w.third }
        rebuildItems()
        o.viewTreeObserver.addOnPreDrawListener(preDraw)
        scan(force = true)
        status = "attached at ${composeIdx + 1}"
        Hooks.log("lock: overlay attached (compose=$composeIdx notif=$notifIdx)")
    }

    fun layer(): LockLayer? = overlay?.layer

    private fun detach() {
        overlay?.let { o ->
            setBackCallback(o, false)
            runCatching { o.viewTreeObserver.removeOnPreDrawListener(preDraw) }
            runCatching { o.dispose(); (o.parent as? ViewGroup)?.removeView(o) }
        }
        overlay = null
        stackAnim?.cancel(); stackOpen.value = false; stackT.floatValue = 0f
        notifContainerRef?.get()?.let { runCatching { it.transitionAlpha = 1f; it.setRenderEffect(null) } }
        notifBlur = 0f
        restoreStock()
    }

    // ---------------------------------------------------------------- stock views

    /** Finds the stock lock-screen views among the Compose lock screen's AndroidView holders. */
    private fun scan(force: Boolean = false) {
        val now = SystemClock.uptimeMillis()
        if (!force && now - lastScan < 400) return
        lastScan = now
        val croot = composeRootRef?.get() as? ViewGroup ?: return
        val handler = handlerRef?.get()?.takeIf { it.isAttachedToWindow } ?: findViewsHandler(croot, 0)?.also { handlerRef = WeakReference(it) } ?: return
        val c = config
        for (i in 0 until handler.childCount) {
            val holder = handler.getChildAt(i) as? ViewGroup ?: continue
            val v = holder.getChildAt(0) ?: continue
            val inner = if (v is ViewGroup && v.childCount > 0) v.getChildAt(0) else null
            val name = v.javaClass.name
            val innerName = inner?.javaClass?.name ?: ""
            when {
                ".clocks." in name || ".clocks." in innerName -> if (c.lockClock) {
                    hide(v)
                    // The small clock (above the stack): our compact clock is much shorter, so the stack
                    // (and the AOD notification icons, which follow the same holder) start right under it.
                    if (holder.height in 1..900 && holder !in shrunk) {
                        val sc = holder.resources.displayMetrics.widthPixels / 1080f
                        shrunk[holder] = (SMALL_CLOCK_SHRINK * sc).toInt().coerceAtMost(holder.height)
                        clockHolderInfo = "h=${holder.height} top=${IntArray(2).also { holder.getLocationOnScreen(it) }[1]} shrink=${shrunk[holder]}"
                        holder.requestLayout()
                    }
                }
                name.endsWith("BcSmartspaceView") -> if (c.lockClock) { hide(v); collapsed += holder }
                name.endsWith("DateSmartspaceView") -> if (c.lockClock) { hide(v); collapsed += holder }
                name.endsWith("DeviceEntryIconView") -> if (c.lockHideFingerprint) hide(v)
                name.endsWith("AmbientIndicationContainer") -> ambientRef = WeakReference(v)
                name.endsWith("KeyguardIndicationArea") -> indicationRef = WeakReference(v)
                name.endsWith("NotificationIconContainer") -> aodIconsRef = WeakReference(v)
                name.endsWith("LaunchableLinearLayout") -> {
                    if (v !in shortcutViews) shortcutViews += v
                    // Our discs replace them (their press / hold scale is mirrored): hidden, so they never
                    // show through our discs while those fade in on a wake, nor peek around them on a hold.
                    if (c.lockButtons) hide(v)
                }
            }
        }
        if (force || holdersInfo == "none") holdersInfo = (0 until handler.childCount).joinToString(",") { i ->
            val h = handler.getChildAt(i) as? ViewGroup; val v = h?.getChildAt(0)
            val loc = IntArray(2).also { v?.getLocationOnScreen(it) }
            "${v?.javaClass?.simpleName}@${loc[0]}/${loc[1]}:${v?.width}x${v?.height}:${v?.contentDescription}"
        }
    }

    private fun findViewsHandler(v: View, depth: Int): ViewGroup? {
        if (v.javaClass.name.endsWith("AndroidViewsHandler")) return v as ViewGroup
        if (depth > 4 || v !is ViewGroup) return null
        for (i in 0 until v.childCount) findViewsHandler(v.getChildAt(i), depth + 1)?.let { return it }
        return null
    }

    private fun hide(v: View) {
        hidden[v] = Unit
        if (authenticated && v.javaClass.name.endsWith("DeviceEntryIconView")) return
        if (v.alpha != 0f) v.alpha = 0f
    }

    private fun restoreStock() {
        hidden.keys.toList().forEach { runCatching { it.alpha = 1f } }
        hidden.clear()
        classified.clear()
        collapsed.toList().forEach { runCatching { it.requestLayout() } }
        collapsed.clear()
        shrunk.keys.toList().forEach { runCatching { it.requestLayout() } }
        shrunk.clear()
        ambientRef?.get()?.let { it.alpha = 1f; it.visibility = View.VISIBLE }
        indicationRef?.get()?.let { it.animate().cancel(); it.translationY = 0f; it.alpha = 1f }
        aodIconsRef?.get()?.let { it.translationY = 0f }
        indAlphaTo = -1f
        NotifStyle.restoreAll()
    }

    // ---------------------------------------------------------------- per frame

    private val locTmp = IntArray(2)
    /** The stock torch / camera shortcut views (under our discs): their press / hold scale is mirrored. */
    private val shortcutViews: MutableSet<View> = java.util.Collections.newSetFromMap(java.util.WeakHashMap())
    /** Our discs' scale, left (torch) / right (camera), following the stock buttons' feedback. */
    val btnScale = arrayOf(androidx.compose.runtime.mutableFloatStateOf(1f), androidx.compose.runtime.mutableFloatStateOf(1f))
    private fun subtreeScale(v: View, depth: Int): Float {
        var m = v.scaleX
        if (v is ViewGroup && depth < 4) { var c = 1f; for (i in 0 until v.childCount) c = maxOf(c, subtreeScale(v.getChildAt(i), depth + 1)); m *= c }
        return m
    }
    private fun mirrorShortcuts(l: LockLayer) {
        var changed = false
        for (v in shortcutViews) {
            if (!v.isShown || v.width <= 0) continue
            v.getLocationOnScreen(locTmp)
            val side = if (locTmp[0] + v.width / 2 < l.width / 2) 0 else 1
            val k = (subtreeScale(v, 0) * (if (v.isPressed) 0.94f else 1f)).coerceIn(0.7f, 1.4f)
            if (kotlin.math.abs(btnScale[side].floatValue - k) > 0.002f) { btnScale[side].floatValue = k; changed = true }
        }
        if (changed) { l.invalidate(); androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications() }
    }
    /** Top of the AOD notification icons (px at 1080): ~60 px under the compact clock's date line. */
    private const val AOD_ICONS_TOP = 520f
    private val sheetRect = RectF()
    private val rowSpans = ArrayList<Float>()
    private val gapRects = ArrayList<FloatArray>()
    private val shelfRect = RectF()
    private var compactFrames = 0
    private var lastCompact = false
    /** LOCK_DEBUG big / compact: the clock form, overriding the notifications (null = normal). */
    @Volatile private var forceCompact: Boolean? = null
    private var wokeAt = 0L
    private var dozedAt = 0L
    /** Showing the AOD look: dozing, or asleep / falling asleep per the keyguard transition (AOD paused in the dark). */
    fun dozeLook(): Boolean = dozing || overlay?.layer?.dozeTarget == true

    /** 0..1 over the first ~300 ms after a wake (the stock wallpaper fade-in), 1 otherwise. */
    fun wakeK(): Float {
        if (dozeLook() || wokeAt == 0L) return 1f
        val u = ((SystemClock.uptimeMillis() - wokeAt - WAKE_MATERIAL_DELAY) / WAKE_MATERIAL_MS.toFloat()).coerceIn(0f, 1f)
        return u * u * (3f - 2f * u)
    }
    private const val WAKE_MATERIAL_DELAY = 170L
    private const val WAKE_MATERIAL_MS = 260L

    private val preDraw = ViewTreeObserver.OnPreDrawListener {
        guard("preDraw") { frame() }
        true
    }

    private fun frame() {
        val o = overlay ?: return
        val l = o.layer
        if (!active) return
        // Keep the stock views hidden (their binders sometimes reset alpha).
        hidden.keys.forEach { if (it.alpha != 0f && !(authenticated && it.javaClass.name.endsWith("DeviceEntryIconView"))) it.alpha = 0f }
        // A going-away that never went (no keyguard drop, no cancel seen): whole again after 2.5 s.
        if (leaving && keyguard && SystemClock.uptimeMillis() - leaveAt > 2500L) endLeave()
        val showing = keyguard || dozing
        if (!showing) return
        scan()
        l.checkTime()
        // The notification stack: union of the visible rows, and the shelf pill.
        val nssl = nsslRef?.get()
        var top = Float.MAX_VALUE; var bottom = -1f; var left = 0f; var right = 0f; var rows = 0
        var shelf = false
        rowSpans.clear()
        if (nssl != null && nssl.isShown && nssl.alpha > 0.01f) {
            for (i in 0 until nssl.childCount) {
                val v = nssl.getChildAt(i)
                if (v.visibility != View.VISIBLE || v.alpha < 0.01f) continue
                val cls = v.javaClass.name
                val h = Rows.actualHeight(v)
                if (h <= 0) continue
                val t = nssl.top + v.top + v.translationY + Rows.clipTop(v)
                val b = nssl.top + v.top + v.translationY + h - Rows.clipBottom(v)
                if (b - t < 4f) continue
                if (cls.endsWith("NotificationShelf")) {
                    val w = Rows.shelfWidth(v).takeIf { it > 0f } ?: 300f * l.width / 1080f
                    shelfRect.set(nssl.left + v.left + v.translationX, t, nssl.left + v.left + v.translationX + w, b)
                    shelf = true
                } else if (cls.endsWith("ExpandableNotificationRow")) {
                    rows++
                    top = minOf(top, t); bottom = maxOf(bottom, b)
                    if (rowSpans.size < 64) { rowSpans += t; rowSpans += b; rowSpans += v.alpha }
                    left = nssl.left + v.left + v.translationX; right = left + v.width
                }
            }
        }
        // Only a visible stack on the lock screen decides (on AOD and while waking the stack is
        // hidden: keep the last answer, so the clock doesn't jump big for a moment on wake).
        val stackLive = !dozeLook() && nssl != null && nssl.isShown && nssl.alpha > 0.5f && SystemClock.uptimeMillis() - wokeAt > 700
        val has = rows > 0
        // Debounce: two frames before the clock changes form.
        if (stackLive && has != lastCompact) { compactFrames++; if (compactFrames >= 2) { lastCompact = has; compactFrames = 0 } } else compactFrames = 0
        val sheetOn = config.lockNotifSheet && !dozing && keyguard && !shadeOpen
        // Row restyling stays on through AOD (rows are hidden there), so waking costs nothing, and
        // through the swipe to the bouncer (the rows fade out there: switching them to stock
        // lavender mid-swipe was a visible flash).
        val styleOn = config.lockNotifSheet && keyguard && !shadeOpen
        l.showSheet = false // per-card material instead (CardMaterial)
        if (rows > 0 && sheetOn) { sheetRect.set(left, top, right, bottom); l.setSheet(sheetRect, if (shelf) shelfRect else null) }
        else l.setSheet(null, null)
        // The few-px gaps between attached cards: in stock a crisp separator darker than its (light)
        // cards. With our dark translucent cards the bare wallpaper there read as a light line that
        // changed along its length (sharp where the wallpaper does), and pass 5's untinted blur fill
        // as a light hairline. So: the cards' blur with a darker tint, exactly the gap (no overlap),
        // the full width but the joint's small corners (those notches stay wallpaper, as in stock).
        gapRects.clear()
        if (rows > 1 && sheetOn && o.translationZ <= 0f) {
            val n = rowSpans.size / 3
            val order = (0 until n).sortedBy { rowSpans[it * 3] }
            val na = nssl?.alpha ?: 0f
            for (k in 0 until order.size - 1) {
                val a = order[k]; val b = order[k + 1]
                val g0 = rowSpans[a * 3 + 1]; val g1 = rowSpans[b * 3]
                // Attached cards only (stock: 5 px); a section gap (16 px, big rounded corners) stays wallpaper.
                if (g1 - g0 in 0.5f..(9f * l.width / 1080f)) {
                    gapRects += floatArrayOf(left, g0, right, g1, minOf(rowSpans[a * 3 + 2], rowSpans[b * 3 + 2]) * na)
                }
            }
        }
        l.setGaps(gapRects)
        // AOD: compact while the AOD notification icons show (they sit under the compact clock).
        val aodIcons = aodIconsRef?.get()?.let { it.isShown && it.alpha > 0.01f && (it as? ViewGroup)?.let { g -> (0 until g.childCount).any { i -> g.getChildAt(i).visibility == View.VISIBLE } } == true } == true
        // Falling asleep the AOD icons appear only after the stock fold (~1 s): hold the form meanwhile,
        // else the clock went big and back to compact on every sleep.
        if (dozing && SystemClock.uptimeMillis() - dozedAt > 1200) lastCompact = aodIcons
        forceCompact?.let { lastCompact = it }
        if (!dozing) mirrorShortcuts(l)
        // AOD notification icons: Flexiglass puts them ~290 px under our (shorter) clock; bring them
        // up to ~60 px under its date line. Both move with the same burn-in offset.
        aodIconsRef?.get()?.let { ic ->
            val want = if (dozing && config.lockClock && aodIcons) {
                ic.getLocationOnScreen(locTmp)
                val base = locTmp[1] - ic.translationY
                (AOD_ICONS_TOP * l.width / 1080f + l.burnY) - base
            } else 0f
            if (kotlin.math.abs(ic.translationY - want) > 0.5f) ic.translationY = want.coerceIn(-600f, 0f)
        }
        l.setCompact(lastCompact, animate = true)
        NotifStyle.update(nssl, styleOn && (rows > 0 || NotifStyle.active))
        // During the wake-in of the card material, keep the rows redrawing (bounded: ~400 ms).
        if (!dozeLook() && wokeAt != 0L && SystemClock.uptimeMillis() - wokeAt < WAKE_MATERIAL_DELAY + WAKE_MATERIAL_MS + 40) {
            // The card backgrounds are the rows' direct children (NotificationBackgroundView).
            nssl?.let { n -> for (i in 0 until n.childCount) (n.getChildAt(i) as? ViewGroup)?.let { row -> for (j in 0 until row.childCount) row.getChildAt(j).let { if (it.javaClass.name.endsWith("BackgroundView")) it.invalidate() } } }
            l.invalidate()
        }
        // Bar position / visibility and the stock lines under it.
        val barOn = barVisible.value
        val amb = ambientRef?.get()
        val hasMedia = items.value.any { it is BarItem.Act && it.a.kind == ActivityKind.MEDIA || it is BarItem.Song }
        if (stackT.floatValue > 0f || LockPlayer.t.floatValue > 0f) applyFold()
        if (amb != null) {
            val want = if (barOn && hasMedia) 0f else 1f
            if (amb.alpha != want) amb.alpha = want
            val vis = if (want == 0f) View.INVISIBLE else View.VISIBLE
            if (amb.visibility != vis) amb.visibility = vis
        }
        indicationRef?.get()?.let { ind ->
            // Above the bar with a clear margin; on AOD the bar already shows the charge.
            val want = if (barOn) -170f * l.width / 1080f else 0f
            if (ind.translationY != want) ind.translationY = want
            // Google's "60% • Fully charged by 6:45pm" duplicates the bar's charging item: hidden
            // while the bar has charging. Every other message (face unlock hints, "Swipe up to
            // open", trust, owner info) stays visible.
            val chargingLine = chargeState.value != null && indicationIsCharging(ind)
            val a = if (barOn && (dozing || chargingLine)) 0f else 1f
            val now = SystemClock.uptimeMillis()
            if (indAlphaTo != a) {
                indAlphaTo = a; indAnimUntil = now + 220L
                ind.animate().cancel(); ind.animate().alpha(a).setDuration(if (a == 0f) 120L else 200L).start()
            } else if (now > indAnimUntil && ind.alpha != a) ind.alpha = a
        }
        deviceEntry()
    }

    /** Indication text looks like the charging line ("60% • Fully charged by …", "Charging rapidly", "Charged"). */
    private fun indicationIsCharging(v: View): Boolean {
        val t = indicationText(v) ?: return false
        lastIndication = t
        return Regex("^\\d{1,3}\\s?%").containsMatchIn(t) || t.contains("harg", ignoreCase = true)
    }
    @Volatile private var lastIndication: String? = null
    private var indAlphaTo = -1f
    private var indAnimUntil = 0L
    private fun indicationText(v: View): String? {
        if (v is android.widget.TextView) return v.text?.toString()?.takeIf { it.isNotBlank() && v.isShown }
        if (v is ViewGroup) for (i in 0 until v.childCount) indicationText(v.getChildAt(i))?.let { return it }
        return null
    }

    /**
     * Face unlock: once the face is recognised (the device is no longer "locked" though the
     * keyguard shows), the stock entry icon turns into the open padlock; we hide that icon (fingerprint
     * look), so give it back while the keyguard can be dismissed without a credential.
     */
    private var lastAuthCheck = 0L
    @Volatile var authenticated = false; private set
    private fun deviceEntry() {
        val now = SystemClock.uptimeMillis()
        if (now - lastAuthCheck < 250) return
        lastAuthCheck = now
        val km = ctx?.getSystemService(android.app.KeyguardManager::class.java) ?: return
        val auth = keyguard && !dozing && runCatching { !km.isDeviceLocked }.getOrDefault(false)
        if (auth == authenticated) return
        authenticated = auth
        Hooks.log("lock: authenticated=$auth")
        hidden.keys.filter { it.javaClass.name.endsWith("DeviceEntryIconView") }.forEach { v ->
            v.animate().cancel(); v.animate().alpha(if (auth) 1f else 0f).setDuration(200L).start()
        }
    }

    // ---------------------------------------------------------------- bar

    private fun rebuildItems() {
        val c = Island.controller
        val acts = if (config.lockBar && c != null) c.barActivities() else emptyList()
        val list = ArrayList<BarItem>()
        LockPlayer.onItems(acts)
        acts.forEach { if (!LockPlayer.isOpenFor(it)) list += BarItem.Act(it) }
        Charging.item()?.let { ch ->
            if (config.lockBar) { if (Charging.justPlugged()) list.add(0, ch) else list += ch }
        }
        // Now Playing is the lowest priority: after every activity and the charging item.
        NowPlaying.item()?.let { if (config.lockBar) list += it }
        event?.let { if (config.lockBar) list.add(0, BarItem.Ev(it)) }
        val old = items.value
        val prev = old.getOrNull(barIndex.value)?.id
        items.value = list
        val keep = list.indexOfFirst { it.id == prev }
        // Like the island: a new activity that ranks first takes the bar; otherwise stay put.
        val newTop = list.firstOrNull()?.let { top -> old.none { it.id == top.id } } == true
        barIndex.value = if (keep >= 0 && !newTop && !Charging.justPlugged() && event == null) keep else 0
        chargeState.value = list.firstOrNull { it is BarItem.Charge } as? BarItem.Charge
        if (stackOpen.value && stackItems().isEmpty()) collapseStack()
        androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
    }

    /** Show this item in the bar (the player's art sinks back into its thumbnail). */
    fun focusBar(id: String): Unit = guard("focusBar") {
        val i = items.value.indexOfFirst { it.id == id }
        if (i >= 0 && i != barIndex.value) { barIndex.value = i; update() }
    }

    /**
     * Goo hand-off (see [Goo]): [gooM] is the new lobe's share of the capsule (0..1), [gooDir] the
     * side it grows from (> 0 = right), [gooFrom] the item leaving (set from the commit until the
     * swap ends). Drag = bud (m follows the finger), release = swap to 1 or absorb back to 0.
     */
    val gooM = androidx.compose.runtime.mutableFloatStateOf(0f)
    val gooDir = androidx.compose.runtime.mutableIntStateOf(1)
    val gooFrom = mutableStateOf<BarItem?>(null)
    private var gooAnim: android.animation.ValueAnimator? = null
    private fun gooEnabled() = config.lockGoo && items.value.size > 1 && !dozing

    fun swipe(dir: Int): Unit = guard("swipe") {
        val n = items.value.size
        if (n < 2) return@guard
        val from = items.value.getOrNull(barIndex.value)
        barIndex.value = ((barIndex.value + dir) % n + n) % n
        if (config.lockGoo) {
            // A hand-off still running ends first; a bud being dragged carries on from where it is.
            if (gooFrom.value != null) gooFinish()
            gooDir.intValue = dir
            gooFrom.value = from
            gooTo(1f)
        }
        update()
    }

    /** Animates [gooM] to [to] (1 = swap done, 0 = bud absorbed); the rest of the way scales the time. */
    private fun gooTo(to: Float) {
        gooAnim?.cancel()
        val from = gooM.floatValue
        val dist = kotlin.math.abs(to - from)
        if (dist < 0.001f) { setGoo(to); gooDone(); return }
        gooAnim = android.animation.ValueAnimator.ofFloat(from, to).apply {
            // ColorOS: ~270 ms from the bud to the absorbed far bud; a release mid-way keeps its pace.
            duration = (if (to > from) 60f + 250f * dist else 70f + 230f * dist).toLong()
            interpolator = if (to > from) GOO_SWAP else GOO_BACK
            addUpdateListener { a -> guard("goo") { setGoo(a.animatedValue as Float) } }
            addListener(object : android.animation.AnimatorListenerAdapter() {
                private var cancelled = false
                override fun onAnimationCancel(animation: android.animation.Animator) { cancelled = true }
                override fun onAnimationEnd(animation: android.animation.Animator) { if (!cancelled) guard("gooEnd") { gooDone() } }
            })
            start()
        }
    }

    /** Ends a running hand-off at once (a new drag / swipe starts from a clean capsule). */
    private fun gooFinish() {
        gooAnim?.let { it.cancel(); gooAnim = null }
        if (gooM.floatValue != 0f || gooFrom.value != null) gooDone()
    }

    private fun gooDone() {
        gooAnim = null
        gooFrom.value = null
        setGoo(0f)
    }

    private fun setGoo(v: Float) {
        gooM.floatValue = v
        // The button on the growing side is pushed by the lobes' overshoot (a few px), then springs back.
        val sc = (overlay?.layer?.width?.takeIf { it > 0 } ?: 1080) / 1080f
        nudge.floatValue = if (v > 0f && gooFrom.value != null) Goo.over(BAR_H * sc, v) * 0.22f * gooDir.intValue else 0f
        overlay?.layer?.invalidate()
        androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
    }

    /** Sideways drag on the bar: the capsule and its content follow the finger with a rubber band (px). */
    val barOffset = androidx.compose.runtime.mutableFloatStateOf(0f)
    private var barOffsetAnim: android.animation.ValueAnimator? = null

    /**
     * Finger moved [x] px sideways on the bar. Several items: the bud grows at the end the next
     * item comes from (the capsule stays put). One item: rubber band (max ~36 px).
     */
    fun barDrag(x: Float): Unit = guard("barDrag") {
        val sc = (overlay?.layer?.width?.takeIf { it > 0 } ?: 1080) / 1080f
        if (gooEnabled()) {
            if (gooFrom.value != null) gooFinish()
            gooAnim?.cancel(); gooAnim = null
            if (x != 0f) gooDir.intValue = if (x < 0) 1 else -1
            setGoo(GOO_BUD * (1f - kotlin.math.exp(-kotlin.math.abs(x) / (190f * sc))))
            return@guard
        }
        barOffsetAnim?.cancel()
        val max = 36f * sc
        val r = max * (1f - kotlin.math.exp(-kotlin.math.abs(x) / (max * 2.2f)))
        setBarOffset(if (x < 0) -r else r)
    }

    /** Finger lifted without switching: the bud is absorbed / the rubber band springs back. */
    fun barRelease(): Unit = guard("barRelease") {
        if (gooFrom.value == null && gooM.floatValue > 0f) gooTo(0f)
        barOffsetAnim?.cancel()
        val from = barOffset.floatValue
        if (from == 0f) return@guard
        barOffsetAnim = android.animation.ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 380L
            interpolator = android.view.animation.LinearInterpolator()
            addUpdateListener { a -> guard("barOffset") { setBarOffset(from * (1f - SpringCurve.open(a.animatedValue as Float))) } }
            start()
        }
    }

    private fun setBarOffset(v: Float) {
        barOffset.floatValue = v
        overlay?.layer?.invalidate()
        androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
    }

    /** Largest bud share while dragging (the swap itself needs the release). */
    private const val GOO_BUD = 0.36f
    /** Swap: leaves at the finger's pace, decelerates into the absorbed bud. */
    private val GOO_SWAP = android.view.animation.PathInterpolator(0.3f, 0.35f, 0.25f, 1f)
    private val GOO_BACK = android.view.animation.PathInterpolator(0.2f, 0f, 0f, 1f)

    // ---------------------------------------------------------------- stage 2: card stack

    /** What the stack shows: every bar item but a passing pop-up. */
    fun stackItems(): List<BarItem> = items.value.filter { it !is BarItem.Ev && !(it is BarItem.Act && LockPlayer.isOpenFor(it.a)) }

    /** Tap on the bar. */
    fun onBarTap(item: BarItem): Unit = guard("barTap") {
        if (!config.lockStack) { open(item); return@guard }
        expand()
    }

    fun expand(): Unit = guard("expand") {
        if (stackOpen.value || dozing || !keyguard || bouncer || shadeOpen || stackItems().isEmpty()) return@guard
        if (LockPlayer.open.value) LockPlayer.close()
        stackOpen.value = true
        stackCleanClose.value = false
        Island.controller?.haptic(com.omnipixel.hypercapsule.Haptic.Expand)
        applyFold()
        animateStack(1f)
        update()
    }

    fun collapseStack(animate: Boolean = true): Unit = guard("collapse") {
        if (!stackOpen.value && stackT.floatValue == 0f) return@guard
        val was = stackOpen.value
        if (was) Hooks.log("lock: stack collapse (animate=$animate) from " + Throwable().stackTrace.drop(1).take(4).joinToString(" < ") { it.className.substringAfterLast('.') + "." + it.methodName })
        stackOpen.value = false
        stackCleanClose.value = animate && was && stackT.floatValue >= 0.999f
        if (animate) { if (was) Island.controller?.haptic(com.omnipixel.hypercapsule.Haptic.Collapse); animateStack(0f) }
        else { stackAnim?.cancel(); setStackT(0f) }
        update()
    }

    /** A card was tapped: open its app (through the PIN), the stack closes behind. */
    fun openFromStack(item: BarItem): Unit = guard("openFromStack") {
        if (item is BarItem.Act) open(item)
        collapseStack()
    }

    private fun animateStack(to: Float) {
        stackAnim?.cancel()
        val from = stackT.floatValue
        val n = stackItems().size.coerceAtLeast(1)
        val total = (if (to > from) STACK_IN_MS else STACK_OUT_MS) + (n - 1) * STACK_LAG_MS
        stackAnim = android.animation.ValueAnimator.ofFloat(from, to).apply {
            duration = (total * kotlin.math.abs(to - from)).toLong().coerceAtLeast(1L)
            interpolator = android.view.animation.LinearInterpolator()
            addUpdateListener { a -> guard("stackAnim") { setStackT(a.animatedValue as Float) } }
            start()
        }
    }

    private fun setStackT(t: Float) {
        stackT.floatValue = t
        overlay?.layer?.let { it.stackT = t; it.invalidate() }
        applyFold()
        androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
    }

    /**
     * How far the capsule has given way to the stack (0 = capsule, 1 = gone): it blurs / lifts out
     * in the first 30 % of the opening; closing, it re-forms over the last half while the cards land.
     */
    fun stackLift(t: Float): Float = (t / (if (stackCleanClose.value) 0.5f else 0.3f)).coerceIn(0f, 1f)

    /** Notifications fold away under the stack / player (and come back). */
    private var notifBlur = 0f
    fun applyFold() {
        val t = maxOf(stackT.floatValue, LockPlayer.t.floatValue)
        // While the stack / player shows, our overlay sits above the (faded) notifications for
        // touches too: else a tap on a card went to an invisible notification row under it.
        // translationZ reorders drawing and touch dispatch without moving the view in its parent.
        overlay?.let { o ->
            val z = if (t > 0f || stackOpen.value || LockPlayer.open.value) 1f else 0f
            if (o.translationZ != z) { o.outlineProvider = null; o.translationZ = z }
        }
        val v = notifContainerRef?.get() ?: return
        // The notifications blur and fade away under the stack (first ~45 % of its clock), and back.
        val f = (t * 2.2f).coerceIn(0f, 1f)
        val a = 1f - f
        if (v.transitionAlpha != a) v.transitionAlpha = a
        val blur = (f * 40f * v.resources.displayMetrics.widthPixels / 1080f).let { if (it < 0.5f || f >= 1f) 0f else it }
        if (blur != notifBlur) {
            notifBlur = blur
            v.setRenderEffect(if (blur > 0f) android.graphics.RenderEffect.createBlurEffect(blur, blur, android.graphics.Shader.TileMode.DECAL) else null)
        }
    }

    fun open(item: BarItem): Unit = guard("open") {
        val c = Island.controller ?: return@guard
        when (item) {
            is BarItem.Act -> {
                val open = item.a.open ?: return@guard
                com.omnipixel.hypercapsule.IslandLaunch.viaKeyguard = true
                try { open() } finally { com.omnipixel.hypercapsule.IslandLaunch.viaKeyguard = false }
            }
            is BarItem.Song -> NowPlaying.open(item)
            is BarItem.Charge, is BarItem.Ev -> Unit
        }
        c.haptic(com.omnipixel.hypercapsule.Haptic.Button)
    }

    /** Applies state to the overlay (visibility, bar rect, buttons). */
    fun update(): Unit = guard("update") {
        val o = overlay ?: return@guard
        val l = o.layer
        val c = config
        val show = active && (keyguard || dozing) && !bouncer && !shadeOpen
        l.setFade(show, animate = true)
        // Off the keyguard the whole overlay is gone (no drawing, no touches over apps).
        // Leaving (unlock): stays until its fade is over, even after the keyguard flag dropped.
        val vis = if (active && (keyguard || dozing || (leaving && !leaveDone))) View.VISIBLE else View.GONE
        if (o.visibility != vis) o.visibility = vis
        l.showClock = c.lockClock
        l.showButtons = c.lockButtons
        val list = items.value
        val idx = barIndex.value.coerceIn(0, (list.size - 1).coerceAtLeast(0))
        val cur = list.getOrNull(idx)
        val barOn = c.lockBar && cur != null && show
        if (cur == null && stackOpen.value) collapseStack(animate = false)
        barVisible.value = barOn
        animateBarShow(barOn, animate = o.isAttachedToWindow && o.isShown)
        barDozing.value = dozeLook()
        val sc = l.width.takeIf { it > 0 }?.let { it / 1080f } ?: 1f
        val r = if (barOn) barRectFor(sc) else null
        l.barRect = r
        barRectState.value = r
        l.barOnAod = barOn
        l.brackets = barOn && list.size > 1
        l.torchOn = Island.controller?.barActivities()?.any { it.kind == ActivityKind.FLASHLIGHT } == true
        torchState.value = l.torchOn
        buttonsShown.value = show && c.lockButtons && !dozeLook()
        if (l.width > 0) screenW.value = l.width
        val ch = cur as? BarItem.Charge
        l.chargeFill = ch?.let { it.level / 100f } ?: -1f
        l.chargeFast = ch?.fast == true
        val full = stackOpen.value || LockPlayer.open.value
        o.expanded = full
        setBackCallback(o, full)
        o.touchRect = if (full && l.width > 0) RectF(0f, 0f, l.width.toFloat(), l.height.toFloat()) else if (barOn && !dozing) r else null
        l.invalidate()
        // Our state is written outside any composition: tell Compose now (else it waited).
        androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
    }

    /** Back (gesture or key) closes the stack / player while it shows, like a tap outside. */
    private var backCb: Any? = null
    private var backDispatcher: Any? = null
    private fun setBackCallback(o: View, on: Boolean) {
        if (on == (backCb != null)) return
        runCatching {
            if (on) {
                val d = o.findOnBackInvokedDispatcher() ?: return
                val cb = android.window.OnBackInvokedCallback { guard("back") { if (stackOpen.value) collapseStack(); if (LockPlayer.open.value) LockPlayer.close() } }
                d.registerOnBackInvokedCallback(android.window.OnBackInvokedDispatcher.PRIORITY_OVERLAY, cb)
                backCb = cb; backDispatcher = d
            } else {
                (backDispatcher as? android.window.OnBackInvokedDispatcher)?.unregisterOnBackInvokedCallback(backCb as android.window.OnBackInvokedCallback)
                backCb = null; backDispatcher = null
            }
        }.onFailure { backCb = null; backDispatcher = null; Hooks.log("lock: back callback: $it") }
    }

    private fun animateBarShow(on: Boolean, animate: Boolean) {
        val to = if (on) 1f else 0f
        if (to == barShowTo && (barShowAnim?.isRunning == true || barShow.floatValue == to)) return
        barShowTo = to
        barShowAnim?.cancel()
        if (!animate) { setBarShow(to); return }
        val from = barShow.floatValue
        barShowAnim = android.animation.ValueAnimator.ofFloat(from, to).apply {
            duration = ((if (to > from) BAR_IN_MS else BAR_OUT_MS) * kotlin.math.abs(to - from)).toLong().coerceAtLeast(1L)
            interpolator = android.view.animation.LinearInterpolator()
            addUpdateListener { a -> guard("barShow") { setBarShow(a.animatedValue as Float) } }
            start()
        }
    }

    private fun setBarShow(v: Float) {
        barShow.floatValue = v
        overlay?.layer?.let { it.barShow = v; it.invalidate() }
        androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
    }

    // ---------------------------------------------------------------- notifications

    @Volatile var visibilityProvider: Any? = null

    /** Lock-screen rows draw without their backgrounds (they sit on our sheet). */
    fun notifSheetDrawing(): Boolean = NotifStyle.active

    /** Island activities only show in the bar: their notifications leave the lock-screen list. */
    fun hideFromLockscreen(key: String): Boolean =
        active && config.lockBar && runCatching { Island.handlesNotification(key) }.getOrDefault(false)

    /** Last lock-screen filter decisions (debug): package|id -> stock / ours / shown. */
    private val filterLog = java.util.concurrent.ConcurrentHashMap<String, String>()
    fun noteFilter(key: String, how: String) {
        val k = key.split('|').let { if (it.size > 2) it[1].substringAfterLast('.') + "#" + it[2] else key }
        if (filterLog.size > 40) filterLog.clear()
        filterLog[k] = how + "@" + (SystemClock.uptimeMillis() / 1000 % 10000)
    }

    fun refilterNotifications() {
        val p = visibilityProvider ?: return
        main.post { runCatching { p.javaClass.getMethod("notifyStateChanged", String::class.java).invoke(p, "OmniPixel bar") } }
    }

    // ---------------------------------------------------------------- weather

    fun onWeather(temp: String?, cond: String?, icon: android.graphics.drawable.Drawable?): Unit = guard("weather") {
        weather = Triple(temp, cond, icon)
        overlay?.layer?.let { it.weatherTemp = temp; it.weatherCond = cond; it.weatherIcon = icon }
    }
    private var weather: Triple<String?, String?, android.graphics.drawable.Drawable?>? = null

    // ---------------------------------------------------------------- time, burn-in

    private fun registerTime(ctx: Context) {
        val f = IntentFilter().apply {
            addAction(Intent.ACTION_TIME_TICK); addAction(Intent.ACTION_TIME_CHANGED); addAction(Intent.ACTION_TIMEZONE_CHANGED)
        }
        ctx.registerReceiver(object : BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) = guard("tick") { minute() }
        }, f)
    }

    private fun minute() {
        overlay?.layer?.checkTime()
        updateBurnIn()
        scheduleMinute()
    }

    private val alarmListener = AlarmManager.OnAlarmListener { guard("alarm") { minute() } }

    /** While dozing, a non-wakeup alarm at the next minute (delivered when SystemUI's own AOD tick wakes the CPU). */
    private fun scheduleMinute() {
        val c = ctx ?: return
        val am = c.getSystemService(AlarmManager::class.java) ?: return
        runCatching { am.cancel(alarmListener) }
        if (!dozing || !active) return
        val now = System.currentTimeMillis()
        val next = (now / 60_000 + 1) * 60_000 + 50
        runCatching { am.setExact(AlarmManager.ELAPSED_REALTIME, SystemClock.elapsedRealtime() + (next - now), "OmniPixel:lockMinute", alarmListener, main) }
    }

    /** Stock AOD burn-in: SystemUI's own BurnInHelperKt.getBurnInOffset with its dimens (changes each minute). */
    private fun updateBurnIn() {
        val l = overlay?.layer ?: return
        val c = l.context
        val cl = c.classLoader
        runCatching {
            val helper = Class.forName("com.android.systemui.doze.util.BurnInHelperKt", false, Island.controller?.ctx?.classLoader ?: cl)
            val m = helper.getDeclaredMethod("getBurnInOffset", Int::class.javaPrimitiveType, Boolean::class.javaPrimitiveType)
            val res = c.resources
            fun dimen(n: String) = res.getIdentifier(n, "dimen", "com.android.systemui").takeIf { it != 0 }?.let { res.getDimensionPixelSize(it) } ?: 0
            val ox = dimen("burn_in_prevention_offset_x"); val oy = dimen("burn_in_prevention_offset_y")
            // x at half amplitude: SystemUI's own AOD pieces (notification icons) shift x by half of
            // this zigzag (measured over 24 min: stock -17 px where the full value was -35), y by all of it.
            l.burnX = ((m.invoke(null, ox * 2, true) as Int) - ox) / 2f
            l.burnY = ((m.invoke(null, oy * 2, false) as Int) - oy).toFloat()
            burnInfo = "x=${l.burnX} y=${l.burnY} (dimens $ox/$oy)"
            burnState.value = l.burnX to l.burnY
            l.invalidate()
        }.onFailure { burnInfo = "failed: $it" }
    }
    @Volatile var burnInfo = "none"

    // ---------------------------------------------------------------- safety

    fun fail(where: String, t: Throwable) {
        failures++
        Hooks.status["lockScreenError"] = "$where: $t"
        Hooks.log("lock: $where failed (${failures}): ${t.stackTraceToString().lines().take(6).joinToString(" | ")}")
        if (failures >= MAX_FAILURES && !broken) {
            broken = true
            Hooks.log("lock: too many failures, lock screen off until SystemUI restarts")
            main.post { runCatching { detach() } }
        }
    }

    inline fun guard(where: String, fn: () -> Unit) {
        try { fn() } catch (t: Throwable) { fail(where, t) }
    }

    fun debug(): String = buildString {
        append("active=").append(active).append(" status=").append(status)
        append(" keyguard=").append(keyguard).append(" dozing=").append(dozing).append(" bouncer=").append(bouncer).append(" shade=").append(shadeOpen)
        append(" hidden=").append(hidden.keys.joinToString { it.javaClass.simpleName })
        append(" collapsed=").append(collapsed.size)
        append(" items=").append(items.value.joinToString { it.id }).append(" idx=").append(barIndex.value)
        append(" wall=").append(WallBlur.info)
        append(" weather=").append(weather?.let { "${it.first}|${it.second}|${it.third != null}" })
        append(" burnIn=").append(burnInfo)
        append(" holders=").append(holdersInfo)
        append(" clockHolder=").append(clockHolderInfo).append(" auth=").append(authenticated).append(" ind=").append(lastIndication)
        append(" charging=").append(Charging.debug())
        append(" notifStyle=").append(NotifStyle.debug())
        append(" stack=").append(stackOpen.value).append("/").append(stackT.floatValue)
        append(" player=").append(LockPlayer.debug())
        append(" np=").append(NowPlaying.debug())
        append(" vp=").append(visibilityProvider != null).append(" keyErr=").append(com.omnipixel.xposed.LockHooks.keyErr)
        append(" filter=").append(filterLog.entries.joinToString { "${it.key}:${it.value}" })
        append(" draws=").append(overlay?.layer?.draws).append(" dozeDraws=").append(overlay?.layer?.dozeDraws)
        append(" failures=").append(failures)
        append(" compose=").append(composeInfo).append(" | ").append(composeInfo2).append(" ov=").append(overlay?.composeState())
    }

    /**
     * The bar capsule (ColorOS proportions, measured in nowbar-1.mp4 at 1080 wide: ~490 x 140,
     * fully rounded, vertically centred on the shortcut buttons, centred between them).
     */
    fun barRectFor(sc: Float) = RectF((540f - BAR_W / 2) * sc, (BTN_CY - BAR_H / 2) * sc, (540f + BAR_W / 2) * sc, (BTN_CY + BAR_H / 2) * sc)
    const val BAR_W = 490f
    const val BAR_H = 140f
    /** Centre y of the stock torch / camera buttons (2200..2326 at 1080 wide). */
    const val BTN_CY = 2263f
    /** Bar content metrics in bar units (bar height = 48): the leading thumbnail and its inset. */
    const val THUMB_U = 29f
    const val PAD_U = 9.5f

    /** px (at 1080) the stock small clock's holder is measured shorter by (Flexiglass places the stack on its own: no visible effect on A17). */
    const val SMALL_CLOCK_SHRINK = 140f
    @Volatile var clockHolderInfo = "none"
    @Volatile var holdersInfo = "none"

    private const val MAX_FAILURES = 8
    const val STACK_IN_MS = 330L
    const val STACK_OUT_MS = 330L
    const val STACK_LAG_MS = 33L
    const val BAR_IN_MS = 320L
    const val BAR_OUT_MS = 220L

    /** The bar's show progress as scale / alpha (shared by the canvas capsule and the Compose content). */
    fun barShowScale(v: Float) = 0.9f + 0.1f * SpringCurve.open(v)
    fun barShowAlpha(v: Float) = (v * 1.6f).coerceIn(0f, 1f)
}

/** Something the bar shows. */
sealed class BarItem(val id: String) {
    class Act(val a: LiveActivity) : BarItem(a.id)
    class Charge(val level: Int, val fast: Boolean, val full: Boolean, val watts: Float?, val etaMs: Long) : BarItem("charging")
    class Ev(val e: com.omnipixel.hypercapsule.IslandEvent) : BarItem("event-${e.seq}")
    /** Pixel's Now Playing: a recognised song, or the "See what's playing" offer. */
    class Song(val title: String, val artist: String?, val searching: Boolean, val offer: Boolean,
               val play: android.app.PendingIntent?, val playPkg: String?, val history: android.app.PendingIntent?, val key: String) : BarItem("np-$key")
}

/** Reflection helpers for notification rows (fields of ExpandableView / NotificationShelf). */
internal object Rows {
    private val fields = java.util.concurrent.ConcurrentHashMap<String, java.lang.reflect.Field?>()
    private fun field(c: Class<*>, name: String): java.lang.reflect.Field? = fields.getOrPut(c.name + "#" + name) {
        var k: Class<*>? = c
        while (k != null) {
            runCatching { return@getOrPut k!!.getDeclaredField(name).apply { isAccessible = true } }
            k = k.superclass
        }
        null
    }
    fun actualHeight(v: View): Int = (field(v.javaClass, "mActualHeight")?.getInt(v)) ?: v.height
    fun clipTop(v: View): Int = field(v.javaClass, "mClipTopAmount")?.getInt(v) ?: 0
    fun clipBottom(v: View): Int = field(v.javaClass, "mClipBottomAmount")?.getInt(v) ?: 0
    fun shelfWidth(v: View): Float = field(v.javaClass, "mActualWidth")?.getFloat(v) ?: -1f
}

/**
 * LOCK_DEBUG fakemedia / fakemediaoff: a MediaSession inside SystemUI with a title, generated art
 * and a PLAYING state, but no audio (nothing is ever played). Play / pause / next only change its
 * state, so the bar, stack and player can be tested silently. Testing only.
 */
internal object TestMedia {
    private var session: android.media.session.MediaSession? = null
    private var playing = true
    private var track = 0
    private var posMs = 30_000L

    fun set(ctx: Context, on: Boolean) {
        session?.let { runCatching { it.isActive = false; it.release() } }
        session = null
        if (!on) return
        val s = android.media.session.MediaSession(ctx, "OmniPixelLockTest")
        s.setCallback(object : android.media.session.MediaSession.Callback() {
            override fun onPlay() { playing = true; state(s) }
            override fun onPause() { playing = false; state(s) }
            override fun onSkipToNext() { track++; meta(s); state(s) }
            override fun onSkipToPrevious() { track = (track - 1).coerceAtLeast(0); meta(s); state(s) }
            override fun onSeekTo(pos: Long) { posMs = pos.coerceIn(0L, 240_000L); state(s) }
        })
        playing = true; track = 0
        meta(s); state(s)
        s.isActive = true
        session = s
    }

    private fun meta(s: android.media.session.MediaSession) {
        val bmp = android.graphics.Bitmap.createBitmap(512, 512, android.graphics.Bitmap.Config.ARGB_8888)
        val cv = android.graphics.Canvas(bmp)
        val cols = listOf(0xFFE0567A.toInt() to 0xFF3B4FD8.toInt(), 0xFF2FB58A.toInt() to 0xFF1D3F8F.toInt())[track % 2]
        cv.drawPaint(android.graphics.Paint().apply { shader = android.graphics.LinearGradient(0f, 0f, 512f, 512f, cols.first, cols.second, android.graphics.Shader.TileMode.CLAMP) })
        cv.drawCircle(330f, 190f, 120f, android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply { color = 0x88FFFFFF.toInt() })
        cv.drawRect(60f, 380f, 300f, 440f, android.graphics.Paint().apply { color = 0xCCFFFFFF.toInt() })
        s.setMetadata(android.media.MediaMetadata.Builder()
            .putString(android.media.MediaMetadata.METADATA_KEY_TITLE, "Test Track ${track + 1}")
            .putString(android.media.MediaMetadata.METADATA_KEY_ARTIST, "OmniPixel")
            .putBitmap(android.media.MediaMetadata.METADATA_KEY_ALBUM_ART, bmp)
            .putLong(android.media.MediaMetadata.METADATA_KEY_DURATION, 240_000L)
            .build())
    }

    private fun state(s: android.media.session.MediaSession) {
        val a = android.media.session.PlaybackState.ACTION_PLAY or android.media.session.PlaybackState.ACTION_PAUSE or
            android.media.session.PlaybackState.ACTION_PLAY_PAUSE or android.media.session.PlaybackState.ACTION_SKIP_TO_NEXT or
            android.media.session.PlaybackState.ACTION_SKIP_TO_PREVIOUS or android.media.session.PlaybackState.ACTION_SEEK_TO
        s.setPlaybackState(android.media.session.PlaybackState.Builder().setActions(a)
            .setState(if (playing) android.media.session.PlaybackState.STATE_PLAYING else android.media.session.PlaybackState.STATE_PAUSED, posMs, if (playing) 1f else 0f)
            .build())
    }
}
