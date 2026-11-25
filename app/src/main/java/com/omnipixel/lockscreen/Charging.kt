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
    private val samples = ArrayDeque<Pair<Long, Float>>()
    private var watts: Float? = null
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
        val wasPlugged = plugged
        val changed = p != plugged || lv != level || (st == BatteryManager.BATTERY_STATUS_FULL) != full
        plugged = p; level = lv; full = st == BatteryManager.BATTERY_STATUS_FULL || (p && lv >= 100)
        fast = p && runCatching { SystemEventsSource.isFastCharging(ctx!!) }.getOrDefault(false)
        if (p && !wasPlugged) { pluggedAt = SystemClock.uptimeMillis(); LockScreen.onPlugged(); samples.clear(); watts = null; main.removeCallbacks(poll); main.post(poll); main.postDelayed({ onChange?.invoke() }, PLUG_MS + 50) }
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

    fun item(): BarItem.Charge? = if (!plugged) null else BarItem.Charge(level, fast && !full, full, watts, eta)

    fun debug() = "plugged=$plugged level=$level fast=$fast full=$full raw=$lastRaw W=${watts?.let { "%.1f".format(it) }} eta=$eta"

    private const val PLUG_MS = 4000L
}
