package com.omnipixel.hypercapsule

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Rect
import android.os.Handler
import android.os.SystemClock
import android.os.Looper
import android.os.VibrationAttributes
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.view.HapticFeedbackConstants
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.omnipixel.hypercapsule.sources.ForegroundWatcher
import com.omnipixel.hypercapsule.sources.HotspotSource
import com.omnipixel.hypercapsule.sources.MediaSource
import com.omnipixel.hypercapsule.sources.NotificationSource
import com.omnipixel.hypercapsule.sources.SystemEventsSource
import com.omnipixel.hypercapsule.sources.TorchSource
import com.omnipixel.shared.ActivityKind
import com.omnipixel.shared.Config
import com.omnipixel.shared.EventType
import com.omnipixel.shared.Ipc
import com.omnipixel.xposed.Hooks
import com.omnipixel.xposed.StatusBarBridge
import de.robv.android.xposed.XposedBridge
import java.util.concurrent.ConcurrentHashMap

/** What the island is showing right now. */
sealed interface Display {
    val key: String

    data object Hidden : Display { override val key = "hidden" }
    /** A pop-up in the pill; running activities step aside into the bubbles meanwhile. */
    data class Event(val event: IslandEvent, val bubbles: List<LiveActivity> = emptyList()) : Display {
        override val key = "event-${event.seq}"
    }
    /** Main activity in the pill, up to [IslandController.MAX_BUBBLES] more as bubbles beside it. */
    data class Compact(val activity: LiveActivity, val bubbles: List<LiveActivity>) : Display {
        override val key = "compact-${activity.id}"
    }
    data class Expanded(val activity: LiveActivity) : Display { override val key = "expanded-${activity.id}" }
    /** OPPO style: every activity as its own card, stacked under the camera. */
    data class Stack(val activities: List<LiveActivity>) : Display { override val key = "stack" }
}

class IslandController(val ctx: Context) {
    val main = Handler(Looper.getMainLooper())

    var config by mutableStateOf(Config()); private set

    // Geometry (window == screen coordinates; the window sits at 0,0).
    var cutout by mutableStateOf<Rect?>(null)
    var screenWidth by mutableIntStateOf(0)
    /** From our window's insets; often unknown (then true). See [barsShown]. */
    var statusBarVisible by mutableStateOf(true)
    /** The app in front has hidden the status bar (full screen)… */
    private var appFullscreen by mutableStateOf(false)
    /** …unless it's been swiped in temporarily. */
    private var transientBar by mutableStateOf(false)

    /** Whether activities should show: the status bar is on screen, or the user wants them anyway. */
    private val barsShown: Boolean
        get() = statusBarVisible && (!config.hideInFullscreen || !appFullscreen || transientBar)

    fun onAppFullscreen(hidden: Boolean) {
        appFullscreen = hidden
        if (!hidden) transientBar = false
        if (hidden && config.hideInFullscreen && expanded && event == null) collapse()
    }

    fun onTransientStatusBar(shown: Boolean) { transientBar = shown }
    /** Status bar height in px (0 = unknown); the compact island never gets taller than this. */
    var statusBarHeight by mutableIntStateOf(0)

    // System state.
    private var shadeOpen by mutableStateOf(false)
    private var keyguard by mutableStateOf(false)
    private var dozing by mutableStateOf(false)
    private var bouncer by mutableStateOf(false)
    private var screenOn by mutableStateOf(true)

    // Content.
    private val activities = mutableStateMapOf<String, LiveActivity>()
    /** OPPO style: swiped away until their next meaningful update (id -> what it showed). */
    private val dismissed = mutableStateMapOf<String, DismissSig>()
    /** OPPO style: media paused for a while; hidden from the pill until it plays again. */
    private val quiet = mutableStateMapOf<String, Boolean>()
    private val quietRunnables = mutableMapOf<String, Runnable>()

    data class DismissSig(val title: String, val playing: Boolean?, val incoming: Boolean)

    val oppo: Boolean get() = config.oppo
    var event by mutableStateOf<IslandEvent?>(null); private set
    /** App in front (from [ForegroundWatcher]); its own activities are hidden meanwhile. */
    private var foregroundPkg by mutableStateOf<String?>(null)
    /** Bumped when you leave an app whose activity then comes out of the camera. */
    var emergeSeq by mutableIntStateOf(0); private set
    private val eventQueue = ArrayDeque<IslandEvent>()
    var expanded by mutableStateOf(false); private set
    /** Activity shown when expanded, if not the main one (a tapped bubble). */
    private var expandedId by mutableStateOf<String?>(null)
    private var pinnedId by mutableStateOf<String?>(null)

    /** Notification keys currently shown by the island (read from the chips hook). */
    private val shownKeys = ConcurrentHashMap.newKeySet<String>()

    val notifications = NotificationSource(this)
    internal val media = MediaSource(this)
    private val torch = TorchSource(this)
    private val events = SystemEventsSource(this)
    private val hotspot = HotspotSource(this)
    private val foreground = ForegroundWatcher(this)
    internal val windowRef = IslandWindow(ctx, this)
    // (LaunchOverlay no longer used: launches animate the real window, see launch().)

    /** When the user last expanded / collapsed by hand (OPPO haptics only follow user actions). */
    var userExpandAt = 0L; private set
    var userCollapseAt = 0L; private set

    private val eventTimeout = Runnable { advanceEvent() }
    private val autoCollapse = Runnable { collapse() }

    fun start() {
        loadConfig()
        registerReceivers()
        windowRef.attach()

        // Start each source independently so one failing can't stop the others.
        startSafely("notificationSource") { notifications.start() }
        startSafely("media") { media.start() }
        startSafely("torch") { torch.start() }
        startSafely("systemEvents") { events.start() }
        startSafely("hotspot") { hotspot.start() }
        startSafely("foreground") { foreground.start(); Hooks.status["foreground"] = "ok" }
        Hooks.status["island"] = "running"
        main.postDelayed(healthCheck, HEALTH_MS)
    }

    /** Every few seconds while something should be on screen: is the window still drawable? */
    private val healthCheck: Runnable = object : Runnable {
        override fun run() {
            runCatching { if (systemAllows && display !is Display.Hidden) windowRef.checkAndHeal("periodic") }
            main.postDelayed(this, HEALTH_MS)
        }
    }

    // ---------------------------------------------------------------- state

