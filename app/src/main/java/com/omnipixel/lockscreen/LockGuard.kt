package com.omnipixel.lockscreen

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Handler
import android.os.Looper
import com.omnipixel.xposed.Hooks
import java.io.File

/**
 * Crash safety net for the lock screen. If SystemUI crashes [CRASHES] times within [WINDOW_MS] while
 * OmniPixel's lock screen is on, the lock screen turns itself off (stock lock screen) and a
 * notification explains why, with a "Turn back on" action.
 *
 * It has to work inside the crash loop itself, so the count is kept in a file and bumped at the very
 * start of SystemUI ([onProcessStart], from HookEntry, before any of our hooks run). Our own restarts
 * (adb kill, installs) must not count: once SystemUI's Application exists, [confirm] checks the
 * system's own record of how the previous processes ended (ApplicationExitInfo) and only crashes,
 * native crashes and ANRs trip it. A start that lives [WINDOW_MS] clears the count.
 */
object LockGuard {
    const val WINDOW_MS = 120_000L
    const val CRASHES = 3
    private const val CHANNEL = "omnipixel_lock_guard"
    private const val NOTIF_ID = 0x0C0FFEE
    const val ACTION_ON = "com.omnipixel.LOCK_GUARD_ON"

    private var file: File? = null
    /** The lock screen is off after a crash loop (persists until "Turn back on"). */
    @Volatile var off = false; private set
    @Volatile var reason: String? = null; private set
    /** This start is the Nth within the window: [confirm] decides with the exit records. */
    @Volatile var pending = false; private set
    @Volatile var info = "none"
    private val main = Handler(Looper.getMainLooper())

    private class State(val off: Boolean, val reason: String?, val starts: List<Long>)

    private fun read(): State {
        val f = file ?: return State(false, null, emptyList())
        val lines = runCatching { f.readLines() }.getOrDefault(emptyList())
        fun v(k: String) = lines.firstOrNull { it.startsWith("$k=") }?.substringAfter('=')
        return State(v("off") == "1", v("reason")?.takeIf { it.isNotBlank() },
            v("starts")?.split(',')?.mapNotNull { it.trim().toLongOrNull() } ?: emptyList())
    }

    private fun write(off: Boolean, reason: String?, starts: List<Long>) {
        val f = file ?: return
        runCatching { f.writeText("off=${if (off) 1 else 0}\nreason=${reason ?: ""}\nstarts=${starts.joinToString(",")}\n") }
    }

    /**
     * HookEntry, first thing in SystemUI's process (no Context yet): count this start. Returns true when
     * this start may be the [CRASHES]-th crash in the window (the lock screen, not everything, should go).
     */
    fun onProcessStart(dir: File): Boolean {
        file = File(dir, "omnipixel_lockguard")
        val st = read()
        if (st.off) { off = true; reason = st.reason; info = "off (${st.reason})"; return false }
        val now = System.currentTimeMillis()
        val starts = st.starts.filter { now - it in 0 until WINDOW_MS } + now
        pending = starts.size > CRASHES
        write(false, null, starts)
        info = "starts=${starts.size} pending=$pending"
        return pending
    }

    /** SystemUI's Application exists: confirm a pending trip with the exit records, keep the notice up while off. */
    fun confirm(ctx: Context) {
        runCatching {
            registerOn(ctx)
            if (off) { notify(ctx); return }
            if (pending) {
                val crashes = recentCrashes(ctx)
                pending = false
                if (crashes >= CRASHES) trip(ctx, "System UI stopped $crashes times in 2 minutes with OmniPixel's lock screen on")
                else info = "not tripped: $crashes crashes in the window (other restarts don't count)"
            }
            // Up for the whole window: this start was fine, forget the earlier ones.
            main.postDelayed({ if (!off) { write(false, null, emptyList()); info = "stable" } }, WINDOW_MS)
        }.onFailure { Hooks.log("lock: guard confirm failed: $it") }
    }

    private val CRASH_REASONS = setOf(ApplicationExitInfo.REASON_CRASH, ApplicationExitInfo.REASON_CRASH_NATIVE, ApplicationExitInfo.REASON_ANR)

    private fun recentCrashes(ctx: Context): Int {
        val am = ctx.getSystemService(ActivityManager::class.java) ?: return 0
        val now = System.currentTimeMillis()
        val list = am.getHistoricalProcessExitReasons(ctx.packageName, 0, 16)
        val main = list.filter { it.processName == ctx.packageName && now - it.timestamp in 0 until WINDOW_MS }
        Hooks.log("lock: guard exits in window: " + main.joinToString { "${it.reason}@${(now - it.timestamp) / 1000}s" })
        return main.count { it.reason in CRASH_REASONS }
    }

    private fun trip(ctx: Context, why: String) {
        off = true; reason = why
        write(true, why, emptyList())
        info = "TRIPPED: $why"
        Hooks.log("lock: guard tripped, lock screen off: $why")
        notify(ctx)
    }

    /** LOCK_DEBUG `guardtest`: trip as a real crash loop would (notification and all), for checking the flow. */
    fun debugTrip(ctx: Context) { trip(ctx, "Test: System UI stopped 3 times in 2 minutes with OmniPixel's lock screen on"); LockScreen.onGuardChanged() }

    /** "Turn back on" (notification action or LOCK_DEBUG `guardon`). */
    fun turnOn(ctx: Context) {
        off = false; reason = null; pending = false
        write(false, null, emptyList())
        info = "turned back on"
        runCatching { ctx.getSystemService(NotificationManager::class.java)?.cancel(NOTIF_ID) }
        Hooks.log("lock: guard: lock screen turned back on")
        LockScreen.onGuardChanged()
    }

    private var registered = false
    private fun registerOn(ctx: Context) {
        if (registered) return
        registered = true
        ctx.registerReceiver(object : BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) { LockScreen.guard("guardOn") { turnOn(c) } }
        }, IntentFilter(ACTION_ON), Context.RECEIVER_NOT_EXPORTED)
    }

    private fun notify(ctx: Context) {
        runCatching {
            val nm = ctx.getSystemService(NotificationManager::class.java) ?: return
            nm.createNotificationChannel(NotificationChannel(CHANNEL, "OmniPixel lock screen safety", NotificationManager.IMPORTANCE_DEFAULT).apply {
                description = "Shown when OmniPixel switches its lock screen off after System UI kept crashing"
                setSound(null, null)
            })
            val pi = PendingIntent.getBroadcast(ctx, 1, Intent(ACTION_ON).setPackage(ctx.packageName), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            val text = "${reason ?: "System UI kept crashing"}, so it switched back to the stock lock screen. Turn it back on once you've updated or changed what caused it."
            val n = Notification.Builder(ctx, CHANNEL)
                .setSmallIcon(android.R.drawable.stat_sys_warning)
                .setContentTitle("OmniPixel lock screen turned off")
                .setContentText(text)
                .setStyle(Notification.BigTextStyle().bigText(text))
                .setOngoing(false)
                .setAutoCancel(false)
                .addAction(Notification.Action.Builder(null, "Turn back on", pi).build())
                .build()
            nm.notify(NOTIF_ID, n)
        }.onFailure { Hooks.log("lock: guard notify failed: $it") }
    }
}
