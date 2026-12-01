package com.omnipixel.app

import android.graphics.Rect
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ViewList
import androidx.compose.material.icons.rounded.Animation
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.BatteryChargingFull
import androidx.compose.material.icons.rounded.CameraAlt
import androidx.compose.material.icons.rounded.CenterFocusStrong
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.MusicNote
import androidx.compose.material.icons.rounded.NotificationsActive
import androidx.compose.material.icons.rounded.Palette
import androidx.compose.material.icons.rounded.PhotoCamera
import androidx.compose.material.icons.rounded.Schedule
import androidx.compose.material.icons.rounded.SmartButton
import androidx.compose.material.icons.rounded.Straighten
import androidx.compose.material.icons.rounded.TextFields
import androidx.compose.material.icons.rounded.Timer
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material.icons.rounded.TouchApp
import androidx.compose.material.icons.rounded.Widgets
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.vector.ImageVector
import com.omnipixel.shared.Config
import com.omnipixel.shared.EventType
import com.omnipixel.shared.IslandOutline
import com.omnipixel.shared.IslandStyle
import com.omnipixel.shared.Names

/**
 * The manager app's content as data: pages (one per OmniPixel feature) made of titled sections of
 * items. The home grid, the feature list, the detail pages and search are all drawn from this, so
 * a setting is declared once. Every setting of the old single-page screen is here.
 */
internal class Env(
    val cfg: Config,
    val update: (Config) -> Unit,
    val draft: Config?,
    val setDraft: (Config?) -> Unit,
    val onPreview: (String) -> Unit,
    val font: FontState?,
    val onFont: (Boolean) -> Unit,
    val cutout: Rect?,
    val statusBarPx: Int,
)

internal sealed interface Item {
    val title: String
    /** Text search matches against (title, subtitle, extra words). */
    val search: String
    val visible: (Config) -> Boolean
}

internal class SwitchItem(
    override val title: String,
    val subtitle: (Config) -> String?,
    val get: (Config) -> Boolean,
    val set: (Config, Boolean) -> Config,
    override val visible: (Config) -> Boolean = { true },
    val trailing: (@Composable (Env) -> Unit)? = null,
) : Item {
    override val search get() = "$title ${subtitle(Config()) ?: ""}"
}

internal class ChoiceItem(
    override val title: String,
    val subtitle: (Config) -> String?,
    val options: List<Pair<String, Long>>,
    val get: (Config) -> Long,
    val set: (Config, Long) -> Config,
    override val visible: (Config) -> Boolean = { true },
) : Item {
    override val search get() = "$title ${subtitle(Config()) ?: ""} ${options.joinToString(" ") { it.first }}"
}

internal class SliderItem(
    override val title: String,
    val unit: String,
    val range: ClosedFloatingPointRange<Float>,
    val step: Float,
    val get: (Config) -> Float,
    val set: (Config, Float) -> Config,
    /** Drags drive [Env.draft] (the island preview follows the finger). */
    val live: Boolean = false,
    override val visible: (Config) -> Boolean = { true },
) : Item {
    override val search get() = title
    val default get() = get(Config())
}

/** Drawn by its own composable, as its own block (or blocks). */
internal class CustomItem(
    override val title: String,
    override val search: String,
    override val visible: (Config) -> Boolean = { true },
    val content: @Composable (Env) -> Unit,
) : Item

internal class Section(val title: String, val icon: ImageVector, val items: List<Item>)

/** Colour family of a page's tile on the home grid. */
internal enum class Tint { HERO, ACCENT, PLAIN }

internal class Page(
    val id: String,
    val title: String,
    val subtitle: String,
    val icon: ImageVector,
    val illustration: Illustration,
    val sections: List<Section>,
)

internal enum class Illustration { ISLAND, LOCK, ACTIVITIES, POPUPS, CAMERA_FIT, SIGNATURES, APP_MOTION, FONT }

internal val PAUSE_CHOICES = listOf(
    "Immediately" to 0L, "3 s" to 3_000L, "5 s" to 5_000L, "10 s" to 10_000L,
    "30 s" to 30_000L, "1 min" to 60_000L, "5 min" to 300_000L, "Never" to -1L,
)

private const val MAPS = "com.google.android.apps.maps"

