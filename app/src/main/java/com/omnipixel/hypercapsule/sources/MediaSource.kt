package com.omnipixel.hypercapsule.sources

import android.graphics.Bitmap
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSession
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.SystemClock
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Forward10
import androidx.compose.material.icons.rounded.MoreHoriz
import androidx.compose.material.icons.rounded.MusicNote
import androidx.compose.material.icons.rounded.Repeat
import androidx.compose.material.icons.rounded.Replay10
import androidx.compose.material.icons.rounded.Shuffle
import androidx.compose.material.icons.rounded.ThumbDown
import androidx.compose.material.icons.rounded.ThumbUp
import com.omnipixel.hypercapsule.ArtPalette
import com.omnipixel.hypercapsule.Glyph
import com.omnipixel.hypercapsule.IslandAction
import com.omnipixel.hypercapsule.IslandController
import com.omnipixel.hypercapsule.LiveActivity
import com.omnipixel.hypercapsule.MediaState
import com.omnipixel.hypercapsule.Trailing
import com.omnipixel.hypercapsule.sendFromIsland
import com.omnipixel.shared.ActivityKind

/**
 * The playing media session. Shown while playing; kept for [PAUSE_GRACE_MS] after
 * pausing so it can be resumed from the expanded card, then removed.
 */
class MediaSource(private val c: IslandController) {
    private val msm = c.ctx.getSystemService(MediaSessionManager::class.java)
    private val callbacks = mutableMapOf<MediaController, MediaController.Callback>()
    private val artCache = mutableMapOf<String, Bitmap?>()
    /** Sessions found through media notifications (notification key -> token). */
    private val fromNotifications = mutableMapOf<String, MediaSession.Token>()
    private var listenerError: String? = null
    private var outcome = "idle"

    fun start() {
        try {
            msm.addOnActiveSessionsChangedListener({ list -> safe { onSessions(list ?: emptyList()) } }, null, c.main)
            onSessions(msm.getActiveSessions(null))
        } catch (t: Throwable) {
            // Fall back to sessions taken from media notifications (see onMediaNotification).
            listenerError = "${t.javaClass.simpleName}: ${t.message}"
            c.log("media session listener unavailable: $t")
        }
        report()
    }

    /** Media notifications carry their session token; this works without MEDIA_CONTENT_CONTROL. */
    fun onMediaNotification(key: String, token: MediaSession.Token) = safe {
        fromNotifications[key] = token
        track(MediaController(c.ctx, token))
        refresh()
    }

    fun onMediaNotificationRemoved(key: String) = safe {
        val token = fromNotifications.remove(key) ?: return@safe
        if (fromNotifications.values.none { it == token }) untrack(token)
        refresh()
    }

    private fun onSessions(list: List<MediaController>) {
        val keep = list.map { it.sessionToken }.toSet() + fromNotifications.values
        callbacks.keys.filter { it.sessionToken !in keep }.forEach { untrack(it.sessionToken) }
        list.forEach(::track)
        refresh()
    }

    private fun track(ctrl: MediaController) {
        if (callbacks.keys.any { it.sessionToken == ctrl.sessionToken }) return
        val token = ctrl.sessionToken
        val cb = object : MediaController.Callback() {
            override fun onPlaybackStateChanged(state: PlaybackState?) = safe { refresh() }
            override fun onMetadataChanged(metadata: MediaMetadata?) = safe { refresh() }
            override fun onSessionDestroyed() = safe { untrack(token); refresh() }
        }
        ctrl.registerCallback(cb, c.main)
        callbacks[ctrl] = cb
    }

    private fun untrack(token: MediaSession.Token) {
        callbacks.keys.filter { it.sessionToken == token }.forEach { ctrl ->
            callbacks.remove(ctrl)?.let { runCatching { ctrl.unregisterCallback(it) } }
        }
    }