    val systemAllows: Boolean
        get() {
            val c = config
            return c.enabled && screenOn && !shadeOpen && !dozing && !bouncer &&
                !keyguard && cutout != null // never on the lock screen
        }

    fun ordered(): List<LiveActivity> {
        val c = config
        val prio = c.priority
        return activities.values
            .filter { it.kind in c.activities }
            .filter { !c.hideForegroundApp || it.pkg == null || it.pkg != foregroundPkg }
            .filter { !c.oppo || (it.id !in dismissed && (it.id !in quiet || expanded)) }
            .sortedWith(compareBy<LiveActivity>(
                { if (it.id == pinnedId) 0 else 1 },
                { if (it.incoming) 0 else 1 },
                { prio.indexOf(it.kind).let { i -> if (i < 0) 99 else i } },
                // Two of a kind (e.g. two media apps): the playing one, then the most recent.
                { if (it.media?.playing == false) 1 else 0 },
                { -it.activeAt },
            ))
    }

    fun liveById(id: String): LiveActivity? = activities[id]

    /** Media sessions for the shade pager: playing first, then the most recent. */
    fun mediaSessions(): List<LiveActivity> = activities.values
        .filter { it.kind == com.omnipixel.shared.ActivityKind.MEDIA && it.media != null }
        .sortedWith(compareBy<LiveActivity>({ if (it.media?.playing == true) 0 else 1 }, { -it.activeAt }))

    /** A media activity by its track title (the shade player shows the same session). */
    fun mediaByTitle(title: String): LiveActivity? =
        activities.values.firstOrNull { it.kind == com.omnipixel.shared.ActivityKind.MEDIA && it.media != null && it.title == title }

    val display: Display
        get() {
            if (!systemAllows) return Display.Hidden
            val list = ordered()
            val primary = list.firstOrNull()
            if (expanded && config.oppo) {
                // Media cards go to the bottom of the stack (they're the tallest).
                if (list.isNotEmpty()) return Display.Stack(list.sortedBy { if (it.kind == ActivityKind.MEDIA) 1 else 0 })
            } else if (expanded) {
                // A bubble can be expanded directly without becoming the main activity.
                val target = expandedId?.let { id -> list.firstOrNull { it.id == id } } ?: primary
                if (target != null) return Display.Expanded(target)
            }
            // Like Hyper Island, the compact island follows the status bar (hidden in full-screen apps).
            event?.let { return Display.Event(it, if (barsShown) list.take(MAX_BUBBLES) else emptyList()) }
            if (primary != null && barsShown) {
                return Display.Compact(primary, if (config.oppo) list.drop(1) else list.drop(1).take(MAX_BUBBLES))
            }
            return Display.Hidden
        }

    fun handlesNotification(key: String) = key in shownKeys

    /** The island's set of notifications changed: the status bar re-filters its icons now. */
    private fun iconsDirty() {
        main.post { com.omnipixel.xposed.StatusBarBridge.refreshIcons() }
        com.omnipixel.lockscreen.LockScreen.refilterNotifications()
    }

    /** Activities for the lock screen's bar: enabled kinds by priority, playing media before paused. */
    fun barActivities(): List<LiveActivity> {
        val c = config
        val prio = c.priority
        return activities.values
            .filter { it.kind in c.activities }
            .sortedWith(compareBy<LiveActivity>(
                { if (it.incoming) 0 else 1 },
                { if (it.media?.playing == false) 1 else 0 },
                { prio.indexOf(it.kind).let { i -> if (i < 0) 99 else i } },
                { -it.activeAt },
            ))
    }

    /** True while the island is showing a screen recording (so the stock chip can go). */
    fun handlesScreenRecord() = ActivityKind.SCREEN_RECORD in config.activities &&
        activities.values.any { it.kind == ActivityKind.SCREEN_RECORD }

    /** The OPPO surface describes what it's drawing (for checking it against [display]). */
    @Volatile var probe: (() -> String)? = null

    /** One-line snapshot of why the island shows what it shows (for the status card). */
    fun debugState(): String = buildString {
        probe?.let { append("drawn={").append(runCatching { it() }.getOrElse { "?" }).append("}, ") }
        append("window={").append(runCatching { windowRef.health() }.getOrElse { "?" }).append("}, ")
        append("style=").append(config.style)
        append(", display=").append(display.key)
        append(", expanded=").append(expanded)
        append(", dismissed=").append(dismissed.keys.toList())
        append(", quiet=").append(quiet.keys.toList())
        append(", enabled=").append(config.enabled)
        append(", screenOn=").append(screenOn)
        append(", shadeOpen=").append(shadeOpen)
        append(", keyguard=").append(keyguard)
        append(", dozing=").append(dozing)
        append(", bouncer=").append(bouncer)
        append(", statusBarVisible=").append(statusBarVisible)
        append(", foreground=").append(foregroundPkg)
        append(", fullscreen=").append(appFullscreen).append(", transientBar=").append(transientBar)
        append(", cutout=").append(cutout != null)
        append(", activities=").append(activities.values.joinToString(prefix = "[", postfix = "]") { "${it.kind}:${it.id}" })
        append(", allowedKinds=").append(config.activities.joinToString(prefix = "[", postfix = "]"))
    }

    // ---------------------------------------------------------------- activities