internal fun gesturesHelp(cfg: Config) =
    if (cfg.oppo) "Tap to drop out the cards (one per activity) · Hold to open the app · " +
        "Swipe sideways to dismiss, or to switch when several are running · Swipe down for the shade · " +
        "Cards stay until you tap outside them or swipe them up; tap a card to open its app. " +
        "Paused music leaves the island after 5 s and comes back when it plays."
    else "Tap to expand · Hold to open the app · Swipe up to collapse · Swipe down to expand · " +
        "Tap the small bubble to swap the two running activities."

internal val ISLAND = Page(
    "island", "Dynamic island", "HyperCapsule: activities, pop-ups and swipe-home",
    Icons.Rounded.SmartButton, Illustration.ISLAND,
    listOf(
        Section("General", Icons.Rounded.Tune, listOf(
            SwitchItem("HyperCapsule", { "Turn the island around the camera on or off" }, { it.enabled }, { c, v -> c.copy(enabled = v) }),
            ChoiceItem("Island style", { c ->
                if (c.oppo) "OPPO: grows out of the camera and back into it, music shows art and a waveform, tap drips the cards out"
                else "Classic: the original HyperCapsule, with small bubbles beside the pill and a card that collapses on its own"
            }, IslandStyle.entries.map { it.label to it.ordinal.toLong() }, { it.style.ordinal.toLong() },
                { c, v -> c.copy(style = IslandStyle.entries[v.toInt()]) }),
            ChoiceItem("Outline", { c ->
                when (c.outline) {
                    IslandOutline.OFF -> "No outline: on a black screen the island blends in"
                    IslandOutline.ON_BLACK -> "A faint hairline appears around the island only when what's around it is black, so you can see its edge"
                    IslandOutline.ALWAYS -> "A faint hairline around the island whenever it shows"
                }
            }, IslandOutline.entries.map { it.label to it.ordinal.toLong() }, { it.outline.ordinal.toLong() },
                { c, v -> c.copy(outline = IslandOutline.entries[v.toInt()]) }, visible = { it.oppo }),
        )),
        Section("Swipe home", Icons.Rounded.TouchApp, listOf(
            SwitchItem("Swipe home into the island", { "Apps with an activity shrink into the camera when you swipe home (Pixel Launcher must be in this module's LSPosed scope)" },
                { it.flyIntoIsland }, { c, v -> c.copy(flyIntoIsland = v) }),
            SwitchItem("Go into the island instead of picture-in-picture", { "Google Maps navigation shrinks into the island when you go home, instead of a floating window" },
                { MAPS in it.noPipApps }, { c, v -> c.copy(noPipApps = if (v) c.noPipApps + MAPS else c.noPipApps - MAPS) }),
        )),
        Section("Behaviour", Icons.Rounded.Widgets, listOf(
            SwitchItem("Replace charging animation", { c ->
                if (c.oppo) "A green \"Charging\" capsule grows out of the camera (wider for fast charging) and the battery icon steps aside"
                else "Show charging in the island instead of the status bar battery animation"
            }, { it.replaceChargingAnimation }, { c, v -> c.copy(replaceChargingAnimation = v) }),
            SwitchItem("Hide duplicate status bar chips", { "Hide stock call/Live Update chips the island already shows" }, { it.hideStockChips }, { c, v -> c.copy(hideStockChips = v) }),
            SwitchItem("Swipe sideways to hide an activity", { "With one activity, a sideways swipe hides it until it changes. Off: it springs back" },
                { it.swipeToHide }, { c, v -> c.copy(swipeToHide = v) }, visible = { it.oppo }),
            SwitchItem("Hide status bar icons for island activities", { "No timer, stopwatch, music or Live Update icon next to the clock while the island shows it. The notification stays in the shade" },
                { it.hideIslandIcons }, { c, v -> c.copy(hideIslandIcons = v) }),
            SwitchItem("Make room in the status bar", { "Clock and icons slide aside around the island" }, { it.reflowStatusBar }, { c, v -> c.copy(reflowStatusBar = v) }),
            SwitchItem("Expand for incoming calls", { null }, { it.expandIncomingCalls }, { c, v -> c.copy(expandIncomingCalls = v) }),
            SwitchItem("Haptics", { "Vibration feedback from the island" }, { it.haptics }, { c, v -> c.copy(haptics = v) }),
            SwitchItem("Tap small icons to switch", { "Classic style: tapping an activity beside the pill makes it the main one, instead of opening it. Tap the pill to open it." },
                { it.bubbleTapSwaps }, { c, v -> c.copy(bubbleTapSwaps = v) }, visible = { !it.oppo }),
            SwitchItem("Hide in full-screen apps", { "Hide the island while an app hides the status bar (videos, games). Pop-ups still show" },
                { it.hideInFullscreen }, { c, v -> c.copy(hideInFullscreen = v) }),
            SwitchItem("Hide an app's activity while it's open", { "E.g. no music pill inside the music app, no call pill in the phone app" },
                { it.hideForegroundApp }, { c, v -> c.copy(hideForegroundApp = v) }),
        )),
        Section("Media", Icons.Rounded.MusicNote, listOf(
            ChoiceItem("Hide paused media after", { c ->
                if (c.oppo) "How long the music pill stays once you pause (cards still show it for a minute)" else "How long paused media stays in the island"
            }, PAUSE_CHOICES, { it.pausedHideMs }, { c, v -> c.copy(pausedHideMs = v) }),
            ChoiceItem("Shade media player style", { "The Pixel's own media player in the notification shade, Quick Settings and lock screen" },
                listOf("OPPO" to 1L, "Pixel" to 0L), { if (it.shadeMediaOppo) 1L else 0L }, { c, v -> c.copy(shadeMediaOppo = v == 1L) }),
            SwitchItem("Show media playing on other devices", { "E.g. a Nest speaker someone else is casting to (shown by Google Play services). Your own casting from an app still shows" },
                { it.showRemoteMedia }, { c, v -> c.copy(showRemoteMedia = v) }),
        )),
        Section("Timing", Icons.Rounded.Schedule, listOf(
            SliderItem("Pop-up duration", "s", 1f..6f, 0.5f, { it.eventDurationMs / 1000f }, { c, v -> c.copy(eventDurationMs = (v * 1000).toLong()) }),
            SliderItem("Auto-collapse expanded island", "s", 3f..20f, 1f, { it.autoCollapseMs / 1000f }, { c, v -> c.copy(autoCollapseMs = (v * 1000).toLong()) },
                visible = { !it.oppo }),
        )),
        Section("Gestures", Icons.Rounded.TouchApp, listOf(
            CustomItem("Island gestures", "gestures tap hold swipe cards") { env -> HelpBlock(gesturesHelp(env.cfg)) },
        )),
    ),
)

