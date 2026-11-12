package com.hypercapsule.island.sources

import android.graphics.Bitmap
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.SystemClock
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.MusicNote
import com.hypercapsule.island.Glyph
import com.hypercapsule.island.IslandController
import com.hypercapsule.island.LiveActivity
import com.hypercapsule.island.MediaState
import com.hypercapsule.island.Trailing
import com.hypercapsule.island.sendFromIsland
import com.hypercapsule.shared.ActivityKind

/**
 * The playing media session. Shown while playing; kept for [PAUSE_GRACE_MS] after
 * pausing so it can be resumed from the expanded card, then removed.
 */
class MediaSource(private val c: IslandController) {
    private val msm = c.ctx.getSystemService(MediaSessionManager::class.java)
    private val callbacks = mutableMapOf<MediaController, MediaController.Callback>()
    private var shownToken: Any? = null
    private val artCache = mutableMapOf<String, Bitmap?>()
    private val removeAfterPause = Runnable { hide() }

    fun start() {
        runCatching {
            msm.addOnActiveSessionsChangedListener({ list -> onSessions(list ?: emptyList()) }, null, c.main)
            onSessions(msm.getActiveSessions(null))
        }.onFailure { c.log("media: $it") }
    }

    private fun onSessions(list: List<MediaController>) {
        callbacks.keys.filter { old -> list.none { it.sessionToken == old.sessionToken } }.forEach { old ->
            old.unregisterCallback(callbacks.remove(old)!!)
        }
        list.filter { ctrl -> callbacks.keys.none { it.sessionToken == ctrl.sessionToken } }.forEach { ctrl ->
            val cb = object : MediaController.Callback() {
                override fun onPlaybackStateChanged(state: PlaybackState?) = refresh()
                override fun onMetadataChanged(metadata: MediaMetadata?) = refresh()
                override fun onSessionDestroyed() = refresh()
            }
            ctrl.registerCallback(cb, c.main)
            callbacks[ctrl] = cb
        }
        refresh()
    }

    private fun refresh() {
        val ctrls = callbacks.keys
        val playing = ctrls.firstOrNull { it.playbackState?.state == PlaybackState.STATE_PLAYING }
        val current = playing ?: ctrls.firstOrNull { it.sessionToken == shownToken }
        if (current == null || current.metadata == null) { hide(); return }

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