    /** The app in front changed. Leaving an app with an activity brings it out of the camera. */
    fun onForegroundApp(pkg: String?) {
        val prev = foregroundPkg
        if (pkg == prev) return
        // Just launched an app from the island: the task stack still reports the old top for a
        // moment; don't let that bring the pill back mid-launch.
        // Swiping home from an app with an island activity: the launcher is reported on top as
        // soon as the gesture starts, while you still hold the app. Keep its activity hidden until
        // the window actually flies into the island (emerge on release), or a moment passes.
        if (pkg == Ipc.LAUNCHER_PKG && prev != null && prev != pkg && config.flyIntoIsland && !holdExpired &&
            flyTarget(prev)) {
            if (heldPkg == null) {
                heldPkg = prev
                main.removeCallbacks(releaseHold)
                main.postDelayed(releaseHold, HOLD_MS)
            }
            return
        }
        holdExpired = false
        val sinceLaunch = SystemClock.uptimeMillis() - launchedAt
        if (launchedPkg != null && pkg != launchedPkg && sinceLaunch < LAUNCH_GRACE_MS) {
            main.removeCallbacks(recheckForeground)
            main.postDelayed(recheckForeground, LAUNCH_GRACE_MS - sinceLaunch + 50)
            return
        }
        // Just swiped into the island: the task stack may still briefly report that app on top.
        // Ignore that, but look again once the grace period is over: you may really have
        // reopened the app in the meantime, and nothing else would tell us.
        val sinceLeft = SystemClock.uptimeMillis() - leftAt
        if (pkg != null && pkg == leftPkg && sinceLeft < LEFT_GRACE_MS) {
            main.removeCallbacks(recheckForeground)
            main.postDelayed(recheckForeground, LEFT_GRACE_MS - sinceLeft + 50)
            return
        }
        val shownBefore = ordered()
        foregroundPkg = pkg
        // Opening an app (from a card, or any other way) closes the expanded island; it isn't
        // kept open invisibly to come back when you return home.
        if (pkg != null && expanded) collapse()
        if (prev != null && config.hideForegroundApp &&
            flyTarget(prev)) emergeSeq++
        // Opening an app whose activity was showing: it goes back into the camera.
        if (pkg != null && config.hideForegroundApp && shownBefore.any { it.pkg == pkg }) tuckSeq++
        // Timers kept while their app was open: drop them if the app doesn't post them again
        // shortly after you leave it (you stopped or reset them in the app).
        if (prev != null && suspended.any { activities[it]?.pkg == prev }) {
            main.postDelayed({ dropSuspended(prev) }, SUSPEND_GRACE_MS)
        }
    }

    /** [pkg] has an activity the launcher flies it into (see syncLauncher): not paused media. */
    private fun flyTarget(pkg: String?) = pkg != null &&
        activities.values.any { it.pkg == pkg && it.kind in config.activities && it.media?.playing != false }

    /** Bumped when you open an app whose activity was showing (it tucks into the camera). */
    var tuckSeq by mutableIntStateOf(0); private set

    /**
     * Activities whose notification was removed by their own app while it was open. Google
     * Clock only shows its timer/stopwatch notification while it's in the background; keeping
     * the activity meanwhile lets the app fly into the island when you leave it.
     */
    private val suspended = mutableSetOf<String>()

    fun suspendIfForeground(id: String, notificationKey: String): Boolean {
        val a = activities[id] ?: return false
        if (a.kind != ActivityKind.TIMER || a.pkg == null || !config.hideForegroundApp) return false
        // The app usually removes it as it opens, often before our task-stack callback has
        // run, so ask which app is on top right now rather than trusting the last update.
        if (a.pkg != foregroundPkg && a.pkg != foreground.topPackage()) {
            log("timer ${a.id} removed while ${a.pkg} not in front: dropping")
            return false
        }
        log("timer ${a.id} removed by its app while open: keeping it")
        suspended += id
        shownKeys -= notificationKey; iconsDirty()
        return true
    }

    private fun dropSuspended(pkg: String) {
        if (foregroundPkg == pkg) return // back in the app: keep waiting
        suspended.filter { activities[it]?.pkg == pkg }.forEach { suspended -= it; remove(it) }
    }

    private val recheckForeground = Runnable { foreground.refresh() }
    private var leftPkg: String? = null
    private var leftAt = 0L

    /** Pixel Launcher: [pkg]'s window has just flown into the camera. Come out of it now. */
    /** App kept hidden while its window is still being swiped home (see onForegroundApp). */
    private var heldPkg: String? = null
    private var holdExpired = false
    private val releaseHold = Runnable {
        if (heldPkg != null) {
            heldPkg = null
            holdExpired = true
            foreground.refresh()
            holdExpired = false
        }
    }

    /** Where the app's window was when the island took over (screen px), for the landing. */
    var landingRect: FloatArray? = null; private set
    fun takeLandingRect(): FloatArray? = landingRect.also { landingRect = null }

    /** The island's resting pill for each app, sent to Pixel Launcher as the flight's target. */
    private val pillWidths = mutableMapOf<String, Float>()
    private var pillGeom = FloatArray(3) // h, cx, cy

    fun notePill(pkg: String, w: Float, h: Float, cx: Float, cy: Float) {
        val changed = kotlin.math.abs((pillWidths[pkg] ?: 0f) - w) > 1f || pillGeom[0] != h || pillGeom[1] != cx || pillGeom[2] != cy
        if (!changed) return
        pillWidths[pkg] = w
        pillGeom = floatArrayOf(h, cx, cy)
        syncLauncher(force = true)
    }

    fun onSwipedIntoIsland(pkg: String, rect: FloatArray? = null) {
        landingRect = rect
        main.removeCallbacks(releaseHold)
        heldPkg = null
        if (!config.flyIntoIsland) return
        main.removeCallbacks(recheckForeground)
        main.postDelayed(recheckForeground, LEFT_GRACE_MS + 50)
        leftPkg = pkg
        leftAt = SystemClock.uptimeMillis()
        if (foregroundPkg == pkg) foregroundPkg = null
        if (expanded) collapse()
        // A passing system event (a capsule like "Auto") must not sit in the island while the app
        // flies into it: the activity takes the island at once.
        if (event != null) { eventQueue.clear(); advanceEvent() }
        emergeSeq++
        if (activities.values.none { it.pkg == pkg && it.kind in config.activities }) {
            pendingEmergePkg = pkg
            pendingEmergeAt = SystemClock.uptimeMillis()
        }
    }

    private var sentIslandApps: Set<String>? = null

    /** From the Clock hook: its timer alarm is set until this time (elapsedRealtime), 0 = none. */
    private var clockTimerUntil = 0L
    private val clockTimerEnded = Runnable { syncLauncher() }

    fun onClockTimer(until: Long) {
        clockTimerUntil = until
        main.removeCallbacks(clockTimerEnded)
        val left = until - SystemClock.elapsedRealtime()
        if (left > 0) main.postDelayed(clockTimerEnded, left + 50)
        syncLauncher()
    }

    /** Swiped into the island before its activity existed (the Clock posts it a moment later). */
    private var pendingEmergePkg: String? = null
    private var pendingEmergeAt = 0L

