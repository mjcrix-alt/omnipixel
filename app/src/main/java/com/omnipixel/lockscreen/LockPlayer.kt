package com.omnipixel.lockscreen

import android.animation.ValueAnimator
import android.os.SystemClock
import android.view.animation.LinearInterpolator
import android.view.animation.PathInterpolator
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.MusicNote
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.SkipNext
import androidx.compose.material.icons.rounded.SkipPrevious
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlurEffect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.TileMode
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import com.omnipixel.hypercapsule.AodFlight
import com.omnipixel.hypercapsule.Expressive
import com.omnipixel.hypercapsule.Glyph
import com.omnipixel.hypercapsule.GlyphButton
import com.omnipixel.hypercapsule.Haptic
import com.omnipixel.hypercapsule.Island
import com.omnipixel.hypercapsule.IslandController
import com.omnipixel.hypercapsule.LiveActivity
import com.omnipixel.hypercapsule.MediaState
import com.omnipixel.hypercapsule.outputIcon
import com.omnipixel.xposed.Hooks
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

/**
 * Touch & hold music in the bar -> the full lock-screen player (pass 9 redesign, ColorOS layout,
 * nowbar.md §3; approved mockup reference/mockups/aod-player.html).
 *
 * Screen on: the wallpaper is replaced by a soft field of the cover's own colours ([PlayerArt],
 * drawn by [PlayerBackdrop] under the Compose lock screen), the date line and a small centred
 * xMorph clock on top ([LockLayer]), a big rounded cover, a frosted controls card (title, artist,
 * seek, times, previous / play-pause / next, output). Open: the date fades first, the clock
 * shrinks to the centre, the field cross-fades in, the cover grows out of the bar's thumbnail with
 * a slight overshoot while the card unfolds (both blurred -> sharp). Close is the reverse; swipe
 * down follows the finger; back / tap outside close.
 *
 * Always-on ("Option B · colour glow"): the screen turning off with the player open keeps it in a
 * dim form: black, clock + date in the AOD outline style, a soft low-brightness glow of the cover's
 * colours where the cover was (no art pixels), the title / artist in grey and a faint 2 dp progress
 * line, all moving with the stock burn-in offset. Paused for [pauseTimeoutMs] (10 min) or the
 * session gone: back to the normal AOD at the next minute update. Waking springs the full player back.
 *
 * Main thread only; everything wrapped by LockScreen.guard.
 */
object LockPlayer {
    val open = mutableStateOf(false)
    /** 0..1, linear in time (550 ms open, 450 ms close); phases are cut out of it. */
    val t = mutableFloatStateOf(0f)
    val act = mutableStateOf<LiveActivity?>(null)
    /** Always-on form: 0 = screen-on player, 1 = the AOD form (linear in time; see [aodK]). */
    val dz = mutableFloatStateOf(0f)
    /** The running / last [dz] change is a wake (the cover springs back) rather than a sleep. */
    @Volatile var waking = false; private set
    /** [dz] when the running wake began (1 = from the settled AOD form; less = woken part-way into a sleep). */
    @Volatile private var wakeFromD = 1f
    /** Woken part-way into a sleep the player itself opened (the art was still lifting out of the bar). */
    fun partialWake(): Boolean = waking && autoAodWake && wakeFromD < 0.999f
    @Volatile private var autoAodWake = false
    /** The sleep curve's value where the running wake began (see [aodK]). */
    fun sleepKAtWake(sF: Float, sL: Float): Float = SLEEP_EASE.getInterpolation(phase(wakeFromD, sF, sL))
    /** [t] when the running wake began. */
    @Volatile var tAtWake = 1f; private set
    /** Bumped on each minute update while on AOD: the progress line is redrawn then (and only then). */
    val tick = mutableLongStateOf(0L)
    @Volatile private var mediaId: String? = null
    private var anim: ValueAnimator? = null
    private var dzAnim: ValueAnimator? = null
    const val OPEN_MS = 550L
    const val CLOSE_MS = 450L
    const val SLEEP_MS = 520L
    const val WAKE_MS = 560L
    /** t at which the art lifts off the bar's thumbnail (until then it covers the thumbnail exactly). */
    const val LIFT = 0.2f
    /** The media has left the bar: only once the art lifted off its thumbnail (opening), back at once (closing). */
    @Volatile private var lifted = false
    /**
     * This close started from the fully open player: its phases decelerate into the closed state
     * (time-reversed open curves would end at full speed, i.e. snap into the bar). An interrupted
     * open reverses on the open curves instead, so nothing jumps.
     */
    val cleanClose = mutableStateOf(false)

    /** Paused this long (or the session gone) on AOD: back to the normal AOD. LOCK_DEBUG `playertimeout` shortens it. */
    @Volatile var pauseTimeoutMs = 10 * 60_000L
    /** elapsedRealtime when playback was seen paused (0 = playing). */
    @Volatile private var pausedAt = 0L
    @Volatile var lastRevert = "none"; private set
    /** The open player holds a paused media that left the island's list (see onItems). */
    @Volatile private var kept = false

    /** The player's media leaves the bar while the player is open. */
    fun isOpenFor(a: LiveActivity) = lifted && a.id == mediaId

    private fun art(a: LiveActivity?) = (a?.leading as? Glyph.Picture)?.bitmap

    fun tryOpen(item: BarItem): Boolean {
        var ok = false
        LockScreen.guard("playerOpen") {
            val a = (item as? BarItem.Act)?.a ?: run { Hooks.log("lock: player not opened: ${item.javaClass.simpleName} is no activity"); return@guard }
            if (!LockScreen.config.lockPlayer || a.media == null || !LockScreen.keyguard || LockScreen.dozing || open.value) {
                Hooks.log("lock: player not opened: setting=${LockScreen.config.lockPlayer} media=${a.media != null} keyguard=${LockScreen.keyguard} dozing=${LockScreen.dozing} open=${open.value}")
                return@guard
            }
            LockScreen.collapseStack(animate = false)
            mediaId = a.id; act.value = a
            PlayerArt.show(art(a), animate = false)
            dzAnim?.cancel(); dz.floatValue = 0f; waking = false
            pausedAt = if (a.media?.playing == false) SystemClock.elapsedRealtime() else 0L
            lifted = false; cleanClose.value = false
            autoAod = false; fromIsland.value = false
            open.value = true
            if (LockTicks.enabled) LockTicks.open() else Island.controller?.haptic(Haptic.Long)
            animate(1f)
            LockScreen.onItemsChanged()
            ok = true
        }
        return ok
    }

