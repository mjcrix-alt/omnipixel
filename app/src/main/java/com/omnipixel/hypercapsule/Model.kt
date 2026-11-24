package com.omnipixel.hypercapsule

import android.app.ActivityOptions
import android.app.PendingIntent
import android.graphics.Bitmap
import androidx.compose.ui.graphics.vector.ImageVector
import com.omnipixel.shared.ActivityKind
import com.omnipixel.shared.EventType

/** What sits to the left of the camera. */
sealed interface Glyph {
    /** Material icon; [tone] picks the dynamic colour role used to tint it. */
    data class Vector(val icon: ImageVector, val tone: Tone = Tone.Primary) : Glyph
    /** Full-colour picture: album art, caller photo. */
    data class Picture(val bitmap: Bitmap, val circle: Boolean) : Glyph
    /** Monochrome app small icon, tinted with [argb] (or primary when null). */
    data class Mono(val bitmap: Bitmap, val argb: Int?) : Glyph
    /** OPPO style: a glowing accent disc as tall as the pill with [icon] on it (flashlight). */
    data class Glow(val icon: ImageVector, val tone: Tone = Tone.Tertiary) : Glyph
}

/** What sits to the right of the camera in the compact pill. */
sealed interface Trailing {
    data object None : Trailing
    data class Text(val text: String, val tone: Tone = Tone.OnSurface) : Trailing
    /** Ticking clock. [base] is wall-clock ms: start time, or end time when [countDown]. */
    data class Chrono(val base: Long, val countDown: Boolean, val tone: Tone = Tone.OnSurface) : Trailing
    /** 0..1, or negative for indeterminate. */
    data class Progress(val fraction: Float) : Trailing
    data class Equalizer(val playing: Boolean) : Trailing
    data class Level(val percent: Int) : Trailing
    /** Charging started: level and whether it's charging fast (the OPPO style draws its own capsule). */
    data class Charging(val percent: Int, val fast: Boolean) : Trailing
    /** Small icon, optionally followed by short text (e.g. a device count). */
    data class Icon(val icon: ImageVector, val tone: Tone = Tone.OnSurface, val text: String? = null) : Trailing
}

/** Kinds of haptic feedback, matched to the island's animations. */
enum class Haptic {
    Expand, Collapse, Switch, Button, Tick, Long, Edge,
    /** OPPO style, timed to the motion: the drop pinching off the pill. */
    Pinch,
    /** The cards merging back into the pill. */
    Merge,
    /** An app's window landing in the island (squash). */
    Land,
    /** A drag crossing the point where letting go will act (dismiss / switch / shade). */
    Threshold,
}

/** Lets UI pieces (buttons, bubbles) give haptic feedback through the controller. */
val LocalHaptics = androidx.compose.runtime.staticCompositionLocalOf<(Haptic) -> Unit> { {} }

/** Slider detent haptic; the argument is the slider's position 0..1. */
val LocalSliderHaptic = androidx.compose.runtime.staticCompositionLocalOf<(Float) -> Unit> { {} }

enum class Tone { Primary, Secondary, Tertiary, Positive, Negative, Muted, OnSurface, /** ColorOS clock blue (timers, stopwatch). */ ClockBlue, /** Navigation green (Maps). */ NavGreen }

data class IslandAction(
    val label: String,
    val icon: ImageVector? = null,
    val tone: Tone = Tone.Secondary,
    val run: () -> Unit,
)

/** Playback state for the media card, with position extrapolation. */
data class MediaState(
    val playing: Boolean,
    val positionMs: Long,
    val durationMs: Long,
    val speed: Float,
    val updatedAtElapsed: Long,
    val playPause: () -> Unit,
    val next: (() -> Unit)?,
    val previous: (() -> Unit)?,
    val seekTo: ((Long) -> Unit)?,
    /** Colours taken from the album art (computed off the main thread, cached per track). */
    val palette: ArtPalette? = null,
    /** The session's custom actions (like, shuffle, repeat…), in the app's order. */
    val custom: List<IslandAction> = emptyList(),
    /** Where the sound is going (e.g. a Bluetooth headset), null for the phone speaker. */
    val output: String? = null,
    /** The app's launcher icon. */
    val appIcon: Bitmap? = null,
)

/** Album-art colours for the expanded media card (ARGB). */
data class ArtPalette(
    /** Card background, dark enough for white text. */
    val container: Int,
    /** Second gradient stop (a neighbouring hue). */
    val containerEnd: Int,
    /** Bright accent for the seek bar and play button. */
    val accent: Int,
    /** Content on the accent. */
    val onAccent: Int,
    /** The most vivid colour in the art (for glows and gradients). */
    val vibrant: Int = accent,
    /** The art, tiny and pre-blurred (drawn scaled up as the card's backdrop). */
    val backdrop: Bitmap? = null,
)

