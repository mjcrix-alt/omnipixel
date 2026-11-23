package com.omnipixel.hypercapsule.sources

import android.app.Notification
import android.media.session.MediaSession
import android.app.PendingIntent
import android.app.Person
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.Icon
import android.os.Bundle
import android.os.SystemClock
import android.service.notification.StatusBarNotification
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AvTimer
import androidx.compose.material.icons.rounded.Call
import androidx.compose.material.icons.rounded.CallEnd
import androidx.compose.material.icons.rounded.FiberManualRecord
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material.icons.rounded.Timer
import androidx.compose.material.icons.rounded.Close
import com.omnipixel.hypercapsule.Glyph
import com.omnipixel.hypercapsule.Island
import com.omnipixel.hypercapsule.IslandAction
import com.omnipixel.hypercapsule.IslandController
import com.omnipixel.hypercapsule.LiveActivity
import com.omnipixel.hypercapsule.Tone
import com.omnipixel.hypercapsule.Trailing
import com.omnipixel.hypercapsule.sendFromIsland
import com.omnipixel.shared.ActivityKind
import com.omnipixel.shared.Ipc

/**
 * Calls, timers/stopwatches and Live Updates, read from SystemUI's own notification
 * listener (hooked in Hooks.kt). Ordinary notifications are ignored — the island never
 * shows them. Media notifications are only tracked so the stock media chip can be hidden.
 */
class NotificationSource(private val c: IslandController) {
    private val tracked = mutableMapOf<String, StatusBarNotification>()
    private val mediaKeys = mutableSetOf<String>()

    fun start() {
        // Pick up anything already ongoing (e.g. a running timer when SystemUI restarts).
        listOf(1500L, 6000L).forEach { delay -> c.main.postDelayed({ loadActive() }, delay) }
    }

    private fun loadActive() {
        val listener = Island.notificationListener ?: return
        val active = runCatching {
            @Suppress("UNCHECKED_CAST")
            listener.javaClass.getMethod("getActiveNotifications").invoke(listener) as Array<StatusBarNotification>?
        }.getOrNull() ?: return
        active.forEach(::onPosted)
    }

    /** Re-evaluate everything (after settings change). */
    fun refreshAll() {
        tracked.values.toList().forEach(::onPosted)
        mediaKeys.forEach { c.markShown(it, ActivityKind.MEDIA in c.config.activities) }
    }

    fun onRemoved(sbn: StatusBarNotification) {
        if (mediaKeys.remove(sbn.key)) {
            c.markShown(sbn.key, false)
            c.media.onMediaNotificationRemoved(sbn.key)
        }
        if (tracked.remove(sbn.key) != null && !c.suspendIfForeground(sbn.key, sbn.key)) c.remove(sbn.key, sbn.key)
        recordStart.remove(sbn.key)
    }

    fun onPosted(sbn: StatusBarNotification) {
        if (sbn.packageName == Ipc.MODULE_PKG) return
        val n = sbn.notification
        val x = n.extras ?: Bundle.EMPTY

        if (x.containsKey(Notification.EXTRA_MEDIA_SESSION)) {
            mediaKeys += sbn.key
            c.markShown(sbn.key, ActivityKind.MEDIA in c.config.activities)
            x.getParcelable(Notification.EXTRA_MEDIA_SESSION, MediaSession.Token::class.java)
                ?.let { c.media.onMediaNotification(sbn.key, it) }
            return
        }

        val activity = runCatching { classify(sbn, n, x) }.onFailure { c.log("notif ${sbn.key}: $it") }.getOrNull()
        if (activity == null) {
            if (tracked.remove(sbn.key) != null) c.remove(sbn.key, sbn.key)
            return
        }
        tracked[sbn.key] = sbn
        c.upsert(activity.copy(pkg = activity.pkg ?: sbn.packageName), sbn.key)
    }

    // ------------------------------------------------------------------ classification

    private fun classify(sbn: StatusBarNotification, n: Notification, x: Bundle): LiveActivity? {
        val ongoing = n.flags and Notification.FLAG_ONGOING_EVENT != 0
        if (n.flags and Notification.FLAG_GROUP_SUMMARY != 0) return null
        val callType = x.getInt(EXTRA_CALL_TYPE, 0)

        return when {
            callType != 0 || (n.category == Notification.CATEGORY_CALL && ongoing) -> call(sbn, n, x, callType)
            isScreenRecord(sbn, n) -> screenRecord(sbn, n, x)
            isTimer(sbn, n, x, ongoing) -> timer(sbn, n, x)
            isLiveUpdate(n, x, ongoing) -> liveUpdate(sbn, n, x)
            else -> null
        }
    }