    fun close(animate: Boolean = true): Unit = LockScreen.guard("playerClose") {
        if (!open.value && t.floatValue == 0f) return@guard
        val was = open.value
        open.value = false
        lifted = false
        cleanClose.value = animate && was && t.floatValue >= 0.999f
        val id = mediaId
        if (animate && was && dz.floatValue == 0f) LockTicks.close()
        if (animate && was) animate(0f) else { anim?.cancel(); setT(0f); finish() }
        LockScreen.onItemsChanged()
        // The art sinks back into the bar's thumbnail: the bar must show the media again.
        if (animate && was && id != null) LockScreen.focusBar(id)
    }

    private fun finish() {
        mediaId = null; act.value = null; kept = false; autoAod = false
        islandWake = false
        resetGlowOut()
        if (fromIsland.value) { fromIsland.value = false; AodFlight.abort("player closed") }
        // dz stays where it is (an AOD revert ends at 1): resetting it here let the cover draw opaque at the
        // bar's thumbnail for the last frame before the layer went. tryOpen resets it.
        dzAnim?.cancel()
        LockScreen.layer()?.invalidate()
    }

    /** The bar's activities changed: follow the media (new track, state), close if it went away. */
    fun onItems(acts: List<LiveActivity>) {
        // Work the colours of any music out ahead of time: the field is ready when the player opens.
        if (LockScreen.config.lockPlayer) acts.forEach { if (it.media != null) PlayerArt.prefetch(art(it)) }
        val id = mediaId ?: return
        val a = acts.firstOrNull { it.id == id }
        // The media ended: close the way a tap does (an animation already closing just runs on). On
        // AOD this is the revert to the normal AOD layout.
        if (a?.media == null) {
            // A paused session leaves the island's list after its grace (~1 min) though it still exists:
            // the open player keeps it (frozen) until the pause timeout (onMinute / below). Gone while
            // playing = the session really ended.
            val last = act.value
            if (open.value && a == null && last?.media?.playing == false && pausedAt != 0L) {
                if (!kept) { kept = true; Hooks.log("lock: player keeps the paused media (left the island list)") }
                if (SystemClock.elapsedRealtime() - pausedAt < pauseTimeoutMs) return
            }
            if (open.value) { lastRevert = if (dz.floatValue > 0f) "session ended (aod)" else "session ended"; Hooks.log("lock: player close ($lastRevert)"); close(animate = true) }
            return
        }
        kept = false
        act.value = a
        val playing = a.media.playing
        if (!playing && pausedAt == 0L) pausedAt = SystemClock.elapsedRealtime() else if (playing) pausedAt = 0L
        if (open.value) PlayerArt.show(art(a), animate = true)
    }

    // ---------------------------------------------------------------- always-on

    /** The screen is going off (sleep transition started / dozing). The open player keeps going, in its AOD form. */
    fun sleep(): Unit = LockScreen.guard("playerSleep") {
        if (!open.value) {
            if (t.floatValue > 0f) close(animate = false)
            // Music playing in the bar (player not open): the screen going off shows it the same way
            // as the open player's AOD (owner): the art lifts out of the bar as the screen dims.
            if (!openForAod()) return@guard
        }
        // Still opening: land at once (the AOD form is drawn from the open layout). Opened by the sleep
        // itself: the lift runs with the dimming.
        if (t.floatValue < 1f && !autoAod) { anim?.cancel(); setT(1f) }
        if (!waking && (dz.floatValue >= 1f || dzAnim?.isRunning == true)) return@guard
        waking = false
        startGlowGate()
        animateDz(1f, SLEEP_MS)
        Hooks.log("lock: player -> aod form")
    }

    /** No open / close / sleep animation of the player running (the AOD panel switch waits for this). */
    fun settled(): Boolean = anim?.isRunning != true && dzAnim?.isRunning != true

    /** Opened by the screen going off (the player wasn't open): waking puts the music back in the bar. */
    @Volatile var autoAod = false; private set

    private fun openForAod(): Boolean {
        val c = LockScreen.config
        // Locked from an app / home with music in the island: the island flies into the player (AodFlight).
        val plan = AodFlight.current()
        val a = (if (plan != null) islandActivity(plan.id) else null)
            ?: (LockScreen.items.value.getOrNull(LockScreen.barIndex.value) as? BarItem.Act)?.a ?: return false
        val island = plan != null && a.id == plan.id
        Hooks.log("lock: player sleep: island plan=${plan?.id?.take(40) ?: "none (${AodFlight.last})"} -> ${if (island) "island mode" else "bar"}")
        // Music in the bar: only playing music. From the island: what it showed (paused too: it was on screen).
        if (!c.lockPlayer || a.media == null || (!island && a.media.playing != true) || !LockScreen.keyguard) return false
        LockScreen.collapseStack(animate = false)
        mediaId = a.id; act.value = a
        PlayerArt.show(art(a), animate = false)
        dzAnim?.cancel(); dz.floatValue = 0f; waking = false
        pausedAt = if (a.media.playing) 0L else SystemClock.elapsedRealtime()
        lifted = false; cleanClose.value = false
        autoAod = true
        fromIsland.value = island; islandWake = false
        open.value = true
        // From the island: no lift out of the bar (the island's art is the one that moves); the player is
        // laid out open at once and only its AOD form (text, line) fades in around the arriving art.
        if (island) { anim?.cancel(); setT(1f) } else animate(1f)
        LockScreen.onItemsChanged()
        Hooks.log("lock: player opened for the aod (${if (island) "island flight" else "music in the bar"})")
        return true
    }

    /** The island's activity [id] as the bar knows it (or the island's own copy). */
    private fun islandActivity(id: String): LiveActivity? =
        LockScreen.items.value.firstNotNullOfOrNull { (it as? BarItem.Act)?.a?.takeIf { a -> a.id == id } }
            ?: Island.controller?.liveById(id)

    /**
     * Opened for the AOD by the island flying into it (AodFlight): the player's own cover, field and the
     * text's first half of the sleep stay hidden; the island draws the art. Cleared by a wake / close.
     */
    val fromIsland = mutableStateOf(false)