    /** Tells Pixel Launcher which apps should shrink into the island when you swipe home. */
    private fun syncLauncher(force: Boolean = false) {
        val c = config
        val clockTimer = clockTimerUntil > SystemClock.elapsedRealtime() && ActivityKind.TIMER in c.activities
        val pkgs = if (c.enabled && c.flyIntoIsland)
            // Paused / stopped media isn't a live activity: swiping home from that app goes to its
            // icon (stock), not into the island.
            activities.values.filter { it.kind in c.activities && it.media?.playing != false }.mapNotNull { it.pkg }.toSet() +
                (if (clockTimer) setOf(Ipc.CLOCK_PKG) else emptySet())
        else emptySet()
        if (!force && pkgs == sentIslandApps) return
        sentIslandApps = pkgs
        runCatching {
            val list = ArrayList(pkgs)
            ctx.sendBroadcast(Intent(Ipc.ACTION_ISLAND_APPS).setPackage(Ipc.LAUNCHER_PKG)
                .putStringArrayListExtra(Ipc.EXTRA_PACKAGES, list)
                .putExtra("widths", FloatArray(list.size) { pillWidths[list[it]] ?: 0f })
                .putExtra("pillH", pillGeom[0]).putExtra("pillCx", pillGeom[1]).putExtra("pillCy", pillGeom[2]))
        }.onFailure { log("syncLauncher: $it") }
    }

    fun upsert(a: LiveActivity, notificationKey: String? = null) {
        // The app posted again: a kept timer of the same app is replaced by this one.
        suspended -= a.id
        if (a.pkg != null) {
            suspended.filter { activities[it]?.pkg == a.pkg && activities[it]?.kind == a.kind }
                .forEach { suspended -= it; activities.remove(it) }
        }
        val prev = activities[a.id]
        val wasIncoming = prev?.incoming == true
        activities[a.id] = a
        trackDismissed(a)
        trackQuiet(a, prev)
        // OPPO: the newest activity takes the pill (the others wait behind the brackets), except
        // paused media, which never steals it.
        if (config.oppo && prev == null && a.kind in config.activities && activities.size > 1 && a.media?.playing != false &&
            activities.values.none { it.incoming && it.id != a.id }) pinnedId = a.id
        // Media: the one playing wins over a paused one, whichever is pinned.
        if (a.media != null) {
            val pinned = pinnedId?.let { activities[it] }
            if (a.media.playing && pinned != null && pinned.id != a.id && pinned.media?.playing == false) pinnedId = a.id
            // A source that starts playing is the most recent: it takes the pill.
            if (config.oppo && a.media.playing && prev?.media?.playing == false && activities.size > 1 &&
                activities.values.none { it.incoming && it.id != a.id }) pinnedId = a.id
            if (!a.media.playing && pinnedId == a.id) {
                activities.values.filter { it.id != a.id && it.media?.playing == true }.maxByOrNull { it.activeAt }
                    ?.let { pinnedId = it.id }
            }
        }
        if (notificationKey != null) {
            if (a.kind in config.activities) shownKeys += notificationKey else shownKeys -= notificationKey; iconsDirty()
        }
        if (a.incoming && !wasIncoming && config.expandIncomingCalls && a.kind in config.activities) {
            pinnedId = a.id
            expand(autoCollapse = false)
        }
        if (!a.incoming && wasIncoming && expanded) scheduleAutoCollapse(afterCall = true)
        // Its window already went into the camera: come out of it now that there's something.
        if (a.pkg != null && a.pkg == pendingEmergePkg) {
            pendingEmergePkg = null
            if (SystemClock.uptimeMillis() - pendingEmergeAt < PENDING_EMERGE_MS) emergeSeq++
        }
        syncLauncher()
        com.omnipixel.lockscreen.LockScreen.onItemsChanged()
    }

    /** A dismissed activity comes back once it shows something new (next track, play, new call…). */
    private fun trackDismissed(a: LiveActivity) {
        val sig = dismissed[a.id] ?: return
        val playing = a.media?.playing
        val changed = a.title != sig.title || a.incoming != sig.incoming ||
            (playing == true && sig.playing != true)
        if (changed) dismissed.remove(a.id)
        else if (playing != sig.playing) dismissed[a.id] = sig.copy(playing = playing)
    }

    /** When each media activity paused (uptime ms). */
    private val pausedAt = mutableMapOf<String, Long>()

    /**
     * Paused media leaves the pill after the user's "Hide paused media after" time (OPPO; Classic
     * removes it then, see MediaSource); it comes back when it plays.
     */
    private fun trackQuiet(a: LiveActivity, prev: LiveActivity?) {
        val m = a.media ?: return
        if (m.playing) {
            pausedAt.remove(a.id)
            quietRunnables.remove(a.id)?.let(main::removeCallbacks)
            quiet.remove(a.id)
        } else if (prev?.media?.playing != false && a.id !in pausedAt) {
            pausedAt[a.id] = SystemClock.uptimeMillis()
            scheduleQuiet(a.id)
        }
    }

    private fun scheduleQuiet(id: String) {
        quietRunnables.remove(id)?.let(main::removeCallbacks)
        val since = pausedAt[id] ?: return
        val after = config.pausedHideMs
        if (after < 0) { quiet.remove(id); return } // never
        val left = since + after - SystemClock.uptimeMillis()
        if (left <= 0) { quiet[id] = true; return }
        quiet.remove(id)
        val r = Runnable {
            quietRunnables.remove(id)
            if (activities[id]?.media?.playing == false) quiet[id] = true
        }
        quietRunnables[id] = r
        main.postDelayed(r, left)
    }

    fun remove(id: String, notificationKey: String? = null) {
        activities.remove(id)
        dismissed.remove(id)
        quiet.remove(id)
        pausedAt.remove(id)
        quietRunnables.remove(id)?.let(main::removeCallbacks)
        notificationKey?.let { shownKeys -= it }; iconsDirty()
        if (pinnedId == id) pinnedId = null
        if (expandedId == id) expandedId = null
        if (expanded && ordered().isEmpty()) collapse()
        syncLauncher()
        com.omnipixel.lockscreen.LockScreen.onItemsChanged()
    }

    /** Tracks media notification keys so the stock media chip is hidden too. */
    fun markShown(key: String, shown: Boolean) {
        if (shown) shownKeys += key else shownKeys -= key; iconsDirty()
    }

    // ---------------------------------------------------------------- events

    fun postEvent(e: IslandEvent) {
        val c = config
        if (!c.enabled || e.type !in c.events) return
        log("event ${e.type}")
        // On the lock screen / AOD the bar shows it as a brief message instead.
        if (keyguard || dozing) { com.omnipixel.lockscreen.LockScreen.onEvent(e); return }
        if (!systemAllows) return
        // Newer state of the same thing replaces anything still waiting.
        eventQueue.removeAll { it.type.group == e.type.group }
        if (event?.type?.group == e.type.group) {
            event = e
            main.removeCallbacks(eventTimeout)
            main.postDelayed(eventTimeout, e.durationMs ?: c.eventDurationMs)
            return
        }
        eventQueue.addLast(e)
        if (event == null && !expanded) advanceEvent()
    }

