package com.omnipixel.hypercapsule.sources

import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothClass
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
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.DirectionsCar
import androidx.compose.material.icons.rounded.DarkMode
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.Earbuds
import androidx.compose.material.icons.rounded.Headphones
import androidx.compose.material.icons.rounded.LightMode
import androidx.compose.material.icons.rounded.NotificationsActive
import androidx.compose.material.icons.rounded.NotificationsOff
import androidx.compose.material.icons.rounded.PortableWifiOff
import androidx.compose.material.icons.rounded.ScreenLockRotation
import androidx.compose.material.icons.rounded.ScreenRotation
import androidx.compose.material.icons.rounded.Speaker
import androidx.compose.material.icons.rounded.Usb
import androidx.compose.material.icons.rounded.UsbOff
import androidx.compose.material.icons.rounded.Vibration
import androidx.compose.material.icons.rounded.VpnKey
import androidx.compose.material.icons.rounded.VpnLock
import androidx.compose.material.icons.rounded.Watch
import androidx.compose.material.icons.rounded.Wifi
import androidx.compose.material.icons.rounded.WifiOff
import androidx.compose.material.icons.rounded.WifiTethering
import androidx.compose.ui.graphics.vector.ImageVector
import com.omnipixel.hypercapsule.Glyph
import com.omnipixel.hypercapsule.IslandAction
import com.omnipixel.hypercapsule.IslandController
import com.omnipixel.hypercapsule.IslandEvent
import com.omnipixel.hypercapsule.LiveActivity
import com.omnipixel.hypercapsule.Tone
import com.omnipixel.hypercapsule.Trailing
import com.omnipixel.shared.ActivityKind
import com.omnipixel.shared.EventType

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
    private val recentDevices = mutableMapOf<String, Long>()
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
        c.postEvent(IslandEvent(type, Glyph.Vector(icon, tone), trailing ?: Trailing.Text(label, tone.textTone()), open))
    }

    // ------------------------------------------------------------------ broadcasts

    private fun registerBroadcasts() {
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_AIRPLANE_MODE_CHANGED)
            addAction(AudioManager.RINGER_MODE_CHANGED_ACTION)
            addAction(BluetoothAdapter.ACTION_STATE_CHANGED)
            addAction(A2DP_CONNECTION_CHANGED)
            addAction(LE_AUDIO_CONNECTION_CHANGED)
            addAction(BluetoothDevice.ACTION_ACL_CONNECTED)
            addAction(BluetoothDevice.ACTION_ACL_DISCONNECTED)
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
                emit(EventType.AIRPLANE_ON, Icons.Rounded.AirplanemodeActive, "On", settings = Settings.ACTION_AIRPLANE_MODE_SETTINGS)
            else emit(EventType.AIRPLANE_OFF, Icons.Rounded.AirplanemodeInactive, "Off", Tone.Muted, settings = Settings.ACTION_AIRPLANE_MODE_SETTINGS)

            AudioManager.RINGER_MODE_CHANGED_ACTION -> when (i.getIntExtra(AudioManager.EXTRA_RINGER_MODE, -1)) {
                AudioManager.RINGER_MODE_NORMAL -> emit(EventType.SOUND_MODE, Icons.Rounded.NotificationsActive, "Ring", settings = Settings.ACTION_SOUND_SETTINGS)
                AudioManager.RINGER_MODE_VIBRATE -> emit(EventType.SOUND_MODE, Icons.Rounded.Vibration, "Vibrate", Tone.Secondary, settings = Settings.ACTION_SOUND_SETTINGS)
                AudioManager.RINGER_MODE_SILENT -> emit(EventType.SOUND_MODE, Icons.Rounded.NotificationsOff, "Silent", Tone.Muted, settings = Settings.ACTION_SOUND_SETTINGS)
            }

            BluetoothAdapter.ACTION_STATE_CHANGED -> when (i.getIntExtra(BluetoothAdapter.EXTRA_STATE, -1)) {
                BluetoothAdapter.STATE_ON -> emit(EventType.BT_ON, Icons.Rounded.Bluetooth, "On", Tone.Tertiary, settings = Settings.ACTION_BLUETOOTH_SETTINGS)
                BluetoothAdapter.STATE_OFF -> emit(EventType.BT_OFF, Icons.Rounded.BluetoothDisabled, "Off", Tone.Muted, settings = Settings.ACTION_BLUETOOTH_SETTINGS)
            }

            A2DP_CONNECTION_CHANGED, LE_AUDIO_CONNECTION_CHANGED -> {
                val device = i.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java) ?: return
                val state = i.getIntExtra(BluetoothProfile.EXTRA_STATE, -1)
                if (state != BluetoothProfile.STATE_CONNECTED && state != BluetoothProfile.STATE_DISCONNECTED) return
                deviceEvent(device, state == BluetoothProfile.STATE_CONNECTED)
            }

            // Watches don't use the audio profiles; catch them by their raw link instead.
            BluetoothDevice.ACTION_ACL_CONNECTED, BluetoothDevice.ACTION_ACL_DISCONNECTED -> {
                val device = i.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java) ?: return
                if (deviceKind(device) != DeviceKind.Watch) return
                deviceEvent(device, i.action == BluetoothDevice.ACTION_ACL_CONNECTED)
            }

            // With the hotspot live activity on, the island shows it anyway: no pop-up.
            WIFI_AP_STATE_CHANGED -> if (ActivityKind.HOTSPOT !in c.config.activities) when (i.getIntExtra("wifi_state", -1)) {
                AP_ENABLED -> emit(EventType.HOTSPOT_ON, Icons.Rounded.WifiTethering, "On", settings = TETHER_SETTINGS)
                AP_DISABLED -> emit(EventType.HOTSPOT_OFF, Icons.Rounded.PortableWifiOff, "Off", Tone.Muted, settings = TETHER_SETTINGS)
            }

            UsbManager.ACTION_USB_DEVICE_ATTACHED ->
                emit(EventType.USB_ATTACHED, Icons.Rounded.Usb, "", trailing = Trailing.Icon(Icons.Rounded.Check, Tone.Positive))
            UsbManager.ACTION_USB_DEVICE_DETACHED ->
                emit(EventType.USB_DETACHED, Icons.Rounded.UsbOff, "", Tone.Muted, trailing = Trailing.Icon(Icons.Rounded.Close, Tone.Muted))
        }
    }

    /** Icon only (no device name, so the pill stays short); battery level when known. */
    private fun deviceEvent(device: BluetoothDevice, connected: Boolean) {
        // A2DP and LE Audio (and the raw link) can all fire for the same device; announce once.
        val dedupeKey = device.address + connected
        val now = SystemClock.elapsedRealtime()
        if ((recentDevices[dedupeKey] ?: 0) > now - DEVICE_DEDUPE_MS) return
        recentDevices[dedupeKey] = now
        val icon = deviceKind(device).icon
        if (connected) {
            val battery = batteryLevel(device)
            emit(EventType.HEADPHONES_CONNECTED, icon, "", Tone.Tertiary,
                trailing = if (battery in 0..100) Trailing.Level(battery) else Trailing.Icon(Icons.Rounded.Check, Tone.Positive),
                settings = Settings.ACTION_BLUETOOTH_SETTINGS)
        } else {
            emit(EventType.HEADPHONES_DISCONNECTED, icon, "", Tone.Muted,
                trailing = Trailing.Icon(Icons.Rounded.Close, Tone.Muted),
                settings = Settings.ACTION_BLUETOOTH_SETTINGS)
        }
    }

    enum class DeviceKind(val icon: ImageVector) {
        Earbuds(Icons.Rounded.Earbuds), Headphones(Icons.Rounded.Headphones), Speaker(Icons.Rounded.Speaker),
        Watch(Icons.Rounded.Watch), Car(Icons.Rounded.DirectionsCar), Other(Icons.Rounded.Bluetooth),
    }

    /** What sort of device it is: the device's own type tag (Fast Pair etc.) first, then its class. */
    private fun deviceKind(d: BluetoothDevice): DeviceKind {
        val tag = runCatching {
            val m = BluetoothDevice::class.java.getMethod("getMetadata", Int::class.javaPrimitiveType)
            (m.invoke(d, METADATA_DEVICE_TYPE) as? ByteArray)?.let { String(it) }
        }.getOrNull()
        when (tag) {
            "Watch" -> return DeviceKind.Watch
            "Untethered Headset" -> return DeviceKind.Earbuds
            "Headset" -> return DeviceKind.Headphones
            "Speaker" -> return DeviceKind.Speaker
            "Carkit" -> return DeviceKind.Car
        }
        val cls = runCatching { d.bluetoothClass }.getOrNull() ?: return DeviceKind.Other
        if (cls.majorDeviceClass == BluetoothClass.Device.Major.WEARABLE) return DeviceKind.Watch
        return when (cls.deviceClass) {
            BluetoothClass.Device.AUDIO_VIDEO_WEARABLE_HEADSET,
            BluetoothClass.Device.AUDIO_VIDEO_HANDSFREE -> DeviceKind.Earbuds
            BluetoothClass.Device.AUDIO_VIDEO_HEADPHONES -> DeviceKind.Headphones
            BluetoothClass.Device.AUDIO_VIDEO_LOUDSPEAKER,
            BluetoothClass.Device.AUDIO_VIDEO_HIFI_AUDIO,
            BluetoothClass.Device.AUDIO_VIDEO_PORTABLE_AUDIO -> DeviceKind.Speaker
            BluetoothClass.Device.AUDIO_VIDEO_CAR_AUDIO -> DeviceKind.Car
            else -> if (cls.majorDeviceClass == BluetoothClass.Device.Major.AUDIO_VIDEO) DeviceKind.Headphones else DeviceKind.Other
        }
    }

    private fun batteryLevel(d: BluetoothDevice): Int =
        runCatching { BluetoothDevice::class.java.getMethod("getBatteryLevel").invoke(d) as Int }.getOrDefault(-1)

    // ------------------------------------------------------------------ networks

    private fun registerNetworks() {
        val cm = ctx.getSystemService(ConnectivityManager::class.java)

        val wifiRequest = NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI).build()
        cm.registerNetworkCallback(wifiRequest, object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                c.main.post { wifiNetworks.putIfAbsent(network, false) }
            }

            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                c.main.post {
                    if (wifiNetworks[network] == false) {
                        wifiNetworks[network] = true
                        emit(EventType.WIFI_CONNECTED, Icons.Rounded.Wifi, "",
                            trailing = Trailing.Icon(Icons.Rounded.Check, Tone.Positive),
                            settings = Settings.ACTION_WIFI_SETTINGS)
                    }
                }
            }

            override fun onLost(network: Network) {
                c.main.post {
                    val announced = wifiNetworks.remove(network) ?: return@post
                    if (announced && wifiNetworks.isEmpty())
                        emit(EventType.WIFI_DISCONNECTED, Icons.Rounded.WifiOff, "Off", Tone.Muted,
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
                    if (first) emit(EventType.VPN_ON, Icons.Rounded.VpnKey, "On", settings = Settings.ACTION_VPN_SETTINGS)
                }
            }

            override fun onLost(network: Network) {
                c.main.post {
                    if (vpnNetworks.remove(network) && vpnNetworks.isEmpty())
                        emit(EventType.VPN_OFF, Icons.Rounded.VpnLock, "Off", Tone.Muted, settings = Settings.ACTION_VPN_SETTINGS)
                }
            }
        })
    }

    // ------------------------------------------------------------------ settings

    private fun registerSettings() {
        val cr = ctx.contentResolver
        // Only real changes: A17 rewrites these settings with the same value (e.g. when an app that
        // requests an orientation opens), which showed "Auto" in the island and blocked a fly-in.
        var lastBrightAuto = runCatching { Settings.System.getInt(cr, Settings.System.SCREEN_BRIGHTNESS_MODE, 0) }.getOrDefault(-1)
        var lastRotate = runCatching { Settings.System.getInt(cr, Settings.System.ACCELEROMETER_ROTATION, 0) }.getOrDefault(-1)
        cr.registerContentObserver(Settings.System.getUriFor(Settings.System.SCREEN_BRIGHTNESS_MODE), false,
            object : ContentObserver(c.main) {
                override fun onChange(selfChange: Boolean) {
                    val v = Settings.System.getInt(cr, Settings.System.SCREEN_BRIGHTNESS_MODE, 0)
                    if (v == lastBrightAuto) return
                    lastBrightAuto = v
                    val auto = v == Settings.System.SCREEN_BRIGHTNESS_MODE_AUTOMATIC
                    if (auto) emit(EventType.ADAPTIVE_BRIGHTNESS, Icons.Rounded.BrightnessAuto, "Auto", settings = Settings.ACTION_DISPLAY_SETTINGS)
                    else emit(EventType.ADAPTIVE_BRIGHTNESS, Icons.Rounded.BrightnessMedium, "Manual", Tone.Muted, settings = Settings.ACTION_DISPLAY_SETTINGS)
                }
            })
        cr.registerContentObserver(Settings.System.getUriFor(Settings.System.ACCELEROMETER_ROTATION), false,
            object : ContentObserver(c.main) {
                override fun onChange(selfChange: Boolean) {
                    // Something flips it off and back on within ~16 ms as some apps open (seen on the 7a):
                    // report only a value that has settled and differs from the last one shown.
                    c.main.removeCallbacks(rotateSettle)
                    c.main.postDelayed(rotateSettle, 350)
                }
                private val rotateSettle = Runnable {
                    val v = Settings.System.getInt(cr, Settings.System.ACCELEROMETER_ROTATION, 0)
                    if (v == lastRotate) return@Runnable
                    lastRotate = v
                    val on = v == 1
                    if (on) emit(EventType.ROTATE_ON, Icons.Rounded.ScreenRotation, "Auto", settings = Settings.ACTION_DISPLAY_SETTINGS)
                    else emit(EventType.ROTATE_OFF, Icons.Rounded.ScreenLockRotation, "Locked", Tone.Muted, settings = Settings.ACTION_DISPLAY_SETTINGS)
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
                if (night) emit(EventType.DARK_THEME, Icons.Rounded.DarkMode, "Dark", settings = Settings.ACTION_DISPLAY_SETTINGS)
                else emit(EventType.DARK_THEME, Icons.Rounded.LightMode, "Light", Tone.Tertiary, settings = Settings.ACTION_DISPLAY_SETTINGS)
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
        private const val DEVICE_DEDUPE_MS = 4000L
        /** BluetoothDevice.METADATA_DEVICE_TYPE (system API). */
        private const val METADATA_DEVICE_TYPE = 17

        private fun Tone.textTone() = if (this == Tone.Muted) Tone.Muted else Tone.OnSurface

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

        /** OPPO-style charging capsule: shows for about 4 s, then goes back into the camera. */
        fun chargingCapsule(level: Int, fast: Boolean) = IslandEvent(
            EventType.CHARGING_STARTED,
            Glyph.Vector(Icons.Rounded.BatteryChargingFull, Tone.Positive),
            Trailing.Charging(level.coerceIn(0, 100), fast),
            durationMs = if (fast) 4600L else 3800L,
        )

        /**
         * Whether the charger is fast, the way SystemUI decides "Charging rapidly": max current x
         * voltage from the sticky battery broadcast above 7.5 W.
         */
        fun isFastCharging(ctx: Context): Boolean = runCatching {
            val i = ctx.registerReceiver(null, android.content.IntentFilter(Intent.ACTION_BATTERY_CHANGED)) ?: return false
            val ua = i.getIntExtra("max_charging_current", -1)
            var uv = i.getIntExtra("max_charging_voltage", -1)
            if (uv <= 0) uv = 5_000_000
            ua > 0 && (ua / 1000L) * (uv / 1000L) > 7_500_000L
        }.getOrDefault(false)

        /** Sample events for the settings app's preview buttons. */
        fun sample(ctx: Context, type: EventType): IslandEvent {
            val tick = Trailing.Icon(Icons.Rounded.Check, Tone.Positive)
            val cross = Trailing.Icon(Icons.Rounded.Close, Tone.Muted)
            fun on(icon: ImageVector, text: String = "On") = IslandEvent(type, Glyph.Vector(icon), Trailing.Text(text))
            fun off(icon: ImageVector, text: String = "Off") =
                IslandEvent(type, Glyph.Vector(icon, Tone.Muted), Trailing.Text(text, Tone.Muted))
            return when (type) {
                EventType.WIFI_CONNECTED -> IslandEvent(type, Glyph.Vector(Icons.Rounded.Wifi), tick)
                EventType.WIFI_DISCONNECTED -> off(Icons.Rounded.WifiOff)
                EventType.HOTSPOT_ON -> on(Icons.Rounded.WifiTethering)
                EventType.HOTSPOT_OFF -> off(Icons.Rounded.PortableWifiOff)
                EventType.VPN_ON -> on(Icons.Rounded.VpnKey)
                EventType.VPN_OFF -> off(Icons.Rounded.VpnLock)
                EventType.HEADPHONES_CONNECTED -> IslandEvent(type, Glyph.Vector(Icons.Rounded.Earbuds, Tone.Tertiary), Trailing.Level(80))
                EventType.HEADPHONES_DISCONNECTED -> IslandEvent(type, Glyph.Vector(Icons.Rounded.Earbuds, Tone.Muted), cross)
                EventType.BT_ON -> on(Icons.Rounded.Bluetooth)
                EventType.BT_OFF -> off(Icons.Rounded.BluetoothDisabled)
                EventType.AIRPLANE_ON -> on(Icons.Rounded.AirplanemodeActive)
                EventType.AIRPLANE_OFF -> off(Icons.Rounded.AirplanemodeInactive)
                EventType.SOUND_MODE -> on(Icons.Rounded.Vibration, "Vibrate")
                EventType.ADAPTIVE_BRIGHTNESS -> on(Icons.Rounded.BrightnessAuto, "Auto")
                EventType.DARK_THEME -> on(Icons.Rounded.DarkMode, "Dark")
                EventType.ROTATE_ON -> on(Icons.Rounded.ScreenRotation, "Auto")
                EventType.ROTATE_OFF -> off(Icons.Rounded.ScreenLockRotation, "Locked")
                EventType.USB_ATTACHED -> IslandEvent(type, Glyph.Vector(Icons.Rounded.Usb), tick)
                EventType.USB_DETACHED -> IslandEvent(type, Glyph.Vector(Icons.Rounded.UsbOff, Tone.Muted), cross)
                EventType.CHARGING_STARTED -> charging(73)
            }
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