    /** The island going away for a lock while showing [a]: will the AOD player take it (AodFlight.accept)? */
    fun acceptIsland(a: LiveActivity): Boolean {
        var ok = false
        acceptWhyNot = "error"
        LockScreen.guard("playerAcceptIsland") {
            val c = LockScreen.config
            acceptWhyNot = when {
                !LockScreen.active -> "lock screen off"
                !c.lockPlayer -> "lock player setting off"
                a.media == null -> "not media"
                art(a) == null -> "no album art"
                !aodEnabled() -> "always-on display off"
                // Already open on the lock screen by hand (can't really happen from an unlocked phone): leave it.
                open.value && !autoAod -> "player already open by hand"
                else -> null
            } ?: run {
                if (open.value && autoAod && !fromIsland.value) {
                    // The sleep came first and the art already started out of the bar: the island takes over
                    // while that has barely begun (else the bar's lift runs on and the island tucks as before).
                    if (mediaId != a.id || t.floatValue > 0.35f || dz.floatValue > 0.3f)
                        return@run "player already lifting from the bar (id=${mediaId == a.id} t=${"%.2f".format(t.floatValue)} dz=${"%.2f".format(dz.floatValue)})"
                    anim?.cancel(); setT(1f); fromIsland.value = true
                    Hooks.log("lock: player aod from the bar -> island flight")
                }
                null
            }
            ok = acceptWhyNot == null
        }
        Hooks.log("lock: island offer ${a.id.take(40)}: ${if (ok) "accepted" else "declined: $acceptWhyNot"}")
        return ok
    }

    /** Why the last [acceptIsland] said no (null = it accepted). */
    @Volatile var acceptWhyNot: String? = null; private set

    private fun aodEnabled(): Boolean = runCatching {
        android.provider.Settings.Secure.getInt(LockScreen.context()?.contentResolver, "doze_always_on", 1) != 0
    }.getOrDefault(true)

    /** The island's art circle target on AOD: where the glow is (screen px): centre x, centre y, diameter. */
    fun aodArtTarget(): FloatArray? {
        val l = LockScreen.layer() ?: return null
        val sc = LockScreen.screenW.value / 1080f
        return floatArrayOf(LockScreen.screenW.value / 2f + l.burnX, GLOW_CY * sc + l.burnY, COVER_S * 0.4f * sc)
    }

    /** Woken while the island's art was waiting at the AOD circle: the cover starts as that circle. */
    @Volatile var islandWake = false; private set

    /** Island mode (still asleep): the player's own cover / field don't draw; the island's art is the one shown. */
    fun islandHides(): Boolean = fromIsland.value && !waking && !AodFlight.failed

    /** Island mode: the AOD text / line fade in around the arriving art (second half of the sleep). */
    fun islandTextIn(): Float = if (fromIsland.value && !waking) phase(dz.floatValue, 0.45f, 0.55f) else 1f

    /** The screen woke: the AOD form springs back to the full player. */
    fun wake(): Unit = LockScreen.guard("playerWake") {
        // Woken while the island's art waits at the circle: the cover takes over from it in place (round,
        // sharp, opaque at once) and springs back from there.
        // (Once per wake: the transition and the shade state both call this.)
        if (fromIsland.value && !waking) { islandWake = AodFlight.holding; AodFlight.abort("wake", handBack = islandWake) }
        if (autoAod && open.value) {
            // Back to the normal lock screen: the art sinks into the bar's thumbnail while the AOD form brightens.
            autoAod = false
            waking = true; wakeFromD = dz.floatValue.coerceIn(0.001f, 1f); autoAodWake = true; tAtWake = t.floatValue.coerceAtLeast(0.001f)
            animateDz(0f, WAKE_MS)
            close(animate = true)
            Hooks.log("lock: player aod -> bar (opened by the sleep)")
            return@guard
        }
        if (!open.value || dz.floatValue <= 0f || (waking && dzAnim?.isRunning == true)) return@guard
        waking = true; wakeFromD = dz.floatValue.coerceIn(0.001f, 1f); autoAodWake = false
        animateDz(0f, WAKE_MS)
        Hooks.log("lock: player aod -> screen on")
    }

    private fun animateDz(to: Float, ms: Long) {
        dzAnim?.cancel()
        val from = dz.floatValue
        dzAnim = ValueAnimator.ofFloat(from, to).apply {
            duration = (ms * kotlin.math.abs(to - from)).toLong().coerceAtLeast(1L)
            interpolator = LinearInterpolator()
            addUpdateListener { v -> LockScreen.guard("playerDz") { setDz(v.animatedValue as Float) } }
            start()
        }
    }

    private fun setDz(v: Float) {
        dz.floatValue = v
        LockScreen.layer()?.invalidate()
        LockScreen.backdrop()?.sync()
        androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
    }

    /** Minute update (TIME_TICK / our AOD alarm): the progress line moves; a long pause reverts to the normal AOD. */
    fun onMinute(): Unit = LockScreen.guard("playerMinute") {
        if (!open.value || dz.floatValue < 0.999f || !LockScreen.dozing) return@guard
        tick.longValue = SystemClock.elapsedRealtime()
        val p = pausedAt
        if (p != 0L && SystemClock.elapsedRealtime() - p >= pauseTimeoutMs) {
            lastRevert = "paused ${(SystemClock.elapsedRealtime() - p) / 1000}s"
            Hooks.log("lock: player aod revert ($lastRevert, timeout ${pauseTimeoutMs / 1000}s)")
            close(animate = true)
        }
        androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
    }

    /**
     * Progress of the AOD morph for one element, 0 = screen-on look, 1 = AOD look. Sleeping, the
     * element runs over [sF]..[sF]+[sL] of the sleep (decelerating); waking over [wF]..[wF]+[wL]
     * of the wake, with a small overshoot past the screen-on look when [spring].
     */
    fun aodK(sF: Float, sL: Float, wF: Float, wL: Float, spring: Boolean = false): Float {
        val d = dz.floatValue
        if (d <= 0f) return 0f
        if (d >= 1f) return 1f
        if (!waking) return SLEEP_EASE.getInterpolation(phase(d, sF, sL))
        // Woken part-way into a sleep (dz < 1): the wake runs from where the sleep got to. It used to map the
        // remaining dz straight onto the wake's curve, so every element jumped at the wake's first frame (a
        // quick re-wake: the faded, shrunken cover popped back opaque and full size mid-screen, then sank).
        val d0 = wakeFromD
        val from = if (d0 >= 0.999f) 1f else SLEEP_EASE.getInterpolation(phase(d0, sF, sL))
        val p = phase(1f - d / d0, wF, wL)
        return from * (1f - (if (spring) SpringCurve.open(p) else WAKE_EASE.getInterpolation(p)))
    }