    private fun advanceEvent() {
        main.removeCallbacks(eventTimeout)
        event = eventQueue.removeFirstOrNull()
        event?.let { main.postDelayed(eventTimeout, it.durationMs ?: config.eventDurationMs) }
    }

    fun onChargingStarted(level: Int): Boolean {
        val c = config
        if (!c.enabled || EventType.CHARGING_STARTED !in c.events) return false
        // Only take over from the stock animation when the island can actually show it
        // (not on the lock screen / AOD / with the shade open).
        if (!systemAllows) return false
        // A loose cable can report plug-ins every few seconds: one capsule is enough.
        val now = SystemClock.uptimeMillis()
        if (c.oppo && now - lastChargingAt < CHARGING_COOLDOWN_MS) return c.replaceChargingAnimation
        // A flapping cable (power on / off every few seconds): no capsule for a reconnect (lock screen pass 10).
        if (runCatching { com.omnipixel.lockscreen.Charging.bouncing() || com.omnipixel.lockscreen.Charging.recentUnplug(15_000L) }.getOrDefault(false)) return c.replaceChargingAnimation
        lastChargingAt = now
        // Music playing in the island keeps it: charging is the lower priority (owner). The stock
        // animation is still replaced; the lock screen / status bar show the charge as usual.
        if (ordered().any { it.kind == ActivityKind.MEDIA && it.media?.playing == true }) {
            log("charging: media playing in the island, no capsule")
            return c.replaceChargingAnimation
        }
        main.post {
            postEvent(if (c.oppo) SystemEventsSource.chargingCapsule(level, SystemEventsSource.isFastCharging(ctx))
                else SystemEventsSource.charging(level))
        }
        return c.replaceChargingAnimation
    }

    // ---------------------------------------------------------------- gestures

    fun onTap() {
        when {
            // Taps inside the expanded card just keep it open; it collapses on a tap outside
            // it (onOutsideTouch) or a swipe up.
            expanded -> if (!config.oppo) scheduleAutoCollapse()
            event != null -> { haptic(Haptic.Tick); advanceEvent() }
            ordered().isNotEmpty() -> { userExpandAt = SystemClock.uptimeMillis(); expand(autoCollapse = !config.oppo) }
        }
    }

    /**
     * OPPO style, sideways swipe on the pill: a pop-up goes away; with one activity it's dismissed
     * until its next update; with several the next one comes to the front.
     */
    fun onSwipeSideways() {
        if (expanded) return
        if (event != null) { if (!config.oppo) haptic(Haptic.Tick); advanceEvent(); return }
        val list = ordered()
        val primary = list.firstOrNull() ?: return
        if (!config.oppo) haptic(Haptic.Switch)
        if (list.size == 1) {
            // Default: it just springs back (a hidden island read as a bug). Hiding is opt-in.
            if (!config.swipeToHide) { haptic(Haptic.Tick); return }
            dismissed[primary.id] = DismissSig(primary.title, primary.media?.playing, primary.incoming)
            if (pinnedId == primary.id) pinnedId = null
            return
        }
        // Cycle in priority order (ignoring the pin), starting after the one in front.
        val byPriority = list.sortedWith(compareBy<LiveActivity>(
            { if (it.incoming) 0 else 1 },
            { config.priority.indexOf(it.kind).let { i -> if (i < 0) 99 else i } },
        ))
        val next = byPriority[(byPriority.indexOfFirst { it.id == primary.id } + 1) % byPriority.size]
        pinnedId = next.id
    }

    /** OPPO style, swipe down on the pill: falls through to the notification shade. */
    fun closeShade() {
        runCatching {
            val sb = ctx.getSystemService("statusbar") ?: return
            sb.javaClass.getMethod("collapsePanels").invoke(sb)
        }.onFailure { log("closeShade: $it") }
    }

    fun openShade() {
        runCatching {
            val sb = ctx.getSystemService("statusbar") ?: return
            sb.javaClass.getMethod("expandNotificationsPanel").invoke(sb)
        }.onFailure { log("openShade: $it") }
    }

    /** OPPO style: the body of a card was tapped: open its app (the card set the launch source). */
    fun onCardTap(id: String) {
        val a = activities[id] ?: return
        val open = a.open ?: return
        haptic(Haptic.Threshold)
        launchAt = SystemClock.uptimeMillis()
        collapse()
        launch(a, open)
    }

    fun onLongPress() {
        val showingEvent = !expanded && event != null
        val activity = if (showingEvent) null else ordered().firstOrNull()
        val target = if (showingEvent) event?.open else activity?.open
        haptic(Haptic.Long)
        launchAt = SystemClock.uptimeMillis()
        collapse()
        if (showingEvent) advanceEvent()
        if (target != null) launch(activity, target)
    }

    /**
     * Open an app from the island. OPPO style: the app grows out of the pill / card (overlay),
     * from the rect and colour the surface left in [IslandLaunch].
     */
    private fun launch(a: LiveActivity?, open: () -> Unit) {
        // One animation only: the real window grows out of the pill / card (a clip reveal from
        // its rect, see IslandLaunch.options), no overlay of our own on top (that played as a
        // second, "double-layered" launch).
        IslandLaunch.sourceColor = 0xFF000000.toInt()
        // The pill drains into the camera while the app grows out (its own activity hides
        // while the app is open; don't wait for the task stack to say so).
        if (config.oppo && config.hideForegroundApp && a?.pkg != null) {
            leftPkg = null
            launchedPkg = a.pkg
            launchedAt = SystemClock.uptimeMillis()
            if (foregroundPkg != a.pkg) { foregroundPkg = a.pkg; tuckSeq++ }
        }
        open()
        // Activities opened another way (no PendingIntent through IslandLaunch) don't leave a
        // stale rect behind.
        IslandLaunch.source = null
    }

    /** When a launch from the island started: the cards get out of its way instead of merging. */
    var launchAt = 0L
    private var launchedPkg: String? = null
    private var launchedAt = 0L
    private var lastChargingAt = 0L

    private val appIcons = mutableMapOf<String, android.graphics.Bitmap?>()

    private val appPalettes = mutableMapOf<String, ArtPalette?>()

