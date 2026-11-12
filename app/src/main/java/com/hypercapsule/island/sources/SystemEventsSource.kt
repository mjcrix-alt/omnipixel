package com.hypercapsule.island.sources

import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothProfile
import android.content.BroadcastReceiver
import android.content.ComponentCallbacks
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.Configuration
import android.database.ContentObserver
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.media.AudioManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiInfo
import android.os.SystemClock
import android.provider.Settings
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AirplanemodeActive
import androidx.compose.material.icons.rounded.AirplanemodeInactive
import androidx.compose.material.icons.rounded.BatteryChargingFull
import androidx.compose.material.icons.rounded.Bluetooth
import androidx.compose.material.icons.rounded.BluetoothDisabled
import androidx.compose.material.icons.rounded.BrightnessAuto
import androidx.compose.material.icons.rounded.BrightnessMedium
import androidx.compose.material.icons.rounded.DarkMode
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.Headphones
import androidx.compose.material.icons.rounded.HeadsetOff
import androidx.compose.material.icons.rounded.LightMode
import androidx.compose.material.icons.rounded.NotificationsActive
import androidx.compose.material.icons.rounded.NotificationsOff
import androidx.compose.material.icons.rounded.PortableWifiOff
import androidx.compose.material.icons.rounded.ScreenLockRotation
import androidx.compose.material.icons.rounded.ScreenRotation
import androidx.compose.material.icons.rounded.Usb
import androidx.compose.material.icons.rounded.UsbOff
import androidx.compose.material.icons.rounded.Vibration
import androidx.compose.material.icons.rounded.VpnKey
import androidx.compose.material.icons.rounded.VpnLock
import androidx.compose.material.icons.rounded.Wifi
import androidx.compose.material.icons.rounded.WifiOff
import androidx.compose.material.icons.rounded.WifiTethering
import androidx.compose.ui.graphics.vector.ImageVector
import com.hypercapsule.island.Glyph
import com.hypercapsule.island.IslandAction
import com.hypercapsule.island.IslandController
import com.hypercapsule.island.IslandEvent
import com.hypercapsule.island.LiveActivity
import com.hypercapsule.island.Tone
import com.hypercapsule.island.Trailing
import com.hypercapsule.shared.ActivityKind
import com.hypercapsule.shared.EventType

/**
 * Brief pop-ups for system state changes. Uses only public APIs and system broadcasts,
 * so it does not depend on SystemUI internals. Events in the first few seconds after
 * start are ignored (network callbacks and the like report current state on register).
 */
class SystemEventsSource(private val c: IslandController) {
    private val ctx = c.ctx
    private val startedAt = SystemClock.elapsedRealtime()
    private val wifiNetworks = mutableMapOf<Network, Boolean>() // network -> announced
    private val vpnNetworks = mutableSetOf<Network>()
    private val recentHeadphones = mutableMapOf<String, Long>()
    private var lastNight: Boolean? = null

    fun start() {
        registerBroadcasts()
        registerNetworks()
        registerSettings()
        registerDarkTheme()
    }

    private fun emit(type: EventType, icon: ImageVector, label: String, tone: Tone = Tone.Primary,
                     trailing: Trailing? = null, settings: String? = null) {
        if (SystemClock.elapsedRealtime() - startedAt < WARMUP_MS) return
        val open = settings?.let { action -> { openSettings(ctx, action) } }
        c.postEvent(IslandEvent(type, Glyph.Vector(icon, tone), trailing ?: Trailing.Text(label), open))
    }

    // ------------------------------------------------------------------ broadcasts