internal val ACTIVITIES = Page(
    "activities", "Live activities", "What stays in the island, and its priority",
    Icons.Rounded.Timer, Illustration.ACTIVITIES,
    listOf(Section("Activities", Icons.AutoMirrored.Rounded.ViewList, listOf(
        CustomItem("Live activities", "music timer stopwatch call navigation priority") { env -> ActivitiesBlock(env) },
    ))),
)

internal val POPUPS = Page(
    "popups", "Pop-ups", "Brief events shown for a moment",
    Icons.Rounded.NotificationsActive, Illustration.POPUPS,
    EventType.entries.groupBy { it.group }.map { (group, types) ->
        Section(group, Icons.Rounded.NotificationsActive, types.map { t ->
            SwitchItem(t.label, { null }, { t in it.events }, { c, v -> c.copy(events = if (v) c.events + t else c.events - t) },
                trailing = { env -> PreviewButton { env.onPreview("event:${t.name}") } })
        })
    },
)

internal val CAMERA_FIT = Page(
    "fit", "Fit to camera", "Position and padding around the hole",
    Icons.Rounded.CenterFocusStrong, Illustration.CAMERA_FIT,
    listOf(
        Section("Position", Icons.Rounded.Straighten, listOf(
            SliderItem("Horizontal offset", "dp", -20f..20f, 0.5f, { it.offsetXDp }, { c, v -> c.copy(offsetXDp = v) }, live = true),
            SliderItem("Vertical offset", "dp", -10f..10f, 0.5f, { it.offsetYDp }, { c, v -> c.copy(offsetYDp = v) }, live = true),
            SliderItem("Gap beside camera", "dp", 0f..16f, 0.5f, { it.holePadHDp }, { c, v -> c.copy(holePadHDp = v) }, live = true),
            SliderItem("Padding above/below camera", "dp", 0f..12f, 0.5f, { it.holePadVDp }, { c, v -> c.copy(holePadVDp = v) }, live = true),
        )),
        Section("Preview on the phone", Icons.Rounded.BatteryChargingFull, listOf(
            CustomItem("Preview", "preview charging live activity") { env -> FitPreviewButtons(env) },
        )),
    ),
)