    /** Runs on SystemUI's main looper: never let an exception escape. */
    private inline fun safe(fn: () -> Unit) {
        try { fn() } catch (t: Throwable) {
            c.log("media: $t")
            com.omnipixel.xposed.Hooks.status["mediaError"] = "${t.javaClass.simpleName}: ${t.message}"
        }
    }

    private fun report() {
        val mode = if (listenerError == null) "ok" else "notifications only (listener: $listenerError)"
        val playing = callbacks.keys.firstOrNull { it.playbackState?.state == PlaybackState.STATE_PLAYING }
        com.omnipixel.xposed.Hooks.status["media"] =
            "$mode, ${callbacks.size} session(s)" + (playing?.let { ", playing: ${it.packageName}" } ?: "") + ", $outcome"
    }

    private fun refresh() {
        try { refreshInner() } finally { report() }
    }

    /** Packages currently shown (activity id = "media:<pkg>") and when each last started playing. */
    private val shownPkgs = mutableSetOf<String>()
    private val activeAt = mutableMapOf<String, Long>()
    private val pausedSince = mutableMapOf<String, Long>()
    private val wasPlaying = mutableMapOf<String, Boolean>()
    private val expire = Runnable { safe { refresh() } }

    private fun isPlaying(ctrl: MediaController): Boolean {
        val st = ctrl.playbackState?.state
        // Buffering after play / next counts as playing for the UI (no ▶ flicker mid-track-change).
        return st == PlaybackState.STATE_PLAYING || st == PlaybackState.STATE_BUFFERING || st == PlaybackState.STATE_CONNECTING
    }

    /**
     * Remote sessions owned by Google Play services are other devices' Cast sessions (e.g. a Nest
     * someone else is playing to); they're left out unless the user wants them. An app casting
     * from this phone keeps its own (local-app) session and still shows.
     */
    private fun allowed(ctrl: MediaController): Boolean {
        if (c.config.showRemoteMedia) return true
        val remote = runCatching { ctrl.playbackInfo?.playbackType == MediaController.PlaybackInfo.PLAYBACK_TYPE_REMOTE }.getOrDefault(false)
        return !(remote && ctrl.packageName in REMOTE_OWNERS)
    }

    /**
     * One island activity per app with media. Playing ones show; a paused one stays for a while
     * (the island hides it after 5 s and removes it after [PAUSE_GRACE_MS]) but a session that is
     * paused when we first see it never shows, so it can't steal the pill.
     */
    private fun refreshInner() {
        val now = SystemClock.uptimeMillis()
        val byPkg = callbacks.keys.filter { it.metadata != null && allowed(it) }
            .groupBy { it.packageName }
            .mapValues { (_, l) -> l.firstOrNull(::isPlaying) ?: l.first() }
        val keep = mutableSetOf<String>()
        var nextExpiry = Long.MAX_VALUE
        for ((pkg, ctrl) in byPkg) {
            val playing = isPlaying(ctrl)
            if (playing) {
                pausedSince.remove(pkg)
                if (wasPlaying[pkg] != true) activeAt[pkg] = now
            } else {
                if (pkg !in shownPkgs) continue // paused and not showing: doesn't come up
                val since = pausedSince.getOrPut(pkg) { now }
                val grace = graceMs()
                if (now - since >= grace) continue
                if (grace != Long.MAX_VALUE) nextExpiry = minOf(nextExpiry, since + grace)
            }
            wasPlaying[pkg] = playing
            show(pkg, ctrl, playing)
            keep += pkg
        }
        (shownPkgs - keep).forEach { pkg ->
            c.remove(idFor(pkg))
            pausedSince.remove(pkg); wasPlaying.remove(pkg)
        }
        shownPkgs.clear(); shownPkgs += keep
        c.main.removeCallbacks(expire)
        if (nextExpiry != Long.MAX_VALUE) c.main.postAtTime(expire, nextExpiry + 50)
        outcome = if (keep.isEmpty()) "nothing playing" else "shown: ${keep.joinToString()}"
    }

    private fun idFor(pkg: String) = "$ID:$pkg"

