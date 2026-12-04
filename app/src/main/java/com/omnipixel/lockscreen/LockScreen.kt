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
import com.omnipixel.xposed.weakSnapshot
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
    val active: Boolean get() = config.lockScreen && !broken && !debugOff && !LockGuard.off
    @Volatile private var debugOff = false

    // System state (from the shadeState hook).
    @Volatile var keyguard = false; private set
    @Volatile var dozing = false; private set
    private var bouncer = false
    private var shadeOpen = false

    private var overlay: LockOverlay? = null
    /** Pass 9: the player's colour field, under the Compose lock screen (see PlayerBackdrop). */
    private var backdropView: PlayerBackdrop? = null
    fun backdrop(): PlayerBackdrop? = backdropView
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
    /** Goo swipe: the camera / torch button on the bud's side ([nudgeSide]) moves this far (px, screen x, signed). */
    val nudge = androidx.compose.runtime.mutableFloatStateOf(0f)
    /** 0 = torch (left), 1 = camera (right): the disc [nudge] moves. */
    val nudgeSide = androidx.compose.runtime.mutableIntStateOf(1)
    /** Both discs pushed outward (px): the capsule appearing / leaving, the stack lifting out of it. */
    val discPush = androidx.compose.runtime.mutableFloatStateOf(0f)
    /** Stock's "touch & hold" shake (px), mirrored on our disc of that side (stock's own button doesn't draw). */
    val shakeX = arrayOf(androidx.compose.runtime.mutableFloatStateOf(0f), androidx.compose.runtime.mutableFloatStateOf(0f))
    /** Horizontal offset (px) of the torch (0) / camera (1) disc and glyph. */
    fun discDx(side: Int): Float = (if (nudgeSide.intValue == side) nudge.floatValue else 0f) +
        (if (side == 0) -discPush.floatValue else discPush.floatValue) + shakeX[side].floatValue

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

    fun context(): Context? = ctx

    fun start(ctx: Context) {
        if (started) return
        started = true
        this.ctx = ctx
        // Crash safety net first: a confirmed crash loop keeps the lock screen off from here on.
        guard("lockGuard") { LockGuard.confirm(ctx) }
        guard("start") {
            // A song lookup's haptic mute cut short by a SystemUI restart: put the owner's value back.
            Haptics.restore()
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
                    // Burn-in test: `--es mode burn --es arg -131` pins the y offset (no arg = stock's zigzag again).
                    if (mode == "burn") { debugBurnY = i.getStringExtra("arg")?.toFloatOrNull(); updateBurnIn(); return@guard }
                    // Unlock-animation test override: `--es mode unlockanim --es arg on|off` (no arg = the setting).
                    if (mode == "unlockanim") { debugUnlockAnim = i.getStringExtra("arg")?.let { it == "on" }; return@guard }
                    if (mode == "trace") { traceUntil = SystemClock.uptimeMillis() + 30_000L; return@guard }
                    if (mode == "lookuptest") { NowPlaying.debugLookup(); return@guard }
                    // Crash safety net: trip it as a crash loop would / turn the lock screen back on.
                    if (mode == "guardtest") { LockGuard.debugTrip(c); return@guard }
                    if (mode == "guardon") { LockGuard.turnOn(c); return@guard }
                    // Next alarm test: show it whatever the day (the owner's may be days away), "alarmday" = normal.
                    if (mode == "alarmany" || mode == "alarmday") { alarmAnyDay = mode == "alarmany"; refreshAlarm(); return@guard }
                    // New-notification motion test: a silent notification from SystemUI itself, and its removal.
                    if (mode == "notiftest" || mode == "notifclear") { testNotif(c, mode == "notiftest"); return@guard }
                    // Heads-up test (silent, high importance): the unlocked heads-up must stay stock.
                    if (mode == "notifhun") { testNotif(c, true, hun = true); return@guard }
                    // Island test with several activities: a silent ongoing progress notification (a Live Update)
                    // from SystemUI itself; `--es arg 0..100` sets its progress, "notiflivedone" removes it.
                    if (mode == "notiflive" || mode == "notiflivedone") { testLive(c, mode == "notiflive", i.getStringExtra("arg")?.toIntOrNull() ?: 40); return@guard }
                    // Player AOD revert test: `--es mode playertimeout --es arg 60000` (ms; 0 = the real 10 min).
                    if (mode == "playertimeout") { LockPlayer.debugTimeout(i.getStringExtra("arg")?.toLongOrNull() ?: 0L); return@guard }
                    // Fake media pause / play (no audio either way).
                    if (mode == "fakepause" || mode == "fakeplay") { TestMedia.setPlaying(mode == "fakeplay"); return@guard }
                    debugOff = mode == "off"
                    if (debugOff) detach() else ensureAttached()
                    update()
                }
            // Senders need DUMP (adb shell has it, apps don't): test hooks only.
            }, IntentFilter("com.omnipixel.LOCK_DEBUG"), android.Manifest.permission.DUMP, null, Context.RECEIVER_EXPORTED)
            Thread { Digits.load(ctx)?.let { d -> main.post { overlay?.layer?.digits = d } } }.start()
            PlayerArt.onChange = { overlay?.layer?.invalidate(); backdropView?.sync() }
            // Locking with music in the island: it flies into the AOD player (see AodFlight).
            com.omnipixel.hypercapsule.AodFlight.accept = { a -> LockPlayer.acceptIsland(a) }
            com.omnipixel.hypercapsule.AodFlight.whyNot = { LockPlayer.acceptWhyNot ?: "?" }
            com.omnipixel.hypercapsule.AodFlight.target = { runCatching { LockPlayer.aodArtTarget() }.getOrNull() }
            com.omnipixel.hypercapsule.AodFlight.glow = { runCatching { LockPlayer.glowAlpha() }.getOrDefault(0f) }
            com.omnipixel.hypercapsule.AodFlight.playerOpen = { LockPlayer.open.value && LockPlayer.fromIsland.value }
            com.omnipixel.hypercapsule.AodFlight.panelSwitchAt = { runCatching { LockPlayer.panelSwitchPendingAt() }.getOrDefault(0L) }
            WallBlur.addListener { overlay?.layer?.invalidate() }
        }
    }

    /** The crash safety net switched the lock screen off / back on. */
    fun onGuardChanged() = main.post { guard("guardChanged") { if (!active) { collapseStack(animate = false); LockPlayer.close(animate = false); detach() } else ensureAttached(); refilterNotifications(); update() } }

    fun onConfig(c: Config): Unit = guard("config") {
        val was = active
        config = c
        if (was && !active) detach()
        refilterNotifications()
        refreshAlarm()
        update()
    }

    fun onShadeState(shadeOpen: Boolean, keyguard: Boolean, dozing: Boolean, bouncer: Boolean): Unit = guard("state") {
        val dozeChanged = dozing != this.dozing
        val kgChanged = keyguard != this.keyguard
        if (SystemClock.uptimeMillis() < traceUntil && (dozeChanged || kgChanged || bouncer != this.bouncer)) Hooks.log("lock: tr state kg=$keyguard doze=$dozing bouncer=$bouncer shade=$shadeOpen t=${SystemClock.uptimeMillis() % 100000}")
        this.shadeOpen = shadeOpen; this.keyguard = keyguard; this.bouncer = bouncer; this.dozing = dozing
        if (kgChanged && keyguard) lockedAt = SystemClock.uptimeMillis()
        if (!active) return@guard
        if (kgChanged && keyguard) { formCalmAt = SystemClock.uptimeMillis(); NotifSpring.markAll(nsslRef?.get(), aodIconsRef?.get() as? ViewGroup) }
        // Back on the awake lock screen from an app shown over it (secure camera): the rows come in with a fade.
        if (kgChanged) { if (keyguard && !dozing) armReturnFade() else endReturnFade() }
        if (kgChanged && keyguard) { if (leaving) endLeave() else if (shadeSleep) { away = 1f; setLeave(0f) } else if (leaveMain.floatValue != 1f || away != 0f) { away = 0f; setLeave(0f) } }
        if (keyguard || dozing) ensureAttached()
        overlay?.layer?.let { l ->
            // (From the unlocked shade nothing of ours showed before: straight to the AOD form, no lock -> AOD morph.)
            if (dozeChanged && !leaving) l.setDozing(dozing, animate = !(dozing && shadeSleep))
            l.checkTime()
        }
        // (Dozing with the shade still fading: onTransition's UNDEFINED>AOD steps bring us in; the end resets.)
        if (dozeChanged) { scheduleMinute(); updateBurnIn(); if (!dozing) { wokeAt = SystemClock.uptimeMillis(); iconFadeAts.clear(); hiddenAtLayout.clear() } else { dozedAt = SystemClock.uptimeMillis(); watchAodIcons(); main.postDelayed({ guard("dozeSettle") { overlay?.layer?.invalidate() } }, 1300L) } }
        // The stack only lives on the awake lock screen; the player also on AOD (its always-on form, pass 9).
        // Unlocking (leaving) it fades with the rest and is closed once the keyguard has gone.
        if ((!keyguard && !leaving) || bouncer || shadeOpen) { collapseStack(animate = false); LockPlayer.close(animate = false); gooFinish() }
        // (Only when the doze / keyguard flag changes: waking, the AOD>LOCKSCREEN transition starts the player's wake
        // ~20 ms before the shade's dozing flag clears, and a shade update in between re-opened the player for the
        // AOD and closed it again 6 ms later.)
        else if (dozing) { collapseStack(animate = false); gooFinish(); if (dozeChanged || kgChanged) LockPlayer.sleep() }
        // (Not while unlocking: a fingerprint wake-and-unlock from the AOD player sprang the player back
        // open while everything faded — item 6. It fades out in its AOD form instead.)
        if (dozeChanged && !dozing && keyguard && !leaving) LockPlayer.wake()
        if (dozeChanged && !dozing && keyguard && !leaving) armWakeFade()
        if ((keyguard || dozing) && (dozeChanged || kgChanged)) Charging.schedule()
        // Lock-screen card material and text colours only on the lock screen / AOD (never the unlocked or locked shade).
        if ((!keyguard && !dozing) || shadeOpen) { if (NotifStyle.active) NotifStyle.update(nsslRef?.get(), false) }
        update()
    }

    /** When the keyguard last came up (uptime ms): a lock from home / an app, not a re-sleep on the lock screen. */
    @Volatile var lockedAt = 0L
        private set

    /**
     * When the display's pending doze state (the panel's NBM -> LP_DOZE switch) is due (uptime ms; 0 = none known).
     * Locking from home / an app it stays at stock's ~4 s (LockHooks): nothing dim may be on screen then.
     */
    @Volatile var panelSwitchAt = 0L
        private set
    fun notePanelSwitch(at: Long) { panelSwitchAt = at }

    /** The earliest wake signal (LockHooks lockWakeEarly), any thread: the AOD player lets its glow go now. */
    fun onStartedWakingUp(src: String) {
        val now = SystemClock.uptimeMillis()
        if (now - earlyWakeAt < 300L) return
        earlyWakeAt = now
        // (panelSwitchAt is left alone: it is only read while it is still ahead, and the island's art holding for it
        // must keep holding until the wake proper hands it to the player's cover.)
        if (tracing()) Hooks.log("lock: tr early wake ($src) t=${now % 100000}")
        val r = Runnable { guard("earlyWake") { if (active && dozing) LockPlayer.earlyWake(src) } }
        if (Looper.myLooper() == Looper.getMainLooper()) r.run() else main.postAtFrontOfQueue(r)
    }
    @Volatile private var earlyWakeAt = 0L

    /** LOCK_DEBUG trace: log every keyguard transition step (and our state) until then. */
    @Volatile private var traceUntil = 0L
    fun tracing() = SystemClock.uptimeMillis() < traceUntil
    @Volatile var transition = "none"; private set

    /** A keyguard transition step (KeyguardTransitionRepositoryImpl.emitTransition). */
    fun onTransition(from: String, to: String, value: Float, state: String): Unit = guard("transition") {
        transition = "$from>$to ${"%.3f".format(value)} $state"
        // Any keyguard transition in flight holds the clock form (see [decideForm]).
        if (state == "STARTED" || state == "RUNNING") { transInFlight = true; transStepAt = SystemClock.uptimeMillis() }
        else { transInFlight = false; transEndAt = SystemClock.uptimeMillis() }
        if (state == "STARTED" && !(from == "UNDEFINED" && (to == "AOD" || to == "DOZING"))) shadeSleep = false
        if (state == "FINISHED") lastTo = to
        if (state == "STARTED" && to != "LOCKSCREEN") lastTo = to
        if (SystemClock.uptimeMillis() < traceUntil) Hooks.log("lock: tr $transition kg=$keyguard doze=$dozing t=${SystemClock.uptimeMillis() % 100000}")
        if (!active) return@guard
        // Flexiglass reports every scene change away from the lock screen (shade, bouncer, unlock) as
        // LOCKSCREEN>UNDEFINED: that is not an unlock (pass 6 treated it as one: the shade / bouncer
        // started a "leave" that nothing ended until the 2.5 s safety, so the clock stayed away for up
        // to 2.5 s after the shade closed or the bouncer was cancelled). It now fades us with its
        // value instead; real unlocks come from the biometric hook or a transition to GONE.
        // Going: gone by 40 % of the scene's progress. Coming back: whole by 60 %, never dipping (closing
        // the shade, Flexiglass cancels at ~0.5 and replays LOCKSCREEN>UNDEFINED 0.49 STARTED + 1.0
        // FINISHED in the same millisecond before restarting the return: ignored, as it has no RUNNING step).
        val scene = (from == "LOCKSCREEN" && to == "UNDEFINED") || (from == "UNDEFINED" && to == "LOCKSCREEN")
        if (scene) sceneAt = SystemClock.uptimeMillis()
        if (from == "LOCKSCREEN" && to == "UNDEFINED") when (state) {
            "STARTED" -> awayRun = 0f
            "RUNNING" -> { awayRun = maxOf(awayRun, value); setAway(1f - (1f - (value / 0.4f).coerceIn(0f, 1f))) }
            "FINISHED" -> if (awayRun > 0.25f) setAway(1f)
            "CANCELED" -> setAway(0f)
        } else if (from == "UNDEFINED" && to == "LOCKSCREEN") {
            when (state) {
                "STARTED", "RUNNING" -> setAway(minOf(away, 1f - (value / 0.6f).coerceIn(0f, 1f)))
                "FINISHED" -> { setAway(0f); awayBackAt = SystemClock.uptimeMillis() }
            }
            if (state == "STARTED" && leaving && keyguard) endLeave()
        }
        // Leaving the shade / bouncer some other way (screen off straight from the shade: UNDEFINED>AOD /
        // DOZING, an occluding app…): the lock screen comes back whole. Without this, away stayed 1 and
        // our clock, bar and discs were missing on the next AOD and lock screen until a later return.
        // Straight to AOD: we come in with the sleep transition (not at its first frame over the dimming shade).
        // Screen off straight from the unlocked shade: the shade stays "open" for the whole ~1.2 s transition, so we
        // were hidden throughout and then snapped in whole at its end (the clock popped in from black, in its lock-
        // screen form, after stock's AOD had faded in). Now we're in the AOD form from the start and fade in with the
        // transition (40-75 % of it, as stock's AOD clock), shade flag or not.
        if (from == "UNDEFINED" && (to == "AOD" || to == "DOZING")) when (state) {
            "STARTED" -> if (shadeOpen && !keyguard) { shadeSleep = true; setAway(1f) }
            "RUNNING" -> setAway(minOf(away, 1f - if (shadeSleep) shadeSleepIn(value) else value))
            // (The shade flag drops a frame after FINISHED: still scene-driven until then, no dip.)
            "FINISHED", "CANCELED" -> { if (shadeSleep) sceneAt = SystemClock.uptimeMillis(); shadeSleep = false; setAway(0f); awayBackAt = SystemClock.uptimeMillis() }
        } else if (from == "UNDEFINED" && to != "LOCKSCREEN" && to != "UNDEFINED" && to != "GONE" && state == "STARTED") { setAway(0f); awayBackAt = SystemClock.uptimeMillis() }
        // Safety: any transition that ends on the lock screen or AOD leaves nothing of a scene fade behind.
        if (state == "FINISHED" && (to == "LOCKSCREEN" || to == "AOD" || to == "DOZING") && away != 0f) setAway(0f)
        if (scene && state != "RUNNING") update()
        val goingAway = to == "GONE" && from != "UNDEFINED" && from != "GONE" && from != "OCCLUDED"
        when (state) {
            "STARTED" -> when {
                goingAway -> startLeave("$from>$to")
                // Sleep / wake: our clock, bar and card material start with the stock transition (the
                // shade's dozing flag comes ~75 ms into a sleep), so the morph runs alongside its fades.
                // (In a dark room the Pixel pauses AOD: the screen just goes off and the shade's dozing
                // flag never changes, so these transitions are the only sleep / wake signal there.)
                from == "LOCKSCREEN" && (to == "AOD" || to == "DOZING") -> { overlay?.layer?.setDozing(true, animate = true); dozedAt = SystemClock.uptimeMillis(); watchAodIcons(); collapseStack(animate = false); LockPlayer.sleep(); update() }
                (from == "AOD" || from == "DOZING") && to == "LOCKSCREEN" && !leaving -> { overlay?.layer?.setDozing(false, animate = true); wokeAt = SystemClock.uptimeMillis(); LockPlayer.wake(); armWakeFade(); update() }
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
        // Pixel Launcher fly-in: a wake-and-unlock (biometric from AOD / a dark screen: modes 1, 2, 6) never
        // asks the launcher for its unlock animation (stock plays the light reveal). Tell it now, only when
        // the home screen is what the unlock lands on, so it can start before the reveal shows it.
        if (unlockAnimOn() && why.startsWith("bio mode") && why.last() in "126") runCatching {
            val c = ctx ?: return@runCatching
            // (SystemUI can't see other apps' tasks here: getRunningTasks returned nothing and no hint went
            // out. The launcher checks itself whether Home is the destination.)
            c.sendBroadcast(Intent(com.omnipixel.xposed.LauncherUnlock.ACTION_HINT).setPackage(com.omnipixel.shared.Ipc.LAUNCHER_PKG))
            if (tracing()) Hooks.log("lock: tr flyin hint sent")
        }
        if (SystemClock.uptimeMillis() < traceUntil) Hooks.log("lock: leave ($why) t=${SystemClock.uptimeMillis() % 100000}")
        // The player (and its colour field) fades with the rest (leaveMain); closed when the leave ends.
        collapseStack(animate = false); gooFinish()
        leaveAnim?.cancel()
        leaveAnim = android.animation.ValueAnimator.ofFloat(0f, 1f).apply {
            duration = LEAVE_MS
            interpolator = android.view.animation.LinearInterpolator()
            addUpdateListener { a -> guard("leave") { setLeave(a.animatedValue as Float) } }
            addListener(object : android.animation.AnimatorListenerAdapter() {
                private var cancelled = false
                override fun onAnimationCancel(animation: android.animation.Animator) { cancelled = true }
                override fun onAnimationEnd(animation: android.animation.Animator) { if (!cancelled) guard("leaveEnd") { leaveDone = true; applyLeaveBlur(0f); if (!keyguard) LockPlayer.close(animate = false); update() } }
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
    private var leaveT = 0f
    private fun setLeave(t: Float) {
        leaveT = t
        val m = (t / 0.7f).coerceIn(0f, 1f)
        // The shade / bouncer scene taking over (away, already eased by onTransition).
        val aw = 1f - away
        leaveMain.floatValue = (1f - (1f - (1f - m) * (1f - m) * (1f - m))) * aw
        // Stock's shortcut buttons no longer draw (hidden in their composable): the discs leave with the rest.
        leaveDisc.floatValue = (1f - m) * (1f - m) * aw
        applyLeaveBlur(if (leaving && !leaveDone) m else 0f)
        // The player's colour field fades with the rest: it is its own view (under the Compose lock
        // screen) and only redraws when told; pass 9 left it drawn whole over the home screen for the
        // ~0.7 s of a fingerprint unlock from the open player (item 6).
        backdropView?.let { b -> if (b.wants()) { if (b.visibility != View.VISIBLE) b.visibility = View.VISIBLE; b.invalidate() } else if (b.visibility == View.VISIBLE) b.visibility = View.INVISIBLE }
        overlay?.layer?.invalidate()
        androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
    }
    /**
     * Oppo-style unlock, SystemUI side (systemui.md 1h, approved mockup): the lock-screen content
     * fades and blurs in place, nothing moves. Our overlay, the player's colour field and the stock
     * notifications blur together (0 -> 30 px at 1080 over the fade). Always cleared when the leave
     * ends or is cancelled: the notification container is the unlocked shade's too.
     */
    private var leaveBlurPx = 0f
    private fun applyLeaveBlur(m: Float) {
        val on = m > 0f && unlockAnimOn()
        val w = overlay?.resources?.displayMetrics?.widthPixels ?: 1080
        val e = if (on) (1f - (1f - m) * (1f - m)) else 0f
        val r = (e * 30f * w / 1080f).let { if (it < 0.5f) 0f else it }
        if (r == leaveBlurPx) return
        leaveBlurPx = r
        val fx = if (r > 0f) android.graphics.RenderEffect.createBlurEffect(r, r, android.graphics.Shader.TileMode.DECAL) else null
        overlay?.setRenderEffect(fx)
        backdropView?.setRenderEffect(fx)
        // (The stack / player fold owns the notifications' effect while it is folded.)
        if (notifBlur == 0f) notifContainerRef?.get()?.setRenderEffect(fx)
    }

    /** Screen off from the unlocked shade (UNDEFINED>AOD with the shade open): we fade in with the transition. */
    @Volatile private var shadeSleep = false
    private fun shadeSleepIn(v: Float): Float { val u = ((v - 0.4f) / 0.35f).coerceIn(0f, 1f); return u * u * (3f - 2f * u) }

    /** Progress of a scene (shade, bouncer) taking over from the lock screen (0 = ours shows). */
    @Volatile var away = 0f; private set
    private var awayRun = 0f
    private var awayBackAt = 0L
    private var sceneAt = 0L
    private fun setAway(v: Float) {
        val a = v.coerceIn(0f, 1f)
        if (a == away) return
        val edge = a == 0f || away == 0f
        away = a
        setLeave(leaveT)
        if (edge) update()
    }

    /** Back on the keyguard (relocked / unlock cancelled): the overlay is whole again. */
    private fun endLeave() {
        if (!leaving) return
        leaving = false; leaveDone = false
        leaveAnim?.cancel(); leaveAnim = null
        if (keyguard) away = 0f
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
            name.endsWith("DeviceEntryIconView") -> { entryRef = WeakReference(v); if (c.lockHideFingerprint) hide(v) }
            // Pixel's Now Playing line: the bar shows Now Playing, so the stock line never shows (lock
            // and AOD), from its first frame after a SystemUI start.
            name.endsWith("AmbientIndicationContainer") -> { ambientRef = WeakReference(v); if (handlesNowPlaying()) hide(v) }
        }
    }
    /** Our bar shows Pixel's Now Playing: the stock line stays hidden whatever the bar shows right now. */
    fun handlesNowPlaying() = active && config.lockBar && config.lockNowPlaying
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
        // (After the refs above, which index the children.) The player's colour field: under the Compose lock screen (its status bar draws over it), over the wallpaper.
        runCatching {
            val b = PlayerBackdrop(root.context).apply { visibility = View.INVISIBLE }
            root.addView(b, composeIdx, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            backdropView = b
        }.onFailure { Hooks.log("lock: backdrop attach failed: $it") }
        // Never build the glyphs here (main thread, ~20 Path.op unions): start()'s thread sets them when ready.
        Digits.loaded()?.let { o.layer.digits = it }
        WallBlur.start(root.context, root.width.takeIf { it > 0 } ?: 1080, root.height.takeIf { it > 0 } ?: 2410)
        o.layer.setDozing(dozing, animate = false)
        weather?.let { w -> o.layer.weatherTemp = w.first; o.layer.weatherCond = w.second; o.layer.weatherIcon = w.third; o.weather.condition = w.second }
        refreshAlarm()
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
        backdropView?.let { b -> runCatching { (b.parent as? ViewGroup)?.removeView(b) } }
        backdropView = null
        stackAnim?.cancel(); stackOpen.value = false; stackT.floatValue = 0f
        notifContainerRef?.get()?.let { runCatching { it.transitionAlpha = 1f; it.setRenderEffect(null) } }
        notifBlur = 0f
        endReturnFade()
        NotifSpring.cancelAll()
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
                name.endsWith("DeviceEntryIconView") -> { entryRef = WeakReference(v); if (c.lockHideFingerprint) hide(v) }
                name.endsWith("AmbientIndicationContainer") -> { ambientRef = WeakReference(v); if (handlesNowPlaying()) hide(v) }
                name.endsWith("KeyguardIndicationArea") -> indicationRef = WeakReference(v)
                // (Prefer the one on screen: a shown container is never swapped for a hidden one.)
                name.endsWith("NotificationIconContainer") -> {
                    aodIconsAll.put(v, true)
                    val cur = aodIconsRef?.get()
                    if (cur == null || cur === v || v.isShown || !cur.isAttachedToWindow || !cur.isShown) aodIconsRef = WeakReference(v)
                }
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
        sweepBlurs(force)
    }

    private fun findViewsHandler(v: View, depth: Int): ViewGroup? {
        if (v.javaClass.name.endsWith("AndroidViewsHandler")) return v as ViewGroup
        if (depth > 4 || v !is ViewGroup) return null
        for (i in 0 until v.childCount) findViewsHandler(v.getChildAt(i), depth + 1)?.let { return it }
        return null
    }

    private fun hide(v: View) {
        hidden[v] = Unit
        if (v.alpha != 0f) v.alpha = 0f
        quenchBlurs(v, 0)
    }

    // ---- cross-window blurs under hidden stock views

    /**
     * BackgroundBlurDrawables (SurfaceFlinger blurs whatever is behind the window in the drawable's
     * region) inside a stock view we hide. A view's alpha never reaches that blur, so the hidden
     * fingerprint icon left its frosted background circle on the lock screen (owner, pass 11). The
     * drawable's own alpha goes to 0, which drops its region; [restoreStock] puts it back.
     * Value: the alpha it had.
     */
    private val quenched = java.util.WeakHashMap<android.graphics.drawable.Drawable, Int>()
    /** The device-entry (fingerprint) icon view, hidden or not. */
    private var entryRef: WeakReference<View>? = null
    private var lastBlurSweep = 0L
    @Volatile private var blurInfo = "none"

    private fun quenchBlurs(v: View, depth: Int) {
        quenchIn(v.background, v, 0)
        quenchIn(v.foreground, v, 0)
        if (v is android.widget.ImageView) quenchIn(v.drawable, v, 0)
        if (v is ViewGroup && depth < 10) for (i in 0 until v.childCount) quenchBlurs(v.getChildAt(i), depth + 1)
    }

    private fun quenchIn(d: android.graphics.drawable.Drawable?, owner: View, depth: Int) {
        forEachBlur(d, depth) { b -> quench(b, owner) }
    }

    /** Every BackgroundBlurDrawable in [d], also inside layer / wrapper / state drawables. */
    private fun forEachBlur(d: android.graphics.drawable.Drawable?, depth: Int, fn: (android.graphics.drawable.Drawable) -> Unit) {
        if (d == null || depth > 4) return
        when {
            d.javaClass.name.endsWith("BackgroundBlurDrawable") -> fn(d)
            d is android.graphics.drawable.LayerDrawable -> for (i in 0 until d.numberOfLayers) forEachBlur(d.getDrawable(i), depth + 1, fn)
            d is android.graphics.drawable.DrawableWrapper -> forEachBlur(d.drawable, depth + 1, fn)
            d is android.graphics.drawable.DrawableContainer -> forEachBlur(d.current, depth + 1, fn)
        }
    }

    private fun quench(d: android.graphics.drawable.Drawable, owner: View) {
        if (d !in quenched) {
            quenched[d] = blurAlpha(d) ?: d.alpha
            Hooks.log("lock: quenched a background blur in ${owner.javaClass.simpleName} (${owner.width}x${owner.height})")
        }
        if ((blurAlpha(d) ?: 255) != 0) d.alpha = 0
    }

    /**
     * The blur's real alpha (its mAlpha field, 0..1), or null if unreadable: Drawable.getAlpha() isn't
     * overridden on every build and would always read 255 (setting 0 each frame could redraw in a loop).
     */
    private var blurAlphaField: java.lang.reflect.Field? = null
    private var blurAlphaTried = false
    private fun blurAlpha(d: android.graphics.drawable.Drawable): Int? {
        if (!blurAlphaTried) {
            blurAlphaTried = true
            blurAlphaField = runCatching { d.javaClass.getDeclaredField("mAlpha").apply { isAccessible = true } }.getOrNull()
        }
        val f = blurAlphaField ?: return null
        return runCatching {
            when (val a = f.get(d)) { is Float -> (a * 255f).toInt(); is Int -> a; else -> null }
        }.getOrNull()
    }

    /**
     * Every few seconds (and on attach): the blurs in the shade window outside the notifications,
     * for the debug dump; quenches those under a hidden view, and a small one over the hidden
     * fingerprint icon's centre (its background, should a build draw it from another view).
     */
    private fun sweepBlurs(force: Boolean) {
        val now = SystemClock.uptimeMillis()
        if (!force && now - lastBlurSweep < 3000L) return
        lastBlurSweep = now
        val root = rootRef?.get() ?: return
        val entry = entryRef?.get()?.takeIf { it in hidden && it.isAttachedToWindow && it.width > 0 }
        val ec = entry?.let { e -> IntArray(2).also { e.getLocationOnScreen(it) }.let { floatArrayOf(it[0] + e.width / 2f, it[1] + e.height / 2f) } }
        val found = ArrayList<String>()
        val skip = setOf<View?>(overlay, backdropView, notifContainerRef?.get())
        fun walk(v: View, depth: Int, underHidden: Boolean) {
            if (v in skip) return
            val h = underHidden || v in hidden
            val ds = ArrayList<android.graphics.drawable.Drawable>()
            forEachBlur(v.background, 0) { ds += it }
            forEachBlur(v.foreground, 0) { ds += it }
            if (v is android.widget.ImageView) forEachBlur(v.drawable, 0) { ds += it }
            if (ds.isNotEmpty()) {
                v.getLocationOnScreen(locTmp)
                val over = ec != null && v.width < root.width / 3 &&
                    ec[0] >= locTmp[0] && ec[0] <= locTmp[0] + v.width && ec[1] >= locTmp[1] && ec[1] <= locTmp[1] + v.height
                ds.forEach { d ->
                    if (h || over) quench(d, v)
                    found += "${v.javaClass.simpleName}@${locTmp[0]},${locTmp[1]}:${v.width}x${v.height} a=${blurAlpha(d)}${if (h || over) " off" else ""}"
                }
            }
            if (v is ViewGroup && depth < 14) for (i in 0 until v.childCount) walk(v.getChildAt(i), depth + 1, h)
        }
        walk(root, 0, false)
        blurInfo = found.joinToString(";").ifEmpty { "none" }
    }

    private fun restoreStock() {
        hidden.keys.weakSnapshot().forEach { runCatching { it.alpha = 1f } }
        hidden.clear()
        quenched.keys.weakSnapshot().forEach { d -> quenched[d]?.let { a -> runCatching { d.alpha = a } } }
        quenched.clear()
        classified.clear()
        collapsed.weakSnapshot().forEach { runCatching { it.requestLayout() } }
        collapsed.clear()
        shrunk.keys.weakSnapshot().forEach { runCatching { it.requestLayout() } }
        shrunk.clear()
        ambientRef?.get()?.let { it.alpha = 1f; it.visibility = View.VISIBLE }
        indicationRef?.get()?.let { it.animate().cancel(); it.translationY = 0f; it.alpha = 1f }
        aodIconsRef?.get()?.let { it.translationY = 0f; it.translationX = 0f; it.transitionAlpha = 1f }
        hiddenAtLayout.keys.weakSnapshot().forEach { runCatching { it.transitionAlpha = 1f } }
        hiddenAtLayout.clear()
        indAlphaTo = -1f
        NotifStyle.restoreAll()
    }

    // ---------------------------------------------------------------- per frame

    private val locTmp = IntArray(2)
    /** The stock torch / camera shortcut views (under our discs): their press / hold scale is mirrored. */
    private val shortcutViews: MutableSet<View> = java.util.Collections.newSetFromMap(java.util.WeakHashMap())
    /** Our discs' scale, left (torch) / right (camera), following the stock buttons' feedback. */
    val btnScale = arrayOf(androidx.compose.runtime.mutableFloatStateOf(1f), androidx.compose.runtime.mutableFloatStateOf(1f))
    // ---- torch / camera discs: stock shake mirrored (no press scale: the overlay never sees the UP of a touch it didn't take)

    private var lastDownSide = -1
    private var lastDownAt = 0L
    /** Which disc (0 torch, 1 camera) is under screen point x, y, or -1. */
    private fun discAt(x: Float, y: Float): Int {
        val w = overlay?.layer?.width?.takeIf { it > 0 } ?: return -1
        val sc = w / 1080f
        val d = 126f * sc; val top = 2200f * sc; val slack = 24f * sc
        if (y < top - slack || y > top + d + slack) return -1
        return when {
            x in (42f * sc - slack)..(42f * sc + d + slack) -> 0
            x in (w - 42f * sc - d - slack)..(w - 42f * sc + slack) -> 1
            else -> -1
        }
    }
    // ---- double-tap empty space to sleep (pass 9 extras)
    private var dtapAt = 0L
    private var dtapX = 0f
    private var dtapY = 0f
    /** The lock-screen rows (incl. the shelf pill) on the last frame, screen px; top < 0 = none. */
    private var rowsTopNow = -1f
    private var rowsBottomNow = -1f
    /** Last keyguard transition that finished (ALTERNATE_BOUNCER / PRIMARY_BOUNCER = a bouncer is up). */
    @Volatile private var lastTo = "LOCKSCREEN"
    @Volatile var dtapInfo = "none"; private set

    /**
     * A touch down our overlay doesn't take (it goes on to the lock screen). Two of them within 320 ms
     * and 120 px on empty space turn the screen off: never on notifications, the bar, the discs, the
     * status bar band, nor with the bouncer / alternate bouncer, shade, cards, player or AOD up.
     */
    fun onEmptyDown(x: Float, y: Float): Unit = guard("doubleTap") {
        val w = overlay?.layer?.width?.takeIf { it > 0 } ?: return@guard
        val sc = w / 1080f
        val now = SystemClock.uptimeMillis()
        val why = when {
            !active || !config.lockDoubleTapSleep -> "off"
            !keyguard || dozeLook() || bouncer || shadeOpen || leaving || away > 0f -> "state"
            lastTo == "ALTERNATE_BOUNCER" || lastTo == "PRIMARY_BOUNCER" || lastTo == "UNDEFINED" -> "bouncer"
            stackOpen.value || LockPlayer.open.value -> "expanded"
            y < 150f * sc -> "status bar"
            discAt(x, y) >= 0 -> "disc"
            barRectFor(sc).let { r -> y > r.top - 30f * sc && x > r.left - 60f * sc && x < r.right + 60f * sc } -> "bar"
            rowsTopNow >= 0f && y > rowsTopNow - 16f * sc && y < rowsBottomNow + 16f * sc -> "notification"
            else -> null
        }
        if (why != null) { dtapAt = 0L; dtapInfo = "no: $why"; return@guard }
        if (dtapAt != 0L && now - dtapAt < 320L && kotlin.math.hypot(x - dtapX, y - dtapY) < 120f * sc) {
            dtapAt = 0L
            val pm = ctx?.getSystemService(android.os.PowerManager::class.java) ?: return@guard
            Hooks.log("lock: double-tap -> sleep at ${x.toInt()},${y.toInt()}")
            dtapInfo = "slept at ${x.toInt()},${y.toInt()}"
            runCatching { pm.javaClass.getMethod("goToSleep", java.lang.Long.TYPE).invoke(pm, SystemClock.uptimeMillis()) }
                .onFailure { Hooks.log("lock: goToSleep failed: $it"); dtapInfo = "failed: $it" }
        } else { dtapAt = now; dtapX = x; dtapY = y; dtapInfo = "first at ${x.toInt()},${y.toInt()}" }
    }

    /** Every touch down on the lock screen (LockOverlay sees it before the stock buttons). */
    fun onScreenDown(x: Float, y: Float): Unit = guard("screenDown") {
        if (!active || !config.lockButtons || dozeLook() || !keyguard) return@guard
        val side = discAt(x, y)
        lastDownSide = side; lastDownAt = SystemClock.uptimeMillis()
    }

    private var shakeAnim: android.animation.ValueAnimator? = null
    /**
     * Stock's "touch & hold to use" shake started (ShortcutElementProvider.FailureAnimation: an
     * Animatable<Offset>, 3 cycles in 285 ms; the button moves ±16 px at 1080). Its button no longer draws, so our disc
     * of the tapped side follows that Animatable's x on every frame: same timing, same amplitude.
     */
    fun onStockShake(animatable: Any): Unit = guard("stockShake") {
        if (!active || !config.lockButtons) return@guard
        val side = if (SystemClock.uptimeMillis() - lastDownAt < 3000L && lastDownSide >= 0) lastDownSide else return@guard
        shakeAnim?.cancel()
        val packed = runCatching { animatable.javaClass.getMethod("getValue") }.getOrNull()
        shakeAnim = android.animation.ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 420L
            interpolator = android.view.animation.LinearInterpolator()
            addUpdateListener { a -> guard("shake") {
                val v = packed?.invoke(animatable)
                val x = v?.let { offsetX(it) } ?: 0f
                // The Animatable's x is the button's offset in px (A/B p7-shake: stock and ours ±16 px at 1080).
                shakeX[side].floatValue = if (a.animatedFraction >= 1f) 0f else x
                overlay?.layer?.invalidate(); androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
            } }
            addListener(object : android.animation.AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: android.animation.Animator) { shakeX[side].floatValue = 0f; overlay?.layer?.invalidate() }
            })
            start()
        }
        Hooks.log("lock: stock shake side=$side")
    }
    /** x of a boxed Compose Offset (packed floats: x in the high 32 bits). */
    private fun offsetX(o: Any): Float? = runCatching {
        if (o is Float) return@runCatching o
        val f = o.javaClass.getDeclaredField("packedValue").apply { isAccessible = true }
        java.lang.Float.intBitsToFloat((f.getLong(o) ushr 32).toInt())
    }.getOrNull()

    /** Top of the AOD notification icons (px at 1080): ~60 px under the compact clock's date line. */
    private const val AOD_ICONS_TOP = 520f
    private val sheetRect = RectF()
    private val rowSpans = ArrayList<Float>()
    private val gapRects = ArrayList<FloatArray>()
    private val shelfRect = RectF()
    private var lastCompact = false
    private var formTrace = ""
    /** LOCK_DEBUG big / compact: the clock form, overriding the notifications (null = normal). */
    @Volatile private var forceCompact: Boolean? = null
    private var wokeAt = 0L
    private var dozedAt = 0L
    /** The awake lock screen is on screen (no AOD look, shade, bouncer, scene change or unlock). */
    fun awakeLockShowing(): Boolean = keyguard && !dozeLook() && !bouncer && !shadeOpen && away == 0f && !leaving

    /** Showing the AOD look: dozing, or asleep / falling asleep per the keyguard transition (AOD paused in the dark). */
    /**
     * Everything on screen has finished moving into the AOD look: no keyguard transition in flight
     * (locking from an app / home runs a longer screen-off), the player's lift and sleep, and our dim.
     * The panel's switch to LP_DOZE flickers dim content, so it waits for this (LockHooks).
     */
    fun dozeVisualsSettled(): Boolean = !inTransition() && LockPlayer.settled() && (overlay?.layer?.dozeSettled ?: true) &&
        !com.omnipixel.hypercapsule.AodFlight.flying

    fun dozeLook(): Boolean = dozing || overlay?.layer?.dozeTarget == true

    // ---- clock form (big = no notifications, compact = notifications)
    // Pass 8: locking from an app runs UNDEFINED>AOD with the keyguard back but the dozing flag only
    // ~550 ms later; meanwhile the stack (hiding for doze) read 0 rows on a "live" lock screen, the
    // clock went big, and back to compact when the AOD icons showed. The form now changes only on a
    // resting screen and only for a real change: a notification row added (compact) or none left in
    // the stack at all (big: no row attached, not just none visible).
    @Volatile private var transInFlight = false
    private var transStepAt = 0L
    /** A transition step in the last 2 s that hasn't finished (a step never followed by its end doesn't hold forever). */
    private fun inTransition() = transInFlight && SystemClock.uptimeMillis() - transStepAt < 2000L
    private var transEndAt = 0L
    /** Keyguard back (relock / SystemUI start): the stack is still settling. */
    private var formCalmAt = 0L
    private var formFrames = 0
    /** A decision seen (the form follows the notifications from then on; before it, the first reading). */
    private var formKnown = false
    private var formSnap = false

    /** Notification rows attached to the stack, visible or not (removed rows leave as transient views). */
    private fun notifKids(nssl: ViewGroup?): Int {
        if (nssl == null) return -1
        var n = 0
        for (i in 0 until nssl.childCount) if (nssl.getChildAt(i).javaClass.name.endsWith("ExpandableNotificationRow")) n++
        return n
    }

    /** The awake lock screen at rest: no keyguard transition, shade, bouncer, unlock, stack / player. */
    private fun formCalm(): Boolean {
        val now = SystemClock.uptimeMillis()
        return keyguard && !dozeLook() && !inTransition() && !leaving && away == 0f && !shadeOpen && !bouncer &&
            stackT.floatValue == 0f && LockPlayer.t.floatValue == 0f &&
            now - transEndAt > FORM_SETTLE_MS && now - wokeAt > 700 && now - formCalmAt > 700
    }

    private fun decideForm(stackLive: Boolean, rows: Int, kids: Int, aodIcons: Boolean) {
        val want: Boolean? = when {
            // Nothing decided yet (SystemUI start): rows already attached are real, so the first frame
            // is compact instead of big until the lock screen settles.
            !formKnown && kids > 0 && keyguard -> true
            // Lock screen at rest: compact as soon as a row shows; big only with no row attached at all.
            stackLive -> if (rows > 0) true else if (kids == 0) false else null
            // AOD (settled after the stock fold, ~1 s): the AOD icons or attached rows mean notifications.
            dozing && !inTransition() && SystemClock.uptimeMillis() - dozedAt > 1200 ->
                if (aodIcons || kids > 0) true else if (kids == 0) false else null
            else -> null
        }
        if (want == null || want == lastCompact) { formFrames = 0; if (want != null) formKnown = true; return }
        // Two frames agreeing (one is enough on AOD, where frames are rare) before the clock changes form.
        formFrames++
        if (formFrames >= 2 || dozing || !formKnown) {
            if (tracing()) Hooks.log("lock: tr form decide ${if (want) "compact" else "big"} rows=$rows kids=$kids icons=$aodIcons live=$stackLive")
            // The first answer after a start snaps (no morph from the default big form).
            if (!formKnown) formSnap = true
            lastCompact = want; formFrames = 0; formKnown = true
        }
    }
    private const val FORM_SETTLE_MS = 250L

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

    /** The AOD icon row's placement (see [frame]; [iconWatch] runs it alone during a sleep). */
    private var iconRescanAt = 0L
    /**
     * Flexiglass builds a new AOD icon container on each sleep: the old reference goes detached and the
     * new one fades in at stock's place until our (400 ms throttled) scan finds it. Look again at once.
     */
    /** Every AOD icon container seen (Flexiglass may show a new one while the old is still attached). */
    private val aodIconsAll = java.util.WeakHashMap<View, Boolean>()
    private fun freshAodIcons() {
        val cur = aodIconsRef?.get()
        // During a sleep look every frame (a new container can appear while the old one still counts as shown).
        if (cur != null && cur.isAttachedToWindow && cur.isShown && SystemClock.uptimeMillis() > iconWatchUntil) return
        val now = SystemClock.uptimeMillis()
        if (now - iconRescanAt < 32L) return
        iconRescanAt = now
        scan(force = true)
        // The AOD icons can also live outside the holders scan() looks at (seen: a container drawn at stock's
        // place while the one we placed sat elsewhere): find every NotificationIconContainer in the window.
        rootRef?.get()?.let { r -> findIconContainers(r, 0) }
    }
    private var iconDiagAt = 0L
    private fun findIconContainers(v: View, d: Int) {
        val n = v.javaClass.name
        if (tracing() && d == 0 && SystemClock.uptimeMillis() - iconDiagAt > 1500L) {
            iconDiagAt = SystemClock.uptimeMillis()
            val sb = StringBuilder()
            fun walkD(x: View, dd: Int) {
                if (x.isShown && (x.javaClass.name.contains("Icon") || x.javaClass.name.contains("Shelf"))) {
                    x.getLocationOnScreen(locTmp); sb.append(x.javaClass.simpleName).append('@').append(locTmp[0]).append('/').append(locTmp[1]).append(':').append(x.width).append('x').append(x.height).append(" a=").append("%.2f".format(x.alpha)).append(" tx=").append(x.translationX.toInt()).append("; ")
                }
                if (x is ViewGroup && dd < 24) for (i in 0 until x.childCount) walkD(x.getChildAt(i), dd + 1)
            }
            walkD(v, 0)
            Hooks.log("lock: tr icon views: $sb")
        }
        if (n.endsWith("NotificationIconContainer")) { aodIconsAll[v] = true; return }
        if (v is ViewGroup && d < 24) for (i in 0 until v.childCount) findIconContainers(v.getChildAt(i), d + 1)
    }

    private fun placeAodIconsOnly() {
        val l = overlay?.layer ?: return
        freshAodIcons()
        val ic = aodIconsRef?.get() as? ViewGroup ?: return
        val aodIcons = ic.isShown && ic.alpha > 0.01f && (0 until ic.childCount).any { ic.getChildAt(it).visibility == View.VISIBLE }
        placeAodIcons(l, aodIcons)
    }

    private var iconTrace = ""
    private val iconFadeAts = java.util.WeakHashMap<View, Long>()
    /** The full player is open (its AOD form shows / is about to): the AOD icons centre under its clock. */
    private fun playerAodIcons() = config.lockClock && LockPlayer.t.floatValue > 0f
    /**
     * Player AOD (pass 12). Stock shows the AOD icons through a Compose AnimatedVisibility fadeIn (a
     * spring, ~300 ms). While its alpha is < 1 that layer is drawn offscreen, clipped to its own
     * bounds, i.e. the row's stock place at the left: our centred row (translated ~310 px right) was
     * cut away for the whole fade and popped in, at full opacity, the frame the fade ended; and a row
     * not placed yet showed for a frame or two at the left. So in the player's AOD the container is
     * hidden from its first layout (before its first frame), and fades in itself (transitionAlpha)
     * only once stock's fade is over ([PLAYER_ICON_HOLD] after it first shows), already centred.
     */
    fun onIconContainerLayout(v: View) = guard("iconLayout") {
        if (!active || !dozeLook() || !config.lockClock) return@guard
        val r = rootRef?.get() ?: return@guard
        if (v.rootView !== r.rootView || inShelf(v)) return@guard
        aodIconsAll[v] = true
        // Every AOD (not only the player's): an icon row laid out before our placement ran drew a frame
        // or two at stock's place (~290 px lower) and then jumped up under the clock, already opaque
        // (the owner's "icons glitch into place" locking the 10 Pro). Hidden from its first layout, it
        // shows only through placeAodIconsIn's fade, already in place.
        if (v !in iconFadeAts) { if (v.transitionAlpha != 0f) v.transitionAlpha = 0f; hiddenAtLayout[v] = true }
        if (SystemClock.uptimeMillis() > iconWatchUntil) watchAodIcons()
    }
    /** Icon rows hidden at layout until placed and faded in (see [onIconContainerLayout]). */
    private val hiddenAtLayout = java.util.WeakHashMap<View, Boolean>()
    /** The shelf's own icon row (inside NotificationShelf) is never an AOD row. */
    private fun inShelf(v: View): Boolean {
        var p = v.parent
        var d = 0
        while (p is View && d < 4) { if (p.javaClass.name.endsWith("NotificationShelf")) return true; p = p.parent; d++ }
        return false
    }
    private const val PLAYER_ICON_HOLD = 400L
    /** Stock's AOD icon fade-in (a ~300 ms spring) is over by then. */
    private const val ICON_HOLD = 450L
    private const val ICON_FADE_MS = 220f
    private const val PLAYER_ICON_FADE_MS = 260f
    private fun placeAodIcons(l: LockLayer, aodIcons: Boolean) {
        // The tracked container, plus any other attached one that is shown (placed the same way before it draws).
        val main0 = aodIconsRef?.get()
        aodIconsAll.keys.weakSnapshot().forEach { v ->
            if (v === main0 || !v.isAttachedToWindow || !v.isShown) return@forEach
            // Never the status bar's own icon row: only containers sitting below it (untranslated top).
            v.getLocationOnScreen(locTmp)
            if (locTmp[1] - v.translationY < 260f * l.width / 1080f) return@forEach
            placeAodIconsIn(l, v, aodIcons || ((v as? ViewGroup)?.childCount ?: 0) > 0)
        }
        main0?.let { placeAodIconsIn(l, it, aodIcons) }
    }

    private fun placeAodIconsIn(l: LockLayer, icv: View, aodIcons: Boolean) {
        val layerW = l.width; val burnXNow = l.burnX
        icv.let { ic ->
            // Placement ignores the container's alpha: stock fades the AOD icons in on the RenderThread
            // (the View's alpha reads 0 until the fade ends), so pass 9 left them at stock's place for the
            // whole fade-in and moved them up / to the centre in one frame afterwards (the AOD "flicker").
            val iconsPlaced = aodIcons || (ic.isShown && (ic as? ViewGroup)?.let { g -> (0 until g.childCount).any { i -> g.getChildAt(i).visibility == View.VISIBLE } } == true)
            val want = if (dozing && config.lockClock && iconsPlaced) {
                ic.getLocationOnScreen(locTmp)
                val base = locTmp[1] - ic.translationY
                (AOD_ICONS_TOP * l.width / 1080f + l.burnY) - base
            } else 0f
            if (kotlin.math.abs(ic.translationY - want) > 0.5f) ic.translationY = want.coerceIn(-600f, 0f)
            // Player on AOD: its clock is centred, so the icons centre under it too (mockup), with the morph.
            // (Follows the player's clock: also while a revert moves it back, t 0.8 -> 0.36.)
            val pk = if (iconsPlaced && LockPlayer.t.floatValue > 0f && LockPlayer.dz.floatValue > 0f)
                LockPlayer.aodK(0.05f, 0.9f, 0.15f, 0.75f).coerceIn(0f, 1f) * ((LockPlayer.t.floatValue - 0.36f) / 0.44f).coerceIn(0f, 1f) else 0f
            val wantX = if (pk > 0f && ic is ViewGroup) {
                // NotificationIconContainer places its icons by translationX (IconState), not by layout:
                // every child's left is the same, so pass 9 centred the first (oldest) icon and the newer
                // ones hung off to its right. Use the drawn position (left + translationX, scaled width).
                var lf = Float.MAX_VALUE; var rf = -Float.MAX_VALUE
                // (Icons hidden by the container's overflow have alpha 0; if every icon reads 0 they are
                // all fading in together, so count them all.)
                val anyOpaque = (0 until ic.childCount).any { val ch = ic.getChildAt(it); ch.visibility == View.VISIBLE && ch.width > 0 && ch.alpha >= 0.01f }
                for (i in 0 until ic.childCount) {
                    val ch = ic.getChildAt(i)
                    if (ch.visibility != View.VISIBLE || ch.width <= 0 || (anyOpaque && ch.alpha < 0.01f)) continue
                    val x0 = ch.left + ch.translationX
                    val w = ch.width * ch.scaleX
                    val px = ch.left + ch.pivotX + ch.translationX
                    val a = px + (x0 - px) * ch.scaleX
                    lf = minOf(lf, a); rf = maxOf(rf, a + w)
                }
                if (lf < rf) {
                    ic.getLocationOnScreen(locTmp)
                    val centre = locTmp[0] - ic.translationX + (lf + rf) / 2f
                    ((layerW / 2f + burnXNow) - centre) * pk
                } else 0f
            } else 0f
            if (kotlin.math.abs(ic.translationX - wantX) > 0.5f) ic.translationX = wantX.coerceIn(-800f, 800f)
            // The container is new on each sleep and, placed at once, came in as a one-frame pop: fade it
            // in (220 ms) from where it sits, through transitionAlpha (stock drives its alpha).
            if (dozing && iconsPlaced) {
                val now = SystemClock.uptimeMillis()
                // (Counted from the row's first laid-out, shown frame: stock's fade starts there, not at
                // the first frame we saw the container with icons but no size yet.)
                val at0 = iconFadeAts[ic] ?: if (ic.width > 0 && ic.isShown) now.also { iconFadeAts[ic] = it } else now + 100_000L
                if (ic in iconFadeAts) hiddenAtLayout.remove(ic)
                // Player AOD: wait out stock's (clipped) Compose fade, then fade in centred (see onIconContainerLayout).
                val player = pk > 0f || playerAodIcons()
                // Every AOD row waits out stock's own fade-in first: while it runs, stock draws the row
                // offscreen clipped to its stock bounds, so our row (moved up under the clock) showed cut
                // in half and then popped whole the frame stock's fade ended (seen on the 7a, frame by
                // frame: the owner's "icons glitch into place"). The player's AOD already did this.
                val hold = if (player) PLAYER_ICON_HOLD else ICON_HOLD
                val fa = ((now - at0 - hold) / (if (player) PLAYER_ICON_FADE_MS else ICON_FADE_MS)).coerceIn(0f, 1f).let { it * it * (3f - 2f * it) }
                if (ic.transitionAlpha != fa) ic.transitionAlpha = fa
                if (fa < 1f) { if (SystemClock.uptimeMillis() > iconWatchUntil) watchAodIcons() }
            } else if (ic.transitionAlpha != 1f && !(dozeLook() && ic in hiddenAtLayout)) ic.transitionAlpha = 1f
            if (tracing()) {
                val ts = "id=${System.identityHashCode(ic) % 10000} shown=${ic.isShown} a=${"%.2f".format(ic.alpha)} ta=${"%.1f".format(ic.transitionAlpha)} w=${ic.width} placed=$iconsPlaced ty=${ic.translationY.toInt()} tx=${ic.translationX.toInt()} n=${(ic as? ViewGroup)?.childCount}"
                if (ts != iconTrace) { iconTrace = ts; Hooks.log("lock: tr icons $ts t=${SystemClock.uptimeMillis() % 100000}") }
            }
        }
    }

    /**
     * Falling asleep, the AOD icons appear ~0.5 s in and fade in without a traversal of our window,
     * so the per-frame placement (up under the clock, centred under the player) can miss their first
     * frames. Run it on every vsync for the first 2 s of a sleep (stops early once awake).
     */
    private var iconWatchUntil = 0L
    private val iconWatch = object : android.view.Choreographer.FrameCallback {
        override fun doFrame(t: Long) {
            guard("iconWatch") {
                if (SystemClock.uptimeMillis() > iconWatchUntil || !dozeLook()) return@guard
                placeAodIconsOnly()
                android.view.Choreographer.getInstance().postFrameCallback(this)
            }
        }
    }
    private fun watchAodIcons() {
        val was = SystemClock.uptimeMillis() < iconWatchUntil
        iconWatchUntil = SystemClock.uptimeMillis() + 2000L
        if (!was) android.view.Choreographer.getInstance().postFrameCallback(iconWatch)
    }

    /**
     * Back from the secure camera (or any app shown over the lock screen): Flexiglass keeps the
     * notification rows hidden through the whole UNDEFINED>LOCKSCREEN return (~0.75 s) and then shows
     * them in one frame (stock does the same), so they snapped in after the clock and bar. Now the
     * container is held invisible from the keyguard's return until the rows show, and they then fade
     * and grow in (0.94 -> 1 around the stack's top centre, as on a wake) through transitionAlpha and
     * the animation matrix, which SystemUI doesn't use on that container.
     */
    private var returnArmedAt = 0L
    private var returnFadeAt = 0L
    /** The fade was armed by a wake: fade only (stock's wake already grows the stack in). */
    private var returnIsWake = false
    /** The return / wake fade's share of the notifications' alpha (1 when none), and the stack / player fold's. */
    private var returnK = 1f
    private var foldA = 1f
    private val returnMatrix = android.graphics.Matrix()
    private fun armReturnFade(wake: Boolean = false) {
        if (!config.lockClock && !config.lockNotifSheet) return
        returnArmedAt = SystemClock.uptimeMillis(); returnFadeAt = 0L; returnIsWake = wake
        notifContainerRef?.get()?.let { if (it.transitionAlpha != 0f) it.transitionAlpha = 0f }
        android.view.Choreographer.getInstance().removeFrameCallback(returnTick)
        android.view.Choreographer.getInstance().postFrameCallback(returnTick)
    }
    /**
     * Waking soon after a lock (from home / an app), Android lays the rows out 0.4-0.8 s after the wake and shows
     * them in one frame, well after the clock, bar and wallpaper (7a qa2 w1/fy_0.6: rows pop in 470 ms after the
     * wake). The return fade (held invisible until the rows show, then faded in) now covers every wake with rows
     * attached; when Android shows them at once it's the same ~300 ms fade-in as the wallpaper's.
     */
    private fun armWakeFade() {
        if (returnArmedAt != 0L || stackT.floatValue > 0f) return
        if (notifKids(nsslRef?.get()) <= 0) return
        armReturnFade(wake = true)
    }
    private fun endReturnFade() {
        if (returnArmedAt == 0L) return
        if (tracing()) Hooks.log("lock: tr return fade end (${if (returnFadeAt == 0L) "no rows" else "${SystemClock.uptimeMillis() - returnFadeAt} ms"}) kg=$keyguard doze=$dozing leaving=$leaving")
        returnArmedAt = 0L; returnFadeAt = 0L; returnK = 1f
        android.view.Choreographer.getInstance().removeFrameCallback(returnTick)
        notifContainerRef?.get()?.let { v -> runCatching { v.transitionAlpha = if (stackT.floatValue == 0f && LockPlayer.t.floatValue == 0f) 1f else foldA; v.animationMatrix = null; v.invalidate() } }
    }
    /** Per frame of our overlay while armed: [rows] = notification rows stock shows now. */
    private fun returnFadeFrame(rows: Int) {
        if (returnArmedAt == 0L) return
        if (rows > 0 && returnFadeAt == 0L) { returnFadeAt = SystemClock.uptimeMillis(); if (tracing()) Hooks.log("lock: tr return fade starts ${returnFadeAt - returnArmedAt} ms after the keyguard came back") }
        stepReturnFade()
    }
    private val returnTick = object : android.view.Choreographer.FrameCallback {
        override fun doFrame(t: Long) { guard("returnFade") { if (returnArmedAt != 0L) { stepReturnFade(); if (returnArmedAt != 0L) android.view.Choreographer.getInstance().postFrameCallback(this) } } }
    }
    private fun stepReturnFade() {
        val v = notifContainerRef?.get() ?: return endReturnFade()
        val now = SystemClock.uptimeMillis()
        // Anything else taking over (unlock, shade, bouncer, sleep, the stack / player) or no rows ever: stock again.
        // (A wake's fade runs on through the AOD player's close into the bar: the fold's alpha is multiplied in.)
        if (!keyguard || dozing || leaving || shadeOpen || bouncer || stackT.floatValue > 0f || (LockPlayer.t.floatValue > 0f && !returnIsWake) ||
            (returnFadeAt == 0L && now - returnArmedAt > RETURN_WAIT_MS)) return endReturnFade()
        if (returnFadeAt == 0L) {
            // Rows are counted in frame() (visible, unclipped: stock hides them by clipping during the
            // return); keep our overlay traversing so it looks every frame.
            returnK = 0f
            if (v.transitionAlpha != 0f) v.transitionAlpha = 0f
            overlay?.invalidate()
            return
        }
        val u = ((now - returnFadeAt) / RETURN_FADE_MS).coerceIn(0f, 1f)
        if (u >= 1f) return endReturnFade()
        val e = 1f - (1f - u) * (1f - u) * (1f - u)
        returnK = (u * 1.6f).coerceIn(0f, 1f).let { it * it * (3f - 2f * it) }
        v.transitionAlpha = returnK * (if (LockPlayer.t.floatValue > 0f) foldA else 1f)
        val sc = if (returnIsWake) 1f else 0.94f + 0.06f * e
        val top = rowsTopNow.takeIf { it >= 0f }?.let { y -> v.getLocationOnScreen(locTmp); overlay?.layer?.getLocationOnScreen(locTmp2); y - (locTmp[1] - locTmp2[1]) } ?: 0f
        returnMatrix.reset(); returnMatrix.setScale(sc, sc, v.width / 2f, top)
        v.animationMatrix = android.graphics.Matrix(returnMatrix)
        v.invalidate()
    }
    private val locTmp2 = IntArray(2)
    private const val RETURN_FADE_MS = 320f
    private const val RETURN_WAIT_MS = 2500L

    private fun frame() {
        val o = overlay ?: return
        val l = o.layer
        if (!active) return
        // Keep the stock views hidden (their binders sometimes reset alpha), their background blurs too.
        hidden.keys.forEach { if (it.alpha != 0f) it.alpha = 0f }
        if (blurAlphaField != null) quenched.keys.weakSnapshot().forEach { d -> if ((blurAlpha(d) ?: 0) != 0) d.alpha = 0 }
        // Hidden stock views whose binder made them VISIBLE again over INVISIBLE (Now Playing): keep invisible.
        ambientRef?.get()?.let { a -> if (a in hidden && a.visibility == View.VISIBLE) a.visibility = View.INVISIBLE }
        // A going-away that never went (no keyguard drop, no cancel seen): whole again after 2.5 s.
        if (leaving && keyguard && SystemClock.uptimeMillis() - leaveAt > 2500L) endLeave()
        backdropView?.let { b -> if (b.visibility == View.VISIBLE && !b.wants()) b.sync() }
        maybeChargeAnim()
        val showing = keyguard || dozing
        if (!showing) {
            // Unlocked: the shade and heads-ups are stock (no card material, stock text colours). Pass 9
            // returned before the restyle switch below, so the lock-screen material stayed on after an
            // unlock and the unlocked shade / heads-ups drew the blurred wallpaper (owner, pass 10).
            if (NotifStyle.active) NotifStyle.update(nsslRef?.get(), false)
            // New-notification motion: never in the unlocked shade / heads-ups; what arrives now is "seen".
            NotifSpring.cancelAll(); NotifSpring.markAll(nsslRef?.get(), aodIconsRef?.get() as? ViewGroup)
            return
        }
        scan()
        if (dozeLook()) freshAodIcons()
        l.checkTime()
        // The notification stack: union of the visible rows, and the shelf pill.
        val nssl = nsslRef?.get()
        var top = Float.MAX_VALUE; var bottom = -1f; var left = 0f; var right = 0f; var rows = 0
        var shelf = false
        rowSpans.clear()
        if (nssl != null && nssl.isShown && nssl.alpha > 0.01f) {
            // The stack's real place on screen (its container is translated / moved by Flexiglass during
            // wake, the shade and the bouncer): pass 9 used nssl.top alone, so the dark separators between
            // attached cards could land across a card's top edge ("cut-off top notification", item 5).
            nssl.getLocationOnScreen(locTmp); val nx = locTmp[0].toFloat(); val ny = locTmp[1].toFloat()
            l.getLocationOnScreen(locTmp); val ox = nx - locTmp[0]; val oy = ny - locTmp[1]
            for (i in 0 until nssl.childCount) {
                val v = nssl.getChildAt(i)
                if (v.visibility != View.VISIBLE || v.alpha < 0.01f) continue
                val cls = v.javaClass.name
                val h = Rows.actualHeight(v)
                if (h <= 0) continue
                val t = oy + v.top + v.translationY + Rows.clipTop(v)
                val b = oy + v.top + v.translationY + h - Rows.clipBottom(v)
                if (b - t < 4f) continue
                if (cls.endsWith("NotificationShelf")) {
                    val w = Rows.shelfWidth(v).takeIf { it > 0f } ?: 300f * l.width / 1080f
                    shelfRect.set(ox + v.left + v.translationX, t, ox + v.left + v.translationX + w, b)
                    shelf = true
                } else if (cls.endsWith("ExpandableNotificationRow")) {
                    rows++
                    top = minOf(top, t); bottom = maxOf(bottom, b)
                    if (rowSpans.size < 64) { rowSpans += t; rowSpans += b; rowSpans += v.alpha }
                    left = ox + v.left + v.translationX; right = left + v.width
                }
            }
        }
        rowsTopNow = if (rows > 0) top else -1f
        returnFadeFrame(rows)
        if (!dozing && NotifStyle.active) CardMaterial.recheck(nssl)
        rowsBottomNow = if (rows > 0) maxOf(bottom, if (shelf) shelfRect.bottom else bottom) else -1f
        val kids = notifKids(nssl)
        val stackLive = formCalm() && nssl != null && nssl.isShown && nssl.alpha > 0.5f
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
        // Only on a resting stack: a row sliding in / out or a scaled container (wake, shade, bouncer,
        // new notification spring) has no clean joint to fill.
        val gapsCalm = !inTransition() && SystemClock.uptimeMillis() - wokeAt > 600L && (notifContainerRef?.get()?.let { it.scaleX == 1f && it.scaleY == 1f } != false) && !NotifSpring.busy() && returnArmedAt == 0L
        if (rows > 1 && sheetOn && o.translationZ <= 0f && gapsCalm) {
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
        decideForm(stackLive, rows, kids, aodIcons)
        forceCompact?.let { lastCompact = it }
        if (tracing()) {
            val ic = aodIconsRef?.get() as? ViewGroup
            val vis = ic?.let { g -> (0 until g.childCount).count { g.getChildAt(it).visibility == View.VISIBLE } } ?: -1
            val fs = "kids=$kids rows=$rows live=$stackLive icons=${ic?.isShown}/${"%.2f".format(ic?.alpha ?: -1f)}/${ic?.childCount}/$vis compact=$lastCompact doze=$dozing look=${dozeLook()}"
            if (fs != formTrace) { formTrace = fs; Hooks.log("lock: tr form $fs t=${SystemClock.uptimeMillis() % 100000}") }
        }
        // (Shake of the discs: onScreenDown / onStockShake; stock's buttons don't draw.)
        // AOD notification icons: Flexiglass puts them ~290 px under our (shorter) clock; bring them
        // up to ~60 px under its date line. Both move with the same burn-in offset.
        placeAodIcons(l, aodIcons)
        l.setCompact(lastCompact, animate = !formSnap); formSnap = false
        // On while the lock screen shows, also before any row is visible: it used to switch on in the frame
        // the rows first counted, which is after the stack drew that frame, so waking after a lock from an
        // app / home showed the rows in stock colours (opaque light cards) for one frame.
        NotifStyle.update(nssl, styleOn && (rows > 0 || NotifStyle.active || nssl != null))
        // New notification spring-in: lock screen at rest / settled AOD only.
        val springRest = awakeLockShowing() && LockPlayer.t.floatValue == 0f && stackT.floatValue == 0f && SystemClock.uptimeMillis() - wokeAt > 700L
        val springAod = dozing && SystemClock.uptimeMillis() - dozedAt > 1500L
        if (shadeOpen || bouncer || leaving) NotifSpring.cancelAll()
        NotifSpring.scan(nssl, aodIconsRef?.get() as? ViewGroup, springRest, springAod, config.lockNotifSpring)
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
        if (amb != null && amb !in hidden) {
            // (Now Playing off in our bar: the stock line only gives way while the bar shows media.)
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
            val a = if (barOn && (dozing || chargingLine) || LockPlayer.t.floatValue > 0f) 0f else 1f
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
     * Face / trust unlock: tracked for PING only. The stock entry icon (fingerprint or open padlock)
     * is never shown on the lock screen or AOD: the owner sees the unlock from the notification
     * content (pass 7 revealed the settled padlock; removed in pass 8). The alternate (UDFPS)
     * bouncer's icon lives in its own window and stays stock.
     */
    private var lastAuthCheck = 0L
    @Volatile var authenticated = false; private set
    private fun deviceEntry() {
        val now = SystemClock.uptimeMillis()
        if (now - lastAuthCheck < 120) return
        lastAuthCheck = now
        val km = ctx?.getSystemService(android.app.KeyguardManager::class.java) ?: return
        val auth = keyguard && !dozing && runCatching { !km.isDeviceLocked }.getOrDefault(false)
        if (auth != authenticated) { authenticated = auth; Hooks.log("lock: authenticated=$auth") }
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
            nudgeShove(dir)
            LockTicks.handoff()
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
        // ColorOS (nowbar-1.mp4 21–25 s, 60 fps): while the bud grows toward the camera, the camera
        // leans into it (up to ~20 px at 1080); at the hand-off it is shoved ~25–30 px away within
        // ~110 ms and springs back over ~300 ms. Drag = lean (here); swap = shove (nudgePush).
        if (nudgeAnim?.isRunning != true) {
            val sc = (overlay?.layer?.width?.takeIf { it > 0 } ?: 1080) / 1080f
            val dir = gooDir.intValue
            nudgeSide.intValue = if (dir > 0) 1 else 0
            nudge.floatValue = if (gooFrom.value == null && v > 0f) -dir * NUDGE_LEAN * sc * smoothK(v / GOO_BUD) else 0f
        }
        overlay?.layer?.invalidate()
        androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
    }
    private fun smoothK(x: Float): Float { val t = x.coerceIn(0f, 1f); return t * t * (3f - 2f * t) }
    private var nudgeAnim: android.animation.ValueAnimator? = null
    /** The disc on the bud's side is shoved away at the hand-off and springs back (ColorOS). */
    private fun nudgeShove(dir: Int) {
        val sc = (overlay?.layer?.width?.takeIf { it > 0 } ?: 1080) / 1080f
        nudgeAnim?.cancel()
        val n0 = nudge.floatValue
        val peak = dir * NUDGE_SHOVE * sc
        nudgeSide.intValue = if (dir > 0) 1 else 0
        nudgeAnim = android.animation.ValueAnimator.ofFloat(0f, 1f).apply {
            duration = SHOVE_UP_MS + SHOVE_BACK_MS
            interpolator = android.view.animation.LinearInterpolator()
            addUpdateListener { a -> guard("shove") {
                nudge.floatValue = shoveCurve(a.animatedValue as Float, n0, peak)
                overlay?.layer?.invalidate(); androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
            } }
            start()
        }
    }
    /** Push curve (u = 0..1 over rise + return): ease-out to [peak] in the first ~26 %, cosine back to 0. */
    private fun shoveCurve(u: Float, from: Float, peak: Float): Float {
        val k = SHOVE_UP_MS.toFloat() / (SHOVE_UP_MS + SHOVE_BACK_MS)
        return if (u < k) { val p = u / k; from + (peak - from) * (1f - (1f - p) * (1f - p) * (1f - p)) }
        else { val p = (u - k) / (1f - k); peak * (0.5f + 0.5f * kotlin.math.cos(Math.PI.toFloat() * p)) }
    }
    private var pushAnim: android.animation.ValueAnimator? = null
    /** Both discs give way (outward [px], or inward if negative) and spring back: the capsule appears / goes, the stack lifts. */
    fun discKick(px: Float) {
        val sc = (overlay?.layer?.width?.takeIf { it > 0 } ?: 1080) / 1080f
        pushAnim?.cancel()
        val p0 = discPush.floatValue
        pushAnim = android.animation.ValueAnimator.ofFloat(0f, 1f).apply {
            duration = SHOVE_UP_MS + SHOVE_BACK_MS
            interpolator = android.view.animation.LinearInterpolator()
            addUpdateListener { a -> guard("discKick") {
                discPush.floatValue = shoveCurve(a.animatedValue as Float, p0, px * sc)
                overlay?.layer?.invalidate(); androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
            } }
            start()
        }
    }
    private const val NUDGE_LEAN = 18f
    private const val NUDGE_SHOVE = 27f
    private const val SHOVE_UP_MS = 110L
    private const val SHOVE_BACK_MS = 320L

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
        if (LockTicks.enabled) LockTicks.open() else Island.controller?.haptic(com.omnipixel.hypercapsule.Haptic.Expand)
        applyFold()
        animateStack(1f)
        // The capsule swells and lifts out between the discs: they give way a little and settle.
        discKick(12f)
        update()
    }

    fun collapseStack(animate: Boolean = true): Unit = guard("collapse") {
        if (!stackOpen.value && stackT.floatValue == 0f) return@guard
        val was = stackOpen.value
        if (was) Hooks.log("lock: stack collapse (animate=$animate) from " + Throwable().stackTrace.drop(1).take(4).joinToString(" < ") { it.className.substringAfterLast('.') + "." + it.methodName })
        stackOpen.value = false
        stackCleanClose.value = animate && was && stackT.floatValue >= 0.999f
        if (animate) {
            if (was) { if (LockTicks.enabled) LockTicks.close() else Island.controller?.haptic(com.omnipixel.hypercapsule.Haptic.Collapse) }
            animateStack(0f)
            // The cards land back in the capsule: the discs take the bump.
            if (was) main.postDelayed({ guard("landKick") { if (!stackOpen.value) discKick(8f) } }, (STACK_OUT_MS * stackT.floatValue * 0.7f).toLong())
        }
        else { stackAnim?.cancel(); setStackT(0f) }
        update()
    }

    /**
     * Stack open, a vertical drag anywhere (LockOverlay keeps it from the shade / bouncer): pulling
     * down runs the ColorOS collapse backwards under the finger (cards blur, shrink and sink toward
     * the capsule); [dy] = px down since the drag started.
     */
    fun stackPull(dy: Float): Unit = guard("stackPull") {
        if (!stackOpen.value) return@guard
        stackAnim?.cancel()
        val sc = (overlay?.layer?.width?.takeIf { it > 0 } ?: 1080) / 1080f
        stackCleanClose.value = true
        val k = (dy.coerceAtLeast(0f) / (PULL_RANGE * sc)).coerceIn(0f, 1f)
        // Rubber-banded: the first part follows the finger closely, never fully closes under it.
        setStackT(1f - 0.85f * (1f - (1f - k) * (1f - k)))
    }

    /** Finger lifted after [stackPull]: far / fast enough closes (from where it is), else it springs back open. */
    fun stackPullEnd(dy: Float, vy: Float): Unit = guard("stackPullEnd") {
        if (!stackOpen.value) return@guard
        val sc = (overlay?.layer?.width?.takeIf { it > 0 } ?: 1080) / 1080f
        if (dy > PULL_CLOSE * sc || vy > 900f * sc || dy < -PULL_CLOSE * sc || vy < -1200f * sc) {
            // Up or down: closes (an upward swipe on the open stack never goes on to the bouncer).
            Hooks.log("lock: stack collapse (pull dy=${dy.toInt()} vy=${vy.toInt()})")
            stackOpen.value = false
            stackCleanClose.value = true
            if (LockTicks.enabled) LockTicks.close() else Island.controller?.haptic(com.omnipixel.hypercapsule.Haptic.Collapse)
            animateStack(0f)
            main.postDelayed({ guard("landKick") { if (!stackOpen.value) discKick(8f) } }, (STACK_OUT_MS * stackT.floatValue * 0.7f).toLong())
            update()
        } else animateStack(1f)
    }
    private const val PULL_RANGE = 900f
    private const val PULL_CLOSE = 140f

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
        foldA = 1f - f
        // (Times a wake's row fade-in, see armWakeFade: the player closing into the bar on a wake.)
        val a = foldA * returnK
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
        // The bouncer / shade flags hide us only when no scene transition does (Flexiglass drives both
        // through LOCKSCREEN<->UNDEFINED, see away): the bouncer flag drops only after the return has
        // finished, and waiting for it held the clock back for the whole slide (~500 ms).
        // (Also the screen-off from the unlocked shade, whose shade flag stays up to the end: see shadeSleep.)
        val sceneDriven = away > 0f || shadeSleep || SystemClock.uptimeMillis() - sceneAt < 1500L
        val show = active && (keyguard || dozing) && ((!bouncer && !shadeOpen) || sceneDriven)
        // Off the keyguard the whole overlay is gone (no drawing, no touches over apps).
        // Leaving (unlock): stays until its fade is over, even after the keyguard flag dropped.
        val vis = if (active && (keyguard || dozing || (leaving && !leaveDone))) View.VISIBLE else View.GONE
        // Coming back after being GONE (relock, SystemUI start): no draw stepped the fade while gone,
        // so it held a stale value and the clock faded in late (on AOD over several rare frames). Snap.
        val reappear = vis == View.VISIBLE && o.visibility != View.VISIBLE
        // Back from the shade / bouncer: the scene's own return already faded us in (away); the shade's
        // bouncer flag drops a frame or two later and must not start a second, late 180 ms fade.
        val backFromScene = show && SystemClock.uptimeMillis() - awayBackAt < 1500L
        l.setFade(show, animate = !reappear && !backFromScene)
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
        // The player on AOD (its always-on form) takes no touches: only the awake player is "open" for them.
        val full = stackOpen.value || (LockPlayer.open.value && !dozeLook())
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
        // The discs react to the capsule: pushed out as it springs in, leaning in as it goes.
        if (!dozeLook() && buttonsShown.value) discKick(if (on) 10f else -6f)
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
    /** Card material may draw: the lock screen or AOD only (read live by the background hook). */
    fun cardMaterialOn(): Boolean = active && (keyguard || dozing) && !shadeOpen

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
        overlay?.weather?.condition = cond
    }
    private var weather: Triple<String?, String?, android.graphics.drawable.Drawable?>? = null

    // ---------------------------------------------------------------- time, burn-in

    private fun registerTime(ctx: Context) {
        val f = IntentFilter().apply {
            addAction(Intent.ACTION_TIME_TICK); addAction(Intent.ACTION_TIME_CHANGED); addAction(Intent.ACTION_TIMEZONE_CHANGED)
            addAction(AlarmManager.ACTION_NEXT_ALARM_CLOCK_CHANGED)
        }
        ctx.registerReceiver(object : BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) = guard("tick") { minute() }
        }, f)
    }

    @Volatile private var alarmAnyDay = false
    private var testNotifN = 0
    /** LOCK_DEBUG notiftest / notifclear: post (silent, low-key) / cancel test notifications from SystemUI. */
    private fun testNotif(c: Context, post: Boolean, hun: Boolean = false) {
        val nm = c.getSystemService(android.app.NotificationManager::class.java) ?: return
        if (!post) {
            // (Every test notification still posted, also from before a SystemUI restart reset the counter.)
            runCatching { nm.activeNotifications.filter { it.tag == "omnipixel_test" }.forEach { nm.cancel(it.tag, it.id) } }
            for (i in 1..testNotifN) nm.cancel("omnipixel_test", i); testNotifN = 0; return
        }
        val ch = if (hun) "omnipixel_test_hun" else "omnipixel_test"
        nm.createNotificationChannel(android.app.NotificationChannel(ch, if (hun) "OmniPixel test (heads-up)" else "OmniPixel test",
            if (hun) android.app.NotificationManager.IMPORTANCE_HIGH else android.app.NotificationManager.IMPORTANCE_DEFAULT).apply { setSound(null, null); enableVibration(false) })
        testNotifN++
        nm.notify("omnipixel_test", testNotifN, android.app.Notification.Builder(c, ch).setSmallIcon(android.R.drawable.stat_notify_chat)
            .setContentTitle("OmniPixel test $testNotifN").setContentText("New-notification motion check").setOnlyAlertOnce(true).build())
    }

    /** LOCK_DEBUG notiflive / notiflivedone: a silent ongoing progress notification (island Live Update test). */
    private fun testLive(c: Context, post: Boolean, progress: Int) {
        val nm = c.getSystemService(android.app.NotificationManager::class.java) ?: return
        if (!post) { nm.cancel("omnipixel_live", 1); return }
        nm.createNotificationChannel(android.app.NotificationChannel("omnipixel_test_live", "OmniPixel test (live)",
            android.app.NotificationManager.IMPORTANCE_LOW).apply { setSound(null, null); enableVibration(false) })
        nm.notify("omnipixel_live", 1, android.app.Notification.Builder(c, "omnipixel_test_live").setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("Test download").setContentText("${progress.coerceIn(0, 100)}%").setOngoing(true).setOnlyAlertOnce(true)
            .setProgress(100, progress.coerceIn(0, 100), false).build())
    }

    /** Next alarm (AlarmManager's alarm clock) for the date line: "7:30" when it rings within a day. */
    private fun refreshAlarm() {
        val l = overlay?.layer ?: return
        val c = ctx ?: return
        l.alarmText = if (!active || !config.lockAlarm) null else runCatching {
            val ac = c.getSystemService(AlarmManager::class.java)?.nextAlarmClock ?: return@runCatching null
            val dt = ac.triggerTime - System.currentTimeMillis()
            if (dt < 0 || (dt > 24 * 3600_000L && !alarmAnyDay)) null
            else android.text.format.DateFormat.format(if (android.text.format.DateFormat.is24HourFormat(c)) "H:mm" else "h:mm", ac.triggerTime).toString()
        }.getOrNull()
    }

    private fun minute() {
        refreshAlarm()
        overlay?.layer?.checkTime()
        updateBurnIn()
        scheduleMinute()
        LockPlayer.onMinute()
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
            // Never further than stock's own range (±dimen) whatever the helper returns: nothing of ours can
            // leave the screen (the bar has its own tighter limit, barBurnY; the player's AOD form sits well inside).
            l.burnX = l.burnX.coerceIn(-ox.toFloat().coerceAtLeast(1f), ox.toFloat().coerceAtLeast(1f))
            l.burnY = l.burnY.coerceIn(-oy.toFloat().coerceAtLeast(1f), oy.toFloat().coerceAtLeast(1f))
            l.burnRangeY = oy.toFloat()
            debugBurnY?.let { l.burnY = it }
            burnInfo = "x=${l.burnX} y=${l.burnY} clockY=${l.clockBurnY()} barY=${barBurnMax.floatValue} (dimens $ox/$oy)"
            burnState.value = l.burnX to l.burnY
            l.invalidate()
        }.onFailure { burnInfo = "failed: $it" }
    }
    @Volatile var burnInfo = "none"
    @Volatile private var debugBurnY: Float? = null
    @Volatile private var debugUnlockAnim: Boolean? = null
    private fun unlockAnimOn() = debugUnlockAnim ?: config.lockUnlockAnim
    /**
     * Largest downward burn-in shift the bar can take and stay on screen (its AOD outline sits ~75 px
     * above the bottom edge; stock's y zigzag reaches +131 px, which cut the outline in half). Set by
     * LockLayer from the bar rect each draw; the bar's y burn-in is min(burnY, this).
     */
    val barBurnMax = androidx.compose.runtime.mutableFloatStateOf(Float.MAX_VALUE)
    fun barBurnY(burnY: Float): Float = minOf(burnY, barBurnMax.floatValue)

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
        append(" blurs=").append(blurInfo).append(" quenched=").append(quenched.size)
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
        append(" player=").append(LockPlayer.debug()).append(" flight={").append(com.omnipixel.hypercapsule.AodFlight.debug()).append("}").append(" backdrop=").append(backdropView?.let { "${it.visibility}/${"%.2f".format(it.shownAlpha)}/${it.isAttachedToWindow}" })
        append(" np=").append(NowPlaying.debug())
        append(" vp=").append(visibilityProvider != null).append(" keyErr=").append(com.omnipixel.xposed.LockHooks.keyErr)
        append(" filter=").append(filterLog.entries.joinToString { "${it.key}:${it.value}" })
        append(" clock=").append(overlay?.layer?.clockState).append(" away=").append(away).append(" leaving=").append(leaving).append(" draws=").append(overlay?.layer?.draws).append(" dozeDraws=").append(overlay?.layer?.dozeDraws)
        append(" chargeAnims=").append(chargeAnims)
        append(" dtap=").append(dtapInfo).append(" alarm=").append(overlay?.layer?.alarmText).append(" wx=").append(overlay?.weather?.debug())
        append(" failures=").append(failures).append(" guard=").append(LockGuard.info)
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
    fun barShowScale(v: Float) = (0.9f + 0.1f * SpringCurve.open(v)) * chargeSwell()

    // ---- plug-in charging animation (pass 9 extras)
    /** 0..1 over [CHARGE_ANIM_MS] after a plug-in on the awake lock screen (0 = none running). */
    val chargePulse = androidx.compose.runtime.mutableFloatStateOf(0f)
    private var chargeAnim: android.animation.ValueAnimator? = null
    @Volatile private var plugPendingAt = 0L
    @Volatile var chargeAnims = 0; private set
    private const val CHARGE_ANIM_MS = 1600L
    /** Bar swell: a spring bump to ~x1.12 in ~200 ms, settling by ~720 ms. */
    fun chargeSwell(): Float {
        val p = chargePulse.floatValue
        if (p <= 0f || p >= 0.45f) return 1f
        val x = p / 0.45f
        return 1f + 0.12f * (kotlin.math.sin(x * Math.PI.toFloat()) * kotlin.math.exp(-2.2f * x)) / 0.43f
    }
    /** Plugged in (Charging): play once the awake lock screen shows (the plug-in usually wakes it). */
    fun onPlugged() { plugPendingAt = SystemClock.uptimeMillis(); overlay?.layer?.invalidate() }
    private fun maybeChargeAnim() {
        val at = plugPendingAt
        if (at == 0L) return
        if (SystemClock.uptimeMillis() - at > 4000L) { plugPendingAt = 0L; return }
        if (!config.lockChargeAnim || !config.lockBar || !awakeLockShowing() || stackOpen.value || LockPlayer.open.value) {
            if (tracing()) Hooks.log("lock: tr charge anim waits: anim=${config.lockChargeAnim} bar=${config.lockBar} awake=${awakeLockShowing()} stack=${stackOpen.value} player=${LockPlayer.open.value}")
            return
        }
        plugPendingAt = 0L
        chargeAnims++
        Hooks.log("lock: charging animation")
        LockTicks.charge()
        chargeAnim?.cancel()
        chargeAnim = android.animation.ValueAnimator.ofFloat(0f, 1f).apply {
            duration = CHARGE_ANIM_MS
            interpolator = android.view.animation.LinearInterpolator()
            addUpdateListener { a -> guard("chargeAnim") {
                chargePulse.floatValue = if (a.animatedFraction >= 1f) 0f else a.animatedValue as Float
                overlay?.layer?.invalidate(); androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
            } }
            start()
        }
    }
    fun barShowAlpha(v: Float) = (v * 1.6f).coerceIn(0f, 1f)
}