    /** Colours of an app's icon (cached), for cards that take the app's colour. */
    fun appPalette(pkg: String): ArtPalette? = appPalettes.getOrPut(pkg) {
        appIcon(pkg)?.let { runCatching { com.omnipixel.hypercapsule.sources.extractPalette(it) }.getOrNull() }
    }

    fun appIcon(pkg: String): android.graphics.Bitmap? = appIcons.getOrPut(pkg) {
        runCatching {
            val d = ctx.packageManager.getApplicationIcon(pkg)
            val b = android.graphics.Bitmap.createBitmap(144, 144, android.graphics.Bitmap.Config.ARGB_8888)
            d.setBounds(0, 0, 144, 144); d.draw(android.graphics.Canvas(b)); b
        }.getOrNull()
    }

    fun onSwipe(up: Boolean) {
        if (up) {
            if (expanded) collapse(feedback = true) else if (event != null) advanceEvent()
        } else if (!expanded && ordered().isNotEmpty()) {
            expand()
        }
    }

    /** A touch landed somewhere else on screen: minimise the expanded island. */
    fun onOutsideTouch() {
        if (expanded) collapse(feedback = true)
    }

    /**
     * Tap on a bubble: open that activity in the expanded island (it stays a bubble), or, with
     * "Tap small icons to switch" on, make it the main activity.
     */
    fun onBubbleTap(id: String) {
        if (activities[id] == null) return
        if (config.bubbleTapSwaps) { onBubbleSwipe(id); return }
        expandedId = id
        expand()
    }

    /** A bubble was swiped onto the pill: it becomes the main activity. */
    fun onBubbleSwipe(id: String) {
        if (activities[id] == null) return
        haptic(Haptic.Switch)
        pinnedId = id
    }

    /** Any touch inside the expanded card keeps it open a little longer. */
    fun onInteraction() {
        if (expanded && !config.oppo) scheduleAutoCollapse()
    }

    /** The system's media output switcher (speakers, headphones, Cast) for this media's app. */
    fun runOutputSwitcher(a: LiveActivity) {
        val pkg = a.pkg ?: return
        runCatching {
            ctx.sendBroadcast(android.content.Intent("com.android.systemui.action.LAUNCH_MEDIA_OUTPUT_DIALOG")
                .setPackage(ctx.packageName).putExtra("package_name", pkg))
            collapse(feedback = false)
        }.onFailure { log("output switcher: $it") }
    }

    fun runAction(action: IslandAction) {
        // (The button itself gives the haptic.)
        action.run()
        if (!config.oppo) scheduleAutoCollapse()
    }

    private fun expand(autoCollapse: Boolean = true) {
        if (!systemAllows) return
        // (OPPO: the surface ticks when the drop pinches off instead.)
        if (!expanded && !config.oppo) haptic(Haptic.Expand)
        main.removeCallbacks(eventTimeout)
        event?.let { eventQueue.addFirst(it) }
        event = null
        expanded = true
        if (autoCollapse) scheduleAutoCollapse() else main.removeCallbacks(this.autoCollapse)
    }

    /** @param feedback vibrate (user-initiated collapse, not the shade/screen-off/timeout) */
    fun collapse(feedback: Boolean = false) {
        main.removeCallbacks(autoCollapse)
        if (!expanded) return
        if (feedback) {
            userCollapseAt = SystemClock.uptimeMillis()
            // (OPPO: the surface ticks when the cards merge into the pill instead.)
            if (!config.oppo) haptic(Haptic.Collapse)
        }
        expanded = false
        expandedId = null
        if (event == null) main.postDelayed({ if (event == null && !expanded) advanceEvent() }, 350)
    }

    /**
     * Classic: the expanded island collapses after a while. OPPO cards don't time out, except
     * once a call that expanded them has been answered.
     */
    private fun scheduleAutoCollapse(afterCall: Boolean = false) {
        main.removeCallbacks(autoCollapse)
        val primary = ordered().firstOrNull()
        if (primary?.incoming == true) return // stay open while ringing
        if (config.oppo && !afterCall) return
        main.postDelayed(autoCollapse, if (config.oppo) CALL_COLLAPSE_MS else config.autoCollapseMs)
    }

    private val vibrator: Vibrator? by lazy {
        runCatching { ctx.getSystemService(VibratorManager::class.java)?.defaultVibrator }.getOrNull()
    }

    /**
     * Haptics matched to the island's motion. Uses rich haptic primitives where supported
     * (a rise that lands as the island settles, etc.), falling back to standard feedback.
     * Follows the system's touch-feedback setting (USAGE_TOUCH) and our own Haptics switch.
     */
    fun haptic(kind: Haptic) {
        if (!config.haptics) return
        runCatching {
            val v = vibrator
            val effect = v?.let { primitiveEffect(it, kind) }
            if (v != null && effect != null) {
                v.vibrate(effect, VibrationAttributes.createForUsage(VibrationAttributes.USAGE_TOUCH))
            } else {
                windowRef.view?.performHapticFeedback(
                    when (kind) {
                        Haptic.Long -> HapticFeedbackConstants.LONG_PRESS
                        Haptic.Expand, Haptic.Switch -> HapticFeedbackConstants.CONFIRM
                        Haptic.Button -> HapticFeedbackConstants.VIRTUAL_KEY
                        else -> HapticFeedbackConstants.CLOCK_TICK
                    }
                )
            }
        }.onFailure { log("haptic: $it") }
    }

    private var lastSliderTick = 0L

    /**
     * Slider detent, like the Pixel brightness slider: a low tick per step whose strength
     * follows the value (a subtle gradient, lighter at the low end), rate-limited.
     */
    fun sliderTick(fraction: Float) {
        if (!config.haptics) return
        val now = android.os.SystemClock.uptimeMillis()
        if (now - lastSliderTick < SLIDER_TICK_MIN_MS) return
        lastSliderTick = now
        runCatching {
            val v = vibrator
            val f = fraction.coerceIn(0f, 1f)
            if (v != null && v.areAllPrimitivesSupported(VibrationEffect.Composition.PRIMITIVE_LOW_TICK)) {
                val scale = 0.08f + 0.42f * f * f
                v.vibrate(
                    VibrationEffect.startComposition()
                        .addPrimitive(VibrationEffect.Composition.PRIMITIVE_LOW_TICK, scale).compose(),
                    VibrationAttributes.createForUsage(VibrationAttributes.USAGE_TOUCH),
                )
            } else {
                windowRef.view?.performHapticFeedback(HapticFeedbackConstants.SEGMENT_FREQUENT_TICK)
            }
        }.onFailure { log("slider haptic: $it") }
    }