    /** SystemUI's own screen recorder: ongoing notification on its `screen_record` channel. */
    private fun isScreenRecord(sbn: StatusBarNotification, n: Notification): Boolean {
        val running = n.flags and (Notification.FLAG_ONGOING_EVENT or Notification.FLAG_FOREGROUND_SERVICE) != 0
        return running && sbn.packageName == Ipc.SYSTEMUI_PKG && n.channelId == SCREEN_RECORD_CHANNEL
    }

    private val recordStart = mutableMapOf<String, Long>()

    private fun screenRecord(sbn: StatusBarNotification, n: Notification, x: Bundle): LiveActivity {
        // The recorder's notification shows a chronometer from `when`; fall back to first sighting.
        val start = if (x.getBoolean(Notification.EXTRA_SHOW_CHRONOMETER) && n.`when` > 0) n.`when`
        else recordStart.getOrPut(sbn.key) { sbn.postTime }
        val stop = n.actions?.firstOrNull { it.title?.toString()?.contains("stop", ignoreCase = true) == true }
            ?: n.actions?.firstOrNull()
        return LiveActivity(
            id = sbn.key,
            kind = ActivityKind.SCREEN_RECORD,
            leading = Glyph.Vector(Icons.Rounded.FiberManualRecord, Tone.Negative),
            trailing = Trailing.Chrono(start, countDown = false, tone = Tone.Negative),
            title = x.text(Notification.EXTRA_TITLE) ?: "Screen recording",
            subtitle = x.text(Notification.EXTRA_TEXT),
            actions = listOfNotNull(stop?.let { a ->
                IslandAction(a.title?.toString() ?: "Stop", Icons.Rounded.Stop, Tone.Negative) { a.actionIntent?.sendFromIsland() }
            }),
            open = n.contentIntent?.let { pi -> { pi.sendFromIsland() } },
        )
    }

    private fun isTimer(sbn: StatusBarNotification, n: Notification, x: Bundle, ongoing: Boolean): Boolean {
        if (!ongoing) return false
        if (n.category == CATEGORY_STOPWATCH) return true
        if (sbn.packageName.contains("deskclock")) {
            // Clock's timers & stopwatch (not alarms, which ring full-screen anyway).
            return n.category != Notification.CATEGORY_ALARM || x.getBoolean(Notification.EXTRA_SHOW_CHRONOMETER)
        }
        if (metricOf(x)?.chronoBase != null) return true // MetricStyle timer/stopwatch
        return x.getBoolean(Notification.EXTRA_SHOW_CHRONOMETER) && x.getBoolean(Notification.EXTRA_CHRONOMETER_COUNT_DOWN)
    }

    private fun isLiveUpdate(n: Notification, x: Bundle, ongoing: Boolean): Boolean {
        if (n.flags and FLAG_PROMOTED_ONGOING != 0) return true
        if (!ongoing) return false
        if (x.getBoolean(EXTRA_REQUEST_PROMOTED)) return true
        // Ongoing progress (Play Store downloads, Telegram uploads, etc.).
        return progressOf(x) != null
    }

    // ------------------------------------------------------------------ builders