    /** Field (screen-on background) opacity over the wallpaper: fades in with the open, out with the close. */
    fun fieldAlpha(): Float {
        val tt = t.floatValue
        if (tt <= 0f || islandHides()) return 0f
        val p = phase(tt, 0.16f, 0.44f)
        return p * p * (3f - 2f * p)
    }

    /**
     * Sleep / wake: the field darkens to black in place (and brightens back) instead of fading, so the
     * wallpaper never shows through while the stock dim runs slower than ours.
     */
    fun fieldDark(): Float = aodK(0f, 0.85f, 0f, 0.6f).coerceIn(0f, 1f)

    /** AOD glow opacity (0..1 of its own peak): in with the sleep, out with the wake / revert. */
    fun glowAlpha(): Float = aodK(0.15f, 0.85f, 0f, 0.5f) * phase(t.floatValue, 0.3f, 0.6f) * glowGate * glowOut

    /**
     * Wake (qa3, owner 10 Pro: "with the music player circle on the aod it flickers when the animation for waking the
     * screen starts"). The display leaves doze (panel LP_DOZE -> NBM, brightness up) ~50-100 ms after the power key,
     * before the AOD>LOCKSCREEN transition starts our wake: the dim glow sat on screen through that switch, stepped
     * (the low-power mode maps dim colours differently, see [glowGate]) and only then faded. It is now let go at the
     * earliest wake signal ([earlyWake]), so it is gone before the panel switches. Driven by the wake signal, not
     * by frames, so the same at 60, 90 or 120 Hz.
     */
    @Volatile var glowOut = 1f; private set
    private var glowOutAnim: ValueAnimator? = null
    private fun resetGlowOut() { glowOutAnim?.cancel(); glowOutAnim = null; glowOut = 1f; gateHandler.removeCallbacks(glowOutUndo) }
    /** A started wake that never reached the lock screen (still dozing 1.5 s later): the glow comes back. */
    private val glowOutUndo = Runnable {
        LockScreen.guard("glowOutUndo") {
            if (!LockScreen.dozing || waking || glowOut >= 1f) return@guard
            Hooks.log("lock: player early wake undone (still dozing)")
            glowOutAnim?.cancel()
            glowOutAnim = ValueAnimator.ofFloat(glowOut, 1f).apply {
                duration = 400L
                addUpdateListener { v -> LockScreen.guard("glowOutAnim") { glowOut = v.animatedValue as Float; LockScreen.layer()?.invalidate() } }
                start()
            }
        }
    }

    /** The earliest wake signal (LockScreen.onStartedWakingUp), before the display leaves doze: the glow goes. */
    fun earlyWake(src: String): Unit = LockScreen.guard("playerEarlyWake") {
        if (!open.value || dz.floatValue <= 0f || waking || glowOut < 1f) return@guard
        val g = glowAlpha()
        // At once, not faded: the display sits in DOZE_SUSPEND (frames are not shown) until it leaves doze 20-70 ms
        // later, so the first frame it shows awake has no glow, however soon that comes (7a: ON 19 ms after this).
        glowOutAnim?.cancel(); glowOutAnim = null
        glowOut = 0f
        LockScreen.layer()?.invalidate()
        gateHandler.removeCallbacks(glowOutUndo); gateHandler.postDelayed(glowOutUndo, 1500L)
        Hooks.log("lock: player early wake ($src): glow ${"%.2f".format(g)} -> 0")
    }

    /**
     * A fresh lock leaves the panel's LP_DOZE switch at stock's ~4 s (LockHooks): while it is still to come and the
     * glow is held back for it, when it is due (uptime ms), else 0. The island's flying art is gone by then.
     */
    fun panelSwitchPendingAt(): Long {
        val at = LockScreen.panelSwitchAt
        return if (glowGate < 1f && gateAnim == null && at > SystemClock.uptimeMillis() && at > gateStartedAt) at else 0L
    }

    /**
     * Panel doze-mode gate (pass 11, owner: the bubble "flickers" as the screen goes to AOD). ~4 s after the
     * power key DozeService puts the panel from its normal mode into LP_DOZE ("SetPixelPowerMode NBM ->
     * LP_DOZE"); a dim colour gradient visibly jumps there while stock's white AOD text barely changes.
     * Screen recordings can't see the panel mode (they were clean), so this is a mitigation: while asleep
     * the glow holds a flat, low level until the display reports DOZE / DOZE_SUSPEND, then fades to its
     * normal level over 600 ms, so its level never changes across the mode switch itself.
     */
    @Volatile var glowGate = 1f; private set
    private const val GATE_MIN = 0f
    private const val GATE_ON = true
    private var gateAnim: ValueAnimator? = null
    private var gateUntil = 0L
    @Volatile private var gateStartedAt = 0L
    private val gatePoll = object : Runnable {
        override fun run() {
            LockScreen.guard("glowGate") {
                if (!LockScreen.dozing && !LockScreen.dozeLook()) return@guard
                val st = runCatching { (LockScreen.context()?.getSystemService(android.hardware.display.DisplayManager::class.java))?.getDisplay(0)?.state }.getOrNull()
                val dozeMode = st == android.view.Display.STATE_DOZE || st == android.view.Display.STATE_DOZE_SUSPEND
                // A fresh lock (from home / an app, e.g. the island's AOD flight) keeps stock's ~4 s panel switch: the
                // glow waits for it too (qa3: it came in at the 1.5 s timeout, so the switch stepped it on screen).
                val sw = LockScreen.panelSwitchAt.takeIf { it > gateStartedAt } ?: 0L
                val until = maxOf(gateUntil, if (sw > 0L) sw + 1_000L else 0L)
                if (dozeMode || SystemClock.uptimeMillis() > until) {
                    Hooks.log("lock: player glow gate -> panel ${if (dozeMode) "doze ($st)" else "timeout"} ${SystemClock.uptimeMillis() - gateStartedAt} ms after the sleep${if (sw > 0L) " (switch due at +${sw - gateStartedAt} ms)" else ""}")
                    gateAnim?.cancel()
                    gateAnim = ValueAnimator.ofFloat(glowGate, 1f).apply {
                        startDelay = if (dozeMode) 120L else 0L
                        duration = 600L; interpolator = android.view.animation.AccelerateDecelerateInterpolator()
                        addUpdateListener { v -> LockScreen.guard("glowGateAnim") { glowGate = v.animatedValue as Float; LockScreen.layer()?.invalidate() } }
                        start()
                    }
                } else gateHandler.postDelayed(this, 50L)
            }
        }
    }
    private val gateHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private fun startGlowGate() {
        gateAnim?.cancel(); gateAnim = null; gateHandler.removeCallbacks(gatePoll)
        resetGlowOut()
        gateStartedAt = SystemClock.uptimeMillis()
        // Owner (2026-12-01): a 30 % bubble that brightened ~4 s later read as a bug, and switching the
        // panel mode mid-fade flickered half the screen. Now the screen goes fully black first, the
        // panel switches to LP_DOZE ~0.65 s in (LockHooks.DOZE_ENTER_MS), and only then does the glow
        // fade in from nothing to its final level: nothing dim is on screen at the switch.
        if (!GATE_ON) { glowGate = 1f; return }
        glowGate = GATE_MIN
        gateUntil = SystemClock.uptimeMillis() + 1_500L
        gateHandler.postDelayed(gatePoll, 200L)
    }

