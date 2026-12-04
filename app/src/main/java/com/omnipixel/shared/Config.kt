package com.omnipixel.shared

import android.net.Uri
import org.json.JSONArray
import org.json.JSONObject

/** Contract between the settings app (module process) and the hooks running in SystemUI. */
object Ipc {
    const val MODULE_PKG = "com.omnipixel"
    const val SYSTEMUI_PKG = "com.android.systemui"
    const val LAUNCHER_PKG = "com.google.android.apps.nexuslauncher"
    const val CLOCK_PKG = "com.google.android.deskclock"
    const val CAMERA_PKG = "com.google.android.GoogleCamera"
    const val AUTHORITY = "com.omnipixel.config"
    val CONFIG_URI: Uri = Uri.parse("content://$AUTHORITY/config")

    /** App -> SystemUI: settings changed, re-read the provider. */
    const val ACTION_CONFIG_CHANGED = "com.omnipixel.CONFIG_CHANGED"
    /** App -> SystemUI: please report hook status. */
    const val ACTION_PING = "com.omnipixel.PING"
    /** SystemUI -> App: hook status report. */
    const val ACTION_STATUS = "com.omnipixel.STATUS"
    /** App -> SystemUI: leave safe mode on next SystemUI start. */
    const val ACTION_REARM = "com.omnipixel.REARM"
    /** App -> SystemUI: show a preview (calibration / testing). */
    const val ACTION_PREVIEW = "com.omnipixel.PREVIEW"

    /** SystemUI -> Pixel Launcher: apps that have an activity in the island. */
    const val ACTION_ISLAND_APPS = "com.omnipixel.ISLAND_APPS"
    /** Pixel Launcher -> SystemUI: please send ACTION_ISLAND_APPS (launcher just started). */
    const val ACTION_REQUEST_ISLAND_APPS = "com.omnipixel.REQUEST_ISLAND_APPS"
    const val EXTRA_PACKAGES = "packages"
    /** Pixel Launcher -> SystemUI: the app's window has reached the camera; come out of it now. */
    const val ACTION_ISLAND_EMERGE = "com.omnipixel.ISLAND_EMERGE"
    const val EXTRA_PACKAGE = "package"
    /** Google Clock -> SystemUI: a timer alarm is scheduled until EXTRA_UNTIL (elapsedRealtime; 0 = none). */
    const val ACTION_CLOCK_TIMER = "com.omnipixel.CLOCK_TIMER"
    const val EXTRA_UNTIL = "until"

    const val EXTRA_STATUS = "status"
    const val EXTRA_SAFE_MODE = "safe_mode"
    const val EXTRA_PREVIEW = "preview"
}

/** Brief pop-ups (Mini Capsule events in MT Capsule terms). */
enum class EventType(val label: String, val group: String) {
    WIFI_CONNECTED("Wi-Fi connected", "Wi-Fi"),
    WIFI_DISCONNECTED("Wi-Fi disconnected", "Wi-Fi"),
    HOTSPOT_ON("Hotspot enabled", "Hotspot"),
    HOTSPOT_OFF("Hotspot disabled", "Hotspot"),
    VPN_ON("VPN enabled", "VPN"),
    VPN_OFF("VPN disabled", "VPN"),
    HEADPHONES_CONNECTED("Bluetooth device connected", "Bluetooth device"),
    HEADPHONES_DISCONNECTED("Bluetooth device disconnected", "Bluetooth device"),
    BT_ON("Bluetooth enabled", "Bluetooth"),
    BT_OFF("Bluetooth disabled", "Bluetooth"),
    AIRPLANE_ON("Airplane mode on", "Airplane mode"),
    AIRPLANE_OFF("Airplane mode off", "Airplane mode"),
    SOUND_MODE("Sound mode", "Sound"),
    ADAPTIVE_BRIGHTNESS("Adaptive brightness", "Display"),
    DARK_THEME("Dark theme", "Display"),
    ROTATE_ON("Auto-rotate enabled", "Display rotation"),
    ROTATE_OFF("Auto-rotate disabled", "Display rotation"),
    USB_ATTACHED("USB device connected", "USB device"),
    USB_DETACHED("USB device disconnected", "USB device"),
    CHARGING_STARTED("Charging started", "Battery"),
}