/** Something that stays in the island while it is happening. */
data class LiveActivity(
    val id: String,
    val kind: ActivityKind,
    val leading: Glyph,
    val trailing: Trailing,
    val title: String,
    val subtitle: String? = null,
    val progress: Float? = null,
    val actions: List<IslandAction> = emptyList(),
    val open: (() -> Unit)? = null,
    val media: MediaState? = null,
    val incoming: Boolean = false,
    /** App the activity belongs to (hidden while that app is open). */
    val pkg: String? = null,
    /** Flashlight strength control: current level, max level, setter. */
    val strength: Triple<Int, Int, (Int) -> Unit>? = null,
    /** When it last became active (uptime ms), to order otherwise equal activities (newest first). */
    val activeAt: Long = 0L,
    /** Hotspot: network name and connected devices (null when unknown). */
    val hotspot: HotspotInfo? = null,
)

/** A device on the hotspot; [blocked] = on the hotspot's blocked list (disconnected by us). */
data class HotspotDevice(val name: String, val mac: String, val blocked: Boolean)

class HotspotInfo(val ssid: String?, val devices: List<HotspotDevice>?, val setBlocked: (mac: String, blocked: Boolean) -> Unit)

/** A brief pop-up that shows, then shrinks back. */
data class IslandEvent(
    val type: EventType,
    val leading: Glyph,
    val trailing: Trailing,
    val open: (() -> Unit)? = null,
    /** How long it shows; null = the user's pop-up duration. */
    val durationMs: Long? = null,
    val seq: Long = nextSeq(),
) {
    companion object {
        private var counter = 0L
        @Synchronized fun nextSeq() = ++counter
    }
}

/**
 * Where the next app launched from the island should grow out of (screen px), set by the OPPO
 * island just before it opens an app, used once. The view is the island's window view.
 */
object IslandLaunch {
    /** SystemUI's ActivityStarterImpl (captured when SystemUI builds it). */
    @Volatile var starter: Any? = null
    @Volatile var lastPath: String = "none"
    /** Uptime until which a launch from the island is animating. */
    @Volatile var activeUntil = 0L
    /** Screen rect a launch reveals from (picked up by the Shell transition hook). */
    @Volatile var revealRect: android.graphics.Rect? = null
    /** Set while the lock screen's bar opens an activity (main thread). */
    @JvmField @Volatile var viaKeyguard = false

    /** Starts [intent] (an app's launch intent), through the keyguard when opened from the bar. */
    fun startIntent(ctx: android.content.Context, intent: android.content.Intent) {
        val st = starter
        if (viaKeyguard && st != null && runCatching {
                st.javaClass.getMethod("postStartActivityDismissingKeyguard", android.content.Intent::class.java, Int::class.javaPrimitiveType).invoke(st, intent, 0)
            }.isSuccess) return
        runCatching { ctx.startActivity(intent) }
    }
    /** true: SystemUI's ActivityTransitionAnimator; false: Shell scale-up from the rect. */
    const val USE_ANIMATOR = false
    /** Our launch controllers: the app window animates above the island's shape (see Hooks). */
    val ours: MutableSet<Any> = java.util.Collections.newSetFromMap(java.util.WeakHashMap())