    private fun call(sbn: StatusBarNotification, n: Notification, x: Bundle, callType: Int): LiveActivity {
        val incoming = callType == CALL_TYPE_INCOMING
        val person = x.getParcelable(EXTRA_CALL_PERSON, Person::class.java)
        val name = person?.name?.toString() ?: x.text(Notification.EXTRA_TITLE) ?: "Call"
        val photo = person?.icon?.let(::bitmap)
        val actions = buildList {
            if (incoming) {
                x.getParcelable(EXTRA_DECLINE_INTENT, PendingIntent::class.java)?.let {
                    add(IslandAction("Decline", Icons.Rounded.CallEnd, Tone.Negative) { it.sendFromIsland() })
                }
                x.getParcelable(EXTRA_ANSWER_INTENT, PendingIntent::class.java)?.let {
                    add(IslandAction("Answer", Icons.Rounded.Call, Tone.Positive) { it.sendFromIsland() })
                }
            } else {
                // Extra call actions (mute, speaker…) first, hang up last.
                addAll(notificationActions(n, limit = 2))
                x.getParcelable(EXTRA_HANG_UP_INTENT, PendingIntent::class.java)?.let {
                    add(IslandAction("Hang up", Icons.Rounded.CallEnd, Tone.Negative) { it.sendFromIsland() })
                }
            }
        }
        val chrono = !incoming && (n.`when` > 0) && (x.getBoolean(Notification.EXTRA_SHOW_CHRONOMETER) || callType == CALL_TYPE_ONGOING)
        return LiveActivity(
            id = sbn.key,
            kind = ActivityKind.CALL,
            leading = photo?.let { Glyph.Picture(it, circle = true) } ?: Glyph.Vector(Icons.Rounded.Call, Tone.Positive),
            trailing = when {
                incoming -> Trailing.Text("Incoming", Tone.Positive)
                chrono -> Trailing.Chrono(n.`when`, countDown = false, tone = Tone.Positive)
                else -> Trailing.Text(x.text(Notification.EXTRA_TEXT) ?: "Call", Tone.Positive)
            },
            title = name,
            subtitle = x.text(Notification.EXTRA_TEXT),
            actions = actions,
            open = n.contentIntent?.let { pi -> { pi.sendFromIsland() } },
            incoming = incoming,
        )
    }

    private fun timer(sbn: StatusBarNotification, n: Notification, x: Bundle): LiveActivity {
        val chrono = x.getBoolean(Notification.EXTRA_SHOW_CHRONOMETER) && n.`when` > 0
        val countDown = x.getBoolean(Notification.EXTRA_CHRONOMETER_COUNT_DOWN)
        // Android 17 MetricStyle (e.g. Google Clock's stopwatch): no title/text/chronometer,
        // the time is a "metric" with a zero point on the elapsedRealtime clock.
        val metric = if (chrono) null else metricOf(x)
        val metricBase = metric?.chronoBase
        // Clock says which it is in its channel ("Stopwatch v2" / timers); else guess.
        val channel = n.channelId?.lowercase().orEmpty()
        val stopwatch = if ("stopwatch" in channel) true else if ("timer" in channel) false else n.category == CATEGORY_STOPWATCH || (chrono && !countDown) ||
            metric?.label?.contains("stopwatch", ignoreCase = true) == true ||
            (metricBase != null && metric?.countDown != true)
        val title = x.text(Notification.EXTRA_TITLE) ?: metric?.label ?: if (stopwatch) "Stopwatch" else "Timer"
        val text = x.text(Notification.EXTRA_TEXT)
        return LiveActivity(
            id = sbn.key,
            kind = ActivityKind.TIMER,
            leading = if (stopwatch) Glyph.Vector(Icons.Rounded.AvTimer, Tone.ClockBlue) else Glyph.Vector(com.omnipixel.hypercapsule.Glyphs.Hourglass, Tone.ClockBlue),
            trailing = when {
                chrono -> Trailing.Chrono(n.`when`, countDown, Tone.ClockBlue)
                metricBase != null -> Trailing.Chrono(metricBase, metric?.countDown == true, Tone.ClockBlue)
                metric?.text != null -> Trailing.Text(metric.text, Tone.ClockBlue)
                else -> Trailing.Text(shortText(x) ?: text ?: title, Tone.ClockBlue)
            },
            title = title,
            subtitle = if (chrono || metricBase != null) text else null,
            actions = notificationActions(n, limit = 3),
            open = n.contentIntent?.let { pi -> { pi.sendFromIsland() } },
        )
    }

    private fun liveUpdate(sbn: StatusBarNotification, n: Notification, x: Bundle): LiveActivity {
        if (n.category == Notification.CATEGORY_NAVIGATION) navigation(sbn, n, x)?.let { return it }
        val title = x.text(Notification.EXTRA_TITLE) ?: appLabel(sbn.packageName)
        val text = x.text(Notification.EXTRA_TEXT) ?: x.text(Notification.EXTRA_SUB_TEXT)
        val progress = progressOf(x)
        val chrono = x.getBoolean(Notification.EXTRA_SHOW_CHRONOMETER) && n.`when` > 0
        val short = shortText(x)
        val metric = metricOf(x)
        val tint = n.color.takeIf { it != Notification.COLOR_DEFAULT && it != 0 }
        val icon = n.smallIcon?.let(::bitmap)
        return LiveActivity(
            id = sbn.key,
            kind = ActivityKind.LIVE_UPDATE,
            leading = icon?.let { Glyph.Mono(it, tint) } ?: Glyph.Vector(Icons.Rounded.Timer),
            trailing = when {
                short != null -> Trailing.Text(short, Tone.Primary)
                metric?.chronoBase != null -> Trailing.Chrono(metric.chronoBase, metric.countDown, Tone.Primary)
                metric?.text != null -> Trailing.Text(metric.text, Tone.Primary)
                progress != null -> Trailing.Progress(progress)
                chrono -> Trailing.Chrono(n.`when`, x.getBoolean(Notification.EXTRA_CHRONOMETER_COUNT_DOWN), Tone.Primary)
                else -> Trailing.Text(title.take(18), Tone.OnSurface)
            },
            title = title,
            subtitle = text,
            progress = progress,
            actions = notificationActions(n, limit = 3),
            open = n.contentIntent?.let { pi -> { pi.sendFromIsland() } },
        )
    }