internal val LOCK = Page(
    "lock", "Lock screen", "Clock, bottom bar, player and always-on",
    Icons.Rounded.Lock, Illustration.LOCK,
    listOf(
        Section("General", Icons.Rounded.Tune, listOf(
            SwitchItem("Lock screen", { "Your xMorph clock with glass hours, a bottom bar for live activities, blurred buttons and a blurred notification sheet. Lock screen and always-on display" },
                { it.lockScreen }, { c, v -> c.copy(lockScreen = v) }),
            SwitchItem("Clock", { "Glass hours and outline minutes (Unbounded), date and weather; shrinks to one line when notifications arrive. Replaces the stock clock and At a Glance" },
                { it.lockClock }, { c, v -> c.copy(lockClock = v) }, visible = { it.lockScreen }),
            SwitchItem("Next alarm", { "Your next alarm (within a day) joins the date line" }, { it.lockAlarm }, { c, v -> c.copy(lockAlarm = v) }, visible = { it.lockScreen }),
            SwitchItem("Live weather icon", { "The weather icon moves gently on the lock screen (rain, clouds, sun…); still on always-on" },
                { it.lockWeatherAnim }, { c, v -> c.copy(lockWeatherAnim = v) }, visible = { it.lockScreen }),
        )),
        Section("Bottom bar", Icons.Rounded.Widgets, listOf(
            SwitchItem("Bottom bar", { "Music, timers, torch, charging and other activities in a blurred bar between the buttons, only there (not in the lock-screen notifications). Swipe sideways to switch" },
                { it.lockBar }, { c, v -> c.copy(lockBar = v) }, visible = { it.lockScreen }),
            SwitchItem("Tap for cards", { "Tap the bar: its activities grow into cards (music, timers, torch with brightness, Maps, charging, hotspot) over a blur; tap outside to close" },
                { it.lockStack }, { c, v -> c.copy(lockStack = v) }, visible = { it.lockScreen && it.lockBar }),
            SwitchItem("Goo swipe", { "Swiping the bar hands over to the next activity with a liquid bud instead of a fade" },
                { it.lockGoo }, { c, v -> c.copy(lockGoo = v) }, visible = { it.lockScreen && it.lockBar }),
            SwitchItem("Charging animation", { "Plugging in swells the bar, fills the charge ring with a glow and a green glow rises from the bottom" },
                { it.lockChargeAnim }, { c, v -> c.copy(lockChargeAnim = v) }, visible = { it.lockScreen }),
        )),
        Section("Music", Icons.Rounded.MusicNote, listOf(
            SwitchItem("Full player", { "Touch & hold music in the bar: big album art and controls over a blur of the cover's colours; stays as a dim glow on the always-on display" },
                { it.lockPlayer }, { c, v -> c.copy(lockPlayer = v) }, visible = { it.lockScreen && it.lockBar }),
            SwitchItem("Album colours on buttons", { "While the full-screen player is open, the torch and camera buttons take the cover's colours" },
                { it.lockPlayerButtons }, { c, v -> c.copy(lockPlayerButtons = v) }, visible = { it.lockScreen }),
            SwitchItem("Now Playing in the bar", { "Songs Pixel recognises (and \"Identify song\") show in the bar, also dim on the always-on display" },
                { it.lockNowPlaying }, { c, v -> c.copy(lockNowPlaying = v) }, visible = { it.lockScreen && it.lockBar }),
            SwitchItem("Identify songs automatically", { "When Pixel offers \"See what's playing\", tap it for you (once per detected song)" },
                { it.lockAutoIdentify }, { c, v -> c.copy(lockAutoIdentify = v) }, visible = { it.lockScreen && it.lockBar && it.lockNowPlaying }),
            SwitchItem("Hide mic indicator for song identification", { "Only while a song is being identified (the Google app listens for ~3 s); any other mic use still shows" },
                { it.lockHideIdMic }, { c, v -> c.copy(lockHideIdMic = v) }, visible = { it.lockScreen && it.lockBar && it.lockNowPlaying }),
            SwitchItem("Vibrate when a song is recognised", { "Now Playing buzzes when \"See what's playing\" finds the song; off mutes that buzz" },
                { it.lockNpVibrate }, { c, v -> c.copy(lockNpVibrate = v) }, visible = { it.lockScreen && it.lockBar && it.lockNowPlaying }),
        )),
        Section("Look", Icons.Rounded.Palette, listOf(
            SwitchItem("Blurred buttons", { "Torch and camera as blurred tinted circles (touch & hold as before)" },
                { it.lockButtons }, { c, v -> c.copy(lockButtons = v) }, visible = { it.lockScreen }),
            SwitchItem("Notification sheet", { "Lock-screen notifications sit on one blurred sheet as borderless rows" },
                { it.lockNotifSheet }, { c, v -> c.copy(lockNotifSheet = v) }, visible = { it.lockScreen }),
            SwitchItem("Hide fingerprint icon", { "The sensor still unlocks; only the icon is hidden" },
                { it.lockHideFingerprint }, { c, v -> c.copy(lockHideFingerprint = v) }, visible = { it.lockScreen }),
        )),
        Section("Motion", Icons.Rounded.Animation, listOf(
            SwitchItem("Oppo-style unlock", { "The lock screen fades and blurs away in place, then your home screen flies in (needs Pixel Launcher ticked in LSPosed)" },
                { it.lockUnlockAnim }, { c, v -> c.copy(lockUnlockAnim = v) }, visible = { it.lockScreen }),
            SwitchItem("New notification motion", { "On the lock screen and always-on only: a new notification springs in at the top (the unlocked shade stays stock)" },
                { it.lockNotifSpring }, { c, v -> c.copy(lockNotifSpring = v) }, visible = { it.lockScreen }),
            SwitchItem("Double-tap to sleep", { "Double-tap an empty part of the lock screen to turn the screen off" },
                { it.lockDoubleTapSleep }, { c, v -> c.copy(lockDoubleTapSleep = v) }, visible = { it.lockScreen }),
            SwitchItem("Light haptic ticks", { "Subtle ticks for the bar hand-off, opening cards and the player" },
                { it.lockTicks }, { c, v -> c.copy(lockTicks = v) }, visible = { it.lockScreen }),
        )),
    ),
)