    /**
     * How long a paused session stays an activity. OPPO hides it from the pill after the user's
     * time (controller) and drops it a minute later (still there for the cards meanwhile);
     * Classic drops it after the user's time. "Never" keeps it while the session exists.
     */
    private fun graceMs(): Long {
        val s = c.config.pausedHideMs
        return when {
            s < 0 -> Long.MAX_VALUE
            c.config.oppo -> maxOf(PAUSE_GRACE_MS, s + 1000)
            else -> s
        }
    }

    /** The settings changed: re-check what stays. */
    fun onConfigChanged() = safe { refresh() }

    private fun show(pkg: String, current: MediaController, isPlaying: Boolean) {
        val state = current.playbackState
        val md = current.metadata ?: return
        val title = md.getString(MediaMetadata.METADATA_KEY_TITLE) ?: md.getString(MediaMetadata.METADATA_KEY_DISPLAY_TITLE) ?: ""
        val artist = md.getString(MediaMetadata.METADATA_KEY_ARTIST) ?: md.getString(MediaMetadata.METADATA_KEY_ALBUM_ARTIST)
        val artKey = current.packageName + title
        val art = art(artKey, md)
        val tc = current.transportControls
        val actions = state?.actions ?: 0L
        val palette = art?.let { palette(artKey, it) }
        val custom = state?.customActions.orEmpty().take(3).map { ca ->
            IslandAction(ca.name?.toString() ?: "", customIcon(ca.action, ca.name?.toString())) {
                runCatching { tc.sendCustomAction(ca, null) }
            }
        }

        c.upsert(
            LiveActivity(
                id = idFor(pkg),
                kind = ActivityKind.MEDIA,
                leading = art?.let { Glyph.Picture(it, circle = false) } ?: Glyph.Vector(Icons.Rounded.MusicNote),
                trailing = Trailing.Equalizer(isPlaying),
                title = title,
                subtitle = artist,
                pkg = current.packageName,
                activeAt = activeAt[pkg] ?: 0L,
                open = {
                    current.sessionActivity?.sendFromIsland() ?: run {
                        c.ctx.packageManager.getLaunchIntentForPackage(current.packageName)
                            ?.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                            ?.let { com.omnipixel.hypercapsule.IslandLaunch.startIntent(c.ctx, it) }
                    }
                },
                media = MediaState(
                    playing = isPlaying,
                    positionMs = state?.position ?: 0L,
                    durationMs = md.getLong(MediaMetadata.METADATA_KEY_DURATION),
                    speed = state?.playbackSpeed?.takeIf { it > 0 } ?: 1f,
                    updatedAtElapsed = state?.lastPositionUpdateTime?.takeIf { it > 0 } ?: SystemClock.elapsedRealtime(),
                    playPause = { if (isPlaying) tc.pause() else tc.play() },
                    next = if (actions and PlaybackState.ACTION_SKIP_TO_NEXT != 0L) ({ tc.skipToNext() }) else null,
                    previous = if (actions and PlaybackState.ACTION_SKIP_TO_PREVIOUS != 0L) ({ tc.skipToPrevious() }) else null,
                    seekTo = if (actions and PlaybackState.ACTION_SEEK_TO != 0L) ({ ms: Long -> tc.seekTo(ms) }) else null,
                    palette = palette,
                    custom = custom,
                    output = outputName(current),
                    appIcon = appIcon(current.packageName),
                ),
            )
        )
    }

    private fun hide() {
        c.main.removeCallbacks(expire)
        shownPkgs.forEach { c.remove(idFor(it)) }
        shownPkgs.clear()
    }

    // ---------------------------------------------------------------- colours, icons, output

    private val palettes = mutableMapOf<String, ArtPalette>()
    private val pending = mutableSetOf<String>()
    private val worker by lazy { java.util.concurrent.Executors.newSingleThreadExecutor { r -> Thread(r, "OmniPixel-palette").apply { isDaemon = true } } }