    private fun registerBroadcasts() {
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_AIRPLANE_MODE_CHANGED)
            addAction(AudioManager.RINGER_MODE_CHANGED_ACTION)
            addAction(BluetoothAdapter.ACTION_STATE_CHANGED)
            addAction(A2DP_CONNECTION_CHANGED)
            addAction(LE_AUDIO_CONNECTION_CHANGED)
            addAction(WIFI_AP_STATE_CHANGED)
            addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
        }
        ctx.registerReceiver(object : BroadcastReceiver() {
            override fun onReceive(context: Context, i: Intent) {
                runCatching { handle(i) }.onFailure { c.log("event: $it") }
            }
        }, filter, Context.RECEIVER_EXPORTED)
    }

    private fun handle(i: Intent) {
        when (i.action) {
            Intent.ACTION_AIRPLANE_MODE_CHANGED -> if (i.getBooleanExtra("state", false))
                emit(EventType.AIRPLANE_ON, Icons.Rounded.AirplanemodeActive, "Airplane mode", settings = Settings.ACTION_AIRPLANE_MODE_SETTINGS)
            else emit(EventType.AIRPLANE_OFF, Icons.Rounded.AirplanemodeInactive, "Airplane off", Tone.Muted, settings = Settings.ACTION_AIRPLANE_MODE_SETTINGS)

            AudioManager.RINGER_MODE_CHANGED_ACTION -> when (i.getIntExtra(AudioManager.EXTRA_RINGER_MODE, -1)) {
                AudioManager.RINGER_MODE_NORMAL -> emit(EventType.SOUND_MODE, Icons.Rounded.NotificationsActive, "Ring", settings = Settings.ACTION_SOUND_SETTINGS)
                AudioManager.RINGER_MODE_VIBRATE -> emit(EventType.SOUND_MODE, Icons.Rounded.Vibration, "Vibrate", Tone.Secondary, settings = Settings.ACTION_SOUND_SETTINGS)
                AudioManager.RINGER_MODE_SILENT -> emit(EventType.SOUND_MODE, Icons.Rounded.NotificationsOff, "Silent", Tone.Muted, settings = Settings.ACTION_SOUND_SETTINGS)
            }

            BluetoothAdapter.ACTION_STATE_CHANGED -> when (i.getIntExtra(BluetoothAdapter.EXTRA_STATE, -1)) {
                BluetoothAdapter.STATE_ON -> emit(EventType.BT_ON, Icons.Rounded.Bluetooth, "Bluetooth on", Tone.Tertiary, settings = Settings.ACTION_BLUETOOTH_SETTINGS)
                BluetoothAdapter.STATE_OFF -> emit(EventType.BT_OFF, Icons.Rounded.BluetoothDisabled, "Bluetooth off", Tone.Muted, settings = Settings.ACTION_BLUETOOTH_SETTINGS)
            }

            A2DP_CONNECTION_CHANGED, LE_AUDIO_CONNECTION_CHANGED -> {
                val device = i.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java) ?: return
                val state = i.getIntExtra(BluetoothProfile.EXTRA_STATE, -1)
                if (state != BluetoothProfile.STATE_CONNECTED && state != BluetoothProfile.STATE_DISCONNECTED) return
                // A2DP and LE Audio can both fire for the same buds; announce once.
                val dedupeKey = device.address + state
                val now = SystemClock.elapsedRealtime()
                if ((recentHeadphones[dedupeKey] ?: 0) > now - 4000) return
                recentHeadphones[dedupeKey] = now
                val name = runCatching { device.alias ?: device.name }.getOrNull() ?: "Headphones"
                if (state == BluetoothProfile.STATE_CONNECTED) {
                    val battery = batteryLevel(device)
                    emit(EventType.HEADPHONES_CONNECTED, Icons.Rounded.Headphones, name, Tone.Tertiary,
                        trailing = if (battery in 0..100) Trailing.Level(battery) else null,
                        settings = Settings.ACTION_BLUETOOTH_SETTINGS)
                } else {
                    emit(EventType.HEADPHONES_DISCONNECTED, Icons.Rounded.HeadsetOff, name, Tone.Muted,
                        settings = Settings.ACTION_BLUETOOTH_SETTINGS)
                }
            }

            WIFI_AP_STATE_CHANGED -> when (i.getIntExtra("wifi_state", -1)) {
                AP_ENABLED -> emit(EventType.HOTSPOT_ON, Icons.Rounded.WifiTethering, "Hotspot on", settings = TETHER_SETTINGS)
                AP_DISABLED -> emit(EventType.HOTSPOT_OFF, Icons.Rounded.PortableWifiOff, "Hotspot off", Tone.Muted, settings = TETHER_SETTINGS)
            }

            UsbManager.ACTION_USB_DEVICE_ATTACHED -> {
                val d = i.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
                emit(EventType.USB_ATTACHED, Icons.Rounded.Usb, d?.productName ?: "USB device")
            }
            UsbManager.ACTION_USB_DEVICE_DETACHED -> {
                val d = i.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
                emit(EventType.USB_DETACHED, Icons.Rounded.UsbOff, d?.productName ?: "USB removed", Tone.Muted)
            }
        }
    }

    private fun batteryLevel(d: BluetoothDevice): Int =
        runCatching { BluetoothDevice::class.java.getMethod("getBatteryLevel").invoke(d) as Int }.getOrDefault(-1)

    // ------------------------------------------------------------------ networks

    private fun registerNetworks() {
        val cm = ctx.getSystemService(ConnectivityManager::class.java)

        val wifiRequest = NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI).build()
        cm.registerNetworkCallback(wifiRequest, object : ConnectivityManager.NetworkCallback(FLAG_INCLUDE_LOCATION_INFO) {
            override fun onAvailable(network: Network) {
                c.main.post { wifiNetworks.putIfAbsent(network, false) }
            }

            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                val ssid = (caps.transportInfo as? WifiInfo)?.ssid?.trim('"')
                    ?.takeIf { it.isNotBlank() && it != "<unknown ssid>" }
                c.main.post {
                    if (wifiNetworks[network] == false) {
                        wifiNetworks[network] = true
                        emit(EventType.WIFI_CONNECTED, Icons.Rounded.Wifi, ssid ?: "Wi-Fi connected",
                            settings = Settings.ACTION_WIFI_SETTINGS)
                    }
                }
            }

            override fun onLost(network: Network) {
                c.main.post {
                    val announced = wifiNetworks.remove(network) ?: return@post
                    if (announced && wifiNetworks.isEmpty())
                        emit(EventType.WIFI_DISCONNECTED, Icons.Rounded.WifiOff, "Wi-Fi off", Tone.Muted,
                            settings = Settings.ACTION_WIFI_SETTINGS)
                }
            }
        })

        val vpnRequest = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_VPN)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            .build()
        cm.registerNetworkCallback(vpnRequest, object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                c.main.post {
                    val first = vpnNetworks.isEmpty()
                    vpnNetworks += network
                    if (first) emit(EventType.VPN_ON, Icons.Rounded.VpnKey, "VPN on", settings = Settings.ACTION_VPN_SETTINGS)
                }
            }

            override fun onLost(network: Network) {
                c.main.post {
                    if (vpnNetworks.remove(network) && vpnNetworks.isEmpty())
                        emit(EventType.VPN_OFF, Icons.Rounded.VpnLock, "VPN off", Tone.Muted, settings = Settings.ACTION_VPN_SETTINGS)
                }
            }
        })
    }

    // ------------------------------------------------------------------ settings

    private fun registerSettings() {
        val cr = ctx.contentResolver
        cr.registerContentObserver(Settings.System.getUriFor(Settings.System.SCREEN_BRIGHTNESS_MODE), false,
            object : ContentObserver(c.main) {
                override fun onChange(selfChange: Boolean) {
                    val auto = Settings.System.getInt(cr, Settings.System.SCREEN_BRIGHTNESS_MODE, 0) ==
                        Settings.System.SCREEN_BRIGHTNESS_MODE_AUTOMATIC
                    if (auto) emit(EventType.ADAPTIVE_BRIGHTNESS, Icons.Rounded.BrightnessAuto, "Adaptive on", settings = Settings.ACTION_DISPLAY_SETTINGS)
                    else emit(EventType.ADAPTIVE_BRIGHTNESS, Icons.Rounded.BrightnessMedium, "Adaptive off", Tone.Muted, settings = Settings.ACTION_DISPLAY_SETTINGS)
                }
            })
        cr.registerContentObserver(Settings.System.getUriFor(Settings.System.ACCELEROMETER_ROTATION), false,
            object : ContentObserver(c.main) {
                override fun onChange(selfChange: Boolean) {
                    val on = Settings.System.getInt(cr, Settings.System.ACCELEROMETER_ROTATION, 0) == 1
                    if (on) emit(EventType.ROTATE_ON, Icons.Rounded.ScreenRotation, "Auto-rotate on", settings = Settings.ACTION_DISPLAY_SETTINGS)
                    else emit(EventType.ROTATE_OFF, Icons.Rounded.ScreenLockRotation, "Rotation locked", Tone.Muted, settings = Settings.ACTION_DISPLAY_SETTINGS)
                }
            })
    }

    private fun registerDarkTheme() {
        lastNight = isNight(ctx.resources.configuration)
        ctx.applicationContext.registerComponentCallbacks(object : ComponentCallbacks {
            override fun onConfigurationChanged(newConfig: Configuration) {
                val night = isNight(newConfig)
                if (night == lastNight) return
                lastNight = night
                if (night) emit(EventType.DARK_THEME, Icons.Rounded.DarkMode, "Dark theme", settings = Settings.ACTION_DISPLAY_SETTINGS)
                else emit(EventType.DARK_THEME, Icons.Rounded.LightMode, "Light theme", Tone.Tertiary, settings = Settings.ACTION_DISPLAY_SETTINGS)
            }

            @Deprecated("Deprecated in Java")
            override fun onLowMemory() = Unit
        })
    }

    private fun isNight(conf: Configuration) =
        (conf.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES

    companion object {
        private const val WARMUP_MS = 5000L
        private const val A2DP_CONNECTION_CHANGED = "android.bluetooth.a2dp.profile.action.CONNECTION_STATE_CHANGED"
        private const val LE_AUDIO_CONNECTION_CHANGED = "android.bluetooth.action.LE_AUDIO_CONNECTION_STATE_CHANGED"
        private const val WIFI_AP_STATE_CHANGED = "android.net.wifi.WIFI_AP_STATE_CHANGED"
        private const val AP_DISABLED = 11
        private const val AP_ENABLED = 13
        private const val TETHER_SETTINGS = "android.settings.TETHER_SETTINGS"
        private const val FLAG_INCLUDE_LOCATION_INFO = 1

        fun openSettings(ctx: Context, action: String) {
            runCatching {
                ctx.startActivity(Intent(action).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP))
            }
        }

        fun charging(level: Int) = IslandEvent(
            EventType.CHARGING_STARTED,
            Glyph.Vector(Icons.Rounded.BatteryChargingFull, Tone.Positive),
            if (level in 0..100) Trailing.Level(level) else Trailing.Text("Charging", Tone.Positive),
        )

        /** Sample events for the settings app's preview buttons. */
        fun sample(ctx: Context, type: EventType): IslandEvent {
            val (icon, label) = when (type) {
                EventType.WIFI_CONNECTED -> Icons.Rounded.Wifi to "HomeNet"
                EventType.WIFI_DISCONNECTED -> Icons.Rounded.WifiOff to "Wi-Fi off"
                EventType.HOTSPOT_ON -> Icons.Rounded.WifiTethering to "Hotspot on"
                EventType.HOTSPOT_OFF -> Icons.Rounded.PortableWifiOff to "Hotspot off"
                EventType.VPN_ON -> Icons.Rounded.VpnKey to "VPN on"
                EventType.VPN_OFF -> Icons.Rounded.VpnLock to "VPN off"
                EventType.HEADPHONES_CONNECTED -> Icons.Rounded.Headphones to "Pixel Buds Pro 2"
                EventType.HEADPHONES_DISCONNECTED -> Icons.Rounded.HeadsetOff to "Pixel Buds Pro 2"
                EventType.BT_ON -> Icons.Rounded.Bluetooth to "Bluetooth on"
                EventType.BT_OFF -> Icons.Rounded.BluetoothDisabled to "Bluetooth off"
                EventType.AIRPLANE_ON -> Icons.Rounded.AirplanemodeActive to "Airplane mode"
                EventType.AIRPLANE_OFF -> Icons.Rounded.AirplanemodeInactive to "Airplane off"
                EventType.SOUND_MODE -> Icons.Rounded.Vibration to "Vibrate"
                EventType.ADAPTIVE_BRIGHTNESS -> Icons.Rounded.BrightnessAuto to "Adaptive on"
                EventType.DARK_THEME -> Icons.Rounded.DarkMode to "Dark theme"
                EventType.ROTATE_ON -> Icons.Rounded.ScreenRotation to "Auto-rotate on"
                EventType.ROTATE_OFF -> Icons.Rounded.ScreenLockRotation to "Rotation locked"
                EventType.USB_ATTACHED -> Icons.Rounded.Usb to "USB device"
                EventType.USB_DETACHED -> Icons.Rounded.UsbOff to "USB removed"
                EventType.CHARGING_STARTED -> return charging(73)
            }
            val trailing = if (type == EventType.HEADPHONES_CONNECTED) Trailing.Level(80) else Trailing.Text(label)
            return IslandEvent(type, Glyph.Vector(icon), trailing)
        }

        fun sampleActivity(c: IslandController, id: String) = LiveActivity(
            id = id,
            kind = ActivityKind.LIVE_UPDATE,
            leading = Glyph.Vector(Icons.Rounded.Download),
            trailing = Trailing.Progress(0.42f),
            title = "Preview download",
            subtitle = "42% · 3 min left",
            progress = 0.42f,
            actions = listOf(IslandAction("Dismiss", tone = Tone.Secondary) { c.remove(id) }),
        )
    }
}
