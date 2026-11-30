package com.omnipixel.app

import android.content.ClipData
import android.content.ClipboardManager
import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.KeyboardArrowUp
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Remove
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LargeTopAppBar
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import com.omnipixel.shared.ActivityKind
import com.omnipixel.shared.Config
import com.omnipixel.shared.EventType
import com.omnipixel.shared.IslandStyle
import kotlin.math.roundToInt

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(
    initial: Config,
    status: String?,
    safeMode: Boolean,
    cutout: android.graphics.Rect?,
    statusBarPx: Int,
    onChange: (Config) -> Unit,
    onPing: () -> Unit,
    onPreview: (String) -> Unit,
    onRestartSystemUi: () -> Unit,
    onRearm: () -> Unit,
    font: FontState? = null,
    onFont: (Boolean) -> Unit = {},
) {
    var cfg by remember { mutableStateOf(initial) }
    /** Calibration values while a slider is being dragged (drives the preview live). */
    var draft by remember { mutableStateOf<Config?>(null) }
    fun update(c: Config) { cfg = c; onChange(c) }
    val scroll = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()

    Scaffold(
        modifier = Modifier.nestedScroll(scroll.nestedScrollConnection),
        topBar = { LargeTopAppBar(title = { Text("OmniPixel") }, scrollBehavior = scroll) },
    ) { pad ->
        LazyColumn(
            Modifier.fillMaxSize(),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = pad.calculateTopPadding(), bottom = 32.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            item { StatusCard(status, safeMode, onPing, onRestartSystemUi, onRearm) }
            item { FeatureHeader("System font", "Through the OmniPixel root module; no separate font module needed.") }
            item {
                SettingCard {
                    val on = font?.wanted == true
                    SwitchRow(
                        "System font: Google Sans Flex",
                        when {
                            font == null -> "Needs root and the OmniPixel root module"
                            on && !font.mounted -> "Applies after a reboot"
                            !on && font.mounted -> "Stock font after a reboot"
                            else -> "Replaces Roboto everywhere. Applies after a reboot"
                        },
                        on,
                    ) { if (font != null) onFont(it) }
                    font?.autoOff?.let { line ->
                        // "YYYY-MM-DD HH:MM reason" from the module's boot guard.
                        val parts = line.split(' ', limit = 3)
                        val text = if (parts.size == 3) "Turned off automatically on ${parts[0]} ${parts[1]}: ${parts[2]}. The phone restarted with the stock font."
                        else "Turned off automatically: $line"
                        Text(
                            text,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                            modifier = Modifier.padding(start = 16.dp, end = 16.dp, bottom = 12.dp),
                        )
                    }
                }
            }
            item { FeatureHeader("App animations", "ColorOS-style app open and close in Pixel Launcher.") }
            item {
                SettingCard {
                    SwitchRow("App open & close", "The app races to the middle as a small card, then fills the screen; closing curves back into its icon",
                        cfg.appMotion) { update(cfg.copy(appMotion = it)) }
                }
            }
            item { FeatureHeader(com.omnipixel.shared.Names.SIGNATURES, "Leica, film and 2007-CCD signatures chosen in Pixel Camera's own Photo settings. Google's HDR+, Night Sight, zoom and Ultra HDR stay; only the signature is added.") }
            item {
                SettingCard {
                    SwitchRow(com.omnipixel.shared.Names.SIGNATURES,
                        "In Pixel Camera: a \"${com.omnipixel.shared.Names.SIGNATURE_ROW}\" row at the top of Photo settings, a live viewfinder tint and graded photos. Needs Pixel Camera ticked in this module's LSPosed scope. Custom signatures: put <id>.cube / <id>.json in /sdcard/OmniPixel/PhotoSignatures, then switch this off and on",
                        cfg.photoSignatures) { update(cfg.copy(photoSignatures = it)) }
                }
            }
            item { FeatureHeader("Lock screen", "Your xMorph clock with glass hours, a bottom bar for live activities, blurred buttons and a blurred notification sheet. Lock screen and always-on display.") }
            item {
                SettingCard {
                    SwitchRow("Lock screen", "Turn OmniPixel's lock screen on or off", cfg.lockScreen) { update(cfg.copy(lockScreen = it)) }
                    if (cfg.lockScreen) {
                        SwitchRow("Clock", "Glass hours and outline minutes (Unbounded), date and weather; shrinks to one line when notifications arrive. Replaces the stock clock and At a Glance",
                            cfg.lockClock) { update(cfg.copy(lockClock = it)) }
                        SwitchRow("Bottom bar", "Music, timers, torch, charging and other activities in a blurred bar between the buttons, only there (not in the lock-screen notifications). Swipe sideways to switch",
                            cfg.lockBar) { update(cfg.copy(lockBar = it)) }
                        if (cfg.lockBar) {
                            SwitchRow("Tap for cards", "Tap the bar: its activities grow into cards (music, timers, torch with brightness, Maps, charging, hotspot) over a blur; tap outside to close",
                                cfg.lockStack) { update(cfg.copy(lockStack = it)) }
                            SwitchRow("Goo swipe", "Swiping the bar hands over to the next activity with a liquid bud instead of a fade",
                                cfg.lockGoo) { update(cfg.copy(lockGoo = it)) }
                            SwitchRow("Full player", "Touch & hold music in the bar: big album art and controls over a blur of the cover's colours; stays as a dim glow on the always-on display",
                                cfg.lockPlayer) { update(cfg.copy(lockPlayer = it)) }
                            SwitchRow("Now Playing in the bar", "Songs Pixel recognises (and \"Identify song\") show in the bar, also dim on the always-on display",
                                cfg.lockNowPlaying) { update(cfg.copy(lockNowPlaying = it)) }
                            if (cfg.lockNowPlaying) {
                                SwitchRow("Identify songs automatically", "When Pixel offers \"See what's playing\", tap it for you (once per detected song)",
                                    cfg.lockAutoIdentify) { update(cfg.copy(lockAutoIdentify = it)) }
                                SwitchRow("Hide mic indicator for song identification", "Only while a song is being identified (the Google app listens for ~3 s); any other mic use still shows",
                                    cfg.lockHideIdMic) { update(cfg.copy(lockHideIdMic = it)) }
                                SwitchRow("Vibrate when a song is recognised", "Now Playing buzzes when \"See what's playing\" finds the song; off mutes that buzz",
                                    cfg.lockNpVibrate) { update(cfg.copy(lockNpVibrate = it)) }
                            }
                        }
                        SwitchRow("Blurred buttons", "Torch and camera as blurred tinted circles (touch & hold as before)",
                            cfg.lockButtons) { update(cfg.copy(lockButtons = it)) }
                        SwitchRow("Notification sheet", "Lock-screen notifications sit on one blurred sheet as borderless rows",
                            cfg.lockNotifSheet) { update(cfg.copy(lockNotifSheet = it)) }
                        SwitchRow("Hide fingerprint icon", "The sensor still unlocks; only the icon is hidden",
                            cfg.lockHideFingerprint) { update(cfg.copy(lockHideFingerprint = it)) }
                        SwitchRow("Double-tap to sleep", "Double-tap an empty part of the lock screen to turn the screen off",
                            cfg.lockDoubleTapSleep) { update(cfg.copy(lockDoubleTapSleep = it)) }
                        SwitchRow("Next alarm", "Your next alarm (within a day) joins the date line",
                            cfg.lockAlarm) { update(cfg.copy(lockAlarm = it)) }
                        SwitchRow("Live weather icon", "The weather icon moves gently on the lock screen (rain, clouds, sun…); still on always-on",
                            cfg.lockWeatherAnim) { update(cfg.copy(lockWeatherAnim = it)) }
                        SwitchRow("Charging animation", "Plugging in swells the bar, fills the charge ring with a glow and a green glow rises from the bottom",
                            cfg.lockChargeAnim) { update(cfg.copy(lockChargeAnim = it)) }
                        SwitchRow("Oppo-style unlock", "The lock screen fades and blurs away in place, then your home screen flies in (needs Pixel Launcher ticked in LSPosed)",
                            cfg.lockUnlockAnim) { update(cfg.copy(lockUnlockAnim = it)) }
                        SwitchRow("New notification motion", "On the lock screen and always-on only: a new notification springs in at the top (the unlocked shade stays stock)",
                            cfg.lockNotifSpring) { update(cfg.copy(lockNotifSpring = it)) }
                        SwitchRow("Album colours on buttons", "While the full-screen player is open, the torch and camera buttons take the cover's colours",
                            cfg.lockPlayerButtons) { update(cfg.copy(lockPlayerButtons = it)) }
                        SwitchRow("Light haptic ticks", "Subtle ticks for the bar hand-off, opening cards and the player",
                            cfg.lockTicks) { update(cfg.copy(lockTicks = it)) }
                    }
                }
            }
            item { FeatureHeader("HyperCapsule", "Dynamic island around the camera: live activities, pop-ups and swipe-home into the island.") }
            item {
                SettingCard {
                    SwitchRow("HyperCapsule", "Turn the island on or off", cfg.enabled) { update(cfg.copy(enabled = it)) }
                    Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
                        Text("Island style", style = MaterialTheme.typography.bodyLarge)
                        Text(
                            if (cfg.oppo) "OPPO: grows out of the camera and back into it, music shows art and a waveform, " +
                                "tap drips the cards out, more activities wait behind \"( )\" brackets"
                            else "Classic: the original HyperCapsule, with small bubbles beside the pill and a card that collapses on its own",
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Row(Modifier.padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            IslandStyle.entries.forEach { st ->
                                if (cfg.style == st) Button(onClick = {}) { Text(st.label) }
                                else OutlinedButton(onClick = { update(cfg.copy(style = st)) }) { Text(st.label) }
                            }
                        }
                    }
                }
            }

            section("Live activities", "Stay in the island while happening. Arrows set priority.")
            item { ActivitiesCard(cfg, ::update) }

            section("Brief pop-ups", "Shown for a moment, then the island shrinks back.")
            EventType.entries.groupBy { it.group }.forEach { (group, types) ->
                item(key = "group-$group") {
                    SettingCard {
                        Text(group, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.padding(start = 16.dp, top = 12.dp))
                        types.forEach { t ->
                            SwitchRow(t.label, null, t in cfg.events,
                                trailing = {
                                    IconButton(onClick = { onPreview("event:${t.name}") }) {
                                        Icon(Icons.Rounded.Visibility, contentDescription = "Preview")
                                    }
                                },
                            ) { on -> update(cfg.copy(events = if (on) cfg.events + t else cfg.events - t)) }
                        }
                    }
                }
            }

            section("Behaviour", null)
            item {
                SettingCard {
                    SwitchRow("Replace charging animation", if (cfg.oppo) "A green \"Charging\" capsule grows out of the camera (wider for fast charging) and the battery icon steps aside"
                        else "Show charging in the island instead of the status bar battery animation",
                        cfg.replaceChargingAnimation) { update(cfg.copy(replaceChargingAnimation = it)) }
                    SwitchRow("Hide duplicate status bar chips", "Hide stock call/Live Update chips the island already shows",
                        cfg.hideStockChips) { update(cfg.copy(hideStockChips = it)) }
                    if (cfg.oppo) SwitchRow("Swipe sideways to hide an activity", "With one activity, a sideways swipe hides it until it changes. Off: it springs back",
                        cfg.swipeToHide) { update(cfg.copy(swipeToHide = it)) }
                    SwitchRow("Go into the island instead of picture-in-picture", "Google Maps navigation shrinks into the island when you go home, instead of a floating window",
                        "com.google.android.apps.maps" in cfg.noPipApps) { on ->
                        update(cfg.copy(noPipApps = if (on) cfg.noPipApps + "com.google.android.apps.maps" else cfg.noPipApps - "com.google.android.apps.maps"))
                    }
                    SwitchRow("Hide status bar icons for island activities", "No timer, stopwatch, music or Live Update icon next to the clock while the island shows it. The notification stays in the shade",
                        cfg.hideIslandIcons) { update(cfg.copy(hideIslandIcons = it)) }
                    SwitchRow("Make room in the status bar", "Clock and icons slide aside around the island",
                        cfg.reflowStatusBar) { update(cfg.copy(reflowStatusBar = it)) }
                    SwitchRow("Expand for incoming calls", null, cfg.expandIncomingCalls) { update(cfg.copy(expandIncomingCalls = it)) }
                    SwitchRow("Haptics", null, cfg.haptics) { update(cfg.copy(haptics = it)) }
                    if (!cfg.oppo) SwitchRow("Tap small icons to switch", "Classic style: tapping an activity beside the pill makes it the main one, instead of opening it. Tap the pill to open it.",
                        cfg.bubbleTapSwaps) { update(cfg.copy(bubbleTapSwaps = it)) }
                    SwitchRow("Hide in full-screen apps", "Hide the island while an app hides the status bar (videos, games). Pop-ups still show",
                        cfg.hideInFullscreen) { update(cfg.copy(hideInFullscreen = it)) }
                    ChoiceRow(
                        "Hide paused media after",
                        if (cfg.oppo) "How long the music pill stays once you pause (cards still show it for a minute)"
                        else "How long paused media stays in the island",
                        PAUSE_CHOICES, cfg.pausedHideMs,
                    ) { update(cfg.copy(pausedHideMs = it)) }
                    ChoiceRow("Shade media player style", "The Pixel's own media player in the notification shade, Quick Settings and lock screen",
                        listOf("OPPO" to 1L, "Pixel" to 0L), if (cfg.shadeMediaOppo) 1L else 0L,
                    ) { update(cfg.copy(shadeMediaOppo = it == 1L)) }
                    SwitchRow("Show media playing on other devices", "E.g. a Nest speaker someone else is casting to (shown by Google Play services). Your own casting from an app still shows",
                        cfg.showRemoteMedia) { update(cfg.copy(showRemoteMedia = it)) }
                    SwitchRow("Hide an app's activity while it's open", "E.g. no music pill inside the music app, no call pill in the phone app",
                        cfg.hideForegroundApp) { update(cfg.copy(hideForegroundApp = it)) }
                    SwitchRow("Swipe home into the island", "Apps with an activity shrink into the camera when you swipe home (Pixel Launcher must be ticked in this module's LSPosed scope)",
                        cfg.flyIntoIsland) { update(cfg.copy(flyIntoIsland = it)) }
                    SliderRow("Pop-up duration", cfg.eventDurationMs / 1000f, 1f..6f, "s", step = 0.5f) {
                        update(cfg.copy(eventDurationMs = (it * 1000).toLong()))
                    }
                    if (!cfg.oppo) SliderRow("Auto-collapse expanded island", cfg.autoCollapseMs / 1000f, 3f..20f, "s", step = 1f) {
                        update(cfg.copy(autoCollapseMs = (it * 1000).toLong()))
                    }
                }
            }

            section("Fit around the camera", "Use the preview buttons while adjusting.")
            item {
                SettingCard {
                    IslandPreview(draft ?: cfg, cutout, statusBarPx, Modifier.padding(16.dp))
                    SliderRow("Horizontal offset", cfg.offsetXDp, -20f..20f, "dp", step = 0.5f,
                        onLive = { draft = cfg.copy(offsetXDp = it) }) { draft = null; update(cfg.copy(offsetXDp = it)) }
                    SliderRow("Vertical offset", cfg.offsetYDp, -10f..10f, "dp", step = 0.5f,
                        onLive = { draft = cfg.copy(offsetYDp = it) }) { draft = null; update(cfg.copy(offsetYDp = it)) }
                    SliderRow("Gap beside camera", cfg.holePadHDp, 0f..16f, "dp", step = 0.5f,
                        onLive = { draft = cfg.copy(holePadHDp = it) }) { draft = null; update(cfg.copy(holePadHDp = it)) }
                    SliderRow("Padding above/below camera", cfg.holePadVDp, 0f..12f, "dp", step = 0.5f,
                        onLive = { draft = cfg.copy(holePadVDp = it) }) { draft = null; update(cfg.copy(holePadVDp = it)) }
                    Row(Modifier.padding(16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilledTonalButton(onClick = { onPreview("charging") }) { Text("Charging") }
                        if (cfg.oppo) FilledTonalButton(onClick = { onPreview("charging-fast") }) { Text("Fast") }
                        FilledTonalButton(onClick = { onPreview("activity") }) { Text("Live activity") }
                        OutlinedButton(onClick = { onPreview("clear") }) { Text("Clear") }
                    }
                }
            }

            section("Gestures", null)
            item {
                SettingCard {
                    Text(
                        if (cfg.oppo) "Tap to drop out the cards (one per activity) · Hold to open the app · " +
                            "Swipe sideways to dismiss, or to switch when several are running · Swipe down for the shade · " +
                            "Cards stay until you tap outside them or swipe them up; tap a card to open its app. " +
                            "Paused music leaves the island after 5 s and comes back when it plays."
                        else "Tap to expand · Hold to open the app · Swipe up to collapse · Swipe down to expand · " +
                            "Tap the small bubble to swap the two running activities.",
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.padding(16.dp),
                    )
                }
            }
        }
    }
}

private fun LazyListScope.section(title: String, subtitle: String?) {
    item(key = "section-$title") {
        Column(Modifier.padding(start = 8.dp, top = 14.dp, bottom = 2.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.primary)
            subtitle?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
        }
    }
}

/** Top of each OmniPixel feature's group of settings. */
@Composable
private fun FeatureHeader(name: String, description: String) {
    Column(Modifier.fillMaxWidth().padding(top = 18.dp, bottom = 2.dp, start = 4.dp, end = 4.dp)) {
        Text(name, style = MaterialTheme.typography.headlineSmall, color = MaterialTheme.colorScheme.primary)
        Text(description, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun SettingCard(content: @Composable () -> Unit) {
    Card(
        shape = RoundedCornerShape(24.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
        modifier = Modifier.fillMaxWidth(),
    ) { Column { content() } }
}

@Composable
private fun SwitchRow(
    title: String,
    subtitle: String?,
    checked: Boolean,
    trailing: (@Composable () -> Unit)? = null,
    onChange: (Boolean) -> Unit,
) {
    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            subtitle?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
        }
        trailing?.invoke()
        Switch(checked = checked, onCheckedChange = onChange)
    }
}

/** Slider with − / + buttons on either side that nudge the value by [step]. */
@Composable
private fun SliderRow(
    title: String,
    value: Float,
    range: ClosedFloatingPointRange<Float>,
    unit: String,
    step: Float,
    onLive: (Float) -> Unit = {},
    onDone: (Float) -> Unit,
) {
    var v by remember(value) { mutableFloatStateOf(value) }
    fun nudge(delta: Float) {
        // Snap to the step grid so repeated taps land on round values.
        v = (((v + delta) / step).roundToInt() * step).coerceIn(range.start, range.endInclusive)
        onDone(v)
    }
    Column(Modifier.padding(horizontal = 8.dp, vertical = 4.dp)) {
        Row(Modifier.padding(horizontal = 8.dp)) {
            Text(title, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
            Text("${(v * 10).roundToInt() / 10f} $unit", style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = { nudge(-step) }, enabled = v > range.start) {
                Icon(Icons.Rounded.Remove, contentDescription = "Decrease $title")
            }
            Slider(
                value = v,
                onValueChange = { v = it; onLive(it) },
                valueRange = range,
                onValueChangeFinished = { onDone(v) },
                modifier = Modifier.weight(1f),
            )
            IconButton(onClick = { nudge(step) }, enabled = v < range.endInclusive) {
                Icon(Icons.Rounded.Add, contentDescription = "Increase $title")
            }
        }
    }
}

@Composable
private fun ActivitiesCard(cfg: Config, update: (Config) -> Unit) {
    SettingCard {
        cfg.priority.forEachIndexed { i, kind ->
            SwitchRow(kind.label, kind.description, kind in cfg.activities, trailing = {
                IconButton(enabled = i > 0, onClick = { update(cfg.copy(priority = cfg.priority.swap(i, i - 1))) }) {
                    Icon(Icons.Rounded.KeyboardArrowUp, "Higher priority")
                }
                IconButton(enabled = i < cfg.priority.lastIndex, onClick = { update(cfg.copy(priority = cfg.priority.swap(i, i + 1))) }) {
                    Icon(Icons.Rounded.KeyboardArrowDown, "Lower priority")
                }
            }) { on -> update(cfg.copy(activities = if (on) cfg.activities + kind else cfg.activities - kind)) }
        }
    }
}

private fun List<ActivityKind>.swap(a: Int, b: Int) = toMutableList().also { val t = it[a]; it[a] = it[b]; it[b] = t }

@Composable
private fun StatusCard(status: String?, safeMode: Boolean, onPing: () -> Unit, onRestart: () -> Unit, onRearm: () -> Unit) {
    Card(
        shape = RoundedCornerShape(28.dp),
        colors = CardDefaults.cardColors(
            containerColor = if (safeMode) MaterialTheme.colorScheme.errorContainer else MaterialTheme.colorScheme.primaryContainer,
        ),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    when {
                        safeMode -> "Safe mode — SystemUI kept crashing"
                        status == null -> "Not active"
                        else -> "Active in SystemUI"
                    },
                    style = MaterialTheme.typography.titleLarge,
                    modifier = Modifier.weight(1f),
                )
                if (status != null) {
                    val ctx = LocalContext.current
                    IconButton(onClick = {
                        ctx.getSystemService(ClipboardManager::class.java)
                            ?.setPrimaryClip(ClipData.newPlainText("OmniPixel status", status))
                        Toast.makeText(ctx, "Status copied", Toast.LENGTH_SHORT).show()
                    }) { Icon(Icons.Rounded.ContentCopy, "Copy status") }
                }
                IconButton(onClick = onPing) { Icon(Icons.Rounded.Refresh, "Refresh status") }
            }
            Text(
                status ?: "Enable OmniPixel in LSPosed (System UI, Pixel Launcher and Clock in scope), then restart SystemUI.",
                style = MaterialTheme.typography.bodySmall.copy(fontFamily = if (status != null) FontFamily.Monospace else null),
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (safeMode) Button(onClick = onRearm) { Text("Re-arm & restart SystemUI") }
                else FilledTonalButton(onClick = onRestart) { Text("Restart SystemUI") }
                Spacer(Modifier.width(1.dp))
            }
        }
    }
}


private val PAUSE_CHOICES = listOf(
    "Immediately" to 0L, "3 s" to 3_000L, "5 s" to 5_000L, "10 s" to 10_000L,
    "30 s" to 30_000L, "1 min" to 60_000L, "5 min" to 300_000L, "Never" to -1L,
)

/** A titled row of choice chips. */
@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
private fun ChoiceRow(title: String, subtitle: String?, options: List<Pair<String, Long>>, selected: Long, onSelect: (Long) -> Unit) {
    Column(Modifier.padding(horizontal = 16.dp, vertical = 10.dp)) {
        Text(title, style = MaterialTheme.typography.bodyLarge)
        subtitle?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
        androidx.compose.foundation.layout.FlowRow(
            Modifier.padding(top = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            options.forEach { (label, value) ->
                androidx.compose.material3.FilterChip(
                    selected = value == selected,
                    onClick = { onSelect(value) },
                    label = { Text(label) },
                )
            }
        }
    }
}