    /**
     * Turn-by-turn navigation (Google Maps): "120 m · Turn left onto Rahoon Rd" → pill: the
     * manoeuvre arrow + "120 m"; card: the arrow big, "120 m" bold, the instruction as the label,
     * the arrival time, End as a red stop button. The route progress isn't shown (it barely moves).
     */
    private fun navigation(sbn: StatusBarNotification, n: Notification, x: Bundle): LiveActivity? {
        val title = x.text(Notification.EXTRA_TITLE) ?: return null
        val parts = title.split(" · ", " • ", limit = 2)
        val dist = parts.getOrNull(0)?.trim()?.takeIf { parts.size == 2 && it.length <= 10 }
        val instruction = if (dist != null) parts[1].trim() else title
        val eta = x.text(Notification.EXTRA_SUB_TEXT) ?: x.text(Notification.EXTRA_TEXT)
        val arrow = (n.getLargeIcon() ?: n.smallIcon)?.let(::bitmap)
        return LiveActivity(
            id = sbn.key,
            kind = ActivityKind.LIVE_UPDATE,
            leading = arrow?.let { Glyph.Mono(it, 0xFF4ADE80.toInt()) } ?: Glyph.Vector(Icons.Rounded.Timer, Tone.NavGreen),
            // No distance ("Walk north-east on …"): the pill keeps to the arrival time / a short
            // word, never the whole sentence (it pushed the clock off the status bar).
            trailing = Trailing.Text(dist ?: eta?.removePrefix("Arrive ")?.take(8) ?: "Go", Tone.NavGreen),
            title = dist ?: instruction,
            subtitle = listOfNotNull(if (dist != null) instruction else null, eta).joinToString(" · ").ifBlank { null },
            actions = (n.actions ?: emptyArray()).filter { it.actionIntent != null && !it.title.isNullOrBlank() }.take(2)
                .map { a -> IslandAction(a.title.toString(), Icons.Rounded.Close, Tone.Negative) { a.actionIntent.sendFromIsland() } },
            open = n.contentIntent?.let { pi -> { pi.sendFromIsland() } },
            pkg = sbn.packageName,
        )
    }

    // ------------------------------------------------------------------ helpers

    private fun notificationActions(n: Notification, limit: Int): List<IslandAction> =
        (n.actions ?: emptyArray())
            .filter { it.actionIntent != null && it.remoteInputs.isNullOrEmpty() && !it.title.isNullOrBlank() }
            .take(limit)
            .map { a -> IslandAction(a.title.toString(), tone = Tone.Secondary) { a.actionIntent.sendFromIsland() } }

    /** 0..1, -1 for indeterminate, or null when there is no progress. */
    private fun progressOf(x: Bundle): Float? {
        if (x.getBoolean(Notification.EXTRA_PROGRESS_INDETERMINATE)) return -1f
        val max = x.getInt(Notification.EXTRA_PROGRESS_MAX, 0).takeIf { it > 0 } ?: progressStyleMax(x) ?: return null
        val cur = x.getInt(Notification.EXTRA_PROGRESS, 0)
        return (cur.toFloat() / max).coerceIn(0f, 1f)
    }

    /** Android 16+ ProgressStyle stores segments instead of a max. */
    private fun progressStyleMax(x: Bundle): Int? = runCatching {
        @Suppress("DEPRECATION")
        val segs = x.getParcelableArrayList<Bundle>(EXTRA_PROGRESS_SEGMENTS) ?: return@runCatching null
        segs.sumOf { it.getInt("length", 0) }.takeIf { it > 0 }
    }.getOrNull()