    /** Cached palette, or null now and a refresh once it's been worked out on a worker thread. */
    private fun palette(key: String, art: Bitmap): ArtPalette? {
        palettes[key]?.let { return it }
        if (pending.add(key)) worker.execute {
            val monet = runCatching { c.ctx.getColor(android.R.color.system_accent1_400) }.getOrNull()
            val p = runCatching { extractPalette(art, monet) }.getOrNull()
            c.main.post {
                pending.remove(key)
                if (p != null) {
                    if (palettes.size > 12) palettes.clear()
                    palettes[key] = p
                    safe { refresh() }
                }
            }
        }
        return null
    }

    private val icons = mutableMapOf<String, Bitmap?>()

    private fun appIcon(pkg: String): Bitmap? = icons.getOrPut(pkg) {
        runCatching {
            val d = c.ctx.packageManager.getApplicationIcon(pkg)
            val size = 96
            val b = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
            val cv = android.graphics.Canvas(b)
            d.setBounds(0, 0, size, size)
            d.draw(cv)
            b
        }.getOrNull()
    }

    /** Name of the output device when it isn't the phone itself. */
    private fun outputName(ctrl: MediaController): String? = runCatching {
        val am = c.ctx.getSystemService(android.media.AudioManager::class.java)
        val devs = am.getDevices(android.media.AudioManager.GET_DEVICES_OUTPUTS)
        val ext = devs.firstOrNull {
            it.type == android.media.AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
                it.type == android.media.AudioDeviceInfo.TYPE_BLE_HEADSET ||
                it.type == android.media.AudioDeviceInfo.TYPE_WIRED_HEADPHONES ||
                it.type == android.media.AudioDeviceInfo.TYPE_USB_HEADSET
        }
        if (ctrl.playbackInfo?.playbackType == MediaController.PlaybackInfo.PLAYBACK_TYPE_REMOTE) "Cast"
        else ext?.productName?.toString()?.takeIf { it.isNotBlank() }
    }.getOrNull()

    private fun customIcon(action: String, name: String?): androidx.compose.ui.graphics.vector.ImageVector {
        val s = (action + " " + (name ?: "")).lowercase()
        return when {
            "dislike" in s || "thumbs_down" in s -> Icons.Rounded.ThumbDown
            "like" in s || "thumb" in s || "favorite" in s || "heart" in s -> Icons.Rounded.ThumbUp
            "shuffle" in s -> Icons.Rounded.Shuffle
            "repeat" in s -> Icons.Rounded.Repeat
            "rewind" in s || "back" in s -> Icons.Rounded.Replay10
            "forward" in s || "skip" in s -> Icons.Rounded.Forward10
            else -> Icons.Rounded.MoreHoriz
        }
    }

    /**
     * The session's art as is: Compose draws it directly (hardware bitmaps included), and scaling
     * it here meant a GPU read-back on SystemUI's main thread at every track change.
     */
    private fun art(key: String, md: MediaMetadata): Bitmap? = artCache.getOrPut(key) {
        if (artCache.size > 8) artCache.clear()
        md.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART)
            ?: md.getBitmap(MediaMetadata.METADATA_KEY_ART)
            ?: md.getBitmap(MediaMetadata.METADATA_KEY_DISPLAY_ICON)
    }

    companion object {
        const val ID = "media"
        /** Owners of remote (Cast) sessions that belong to other devices, not an app on this phone. */
        private val REMOTE_OWNERS = setOf("com.google.android.gms")
        private const val PAUSE_GRACE_MS = 60_000L
    }
}

/**
 * Colours of the art (saturation-weighted hue histogram on a 32 px copy): the dominant hue for the
 * card, the most vivid one for the accent / gradient end, and a tiny box-blurred copy of the art
 * for the card's backdrop (drawn scaled up, so it reads as a heavy blur at no per-frame cost).
 * Art with hardly any colour falls back to the wallpaper (Monet) accent [monet] instead of grey.
 * Runs on a worker thread.
 */