/** Persistent island content (Dynamic cards in MT Capsule terms). */
enum class ActivityKind(val label: String, val description: String) {
    CALL("Calls", "Incoming and ongoing phone or messenger calls"),
    SCREEN_RECORD("Screen recording", "While the screen is being recorded (replaces the status bar chip)"),
    TIMER("Timer & stopwatch", "Clock timers and stopwatches"),
    LIVE_UPDATE("Live Updates & progress", "Maps, Play Store, Telegram and other progress"),
    MEDIA("Media player", "While media is playing"),
    HOTSPOT("Hotspot", "While the hotspot is on, with how many devices are connected"),
    FLASHLIGHT("Flashlight", "While the flashlight is on"),
}

/** How the island looks and behaves. */
enum class IslandStyle(val label: String) {
    /** ColorOS 16 "Fluid Cloud": dot-first entry, droplet cards, brackets for more activities. */
    OPPO("Modern"),
    /** The original HyperCapsule: side bubbles, morphing card with auto-collapse. */
    CLASSIC("Classic"),
}

/** A hairline around the island so its edge shows against black. */
enum class IslandOutline(val label: String) {
    OFF("Off"),
    /** Only while what's around the island is (nearly) black: SurfaceFlinger samples a ring around it. */
    ON_BLACK("On black"),
    ALWAYS("Always"),
}