    /**
     * Launch [pi] through SystemUI's ActivityStarter from a stand-in view placed exactly on the
     * pill / card (black, its corner radius), so ActivityTransitionAnimator grows the real window
     * out of it: one animation, the same one notifications use. False = not possible (caller
     * falls back to a plain send).
     */
    fun launchAnimated(pi: PendingIntent): Boolean {
        val r = source ?: return false
        val root = view as? android.view.ViewGroup ?: return false
        val st = starter ?: return false
        source = null
        return runCatching {
            val loc = IntArray(2); root.getLocationOnScreen(loc)
            // A SystemUI LaunchableView (the animator requires one), from SystemUI's classloader.
            val stand = runCatching {
                Class.forName("com.android.systemui.animation.view.LaunchableFrameLayout", false, st.javaClass.classLoader)
                    .getConstructor(android.content.Context::class.java).newInstance(root.context) as android.view.View
            }.getOrElse { android.view.View(root.context) }
            stand.background = android.graphics.drawable.GradientDrawable().apply {
                // Transparent: the animator draws this as an opaque "background" over the app
                // window until late in the launch (an empty black rect). Clear, the real window
                // shows inside the growing rounded crop from the start.
                setColor(android.graphics.Color.TRANSPARENT)
                // The animator reads the start radius from cornerRadii (null for a plain
                // cornerRadius, which made the shape start square).
                val rad = sourceRadius.takeIf { it > 0f } ?: (minOf(r.width(), r.height()) / 2f)
                cornerRadii = FloatArray(8) { rad }
            }
            val lp = android.widget.FrameLayout.LayoutParams(r.width(), r.height())
            lp.leftMargin = r.left - loc[0]; lp.topMargin = r.top - loc[1]
            root.addView(stand, lp)
            com.omnipixel.hypercapsule.Island.controller?.windowRef?.fullHeightFor(1500)
            stand.viewTreeObserver.addOnPreDrawListener(object : android.view.ViewTreeObserver.OnPreDrawListener {
                override fun onPreDraw(): Boolean {
                    stand.viewTreeObserver.removeOnPreDrawListener(this)
                    val ok = runCatching {
                        // Build the controller ourselves (the View overload went nowhere on A17).
                        val cl = st.javaClass.classLoader
                        val ctrlCls = Class.forName("com.android.systemui.animation.ActivityTransitionAnimator\$Controller", false, cl)
                        // R8 left fromView as a static method on the companion class.
                        val m = Class.forName("com.android.systemui.animation.ActivityTransitionAnimator\$Controller\$Companion", false, cl)
                            .getDeclaredMethod("fromView", android.view.View::class.java, Integer::class.java).apply { isAccessible = true }
                        val ctrl = (if (java.lang.reflect.Modifier.isStatic(m.modifiers)) m.invoke(null, stand, null)
                            else m.invoke(m.declaringClass.getDeclaredField("\$\$INSTANCE").get(null), stand, null)) ?: error("fromView returned null")
                        check(ctrlCls.isInstance(ctrl)) { "not a Controller" }
                        ours.add(ctrl)
                        st.javaClass.getMethod("startPendingIntentDismissingKeyguard", PendingIntent::class.java,
                            Runnable::class.java, ctrlCls).invoke(st, pi, null, ctrl)
                    }
                    if (ok.isSuccess) activeUntil = android.os.SystemClock.uptimeMillis() + 1200
                    lastPath = if (ok.isSuccess) "ActivityStarter(view)" else "fallback: ${ok.exceptionOrNull()?.cause ?: ok.exceptionOrNull()}"
                    com.omnipixel.xposed.Hooks.status["launchPath"] = lastPath
                    if (ok.isFailure) runCatching { pi.send(null, 0, null, null, null, null, ActivityOptions.makeBasic().apply {
                        @Suppress("DEPRECATION") setPendingIntentBackgroundActivityStartMode(ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED) }.toBundle()) }
                    stand.postDelayed({ runCatching { root.removeView(stand) } }, 1500)
                    return true
                }
            })
            stand.invalidate()
            true
        }.getOrElse { lastPath = "error: $it"; false }
    }

    @Volatile var source: android.graphics.Rect? = null
    /** Colour of what the launch grows out of (the pill's black, or a card's colour). */
    @Volatile var sourceColor: Int = 0xFF000000.toInt()
    /** Corner radius of what the launch grows out of (px; 0 = half the height, a pill). */
    @Volatile var sourceRadius: Float = 0f
    @Volatile var view: android.view.View? = null

    /** Options for an app launch from the island: grows out of [source] when one is set. */
    fun options(): ActivityOptions {
        val r = source
        val v = view
        source = null
        if (r != null && !r.isEmpty) {
            revealRect = android.graphics.Rect(r)
            activeUntil = android.os.SystemClock.uptimeMillis() + 1500
        }
        if (r != null && v != null && !r.isEmpty) {
            // The window is revealed from the pill / card's rect outwards (Shell honours clip
            // reveal for launches SystemUI starts). Coordinates are relative to [v] (the
            // island window, full width at the top of the screen).
            val loc = IntArray(2); v.getLocationOnScreen(loc)
            runCatching { return ActivityOptions.makeClipRevealAnimation(v, r.left - loc[0], r.top - loc[1], r.width(), r.height()) }
        }
        return ActivityOptions.makeBasic()
    }
}

/** SystemUI may start activities from the background; opt in so taps on the island work. */
fun PendingIntent.sendFromIsland() {
    // From the lock screen's bar: through SystemUI's ActivityStarter, which asks for the
    // PIN / fingerprint first and then opens the app (like a notification tap).
    if (IslandLaunch.viaKeyguard) {
        val st = IslandLaunch.starter
        if (st != null && runCatching {
                st.javaClass.getMethod("startPendingIntentDismissingKeyguard", PendingIntent::class.java).invoke(st, this)
            }.isSuccess) return
    }
    if (IslandLaunch.USE_ANIMATOR && IslandLaunch.launchAnimated(this)) return
    val opts = IslandLaunch.options()
    @Suppress("DEPRECATION")
    runCatching { opts.setPendingIntentBackgroundActivityStartMode(ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED) }
    runCatching { send(null, 0, null, null, null, null, opts.toBundle()) }
}