    // ---------------------------------------------------------------- pull to close

    /** Vertical drag on the open player ([dy] px down since it started): t follows the finger (rubber band). */
    fun pull(dy: Float): Unit = LockScreen.guard("playerPull") {
        if (!open.value || dz.floatValue > 0f) return@guard
        anim?.cancel()
        val sc = LockScreen.screenW.value / 1080f
        cleanClose.value = true
        val k = (dy.coerceAtLeast(0f) / (PULL_RANGE * sc)).coerceIn(0f, 1f)
        setT(1f - 0.85f * (1f - (1f - k) * (1f - k)))
        // Pulled past halfway: the media is back in the bar, so the shrinking cover hovers over its own
        // thumbnail (setT lifts it out again if the finger goes back up).
        if (lifted && t.floatValue < 0.5f) { lifted = false; LockScreen.onItemsChanged(); mediaId?.let { LockScreen.focusBar(it) } }
    }

    /** Finger lifted after [pull]: far / fast enough closes from where it is (up or down), else springs back open. */
    fun pullEnd(dy: Float, vy: Float): Unit = LockScreen.guard("playerPullEnd") {
        if (!open.value) return@guard
        val sc = LockScreen.screenW.value / 1080f
        if (dy > PULL_CLOSE * sc || vy > 900f * sc || dy < -PULL_CLOSE * sc || vy < -1200f * sc) {
            Hooks.log("lock: player close (pull dy=${dy.toInt()} vy=${vy.toInt()})")
            val id = mediaId
            open.value = false; lifted = false; cleanClose.value = true
            if (LockTicks.enabled) LockTicks.close() else Island.controller?.haptic(Haptic.Collapse)
            animate(0f)
            LockScreen.onItemsChanged()
            if (id != null) LockScreen.focusBar(id)
        } else { cleanClose.value = false; animate(1f) }
    }
    private fun pulling() = cleanClose.value && open.value && anim?.isRunning != true
    private const val PULL_RANGE = 900f
    private const val PULL_CLOSE = 140f

    private fun animate(to: Float) {
        anim?.cancel()
        val from = t.floatValue
        val ms = if (to > from) OPEN_MS else CLOSE_MS
        anim = ValueAnimator.ofFloat(from, to).apply {
            duration = (ms * kotlin.math.abs(to - from)).toLong().coerceAtLeast(1L)
            interpolator = LinearInterpolator()
            addUpdateListener { v -> LockScreen.guard("playerAnim") {
                setT(v.animatedValue as Float)
                if (to == 0f && v.animatedFraction >= 1f) finish()
            } }
            start()
        }
    }

    private fun setT(v: Float) {
        t.floatValue = v
        if (open.value && !lifted && v >= (if (pulling()) 0.55f else LIFT)) { lifted = true; LockScreen.onItemsChanged() }
        LockScreen.layer()?.let { it.playerT = v; it.playerClosing = cleanClose.value; it.invalidate() }
        LockScreen.backdrop()?.sync()
        LockScreen.applyFold()
        androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
    }

    /** LOCK_DEBUG `playertimeout` (ms; 0 = back to 10 min): the AOD revert can be tested in a minute or two. */
    fun debugTimeout(ms: Long) { pauseTimeoutMs = if (ms > 0) ms else 10 * 60_000L; Hooks.log("lock: player pause timeout ${pauseTimeoutMs / 1000}s") }

    fun debug() = "open=${open.value} t=${"%.2f".format(t.floatValue)} dz=${"%.2f".format(dz.floatValue)}${if (waking) "w" else ""} id=${mediaId != null}${if (kept) " kept" else ""} " +
        "paused=${if (pausedAt == 0L) "no" else "${(SystemClock.elapsedRealtime() - pausedAt) / 1000}s"} timeout=${pauseTimeoutMs / 1000}s revert=$lastRevert art=${PlayerArt.debug()} field=${"%.2f".format(fieldAlpha())}"

    private val SLEEP_EASE = PathInterpolator(0.4f, 0f, 0.2f, 1f)
    private val WAKE_EASE = PathInterpolator(0.2f, 0f, 0f, 1f)

    // ---------------------------------------------------------------- geometry (px at 1080 x 2410; mockup px x 3)

    /** Cover: 762 px square, top 786, radius 54. */
    const val COVER_X = 159f; const val COVER_Y = 786f; const val COVER_S = 762f; const val COVER_R = 54f
    /** AOD glow: centred at y 990 (where the cover was), 690 px across. */
    const val GLOW_CY = 990f; const val GLOW_D = 690f
    /** Controls card: 852 x 372 at (114, 1680), radius 66; on AOD its text sits under the glow (top 1386). */
    const val CARD_X = 114f; const val CARD_Y = 1680f; const val CARD_W = 852f; const val CARD_H = 372f; const val CARD_R = 66f
    const val CARD_Y_AOD = 1386f
}

/** Phase curve: a spring with a small overshoot opening; a clean close settles without overshoot. */
private fun ease(p: Float, closing: Boolean) = SpringCurve.phase(p, closing)
private fun lerp(a: Float, b: Float, t: Float) = a + (b - a) * t
/** Player previous / next: slides out in its direction on a tap (MediaGlyphs), squeezes while pressed. */
@Composable
private fun PlayerSkip(icon: androidx.compose.ui.graphics.vector.ImageVector, dir: Float, size: androidx.compose.ui.unit.Dp, run: (() -> Unit)?) {
    val kick = MediaGlyphs.rememberKick()
    val launch = MediaGlyphs.kickLauncher(kick)
    val haptics = com.omnipixel.hypercapsule.LocalHaptics.current
    MediaGlyphs.PressBox(size * 1.5f, run != null, { haptics(com.omnipixel.hypercapsule.Haptic.Button); launch(); runCatching { run?.invoke() } }) { pressed ->
        val s = MediaGlyphs.pressScale(pressed)
        MediaGlyphs.SkipSlide(icon, dir, kick, size, Color.White.copy(alpha = if (run != null) 1f else 0.35f),
            Modifier.graphicsLayer { scaleX = s; scaleY = s })
    }
}