data class Config(
    val enabled: Boolean = true,
    val style: IslandStyle = IslandStyle.OPPO,
    val outline: IslandOutline = IslandOutline.ON_BLACK,
    val events: Set<EventType> = EventType.entries.toSet(),
    val activities: Set<ActivityKind> = ActivityKind.entries.toSet(),
    val priority: List<ActivityKind> = listOf(
        ActivityKind.CALL, ActivityKind.SCREEN_RECORD, ActivityKind.TIMER, ActivityKind.LIVE_UPDATE,
        ActivityKind.MEDIA, ActivityKind.HOTSPOT, ActivityKind.FLASHLIGHT,
    ),
    /** Swallow the stock status-bar battery chip animation when charging starts. */
    val replaceChargingAnimation: Boolean = true,
    /** Hide stock status-bar chips for things the island is already showing. */
    val hideStockChips: Boolean = true,
    /** Push the clock and status icons aside to make room for the island. */
    val reflowStatusBar: Boolean = true,
    /** No longer used: the island never shows on the lock screen. Kept for saved settings. */
    val showOnLockscreen: Boolean = false,
    /** Auto-expand the island for incoming calls (Hyper Island behaviour). */
    val expandIncomingCalls: Boolean = true,
    val eventDurationMs: Long = 2500,
    val autoCollapseMs: Long = 6000,
    val haptics: Boolean = true,
    /** Tapping a small activity beside the pill makes it the main one (instead of expanding it). */
    val bubbleTapSwaps: Boolean = false,
    /** Swiping home from an app with an island activity shrinks it into the camera (Pixel Launcher). */
    val flyIntoIsland: Boolean = true,
    /** Don't show an app's own activity (music, call…) while that app is open. */
    val hideForegroundApp: Boolean = true,
    /** Hide the island while an app is full screen (status bar hidden), like Hyper Island. */
    val hideInFullscreen: Boolean = true,
    /** How long paused media stays in the island (ms); 0 = at once, -1 = never. */
    val pausedHideMs: Long = 5000L,
    /** Show media playing on other devices (Cast sessions from Google Play services). */
    val showRemoteMedia: Boolean = false,
    /** The Pixel's own media player (shade, Quick Settings, lock screen) in the ColorOS card style. */
    val shadeMediaOppo: Boolean = false,
    /** Hide a notification's status bar icon while the island shows it (it stays in the shade). */
    val hideIslandIcons: Boolean = true,
    /** OPPO: a sideways swipe on a single activity hides it until its next update (else springs back). */
    val swipeToHide: Boolean = false,
    /** Apps that go into the island instead of picture-in-picture (their PiP app-op is off). */
    val noPipApps: Set<String> = setOf("com.google.android.apps.maps"),
    /** OmniPixel "App animations": ColorOS-style app open and close (Pixel Launcher). */
    val appMotion: Boolean = true,
    /** App animations style: 0 Fast, 1 Soft, 2 Fluid (Motion.Style). */
    val motionStyle: Int = 0,
    /** OmniPixel "Photo Signatures": signature switcher and grading inside Pixel Camera (needs Pixel Camera in LSPosed scope). */
    val photoSignatures: Boolean = true,
    /** OmniPixel "Lock screen": master switch for our keyguard (clock, bar, buttons, notification sheet). */
    val lockScreen: Boolean = true,
    /** Our xMorph-style clock and date / weather replace the stock clock and At a Glance. */
    val lockClock: Boolean = true,
    /** Hide the under-display fingerprint icon (the sensor still works). */
    val lockHideFingerprint: Boolean = true,
    /** Torch / camera shortcuts drawn as blurred tinted circles. */
    val lockButtons: Boolean = true,
    /** Bottom bar ("Now Bar") with the top activity; activities leave the lock-screen notification list. */
    val lockBar: Boolean = true,
    /** Lock-screen notifications on one blurred sheet with borderless rows. */
    val lockNotifSheet: Boolean = true,
    /** Tap the bar: its activities inflate into a stack of cards over a strong blur. */
    val lockStack: Boolean = true,
    /** Swiping the bar hands over with a goo (bud, neck, swap) instead of a cross-fade. */
    val lockGoo: Boolean = true,
    /** Touch & hold music in the bar: the full lock-screen player. */
    val lockPlayer: Boolean = true,
    /** Pixel's Now Playing (recognised songs, "See what's playing") in the bar instead of the line above it. */
    val lockNowPlaying: Boolean = true,
    /** Tap Pixel's "See what's playing" automatically, once per detected song. */
    val lockAutoIdentify: Boolean = true,
    /** Hide the microphone indicator while an automatic song identification runs (Now Playing / ASI only). */
    val lockHideIdMic: Boolean = false,
    /** Let Now Playing vibrate when a song lookup ("See what's playing") finds the song. Off: we mute that one buzz. */
    val lockNpVibrate: Boolean = false,
    /** Double-tap empty lock-screen space to turn the screen off. */
    val lockDoubleTapSleep: Boolean = true,
    /** Next alarm (within 24 h) in the date line. */
    val lockAlarm: Boolean = true,
    /** Animated weather icon on the lock screen (static on always-on). */
    val lockWeatherAnim: Boolean = true,
    /** Plug-in charging animation in the bar. */
    val lockChargeAnim: Boolean = true,
    /** Oppo-style unlock: lock content fades and blurs, home screen flies in. */
    val lockUnlockAnim: Boolean = true,
    val lockNotifSpring: Boolean = true,
    val lockPlayerButtons: Boolean = true,
    /** Light haptic ticks for the bar hand-off, cards and player. */
    val lockTicks: Boolean = true,
    // Calibration around the punch-hole (dp).
    val offsetXDp: Float = 0f,
    val offsetYDp: Float = 0f,
    val holePadHDp: Float = 3f,
    val holePadVDp: Float = 5f,
) {
    val oppo get() = style == IslandStyle.OPPO

    /** App animations don't depend on the island's master switch. */
    fun enabledAppMotion() = appMotion

    fun toJson(): String = JSONObject().apply {
        put("enabled", enabled)
        put("style", style.name)
        put("outline", outline.name)
        put("events", JSONArray(events.map { it.name }))
        put("activities", JSONArray(activities.map { it.name }))
        put("priority", JSONArray(priority.map { it.name }))
        put("replaceChargingAnimation", replaceChargingAnimation)
        put("hideStockChips", hideStockChips)
        put("reflowStatusBar", reflowStatusBar)
        put("showOnLockscreen", showOnLockscreen)
        put("expandIncomingCalls", expandIncomingCalls)
        put("eventDurationMs", eventDurationMs)
        put("autoCollapseMs", autoCollapseMs)
        put("haptics", haptics)
        put("bubbleTapSwaps", bubbleTapSwaps)
        put("flyIntoIsland", flyIntoIsland)
        put("hideForegroundApp", hideForegroundApp)
        put("hideInFullscreen", hideInFullscreen)
        put("appMotion", appMotion)
        put("motionStyle", motionStyle)
        put("photoSignatures", photoSignatures)
        put("lockScreen", lockScreen)
        put("lockClock", lockClock)
        put("lockHideFingerprint", lockHideFingerprint)
        put("lockButtons", lockButtons)
        put("lockBar", lockBar)
        put("lockNotifSheet", lockNotifSheet)
        put("lockStack", lockStack)
        put("lockGoo", lockGoo)
        put("lockPlayer", lockPlayer)
        put("lockNowPlaying", lockNowPlaying)
        put("lockAutoIdentify", lockAutoIdentify)
        put("lockHideIdMic", lockHideIdMic)
        put("lockNpVibrate", lockNpVibrate)
        put("lockDoubleTapSleep", lockDoubleTapSleep)
        put("lockAlarm", lockAlarm)
        put("lockWeatherAnim", lockWeatherAnim)
        put("lockChargeAnim", lockChargeAnim)
        put("lockUnlockAnim", lockUnlockAnim)
        put("lockNotifSpring", lockNotifSpring)
        put("lockPlayerButtons", lockPlayerButtons)
        put("lockTicks", lockTicks)
        put("showRemoteMedia", showRemoteMedia)
        put("shadeMediaOppo", shadeMediaOppo)
        put("hideIslandIcons", hideIslandIcons)
        put("swipeToHide", swipeToHide)
        put("noPipApps", org.json.JSONArray(noPipApps.toList()))
        put("pausedHideMs", pausedHideMs)
        put("offsetXDp", offsetXDp.toDouble())
        put("offsetYDp", offsetYDp.toDouble())
        put("holePadHDp", holePadHDp.toDouble())
        put("holePadVDp", holePadVDp.toDouble())
    }.toString()

    companion object {
        fun fromJson(s: String?): Config {
            if (s.isNullOrBlank()) return Config()
            return runCatching {
                val o = JSONObject(s)
                val d = Config()
                fun <E : Enum<E>> names(key: String, values: Array<E>, def: Collection<E>): List<E> {
                    val arr = o.optJSONArray(key) ?: return def.toList()
                    return (0 until arr.length()).mapNotNull { i -> values.firstOrNull { it.name == arr.optString(i) } }
                }
                val prio = names("priority", ActivityKind.entries.toTypedArray(), d.priority)
                // Kinds added in a newer version (absent from the saved priority list) are new
                // to this user: enable them and slot them in at their default position.
                val added = ActivityKind.entries.filter { it !in prio }
                val mergedPrio = prio.toMutableList().apply {
                    added.forEach { k -> add(d.priority.indexOf(k).coerceIn(0, size), k) }
                }
                Config(
                    enabled = o.optBoolean("enabled", d.enabled),
                    style = IslandStyle.entries.firstOrNull { it.name == o.optString("style") } ?: d.style,
                    outline = IslandOutline.entries.firstOrNull { it.name == o.optString("outline") } ?: d.outline,
                    events = names("events", EventType.entries.toTypedArray(), d.events).toSet(),
                    activities = names("activities", ActivityKind.entries.toTypedArray(), d.activities).toSet() + added,
                    priority = mergedPrio,
                    replaceChargingAnimation = o.optBoolean("replaceChargingAnimation", d.replaceChargingAnimation),
                    hideStockChips = o.optBoolean("hideStockChips", d.hideStockChips),
                    reflowStatusBar = o.optBoolean("reflowStatusBar", d.reflowStatusBar),
                    showOnLockscreen = o.optBoolean("showOnLockscreen", d.showOnLockscreen),
                    expandIncomingCalls = o.optBoolean("expandIncomingCalls", d.expandIncomingCalls),
                    eventDurationMs = o.optLong("eventDurationMs", d.eventDurationMs),
                    autoCollapseMs = o.optLong("autoCollapseMs", d.autoCollapseMs),
                    haptics = o.optBoolean("haptics", d.haptics),
                    bubbleTapSwaps = o.optBoolean("bubbleTapSwaps", d.bubbleTapSwaps),
                    flyIntoIsland = o.optBoolean("flyIntoIsland", d.flyIntoIsland),
                    hideForegroundApp = o.optBoolean("hideForegroundApp", d.hideForegroundApp),
                    hideInFullscreen = o.optBoolean("hideInFullscreen", d.hideInFullscreen),
                    appMotion = o.optBoolean("appMotion", d.appMotion),
                    motionStyle = o.optInt("motionStyle", d.motionStyle).coerceIn(0, 2),
                    photoSignatures = o.optBoolean("photoSignatures", d.photoSignatures),
                    lockScreen = o.optBoolean("lockScreen", d.lockScreen),
                    lockClock = o.optBoolean("lockClock", d.lockClock),
                    lockHideFingerprint = o.optBoolean("lockHideFingerprint", d.lockHideFingerprint),
                    lockButtons = o.optBoolean("lockButtons", d.lockButtons),
                    lockBar = o.optBoolean("lockBar", d.lockBar),
                    lockNotifSheet = o.optBoolean("lockNotifSheet", d.lockNotifSheet),
                    lockStack = o.optBoolean("lockStack", d.lockStack),
                    lockGoo = o.optBoolean("lockGoo", d.lockGoo),
                    lockPlayer = o.optBoolean("lockPlayer", d.lockPlayer),
                    lockNowPlaying = o.optBoolean("lockNowPlaying", d.lockNowPlaying),
                    lockAutoIdentify = o.optBoolean("lockAutoIdentify", d.lockAutoIdentify),
                    lockHideIdMic = o.optBoolean("lockHideIdMic", d.lockHideIdMic),
                    lockNpVibrate = o.optBoolean("lockNpVibrate", d.lockNpVibrate),
                    lockDoubleTapSleep = o.optBoolean("lockDoubleTapSleep", d.lockDoubleTapSleep),
                    lockAlarm = o.optBoolean("lockAlarm", d.lockAlarm),
                    lockWeatherAnim = o.optBoolean("lockWeatherAnim", d.lockWeatherAnim),
                    lockChargeAnim = o.optBoolean("lockChargeAnim", d.lockChargeAnim),
                    lockUnlockAnim = o.optBoolean("lockUnlockAnim", d.lockUnlockAnim),
                    lockNotifSpring = o.optBoolean("lockNotifSpring", d.lockNotifSpring),
                    lockPlayerButtons = o.optBoolean("lockPlayerButtons", d.lockPlayerButtons),
                    lockTicks = o.optBoolean("lockTicks", d.lockTicks),
                    showRemoteMedia = o.optBoolean("showRemoteMedia", d.showRemoteMedia),
                    shadeMediaOppo = o.optBoolean("shadeMediaOppo", d.shadeMediaOppo),
                    hideIslandIcons = o.optBoolean("hideIslandIcons", d.hideIslandIcons),
                    swipeToHide = o.optBoolean("swipeToHide", d.swipeToHide),
                    noPipApps = o.optJSONArray("noPipApps")?.let { a -> (0 until a.length()).map { a.getString(it) }.toSet() } ?: d.noPipApps,
                    pausedHideMs = o.optLong("pausedHideMs", d.pausedHideMs),
                    offsetXDp = o.optDouble("offsetXDp", d.offsetXDp.toDouble()).toFloat(),
                    offsetYDp = o.optDouble("offsetYDp", d.offsetYDp.toDouble()).toFloat(),
                    holePadHDp = o.optDouble("holePadHDp", d.holePadHDp.toDouble()).toFloat(),
                    holePadVDp = o.optDouble("holePadVDp", d.holePadVDp.toDouble()).toFloat(),
                )
            }.getOrElse { Config() }
        }
    }
}