    private fun primitiveEffect(v: Vibrator, kind: Haptic): VibrationEffect? {
        val c = VibrationEffect.startComposition()
        val parts: List<Triple<Int, Float, Int>> = when (kind) {
            // Swell as it opens, land with a click as the spring settles.
            Haptic.Expand -> listOf(
                Triple(VibrationEffect.Composition.PRIMITIVE_QUICK_RISE, 0.35f, 0),
                Triple(VibrationEffect.Composition.PRIMITIVE_CLICK, 0.6f, 70),
            )
            // Falling off, then a soft tick as it tucks back around the camera.
            Haptic.Collapse -> listOf(
                Triple(VibrationEffect.Composition.PRIMITIVE_QUICK_FALL, 0.4f, 0),
                Triple(VibrationEffect.Composition.PRIMITIVE_TICK, 0.5f, 50),
            )
            // Lift-off, then landing in the new place.
            Haptic.Switch -> listOf(
                Triple(VibrationEffect.Composition.PRIMITIVE_LOW_TICK, 0.7f, 0),
                Triple(VibrationEffect.Composition.PRIMITIVE_TICK, 0.8f, 150),
            )
            Haptic.Button -> listOf(Triple(VibrationEffect.Composition.PRIMITIVE_CLICK, if (config.oppo) 0.45f else 0.7f, 0))
            Haptic.Tick -> listOf(Triple(VibrationEffect.Composition.PRIMITIVE_TICK, 0.6f, 0))
            // Slider hitting either end.
            Haptic.Edge -> listOf(Triple(VibrationEffect.Composition.PRIMITIVE_CLICK, 0.5f, 0))
            Haptic.Long -> listOf(Triple(VibrationEffect.Composition.PRIMITIVE_CLICK, if (config.oppo) 0.6f else 1f, 0))
            // OPPO style: light, crisp ticks at the moments the motion "lands".
            Haptic.Pinch -> listOf(Triple(VibrationEffect.Composition.PRIMITIVE_TICK, 0.5f, 0))
            Haptic.Merge -> listOf(Triple(VibrationEffect.Composition.PRIMITIVE_LOW_TICK, 0.6f, 0))
            Haptic.Land -> listOf(Triple(VibrationEffect.Composition.PRIMITIVE_LOW_TICK, 0.45f, 0))
            Haptic.Threshold -> listOf(Triple(VibrationEffect.Composition.PRIMITIVE_TICK, 0.35f, 0))
        }
        val ids = parts.map { it.first }.distinct().toIntArray()
        if (!v.areAllPrimitivesSupported(*ids)) return null
        parts.forEach { (id, scale, delay) -> c.addPrimitive(id, scale, delay) }
        return c.compose()
    }

    // ---------------------------------------------------------------- system

    fun onShadeState(shadeOpen: Boolean, keyguard: Boolean, dozing: Boolean, bouncer: Boolean) {
        val before = if (systemAllows) display else null
        this.shadeOpen = shadeOpen
        this.keyguard = keyguard
        // Overlay off until paging and z-order are reliable (see ShadeMediaOverlay): stock + our colours.
        runCatching { ShadeMediaOverlay.enabled = OVERLAY_READY && config.shadeMediaOppo; ShadeMediaOverlay.onShade(shadeOpen) }
        this.dozing = dozing
        this.bouncer = bouncer
        if (before != null && !systemAllows && (keyguard || dozing) && !shadeOpen && !bouncer) offerAodFlight(before, "shade state kg=$keyguard doze=$dozing")
        if (!systemAllows) {
            collapse()
            eventQueue.clear()
            if (event != null) advanceEvent()
        }
        refreshFootprint()
    }

    /**
     * The island is going away because the phone is locking (keyguard / dozing / screen off) while it
     * showed [before]: music in the pill (or the expanded stack's media card) may fly into the AOD
     * player instead of shrinking into the camera (see [AodFlight]). OPPO style only.
     */
    private fun offerAodFlight(before: Display?, why: String) {
        if (!config.oppo) return
        if (before == null) {
            // (Normal after the shade state's offer: the island was hidden by it.)
            if (AodFlight.current() == null && !AodFlight.flying) log("aod flight: no offer ($why): the island was already hidden (systemAllows false before)")
            return
        }
        val a = when (before) {
            is Display.Compact -> before.activity.takeIf { it.media != null }
            is Display.Stack -> before.activities.firstOrNull { it.media != null }
            else -> null
        }
        if (a == null) { log("aod flight: no offer ($why): no music in the island (${before.key})"); return }
        offerFor(a, "$why, ${before.key}")
    }

    private fun offerFor(a: LiveActivity, why: String): Boolean {
        if (AodFlight.current()?.id == a.id) { log("aod flight: offer ($why): plan for ${a.id} already fresh"); return true }
        return if (AodFlight.offer(a)) {
            // The flight crosses the screen: the window must reach the AOD art circle (resized ahead of
            // the flight's first frame; back to its strip afterwards).
            windowRef.fullHeightFor(3500)
            log("aod flight: offered ${a.id} ($why): accepted")
            true
        } else {
            log("aod flight: offered ${a.id} ($why): declined (${AodFlight.declinedWhy})")
            false
        }
    }

    /**
     * The island's fast hide found no plan for music it is showing ([id]): offer it now, if the hide is
     * for the phone locking (keyguard / dozing / screen off; not the shade or the bouncer). Covers an
     * order of events where the offer at the state change was missed (10 Pro, Android 17: no offer was
     * logged and the island tucked into the camera).
     */
    fun offerAtHide(id: String): Boolean {
        if (!config.oppo) return false
        val locking = (keyguard || dozing || !screenOn) && !shadeOpen && !bouncer
        if (!locking) { log("aod flight: no offer at hide: not locking (kg=$keyguard doze=$dozing screenOn=$screenOn shade=$shadeOpen bouncer=$bouncer)"); return false }
        val a = activities[id]?.takeIf { it.media != null }
        if (a == null) { log("aod flight: no offer at hide: $id is not music any more"); return false }
        return offerFor(a, "at hide")
    }

    private var footLeft = 0
    private var footRight = 0

    /**
     * The UI reports how far the island reaches left and right of the camera's centre (px),
     * so each side of the status bar only gives up the room it actually needs.
     */
    fun reportFootprint(left: Int, right: Int) {
        footLeft = left
        footRight = right
        refreshFootprint()
    }

