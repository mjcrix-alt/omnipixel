package com.omnipixel.hypercapsule.sources

import android.graphics.Bitmap
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSession
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.SystemClock
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.MusicNote
import com.omnipixel.hypercapsule.Glyph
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
    private var shownToken: Any? = null
    private val artCache = mutableMapOf<String, Bitmap?>()
    private val removeAfterPause = Runnable { safe { hide() } }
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

    private fun refreshInner() {
        val ctrls = callbacks.keys
        val playing = ctrls.firstOrNull { it.playbackState?.state == PlaybackState.STATE_PLAYING }
        val current = playing ?: ctrls.firstOrNull { it.sessionToken == shownToken }
        if (current == null) { outcome = "nothing playing"; hide(); return }
        if (current.metadata == null) { outcome = "no metadata from ${current.packageName}"; hide(); return }

        shownToken = current.sessionToken
        val state = current.playbackState
        val isPlaying = state?.state == PlaybackState.STATE_PLAYING
        c.main.removeCallbacks(removeAfterPause)
        if (!isPlaying) c.main.postDelayed(removeAfterPause, PAUSE_GRACE_MS)

        val md = current.metadata!!
        val title = md.getString(MediaMetadata.METADATA_KEY_TITLE) ?: md.getString(MediaMetadata.METADATA_KEY_DISPLAY_TITLE) ?: ""
        val artist = md.getString(MediaMetadata.METADATA_KEY_ARTIST) ?: md.getString(MediaMetadata.METADATA_KEY_ALBUM_ARTIST)
        val art = art(current.packageName + title, md)
        val tc = current.transportControls
        val actions = state?.actions ?: 0L

        c.upsert(
            LiveActivity(
                id = ID,
                kind = ActivityKind.MEDIA,
                leading = art?.let { Glyph.Picture(it, circle = false) } ?: Glyph.Vector(Icons.Rounded.MusicNote),
                trailing = Trailing.Equalizer(isPlaying),
                title = title,
                subtitle = artist,
                pkg = current.packageName,
                open = {
                    current.sessionActivity?.sendFromIsland() ?: run {
                        c.ctx.packageManager.getLaunchIntentForPackage(current.packageName)
                            ?.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                            ?.let { runCatching { c.ctx.startActivity(it) } }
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
                ),
            )
        )
        outcome = "shown: ${current.packageName}"
    }

    private fun hide() {
        c.main.removeCallbacks(removeAfterPause)
        shownToken = null
        c.remove(ID)
    }

    private fun art(key: String, md: MediaMetadata): Bitmap? = artCache.getOrPut(key) {
        if (artCache.size > 8) artCache.clear()
        val src = md.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART)
            ?: md.getBitmap(MediaMetadata.METADATA_KEY_ART)
            ?: md.getBitmap(MediaMetadata.METADATA_KEY_DISPLAY_ICON)
            ?: return@getOrPut null
        val max = 256
        if (src.width <= max && src.height <= max) src
        else Bitmap.createScaledBitmap(src, max, (max * src.height / src.width.toFloat()).toInt().coerceAtLeast(1), true)
    }

    companion object {
        const val ID = "media"
        private const val PAUSE_GRACE_MS = 60_000L
    }
}
