package com.omnipixel.hypercapsule.sources

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.wifi.WifiManager
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Devices
import androidx.compose.material.icons.rounded.PortableWifiOff
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.WifiTethering
import com.omnipixel.hypercapsule.Glyph
import com.omnipixel.hypercapsule.IslandAction
import com.omnipixel.hypercapsule.IslandController
import com.omnipixel.hypercapsule.LiveActivity
import com.omnipixel.hypercapsule.Tone
import com.omnipixel.hypercapsule.Trailing
import com.omnipixel.shared.ActivityKind
import java.lang.reflect.Proxy
import java.util.concurrent.Executor

/**
 * Hotspot on → stays in the island with the number of connected devices.
 *
 * On/off comes from the public WIFI_AP_STATE_CHANGED broadcast. The client count comes from
 * WifiManager.SoftApCallback, a system API (SystemUI holds the permission, and its own hotspot
 * tile uses it); it isn't in the public SDK, so it's registered through reflection and a
 * proxy. If that fails, the island still shows the hotspot, just without a count.
 */
class HotspotSource(private val c: IslandController) {
    private val ctx = c.ctx
    private val wm = ctx.getSystemService(WifiManager::class.java)
    private var enabled = false
    /** Connected devices, or null if unknown. */
    private var clients: Int? = null

    fun start() {
        enabled = runCatching { WifiManager::class.java.getMethod("isWifiApEnabled").invoke(wm) as Boolean }
            .getOrDefault(false)
        ctx.registerReceiver(object : BroadcastReceiver() {
            override fun onReceive(context: Context, i: Intent) {
                runCatching { onState(i.getIntExtra("wifi_state", -1)) }.onFailure { c.log("hotspot: $it") }
            }
        }, IntentFilter(WIFI_AP_STATE_CHANGED), Context.RECEIVER_EXPORTED)
        runCatching { registerClientCallback() }.onFailure { c.log("hotspot clients: $it") }
        update()
    }

    private fun onState(state: Int) {
        when (state) {
            AP_ENABLED -> enabled = true
            AP_DISABLED, AP_FAILED -> { enabled = false; clients = null }
            else -> return
        }
        update()
    }

    private fun registerClientCallback() {
        val cbClass = Class.forName("android.net.wifi.WifiManager\$SoftApCallback")
        val proxy = Proxy.newProxyInstance(cbClass.classLoader, arrayOf(cbClass)) { self, method, args ->
            when (method.name) {
                "equals" -> self === args?.getOrNull(0)
                "hashCode" -> System.identityHashCode(self)
                "toString" -> "OmniPixelSoftApCallback"
                else -> {
                    runCatching { onCallback(method.name, args) }.onFailure { c.log("hotspot cb: $it") }
                    null
                }
            }
        }
        val executor = Executor { r -> c.main.post(r) }
        WifiManager::class.java.getMethod("registerSoftApCallback", Executor::class.java, cbClass)
            .invoke(wm, executor, proxy)
    }

    /** Runs on the main thread (via the executor). */
    private fun onCallback(name: String, args: Array<out Any?>?) {
        when (name) {
            // Total over all bands. (The two-argument form is per band; ignore it.)
            "onConnectedClientsChanged" -> if (args?.size == 1) {
                clients = (args[0] as? List<*>)?.size ?: return
                update()
            }
            "onStateChanged" -> {
                val state = when (val first = args?.getOrNull(0)) {
                    is Int -> first
                    null -> return
                    // Newer releases pass a SoftApState object.
                    else -> runCatching { first.javaClass.getMethod("getState").invoke(first) as Int }.getOrNull() ?: return
                }
                onState(state)
            }
        }
    }

    private fun update() {
        if (!enabled) { c.remove(ID); return }
        val n = clients
        c.upsert(
            LiveActivity(
                id = ID,
                kind = ActivityKind.HOTSPOT,
                leading = Glyph.Vector(Icons.Rounded.WifiTethering, Tone.Primary),
                trailing = if (n != null) Trailing.Icon(Icons.Rounded.Devices, Tone.Muted, n.toString())
                else Trailing.Text("On"),
                title = "Hotspot",
                subtitle = when (n) {
                    null -> "On"
                    0 -> "No devices connected"
                    1 -> "1 device connected"
                    else -> "$n devices connected"
                },
                actions = listOf(
                    IslandAction("Turn off", Icons.Rounded.PortableWifiOff, Tone.Primary) { turnOff() },
                    IslandAction("Settings", Icons.Rounded.Settings, Tone.Secondary) { openSettings() },
                ),
                open = ::openSettings,
            )
        )
    }

    private fun openSettings() = SystemEventsSource.openSettings(ctx, TETHER_SETTINGS)

    /** TetheringManager.stopTethering(TETHERING_WIFI), as SystemUI's hotspot tile does. */
    private fun turnOff() {
        val ok = runCatching {
            val tm = ctx.getSystemService("tethering")!!
            tm.javaClass.getMethod("stopTethering", Int::class.javaPrimitiveType).invoke(tm, TETHERING_WIFI)
        }.onFailure { c.log("hotspot stop: $it") }.isSuccess
        if (!ok) openSettings()
    }

    companion object {
        const val ID = "hotspot"
        private const val WIFI_AP_STATE_CHANGED = "android.net.wifi.WIFI_AP_STATE_CHANGED"
        private const val AP_DISABLED = 11
        private const val AP_ENABLED = 13
        private const val AP_FAILED = 14
        private const val TETHERING_WIFI = 0
        private const val TETHER_SETTINGS = "android.settings.TETHER_SETTINGS"
    }
}