/** Something the bar shows. */
sealed class BarItem(val id: String) {
    class Act(val a: LiveActivity) : BarItem(a.id)
    class Charge(val level: Int, val fast: Boolean, val full: Boolean, val watts: Float?, val etaMs: Long, val paused: Boolean = false) : BarItem("charging")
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

    fun setPlaying(on: Boolean) { val s = session ?: return; playing = on; state(s) }

    private fun meta(s: android.media.session.MediaSession) {
        val bmp = android.graphics.Bitmap.createBitmap(512, 512, android.graphics.Bitmap.Config.ARGB_8888)
        val cv = android.graphics.Canvas(bmp)
        val cols = listOf(Triple(0xFFE0567A.toInt(), 0xFF3B4FD8.toInt(), 0xFFFF9A62.toInt()), Triple(0xFF2FB58A.toInt(), 0xFF1D3F8F.toInt(), 0xFFE8C547.toInt()))[track % 2]
        cv.drawPaint(android.graphics.Paint().apply { shader = android.graphics.LinearGradient(0f, 0f, 512f, 512f, cols.first, cols.second, android.graphics.Shader.TileMode.CLAMP) })
        cv.drawCircle(150f, 150f, 130f, android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply { shader = android.graphics.RadialGradient(150f, 150f, 130f, cols.third, cols.third and 0x00FFFFFF, android.graphics.Shader.TileMode.CLAMP) })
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
