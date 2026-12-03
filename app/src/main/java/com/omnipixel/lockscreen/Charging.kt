package com.omnipixel.lockscreen

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import com.omnipixel.hypercapsule.sources.SystemEventsSource
import kotlin.math.abs

/**
 * Charging as a bar activity: level, fast / normal (the island's detection), live wattage
 * (|current_now| x voltage, averaged over ~5 s, sampled every 2 s while plugged and the lock
 * screen is up) and time to full (BatteryManager.computeChargeTimeRemaining).
 */
internal object Charging {
    private val main = Handler(Looper.getMainLooper())
    private var ctx: Context? = null
    private var onChange: (() -> Unit)? = null
    var plugged = false; private set
    var level = 0; private set
    private var full = false
    private var fast = false
    private var voltageMv = 0
    private var pluggedAt = 0L
    private var unpluggedAt = 0L
    private var seenFirst = false
    private var lastAnimAt = 0L
    @Volatile private var lastBounceAt = 0L
    private const val BOUNCE_MS = 15_000L
    /** Unplugged within [ms] before now (the stock charging-start callback can come before our broadcast). */
    fun recentUnplug(ms: Long) = unpluggedAt != 0L && SystemClock.uptimeMillis() - unpluggedAt < ms
    /** The last plug-in was a reconnect of a flapping cable (island: no capsule either). */
    fun bouncing() = SystemClock.uptimeMillis() - lastBounceAt < 2_000L || (unpluggedAt != 0L && SystemClock.uptimeMillis() - unpluggedAt < BOUNCE_MS && !plugged)
    private val samples = ArrayDeque<Pair<Long, Float>>()
    private var watts: Float? = null
    private var paused = false
    private var eta = -1L
    private var lastRaw = "?"

    fun start(c: Context, changed: () -> Unit) {
        ctx = c; onChange = changed
        c.registerReceiver(object : BroadcastReceiver() {
            override fun onReceive(context: Context, i: Intent) = LockScreen.guard("battery") { onBattery(i) }
        }, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
    }

    private fun onBattery(i: Intent) {
        val p = i.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0
        val lv = i.getIntExtra(BatteryManager.EXTRA_LEVEL, 0) * 100 / i.getIntExtra(BatteryManager.EXTRA_SCALE, 100).coerceAtLeast(1)
        val st = i.getIntExtra(BatteryManager.EXTRA_STATUS, 0)
        voltageMv = i.getIntExtra(BatteryManager.EXTRA_VOLTAGE, 0)
        // The first (sticky) broadcast after a SystemUI start is the current state, not a plug-in: it neither
        // animates nor starts the once-a-minute limit (it made a real plug-in within a minute of a restart bounce).
        val first = !seenFirst
        val wasPlugged = if (first) p else plugged
        seenFirst = true
        if (first && p) { pluggedAt = SystemClock.uptimeMillis() - PLUG_MS; main.removeCallbacks(poll); main.post(poll) }
        val changed = p != plugged || lv != level || (st == BatteryManager.BATTERY_STATUS_FULL) != full ||
            (p && st == BatteryManager.BATTERY_STATUS_NOT_CHARGING) != paused
        plugged = p; level = lv; full = st == BatteryManager.BATTERY_STATUS_FULL || (p && lv >= 100)
        // Plugged in but not charging (a charge limit / adaptive hold, a weak port): not "fast", and the bar says so
        // (it showed "Fast charging · 0.0 W" on a laptop port at 99 %).
        paused = p && st == BatteryManager.BATTERY_STATUS_NOT_CHARGING
        fast = p && !paused && runCatching { SystemEventsSource.isFastCharging(ctx!!) }.getOrDefault(false)
        val now = SystemClock.uptimeMillis()
        if (!p && wasPlugged) unpluggedAt = now
        // A cable / port that drops power every few seconds (seen on the owner's laptop port at 97 %: USB
        // powered on ~5 s, off ~5 s) played the plug-in animation and its tick on every reconnect. Only a
        // plug-in after >= 15 s unplugged (or the first one) animates, and at most once a minute.
        val bounce = p && !wasPlugged && ((unpluggedAt != 0L && now - unpluggedAt < BOUNCE_MS) || now - lastAnimAt < 60_000L)
        if (p != wasPlugged) com.omnipixel.xposed.Hooks.log("lock: plug $wasPlugged -> $p bounce=$bounce sinceUnplug=${if (unpluggedAt == 0L) -1 else now - unpluggedAt} sinceAnim=${now - lastAnimAt}")
        if (p && !wasPlugged && !bounce) lastAnimAt = now
        if (p && !wasPlugged && bounce) lastBounceAt = now
        if (p && !wasPlugged) { pluggedAt = SystemClock.uptimeMillis(); if (!bounce) LockScreen.onPlugged(); samples.clear(); watts = null; main.removeCallbacks(poll); main.post(poll); main.postDelayed({ onChange?.invoke() }, PLUG_MS + 50) }
        if (!p) { main.removeCallbacks(poll); samples.clear(); watts = null }
        if (changed || p != wasPlugged) onChange?.invoke()
    }

    private val poll: Runnable = object : Runnable {
        override fun run() {
            LockScreen.guard("chargePoll") {
                if (!plugged) return@guard
                sample()
                // Only when what the bar shows changes (no recomposition / AOD redraw otherwise).
                val sig = "${level}|${fast}|${full}|${watts?.let { "%.1f".format(it) }}|${eta / 60_000}"
                if (sig != lastSig) { lastSig = sig; onChange?.invoke() }
                // Low power on AOD: once a minute (the AOD bar shows no per-second detail).
                if (LockScreen.dozing) main.postDelayed(this, 60_000)
                else if (LockScreen.keyguard) main.postDelayed(this, 2000)
            }
        }
    }

    private var lastSig = ""

    /** Called when the lock screen / AOD shows or switches: (re)start sampling at that state's rate. */
    fun schedule() { if (plugged) { main.removeCallbacks(poll); main.post(poll) } }

    private fun sample() {
        val c = ctx ?: return
        val bm = c.getSystemService(BatteryManager::class.java) ?: return
        val ua = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW)
        lastRaw = "${ua}uA ${voltageMv}mV"
        if (ua != Int.MIN_VALUE && voltageMv > 0) {
            val w = abs(ua.toFloat()) / 1_000_000f * voltageMv / 1000f
            val now = SystemClock.uptimeMillis()
            samples.addLast(now to w)
            while (samples.isNotEmpty() && now - samples.first().first > 5_000) samples.removeFirst()
            watts = samples.map { it.second }.average().toFloat()
        }
        eta = runCatching { bm.computeChargeTimeRemaining() }.getOrDefault(-1L)
    }

    fun justPlugged() = plugged && SystemClock.uptimeMillis() - pluggedAt < PLUG_MS

    fun item(): BarItem.Charge? = if (!plugged) null else BarItem.Charge(level, fast && !full, full, watts?.takeIf { it >= 0.1f }, eta, paused && !full)

    fun debug() = "plugged=$plugged level=$level fast=$fast full=$full raw=$lastRaw W=${watts?.let { "%.1f".format(it) }} eta=$eta"

    private const val PLUG_MS = 4000L
}
