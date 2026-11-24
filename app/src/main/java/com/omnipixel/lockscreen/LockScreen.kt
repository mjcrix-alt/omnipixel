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
            // Testing: `am broadcast -a com.omnipixel.LOCK_DEBUG -p com.android.systemui --es mode off|on`
            ctx.registerReceiver(object : BroadcastReceiver() {
                override fun onReceive(c: Context, i: Intent) = guard("debug") {
                    val mode = i.getStringExtra("mode")
                    Hooks.log("lock: debug mode=$mode amb=${ambientRef?.get() != null}")
                    // Now Playing test: drive the real AmbientIndicationContainer with a "See what's
                    // playing" offer whose intent only logs (checks the bar item and auto-identify).
                    if (mode == "npoffer" || mode == "npclear") { NowPlaying.debugOffer(c, ambientRef?.get(), mode == "npoffer"); return@guard }
                    debugOff = mode == "off"
                    if (debugOff) detach() else ensureAttached()
                    update()
                }
            }, IntentFilter("com.omnipixel.LOCK_DEBUG"), Context.RECEIVER_EXPORTED)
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
        this.shadeOpen = shadeOpen; this.keyguard = keyguard; this.bouncer = bouncer; this.dozing = dozing
        if (!active) return@guard
        if (keyguard || dozing) ensureAttached()
        overlay?.layer?.let { l ->
            if (dozeChanged) l.setDozing(dozing, animate = true)
            l.checkTime()
        }
        if (dozeChanged) { scheduleMinute(); updateBurnIn(); if (!dozing) wokeAt = SystemClock.uptimeMillis() }
        // The stack / player only live on the awake lock screen.
        if (dozing || !keyguard || bouncer || shadeOpen) { collapseStack(animate = false); LockPlayer.close(animate = false) }
        if ((keyguard || dozing) && (dozeChanged || kgChanged)) Charging.schedule()
        update()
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
        Digits.load(root.context)?.let { o.layer.digits = it } // cached after the first load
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
            runCatching { o.viewTreeObserver.removeOnPreDrawListener(preDraw) }
            runCatching { o.dispose(); (o.parent as? ViewGroup)?.removeView(o) }
        }
        overlay = null
        stackAnim?.cancel(); stackOpen.value = false; stackT.floatValue = 0f
        overlay?.translationZ = 0f
        notifContainerRef?.get()?.let { runCatching { it.transitionAlpha = 1f } }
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
                    // The small clock (beside the stack): our compact clock is ~140 px shorter.
                    if (holder.height in 1..700 && holder !in shrunk) { shrunk[holder] = (140f * holder.resources.displayMetrics.widthPixels / 1080f).toInt(); holder.requestLayout() }
                }
                name.endsWith("BcSmartspaceView") -> if (c.lockClock) { hide(v); collapsed += holder }
                name.endsWith("DateSmartspaceView") -> if (c.lockClock) { hide(v); collapsed += holder }
                name.endsWith("DeviceEntryIconView") -> if (c.lockHideFingerprint) hide(v)
                name.endsWith("AmbientIndicationContainer") -> ambientRef = WeakReference(v)
                name.endsWith("KeyguardIndicationArea") -> indicationRef = WeakReference(v)
                name.endsWith("NotificationIconContainer") -> aodIconsRef = WeakReference(v)
            }
        }
    }

    private fun findViewsHandler(v: View, depth: Int): ViewGroup? {
        if (v.javaClass.name.endsWith("AndroidViewsHandler")) return v as ViewGroup
        if (depth > 4 || v !is ViewGroup) return null
        for (i in 0 until v.childCount) findViewsHandler(v.getChildAt(i), depth + 1)?.let { return it }
        return null
    }

    private fun hide(v: View) { hidden[v] = Unit; if (v.alpha != 0f) v.alpha = 0f }

    private fun restoreStock() {
        hidden.keys.toList().forEach { runCatching { it.alpha = 1f } }
        hidden.clear()
        classified.clear()
        collapsed.toList().forEach { runCatching { it.requestLayout() } }
        collapsed.clear()
        shrunk.keys.toList().forEach { runCatching { it.requestLayout() } }
        shrunk.clear()
        ambientRef?.get()?.let { it.alpha = 1f; it.visibility = View.VISIBLE }
        indicationRef?.get()?.let { it.translationY = 0f; it.alpha = 1f }
        NotifStyle.restoreAll()
    }

    // ---------------------------------------------------------------- per frame

    private val sheetRect = RectF()
    private val shelfRect = RectF()
    private var compactFrames = 0
    private var lastCompact = false
    private var wokeAt = 0L

    private val preDraw = ViewTreeObserver.OnPreDrawListener {
        guard("preDraw") { frame() }
        true
    }

    private fun frame() {
        val o = overlay ?: return
        val l = o.layer
        if (!active) return
        // Keep the stock views hidden (their binders sometimes reset alpha).
        hidden.keys.forEach { if (it.alpha != 0f) it.alpha = 0f }
        val showing = keyguard || dozing
        if (!showing) return
        scan()
        l.checkTime()
        // The notification stack: union of the visible rows, and the shelf pill.
        val nssl = nsslRef?.get()
        var top = Float.MAX_VALUE; var bottom = -1f; var left = 0f; var right = 0f; var rows = 0
        var shelf = false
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
                    left = nssl.left + v.left + v.translationX; right = left + v.width
                }
            }
        }
        // Only a visible stack on the lock screen decides (on AOD and while waking the stack is
        // hidden: keep the last answer, so the clock doesn't jump big for a moment on wake).
        val stackLive = !dozing && nssl != null && nssl.isShown && nssl.alpha > 0.5f && SystemClock.uptimeMillis() - wokeAt > 700
        val has = rows > 0
        // Debounce: two frames before the clock changes form.
        if (stackLive && has != lastCompact) { compactFrames++; if (compactFrames >= 2) { lastCompact = has; compactFrames = 0 } } else compactFrames = 0
        val sheetOn = config.lockNotifSheet && !dozing && keyguard && !shadeOpen && !bouncer
        // Row restyling stays on through AOD (rows are hidden there), so waking costs nothing.
        val styleOn = config.lockNotifSheet && keyguard && !shadeOpen && !bouncer
        l.showSheet = false // per-card material instead (CardMaterial)
        if (rows > 0 && sheetOn) { sheetRect.set(left, top, right, bottom); l.setSheet(sheetRect, if (shelf) shelfRect else null) }
        else l.setSheet(null, null)
        // AOD: compact while the AOD notification icons show (they sit under the compact clock).
        val aodIcons = aodIconsRef?.get()?.let { it.isShown && it.alpha > 0.01f && (it as? ViewGroup)?.let { g -> (0 until g.childCount).any { i -> g.getChildAt(i).visibility == View.VISIBLE } } == true } == true
        if (dozing) lastCompact = aodIcons
        l.setCompact(lastCompact, animate = true)
        NotifStyle.update(nssl, styleOn && (rows > 0 || NotifStyle.active))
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
            val want = if (barOn) -190f * l.width / 1080f else 0f
            if (ind.translationY != want) ind.translationY = want
            val a = if (barOn && dozing) 0f else 1f
            if (ind.alpha != a) ind.alpha = a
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

    fun swipe(dir: Int): Unit = guard("swipe") {
        val n = items.value.size
        if (n < 2) return@guard
        barIndex.value = ((barIndex.value + dir) % n + n) % n
        swipedAt = SystemClock.uptimeMillis(); gooStartAt = swipedAt
        if (config.lockGoo) overlay?.layer?.startGoo(dir, gooStartAt)
        update()
    }

    private var swipedAt = 0L
    /** Uptime of the last goo start (LockLayer's shape and the bar's content share this clock). */
    @Volatile var gooStartAt = 0L; private set
    /** The bar's item just changed because of a swipe (goo), not a new activity (cross-fade). */
    fun lastSwipe() = SystemClock.uptimeMillis() - swipedAt < 500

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
        Island.controller?.haptic(com.omnipixel.hypercapsule.Haptic.Expand)
        applyFold()
        animateStack(1f)
        update()
    }

    fun collapseStack(animate: Boolean = true): Unit = guard("collapse") {
        if (!stackOpen.value && stackT.floatValue == 0f) return@guard
        val was = stackOpen.value
        stackOpen.value = false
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

    /** Notifications fold away under the stack / player (and come back). */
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
        val a = 1f - (t * 2.2f).coerceIn(0f, 1f)
        if (v.transitionAlpha != a) v.transitionAlpha = a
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
        val vis = if (active && (keyguard || dozing)) View.VISIBLE else View.GONE
        if (o.visibility != vis) o.visibility = vis
        l.showClock = c.lockClock
        l.showButtons = c.lockButtons
        val list = items.value
        val idx = barIndex.value.coerceIn(0, (list.size - 1).coerceAtLeast(0))
        val cur = list.getOrNull(idx)
        val barOn = c.lockBar && cur != null && show
        if (cur == null && stackOpen.value) collapseStack(animate = false)
        barVisible.value = barOn
        barDozing.value = dozing
        val sc = l.width.takeIf { it > 0 }?.let { it / 1080f } ?: 1f
        val r = if (barOn) RectF(198f * sc, 2200f * sc, (1080f - 198f) * sc, 2326f * sc) else null
        l.barRect = r
        barRectState.value = r
        l.barOnAod = barOn
        l.brackets = barOn && list.size > 1
        l.torchOn = Island.controller?.barActivities()?.any { it.kind == ActivityKind.FLASHLIGHT } == true
        torchState.value = l.torchOn
        buttonsShown.value = show && c.lockButtons && !dozing
        if (l.width > 0) screenW.value = l.width
        val ch = cur as? BarItem.Charge
        l.chargeFill = ch?.let { it.level / 100f } ?: -1f
        l.chargeFast = ch?.fast == true
        val full = stackOpen.value || LockPlayer.open.value
        o.expanded = full
        o.touchRect = if (full && l.width > 0) RectF(0f, 0f, l.width.toFloat(), l.height.toFloat()) else if (barOn && !dozing) r else null
        l.invalidate()
        // Our state is written outside any composition: tell Compose now (else it waited).
        androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
    }

    // ---------------------------------------------------------------- notifications

    @Volatile var visibilityProvider: Any? = null

    /** Lock-screen rows draw without their backgrounds (they sit on our sheet). */
    fun notifSheetDrawing(): Boolean = NotifStyle.active

    /** Island activities only show in the bar: their notifications leave the lock-screen list. */
    fun hideFromLockscreen(key: String): Boolean =
        active && config.lockBar && runCatching { Island.handlesNotification(key) }.getOrDefault(false)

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
            l.burnX = ((m.invoke(null, ox * 2, true) as Int) - ox).toFloat()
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
        append(" charging=").append(Charging.debug())
        append(" notifStyle=").append(NotifStyle.debug())
        append(" stack=").append(stackOpen.value).append("/").append(stackT.floatValue)
        append(" player=").append(LockPlayer.debug())
        append(" np=").append(NowPlaying.debug())
        append(" failures=").append(failures)
        append(" compose=").append(composeInfo).append(" | ").append(composeInfo2).append(" ov=").append(overlay?.composeState())
    }

    private const val MAX_FAILURES = 8
    const val STACK_IN_MS = 300L
    const val STACK_OUT_MS = 330L
    const val STACK_LAG_MS = 33L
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