internal val SIGNATURES = Page(
    "signatures", Names.SIGNATURES, "Leica, film and CCD looks in Pixel Camera",
    Icons.Rounded.PhotoCamera, Illustration.SIGNATURES,
    listOf(
        Section("General", Icons.Rounded.CameraAlt, listOf(
            SwitchItem(Names.SIGNATURES, {
                "In Pixel Camera: a \"${Names.SIGNATURE_ROW}\" row at the top of Photo settings, a live viewfinder tint and graded photos. " +
                    "Google's HDR+, Night Sight, zoom and Ultra HDR stay. Needs Pixel Camera in this module's LSPosed scope"
            }, { it.photoSignatures }, { c, v -> c.copy(photoSignatures = v) }),
        )),
        Section("Custom signatures", Icons.Rounded.AutoAwesome, listOf(
            CustomItem("Custom signatures", "cube json lut custom folder") {
                HelpBlock("Put <id>.cube and/or <id>.json in /sdcard/OmniPixel/PhotoSignatures to replace a built-in signature, then switch Photo Signatures off and on.")
            },
        )),
    ),
)

internal val APP_MOTION = Page(
    "motion", "App animations", "ColorOS-style open and close",
    Icons.Rounded.Animation, Illustration.APP_MOTION,
    listOf(Section("General", Icons.Rounded.Animation, listOf(
        SwitchItem("App open & close", { "The app races to the middle as a small card, then fills the screen; closing curves back into its icon (Pixel Launcher)" },
            { it.appMotion }, { c, v -> c.copy(appMotion = v) }),
        ChoiceItem("Animation style", { c ->
            when (c.motionStyle) {
                1 -> "Soft: the same motion, slower, with a long gentle slow-down at the end"
                2 -> "Fluid: springier; the app grows just past full screen and settles, icons land with a little give"
                else -> "Fast: the timing measured on ColorOS"
            }
        }, listOf("Fast" to 0L, "Soft" to 1L, "Fluid" to 2L), { it.motionStyle.toLong() },
            { c, v -> c.copy(motionStyle = v.toInt()) }, visible = { it.appMotion }),
    ))),
)

internal val FONT = Page(
    "font", "System font", "Google Sans Flex everywhere",
    Icons.Rounded.TextFields, Illustration.FONT,
    listOf(Section("General", Icons.Rounded.TextFields, listOf(
        CustomItem("System font: Google Sans Flex", "font google sans flex roboto typeface reboot") { env -> FontBlock(env) },
    ))),
)

/** Home grid order: hero, tall accent tile, then small tiles. */
internal val PAGES = listOf(ISLAND, LOCK, ACTIVITIES, POPUPS, CAMERA_FIT, SIGNATURES, APP_MOTION, FONT)