    private fun shortText(x: Bundle): String? = x.text(EXTRA_SHORT_CRITICAL_TEXT)

    /** The critical metric of an Android 17 MetricStyle notification. */
    private class Metric(val label: String?, val chronoBase: Long?, val countDown: Boolean, val text: String?)

    /**
     * Reads `android.metrics` (a list of {label, value} bundles; `android.metrics.criticalIndex`
     * picks the one to show). A time value carries `zeroElapsedRealtime` (when it read 0:00 on
     * the elapsedRealtime clock), which becomes a wall-clock base for a ticking chronometer.
     * Anything else (paused time, numbers, text) is shown as fixed text.
     */
    private fun metricOf(x: Bundle): Metric? = runCatching {
        val list = x.getParcelableArrayList(EXTRA_METRICS, Bundle::class.java)?.takeIf { it.isNotEmpty() }
            ?: return null
        val m = list.getOrNull(x.getInt(EXTRA_METRICS_CRITICAL, 0)) ?: list.first()
        val label = m.getCharSequence("label")?.toString()?.takeIf { it.isNotBlank() }
        val v = m.getBundle("value") ?: return Metric(label, null, false, null)
        val countDown = v.getBoolean("countDown")
        val zero = v.getLong("zeroElapsedRealtime", -1L)
        if (zero > 0L) {
            val base = zero + (System.currentTimeMillis() - SystemClock.elapsedRealtime())
            Metric(label, base, countDown, null)
        } else {
            Metric(label, null, countDown, metricText(v))
        }
    }.onFailure { c.log("metric: $it") }.getOrNull()

    private fun metricText(v: Bundle): String? {
        for (k in v.keySet()) {
            if (k.startsWith("_") || k == "countDown" || k == "format") continue
            @Suppress("DEPRECATION")
            when (val o = v.get(k)) {
                is CharSequence -> if (o.isNotBlank()) return o.toString()
                is Long -> return if (k.contains("elapsed", true) || k.contains("duration", true) ||
                    k.contains("paused", true) || k.contains("remaining", true)) formatDuration(o) else o.toString()
                is Number -> return o.toString()
            }
        }
        return null
    }

    private fun formatDuration(ms: Long): String {
        val s = (ms / 1000).coerceAtLeast(0)
        val h = s / 3600; val m = (s / 60) % 60; val sec = s % 60
        return if (h > 0) "%d:%02d:%02d".format(h, m, sec) else "%d:%02d".format(m, sec)
    }

    private fun Bundle.text(key: String): String? = getCharSequence(key)?.toString()?.takeIf { it.isNotBlank() }

    private fun appLabel(pkg: String): String = runCatching {
        val pm = c.ctx.packageManager
        pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
    }.getOrDefault(pkg)

    private fun bitmap(icon: Icon): Bitmap? = runCatching {
        val d = icon.loadDrawable(c.ctx) ?: return@runCatching null
        val size = 96
        Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888).also { bmp ->
            d.setBounds(0, 0, size, size)
            d.draw(Canvas(bmp))
        }
    }.getOrNull()

    companion object {
        /** Channel of SystemUI's screen recorder notifications. */
        private const val SCREEN_RECORD_CHANNEL = "screen_record"
        /** Notification.FLAG_PROMOTED_ONGOING (API 36): the Live Updates flag. */
        private const val FLAG_PROMOTED_ONGOING = 0x00040000
        private const val EXTRA_REQUEST_PROMOTED = "android.requestPromotedOngoing"
        private const val EXTRA_SHORT_CRITICAL_TEXT = "android.shortCriticalText"
        private const val EXTRA_PROGRESS_SEGMENTS = "android.progressSegments"
        private const val EXTRA_CALL_TYPE = "android.callType"
        private const val EXTRA_CALL_PERSON = "android.callPerson"
        private const val EXTRA_ANSWER_INTENT = "android.answerIntent"
        private const val EXTRA_DECLINE_INTENT = "android.declineIntent"
        private const val EXTRA_HANG_UP_INTENT = "android.hangUpIntent"
        private const val CALL_TYPE_INCOMING = 1
        private const val CALL_TYPE_ONGOING = 2
        private const val CATEGORY_STOPWATCH = "stopwatch"
        /** Notification.MetricStyle extras (Android 17). */
        private const val EXTRA_METRICS = "android.metrics"
        private const val EXTRA_METRICS_CRITICAL = "android.metrics.criticalIndex"
    }
}