internal fun extractPalette(art: Bitmap, monet: Int? = null): ArtPalette {
    val src = if (art.config == Bitmap.Config.HARDWARE) art.copy(Bitmap.Config.ARGB_8888, false) else art
    val n = 32
    val small = Bitmap.createScaledBitmap(src, n, n, true)
    val px = IntArray(n * n)
    small.getPixels(px, 0, n, 0, 0, n, n)
    val bins = FloatArray(36); val satSum = FloatArray(36); val vivid = FloatArray(36)
    val hsv = FloatArray(3)
    for (c in px) {
        android.graphics.Color.colorToHSV(c, hsv)
        if (hsv[1] < 0.15f || hsv[2] < 0.1f) continue
        val b = ((hsv[0] / 10f).toInt()).coerceIn(0, 35)
        val w = hsv[1] * (0.3f + hsv[2])
        bins[b] += w; satSum[b] += hsv[1] * w
        vivid[b] += hsv[1] * hsv[1] * hsv[2]
    }
    var dom = 0; var vib = 0
    for (i in 1 until 36) { if (bins[i] > bins[dom]) dom = i; if (vivid[i] > vivid[vib]) vib = i }
    val colourful = bins[dom] > 1.2f
    fun hsvColor(h: Float, s: Float, v: Float) = android.graphics.Color.HSVToColor(floatArrayOf(((h % 360) + 360) % 360, s.coerceIn(0f, 1f), v.coerceIn(0f, 1f)))
    var domHue = dom * 10f + 5f
    var vibHue = vib * 10f + 5f
    var sat = if (colourful) (satSum[dom] / bins[dom]).coerceIn(0.35f, 0.75f) else 0f
    if (!colourful && monet != null) {
        // Grey / white art: take the wallpaper's accent so the card is never grey.
        android.graphics.Color.colorToHSV(monet, hsv)
        domHue = hsv[0]; vibHue = hsv[0] + 20f; sat = hsv[1].coerceIn(0.35f, 0.7f)
    }
    val vibSat = if (colourful) maxOf(sat, 0.6f) else sat
    // Backdrop: 24 px of the art, box-blurred three times.
    val bd = Bitmap.createScaledBitmap(src, 24, 24, true).copy(Bitmap.Config.ARGB_8888, true)
    repeat(3) { boxBlur(bd, 2) }
    return ArtPalette(
        container = hsvColor(domHue, sat * 0.85f, 0.26f),
        containerEnd = hsvColor(vibHue, vibSat * 0.8f, 0.34f),
        accent = hsvColor(vibHue, (vibSat + 0.05f).coerceAtMost(0.7f), 0.96f),
        onAccent = hsvColor(vibHue, vibSat * 0.9f, 0.16f),
        vibrant = hsvColor(vibHue, vibSat, 0.85f),
        backdrop = bd,
    )
}

/** In-place box blur of a small bitmap (radius in px). */
private fun boxBlur(b: Bitmap, r: Int) {
    val w = b.width; val h = b.height
    val src = IntArray(w * h); b.getPixels(src, 0, w, 0, 0, w, h)
    val tmp = IntArray(w * h)
    fun pass(from: IntArray, to: IntArray, horizontal: Boolean) {
        for (y in 0 until h) for (x in 0 until w) {
            var a = 0; var rr = 0; var g = 0; var bb = 0; var cnt = 0
            for (k in -r..r) {
                val xx = if (horizontal) (x + k).coerceIn(0, w - 1) else x
                val yy = if (horizontal) y else (y + k).coerceIn(0, h - 1)
                val c = from[yy * w + xx]
                a += c ushr 24; rr += (c shr 16) and 0xff; g += (c shr 8) and 0xff; bb += c and 0xff; cnt++
            }
            to[y * w + x] = ((a / cnt) shl 24) or ((rr / cnt) shl 16) or ((g / cnt) shl 8) or (bb / cnt)
        }
    }
    pass(src, tmp, true); pass(tmp, src, false)
    b.setPixels(src, 0, w, 0, 0, w, h)
}