    private fun refreshFootprint() {
        val on = config.reflowStatusBar && systemAllows
        StatusBarBridge.request(if (on) footLeft else 0, if (on) footRight else 0)
    }

    private fun loadConfig() {
        Thread {
            val json = runCatching {
                ctx.contentResolver.query(Ipc.CONFIG_URI, null, null, null, null)?.use { c ->
                    if (c.moveToFirst()) c.getString(0) else null
                }
            }.onFailure { XposedBridge.log("OmniPixel: config read failed: $it") }.getOrNull()
            val cfg = Config.fromJson(json)
            main.post { applyConfig(cfg) }
        }.start()
    }

    private fun applyConfig(c: Config) {
        val styleChanged = c.style != config.style
        config = c
        runCatching { com.omnipixel.lockscreen.LockScreen.onConfig(c) }
        StatusBarBridge.translateMode = c.oppo
        com.omnipixel.xposed.ShadeMedia.enabled = c.shadeMediaOppo
        if (styleChanged) {
            // Start the new style from a clean slate.
            collapse()
            dismissed.clear()
            quiet.clear()
            pinnedId = null
        }
        if (c.oppo) main.removeCallbacks(autoCollapse)
        // "Hide paused media after" applies at once to what's already paused.
        pausedAt.keys.toList().forEach(::scheduleQuiet)
        media.onConfigChanged()
        // Re-evaluate which notification keys we own under the new settings.
        notifications.refreshAll()
        if (!systemAllows) collapse()
        refreshFootprint()
        syncLauncher()
    }

    private fun registerReceivers() {
        val filter = IntentFilter().apply {
            addAction(Ipc.ACTION_CONFIG_CHANGED)
            addAction(Ipc.ACTION_PREVIEW)
            addAction(Intent.ACTION_USER_UNLOCKED)
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Ipc.ACTION_REQUEST_ISLAND_APPS)
            addAction(Ipc.ACTION_ISLAND_EMERGE)
            addAction(Ipc.ACTION_CLOCK_TIMER)
        }
        ctx.registerReceiver(object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                try {
                    when (intent.action) {
                        Ipc.ACTION_CONFIG_CHANGED, Intent.ACTION_USER_UNLOCKED -> loadConfig()
                        Intent.ACTION_SCREEN_ON -> {
                            screenOn = true
                            // Woken before the AOD player took the flight (locking from an app: the player's sleep
                            // only comes with the dozing flag, ~0.5 s in): nothing else stops it, so the art went on
                            // flying over the awake lock screen and bloomed in the clock. (Waiting at an open
                            // player's circle: the player's wake hands it back in place.)
                            val interactive = runCatching { ctx.getSystemService(android.os.PowerManager::class.java)?.isInteractive != false }.getOrDefault(true)
                            // (Only while still awake: a late SCREEN_ON from a quick wake must not stop the next sleep's flight.)
                            if (interactive && ((AodFlight.flying && !(AodFlight.holding && AodFlight.playerOpen?.invoke() == true)) || (!AodFlight.flying && AodFlight.current() != null))) {
                                log("aod flight: screen on (${AodFlight.debug()}): aborting")
                                AodFlight.abort("screen on")
                            }
                            refreshFootprint()
                        }
                        Intent.ACTION_SCREEN_OFF -> {
                            val before = if (systemAllows) display else null
                            screenOn = false
                            if (!shadeOpen && !bouncer) offerAodFlight(before, "screen off")
                            collapse(); refreshFootprint()
                        }
                        Ipc.ACTION_REQUEST_ISLAND_APPS -> syncLauncher(force = true)
                        Ipc.ACTION_CLOCK_TIMER -> onClockTimer(intent.getLongExtra(Ipc.EXTRA_UNTIL, 0L))
                        Ipc.ACTION_ISLAND_EMERGE -> intent.getStringExtra(Ipc.EXTRA_PACKAGE)?.let {
                            onSwipedIntoIsland(it, intent.getFloatArrayExtra("rect"))
                        }
                        Ipc.ACTION_PREVIEW -> preview(intent.getStringExtra(Ipc.EXTRA_PREVIEW) ?: "")
                    }
                } catch (t: Throwable) {
                    log("receiver ${intent.action}: $t")
                }
            }
        }, filter, Context.RECEIVER_EXPORTED)
    }

    private fun preview(what: String) {
        when {
            what == "charging" -> postEvent(if (config.oppo) SystemEventsSource.chargingCapsule(73, fast = false)
                else SystemEventsSource.charging(73))
            what == "charging-fast" -> postEvent(SystemEventsSource.chargingCapsule(64, fast = true))
            what.startsWith("event:") -> runCatching { EventType.valueOf(what.removePrefix("event:")) }
                .getOrNull()?.let { postEvent(SystemEventsSource.sample(ctx, it)) }
            what == "activity" -> {
                val id = "preview-activity"
                upsert(SystemEventsSource.sampleActivity(this, id))
                main.postDelayed({ remove(id) }, 15_000)
            }
            what == "clear" -> {
                remove("preview-activity")
                eventQueue.clear()
                advanceEvent()
            }
        }
    }

    fun log(msg: String) = Hooks.log(msg)

    private inline fun startSafely(name: String, fn: () -> Unit) {
        try { fn() } catch (t: Throwable) {
            Hooks.status[name] = "failed: ${t.javaClass.simpleName}: ${t.message}"
            log("$name start failed: $t")
        }
    }

    companion object {
        /** Shade media overlay (ShadeMediaOverlay): dropped, the shade will become our own Control Centre. Off: stock player with our colours. */
        const val OVERLAY_READY = false
        /** Bubbles beside the pill (so up to three activities at once). */
        const val MAX_BUBBLES = 2
        private const val LEFT_GRACE_MS = 1500L
        private const val SUSPEND_GRACE_MS = 4000L
        private const val PENDING_EMERGE_MS = 2500L
        private const val SLIDER_TICK_MIN_MS = 18L
        private const val HEALTH_MS = 5000L
        private const val LAUNCH_GRACE_MS = 1000L
        private const val HOLD_MS = 1500L
        private const val CHARGING_COOLDOWN_MS = 30_000L
        /** OPPO: paused media leaves the pill after this long. */
        const val QUIET_AFTER_MS = 5000L
        /** OPPO: an answered call's cards fold back after this long. */
        private const val CALL_COLLAPSE_MS = 3000L
    }
}
