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
    /** Connected devices' MACs (null = unknown), host names by MAC, MACs we blocked this session. */
    private var clientMacs: List<String>? = null
    private val hostnames = mutableMapOf<String, String>()
    private val blockedHere = linkedSetOf<String>()

    fun start() {
        enabled = runCatching { WifiManager::class.java.getMethod("isWifiApEnabled").invoke(wm) as Boolean }
            .getOrDefault(false)
        ctx.registerReceiver(object : BroadcastReceiver() {
            override fun onReceive(context: Context, i: Intent) {
                runCatching { onState(i.getIntExtra("wifi_state", -1)) }.onFailure { c.log("hotspot: $it") }
            }
        }, IntentFilter(WIFI_AP_STATE_CHANGED), Context.RECEIVER_EXPORTED)
        runCatching { registerClientCallback() }.onFailure { c.log("hotspot clients: $it") }
        runCatching { registerTetheringCallback() }.onFailure { c.log("hotspot names: $it") }
        update()
    }

    private fun onState(state: Int) {
        when (state) {
            AP_ENABLED -> enabled = true
            AP_DISABLED, AP_FAILED -> { enabled = false; clients = null; clientMacs = null }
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
                val list = args[0] as? List<*> ?: return
                clients = list.size
                clientMacs = list.mapNotNull { cl -> runCatching { cl!!.javaClass.getMethod("getMacAddress").invoke(cl).toString() }.getOrNull() }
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

    /** TetheringManager.TetheringEventCallback.onClientsChanged: host names of tethered clients. */
    private fun registerTetheringCallback() {
        val tm = ctx.getSystemService("tethering") ?: return
        val cbClass = Class.forName("android.net.TetheringManager\$TetheringEventCallback")
        val proxy = Proxy.newProxyInstance(cbClass.classLoader, arrayOf(cbClass)) { self, method, args ->
            when (method.name) {
                "equals" -> self === args?.getOrNull(0)
                "hashCode" -> System.identityHashCode(self)
                "toString" -> "OmniPixelTetheringCallback"
                "onClientsChanged" -> {
                    runCatching {
                        (args?.getOrNull(0) as? Collection<*>)?.forEach { cl ->
                            cl ?: return@forEach
                            val mac = cl.javaClass.getMethod("getMacAddress").invoke(cl).toString()
                            val name = (cl.javaClass.getMethod("getAddresses").invoke(cl) as? List<*>)?.firstNotNullOfOrNull { ai ->
                                runCatching { ai!!.javaClass.getMethod("getHostname").invoke(ai) as? String }.getOrNull()?.takeIf { it.isNotBlank() }
                            }
                            if (name != null) hostnames[mac] = name
                        }
                        update()
                    }.onFailure { c.log("hotspot names cb: $it") }
                    null
                }
                else -> null
            }
        }
        tm.javaClass.getMethod("registerTetheringEventCallback", Executor::class.java, cbClass)
            .invoke(tm, Executor { r -> c.main.post(r) }, proxy)
    }

    private fun softApConfig(): Any? = runCatching { WifiManager::class.java.getMethod("getSoftApConfiguration").invoke(wm) }.getOrNull()

    private fun ssid(cfg: Any?): String? = cfg?.let {
        runCatching { it.javaClass.getMethod("getWifiSsid").invoke(it)?.toString()?.trim('"') }.getOrNull()
            ?: runCatching { it.javaClass.getMethod("getSsid").invoke(it) as? String }.getOrNull()
    }

    @Suppress("UNCHECKED_CAST")
    private fun blockedList(cfg: Any?): List<android.net.MacAddress> = cfg?.let {
        runCatching { it.javaClass.getMethod("getBlockedClientList").invoke(it) as List<android.net.MacAddress> }.getOrNull()
    } ?: emptyList()

    /**
     * "Disconnect": there's no public kick, so the device goes on the hotspot's blocked list
     * (SoftApConfiguration, applied with setSoftApConfiguration, as Settings' client control does),
     * which drops it. Undo takes it off again.
     */
    private fun setBlocked(mac: String, blocked: Boolean) {
        runCatching {
            val cfg = softApConfig() ?: error("no config")
            val list = blockedList(cfg).toMutableList()
            val m = android.net.MacAddress.fromString(mac)
            if (blocked) { if (m !in list) list += m } else list.remove(m)
            val bcls = Class.forName("android.net.wifi.SoftApConfiguration\$Builder")
            val b = bcls.getConstructor(cfg.javaClass).newInstance(cfg)
            bcls.getMethod("setBlockedClientList", List::class.java).invoke(b, list)
            val built = bcls.getMethod("build").invoke(b)
            WifiManager::class.java.getMethod("setSoftApConfiguration", cfg.javaClass).invoke(wm, built)
            if (blocked) blockedHere += mac else blockedHere -= mac
            c.log("hotspot: ${if (blocked) "blocked" else "unblocked"} $mac")
        }.onFailure { c.log("hotspot block: $it") }
        update()
    }

    private fun devices(cfg: Any?): List<com.omnipixel.hypercapsule.HotspotDevice>? {
        val macs = clientMacs ?: return null
        val blocked = blockedList(cfg).map { it.toString() }.toSet()
        val connected = macs.filter { it !in blocked }.map { com.omnipixel.hypercapsule.HotspotDevice(hostnames[it] ?: it, it, false) }
        val held = blockedHere.filter { it in blocked }.map { com.omnipixel.hypercapsule.HotspotDevice(hostnames[it] ?: it, it, true) }
        return connected + held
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
                hotspot = runCatching { softApConfig().let { cfg -> com.omnipixel.hypercapsule.HotspotInfo(ssid(cfg), devices(cfg), ::setBlocked) } }
                    .onFailure { c.log("hotspot info: $it") }.getOrNull(),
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