private fun phase(t: Float, from: Float, len: Float) = ((t - from) / len).coerceIn(0f, 1f)

/** "01:12" (hours only when needed). */
private fun mmss(ms: Long): String {
    val s = (ms.coerceAtLeast(0L) / 1000)
    return if (s >= 3600) "%d:%02d:%02d".format(s / 3600, (s % 3600) / 60, s % 60) else "%02d:%02d".format(s / 60, s % 60)
}

/** Playback position now (extrapolated while playing). */
private fun positionOf(m: MediaState, nowElapsed: Long): Long {
    if (m.durationMs <= 0) return 0
    val p = if (m.playing) m.positionMs + ((nowElapsed - m.updatedAtElapsed) * m.speed).toLong() else m.positionMs
    return p.coerceIn(0, m.durationMs)
}

/** The player's cover and controls card (drawn under the bar, above our canvas layer). */
@Composable
fun PlayerLayer(c: IslandController) {
    val visible by remember { derivedStateOf { LockPlayer.t.floatValue > 0.001f || LockPlayer.open.value } }
    if (!visible) return
    val a = LockPlayer.act.value ?: return
    val m = a.media ?: return
    val d = LocalDensity.current
    val sc = LockScreen.screenW.value / 1080f
    val tState = LockPlayer.t
    fun dp(px: Float) = with(d) { (px * sc).toDp() }
    fun sp(px: Float) = with(d) { (px * sc).toSp() }
    // The bar's thumbnail (where the art grows from): LockScreen.barRectFor, thumb THUMB_U of 48 units.
    val bar = LockScreen.barRectFor(sc)
    val u = bar.height() / 48f
    val thumbX = bar.left + LockScreen.PAD_U * u; val thumbY = bar.top + LockScreen.PAD_U * u; val thumb = LockScreen.THUMB_U * u
    val artX = LockPlayer.COVER_X * sc; val artY = LockPlayer.COVER_Y * sc; val artS = LockPlayer.COVER_S * sc
    val fallback = Color(PlayerArt.colors?.dominant ?: 0xFF2E3A54.toInt())

    // Burn-in (AOD): everything of the AOD form moves with the stock offset, eased with the morph.
    val burn = LockScreen.burnState.value

    Box(Modifier.fillMaxSize().strictTap(Unit) { if (!LockScreen.dozeLook()) LockPlayer.close() }) {
        // ---- Cover: grows from the bar's thumbnail (slight overshoot), blurred until it lands; on
        // AOD it shrinks into the glow's centre and dissolves (blur + fade); waking it springs back.
        Box(
            Modifier
                .offset { IntOffset(artX.roundToInt(), artY.roundToInt()) }
                .size(dp(LockPlayer.COVER_S))
                .graphicsLayer {
                    val tt = tState.floatValue
                    val p = phase(tt, LockPlayer.LIFT, 1f - LockPlayer.LIFT)
                    val e = ease(p, LockPlayer.cleanClose.value)
                    transformOrigin = TransformOrigin(0f, 0f)
                    val s0 = thumb / artS
                    val s1 = lerp(s0, 1f, e)
                    // AOD: shrink about the centre toward the glow's centre.
                    // Woken while the art was still lifting out of the bar for the sleep: it goes straight back into
                    // the bar from where it is (its AOD shrink unwinds with the close). The wake's own spring back
                    // to full size bloomed a full-size cover mid-screen for ~100 ms before it sank (rapid lock / wake).
                    val k = if (LockPlayer.partialWake()) LockPlayer.sleepKAtWake(0f, 0.8f) * (tt / LockPlayer.tAtWake).coerceIn(0f, 1f)
                        else LockPlayer.aodK(0f, 0.8f, 0f, 0.85f, spring = true)
                    val s2 = lerp(1f, 0.4f, k)
                    scaleX = s1 * s2; scaleY = s1 * s2
                    translationX = lerp(thumbX - artX, 0f, e) + artS / 2 * (1f - s2)
                    translationY = lerp(thumbY - artY, 0f, e) + artS / 2 * (1f - s2) +
                        (LockPlayer.GLOW_CY * sc - (artY + artS / 2)) * k + burn.second * k
                    translationX += burn.first * k
                    val ka = LockPlayer.aodK(0.05f, 0.6f, 0f, 0.4f)
                    // Locked from the island: the island's own art flies into the circle instead.
                    val iw = LockPlayer.islandWake && LockPlayer.waking
                    // (This block runs in the frame the cover draws: the island lets its waiting art go after it.)
                    if (iw) AodFlight.coverDrawnAt = SystemClock.uptimeMillis()
                    // Woken while the island's art was still flying (not yet waiting at the circle): that art fades
                    // out where it is, so the cover (never shown in this sleep) stays hidden and the bar's thumbnail
                    // takes the music back. It used to spring out of the circle as a second art beside the fading one.
                    val flightGone = LockPlayer.fromIsland.value && LockPlayer.waking && !LockPlayer.islandWake && !AodFlight.failed
                    alpha = if (LockPlayer.islandHides() || flightGone) 0f else if (iw) 1f else 1f - ka
                    // Always opaque while opening / closing: it lifts off / sinks into the thumbnail it
                    // exactly covers (the bar, drawn above, shows the same picture at that spot).
                    val blur = maxOf((1f - phase(tt, 0.5f, 0.3f)) * 28f * sc, if (iw) 0f else k.coerceIn(0f, 1f) * 36f * sc)
                    renderEffect = if (blur > 0.5f) BlurEffect(blur, blur, TileMode.Decal) else null
                    clip = true
                    // Local radius (it scales with the layer): the thumbnail's 9 units at the start, 54 px at the end.
                    val r0 = lerp(9f * u / s0.coerceAtLeast(0.01f) / sc, LockPlayer.COVER_R, e.coerceIn(0f, 1f))
                    // From the island's round art (woken while it waited): round -> the cover's corners as it springs back.
                    shape = RoundedCornerShape(dp(if (iw) lerp(r0, LockPlayer.COVER_S / 2, k.coerceIn(0f, 1f)) else r0))
                    // Soft shadow under the landed cover (not while it flies, never on AOD).
                    shadowElevation = 30f * sc * phase(tt, 0.6f, 0.4f) * (1f - ka)
                    ambientShadowColor = Color.Black; spotShadowColor = Color.Black
                }
                .pointerInput(Unit) { detectTapGestures(onLongPress = { LockPlayer.close() }, onTap = { }) },
        ) {
            // A new track cross-fades its art.
            androidx.compose.animation.Crossfade(art(a), animationSpec = androidx.compose.animation.core.tween(320), label = "art") { bmp ->
                if (bmp != null) androidx.compose.foundation.Image(remember(bmp) { bmp.asImageBitmap() }, null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
                else Box(Modifier.fillMaxSize().background(fallback), contentAlignment = Alignment.Center) {
                    Image(rememberVectorPainter(Icons.Rounded.MusicNote), null, colorFilter = ColorFilter.tint(Color.White.copy(alpha = 0.85f)), modifier = Modifier.size(dp(260f)))
                }
            }
        }

        // ---- Controls card: unfolds under the cover (open); on AOD only its text and a faint line stay,
        // moved up under the glow, grey; waking the chrome comes back and it unfolds again.
        Box(
            Modifier
                .offset { IntOffset((LockPlayer.CARD_X * sc).roundToInt(), (LockPlayer.CARD_Y * sc).roundToInt()) }
                .width(dp(LockPlayer.CARD_W)).height(dp(LockPlayer.CARD_H))
                .graphicsLayer {
                    val tt = tState.floatValue
                    // ColorOS: the card comes up out of the bar area with the cover (not after it).
                    val p = phase(tt, 0.32f, 0.45f)
                    val e = ease(p, LockPlayer.cleanClose.value)
                    transformOrigin = TransformOrigin(0.5f, 0f)
                    alpha = p * LockPlayer.islandTextIn()
                    scaleY = lerp(0.82f, 1f, e); scaleX = lerp(0.94f, 1f, e)
                    val k = LockPlayer.aodK(0.05f, 0.9f, 0.15f, 0.75f, spring = true)
                    translationY = (1f - e) * 220f * sc + (LockPlayer.CARD_Y_AOD - LockPlayer.CARD_Y) * sc * k + burn.second * k
                    translationX = burn.first * k
                    val blur = (1f - phase(tt, 0.45f, 0.3f)) * 20f * sc
                    renderEffect = if (blur > 0.5f) BlurEffect(blur, blur, TileMode.Decal) else null
                },
        ) {
            // Frosted chrome: white 14 % over the (already heavily blurred) colour field, a faint edge.
            Box(
                Modifier.fillMaxSize()
                    .graphicsLayer {
                        // Sleeping the chrome fades; waking it unfolds again (from the top, small overshoot).
                        alpha = 1f - LockPlayer.aodK(0f, 0.45f, 0.3f, 0.45f)
                        val w = LockPlayer.aodK(0f, 0.45f, 0.3f, 0.6f, spring = true)
                        transformOrigin = TransformOrigin(0.5f, 0f)
                        scaleY = lerp(1f, 0.82f, w); scaleX = lerp(1f, 0.94f, w)
                    }
                    .background(Color.White.copy(alpha = 0.14f), RoundedCornerShape(dp(LockPlayer.CARD_R)))
                    .border(with(d) { (1.5f * sc).toDp() }, Color.White.copy(alpha = 0.08f), RoundedCornerShape(dp(LockPlayer.CARD_R)))
                    .pointerInput(Unit) { detectTapGestures { } },
            )
            // Title (screen on: 48 px medium white; AOD: ~63 px, 62 % white = grey on black).
            Box(
                Modifier.offset { IntOffset(0, (15f * sc).roundToInt()) }.width(dp(LockPlayer.CARD_W)).height(dp(96f))
                    .graphicsLayer {
                        val k = LockPlayer.aodK(0.05f, 0.9f, 0.15f, 0.75f)
                        val s = lerp(1f, 63f / 48f, k)
                        scaleX = s; scaleY = s
                        // Screen on: centre 63 px into the card; AOD: 44 px into it (card moved up already).
                        translationY = (44f - 63f) * sc * k
                        alpha = lerp(1f, 0.62f, k) * aodTextVis()
                    },
                contentAlignment = Alignment.Center,
            ) {
                BasicText(a.title, Modifier.padding(horizontal = dp(54f)), style = Expressive.text(sp(48f), FontWeight.Medium, Color.White).copy(textAlign = TextAlign.Center), maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            a.subtitle?.takeIf { it.isNotBlank() }?.let { sub ->
                Box(
                    Modifier.offset { IntOffset(0, (84f * sc).roundToInt()) }.width(dp(LockPlayer.CARD_W)).height(dp(56f))
                        .graphicsLayer {
                            val k = LockPlayer.aodK(0.05f, 0.9f, 0.15f, 0.75f)
                            val s = lerp(1f, 42f / 39f, k)
                            scaleX = s; scaleY = s
                            translationY = (102f - 112f) * sc * k
                            alpha = lerp(0.7f, 0.40f, k) * aodTextVis()
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    BasicText(sub, Modifier.padding(horizontal = dp(54f)), style = Expressive.text(sp(39f), FontWeight.Normal, Color.White).copy(textAlign = TextAlign.Center), maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
            PlayerSeek(m, c, sc)
            // Previous / play-pause / next: plain glyphs centred (no disc), the output picker at the right.
            Box(
                Modifier.offset { IntOffset(0, ((303f - 63f) * sc).roundToInt()) }.width(dp(LockPlayer.CARD_W)).height(dp(126f))
                    .graphicsLayer { alpha = 1f - LockPlayer.aodK(0f, 0.4f, 0.35f, 0.5f) },
            ) {
                Box(Modifier.align(Alignment.Center).offset { IntOffset((-192f * sc).roundToInt(), 0) }) {
                    PlayerSkip(Icons.Rounded.SkipPrevious, -1f, dp(76f), m.previous)
                }
                Box(Modifier.align(Alignment.Center)) {
                    val play = MediaGlyphs.rememberPlayState(m.playing)
                    val haptics = com.omnipixel.hypercapsule.LocalHaptics.current
                    MediaGlyphs.PressBox(dp(126f), true, { haptics(com.omnipixel.hypercapsule.Haptic.Button); play.tap(); runCatching { m.playPause() } }) { pressed ->
                        val s = MediaGlyphs.pressScale(pressed)
                        MediaGlyphs.PlayPauseMorph(play.shown, dp(84f), Color.White, Modifier.graphicsLayer { scaleX = s; scaleY = s; alpha = if (pressed) 0.75f else 1f })
                    }
                }
                Box(Modifier.align(Alignment.Center).offset { IntOffset((192f * sc).roundToInt(), 0) }) {
                    PlayerSkip(Icons.Rounded.SkipNext, 1f, dp(76f), m.next)
                }
                Box(Modifier.align(Alignment.CenterEnd).offset { IntOffset((-28f * sc).roundToInt(), 0) }) {
                    GlyphButton(outputIcon(m.output), dp(60f), tint = Color.White.copy(alpha = 0.8f)) { c.runOutputSwitcher(a) }
                }
            }
        }
    }
}

/** AOD text / line visibility during a revert (t closing on AOD): they leave with the card's phase. */
private fun aodTextVis(): Float = if (LockPlayer.dz.floatValue > 0f) phase(LockPlayer.t.floatValue, 0.4f, 0.5f).let { if (it >= 1f) 1f else it } else 1f

private fun art(a: LiveActivity) = (a.leading as? Glyph.Picture)?.bitmap

/**
 * Seek bar + times inside the card. Screen on: a thin 3 dp line (white on white 22 %) with a small
 * knob, draggable, "01:12" / "03:08" under its ends; position read every 200 ms while playing.
 * AOD: only a faint 2 dp line (50 % on a 16 % track), 420 px wide, redrawn once a minute.
 */
@Composable
private fun PlayerSeek(m: MediaState, c: IslandController, sc: Float) {
    val d = LocalDensity.current
    fun dp(px: Float) = with(d) { (px * sc).toDp() }
    var dragFrac by remember { mutableStateOf<Float?>(null) }
    var nowMs by remember { mutableLongStateOf(SystemClock.elapsedRealtime()) }
    val aodNow by LockPlayer.tick
    val dozing = LockScreen.barDozing.value
    // Screen on and playing: the position every 200 ms. Never on AOD (the minute tick redraws there).
    LaunchedEffect(m.playing, m.updatedAtElapsed, dozing) {
        nowMs = SystemClock.elapsedRealtime()
        if (dozing) return@LaunchedEffect
        while (m.playing && !LockScreen.dozeLook()) { kotlinx.coroutines.delay(200); nowMs = SystemClock.elapsedRealtime() }
    }
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    val trackW = 756f * sc
    Box(
        Modifier.offset { IntOffset((48f * sc).roundToInt(), ((190f - 30f) * sc).roundToInt()) }.width(dp(756f)).height(dp(60f))
            .pointerInput(m.seekTo != null && m.durationMs > 0) {
                if (m.seekTo == null || m.durationMs <= 0) return@pointerInput
                awaitEachGesture {
                    val down = awaitFirstDown()
                    if (LockScreen.dozeLook()) return@awaitEachGesture
                    down.consume()
                    c.onInteraction()
                    dragFrac = (down.position.x / size.width).coerceIn(0f, 1f)
                    while (true) {
                        val e = awaitPointerEvent()
                        val ch = e.changes.firstOrNull { it.id == down.id } ?: break
                        ch.consume()
                        if (!ch.pressed) break
                        dragFrac = (ch.position.x / size.width).coerceIn(0f, 1f)
                    }
                    dragFrac?.let { f -> m.seekTo.invoke((f * m.durationMs).toLong()) }
                    scope.launch { kotlinx.coroutines.delay(350); dragFrac = null }
                }
            },
    ) {
        Canvas(Modifier.fillMaxSize()) {
            val k = LockPlayer.aodK(0.05f, 0.9f, 0.15f, 0.75f)
            val chrome = LockPlayer.aodK(0f, 0.4f, 0.35f, 0.5f)
            val vis = aodTextVis()
            // On AOD the minute update (tick) redraws this; reading it here subscribes the draw to it.
            val tickAt = aodNow
            val pos = positionOf(m, if (k >= 1f) maxOf(SystemClock.elapsedRealtime(), tickAt) else nowMs)
            val frac = dragFrac ?: if (m.durationMs > 0) pos / m.durationMs.toFloat() else 0f
            val w = lerp(trackW, 420f * sc, k)
            val x0 = (size.width - w) / 2
            // AOD: the line sits a little lower (mockup: 198 px into the moved-up card vs 190).
            val y = size.height / 2 + 8f * sc * k
            val h = lerp(3f * density, 2f * density, k)
            val track = lerp(0.22f, 0.16f, k); val fill = lerp(1f, 0.5f, k)
            val tint = Color(lerp(1f, 214f / 255f, k), lerp(1f, 228f / 255f, k), lerp(1f, 246f / 255f, k))
            val cr = CornerRadius(h / 2)
            drawRoundRect(tint.copy(alpha = track * vis), Offset(x0, y - h / 2), Size(w, h), cr)
            val x = w * frac.coerceIn(0f, 1f)
            if (x > 0.5f) drawRoundRect(tint.copy(alpha = fill * vis), Offset(x0, y - h / 2), Size(maxOf(x, h), h), cr)
            // Knob (screen on only): 7 css px = ~21 px, bigger while dragging.
            val kr = (if (dragFrac != null) 15f else 10.5f) * sc * (1f - chrome)
            if (kr > 0.3f) drawCircle(Color.White.copy(alpha = (1f - chrome) * vis), kr, Offset(x0 + x, y))
        }
    }
    // Times "01:12" / "03:08" under the line's ends (screen on only).
    val shown = (dragFrac?.let { (it * m.durationMs).toLong() } ?: positionOf(m, nowMs))
    Box(
        Modifier.offset { IntOffset((48f * sc).roundToInt(), (205f * sc).roundToInt()) }.width(dp(756f)).height(dp(44f))
            .graphicsLayer { alpha = 1f - LockPlayer.aodK(0f, 0.4f, 0.35f, 0.5f) },
    ) {
        val st = Expressive.text(with(d) { (33f * sc).toSp() }, FontWeight.Normal, Color.White.copy(alpha = 0.6f), tabular = true)
        BasicText(mmss(shown), Modifier.align(Alignment.CenterStart), style = st)
        BasicText(mmss(m.durationMs), Modifier.align(Alignment.CenterEnd), style = st)
    }
}
