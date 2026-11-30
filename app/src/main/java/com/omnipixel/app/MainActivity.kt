package com.omnipixel.app

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import com.omnipixel.shared.IslandGeometry
import com.omnipixel.shared.Ipc
import kotlin.concurrent.thread

class MainActivity : ComponentActivity() {
    private var status by mutableStateOf<String?>(null)
    private var safeMode by mutableStateOf(false)
    private var font by mutableStateOf<FontState?>(null)

    private val statusReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            status = intent.getStringExtra(Ipc.EXTRA_STATUS)
            safeMode = intent.getBooleanExtra(Ipc.EXTRA_SAFE_MODE, false)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Apply "into the island instead of PiP" (default on for Maps) once root is available.
        ConfigStore.load(this).noPipApps.takeIf { it.isNotEmpty() }?.let { apps -> Thread { Root.setPip(apps, emptyList()) }.start() }
        // Photo Signatures: keep Pixel Camera's switch (a global setting) and custom looks in step.
        ConfigStore.load(this).photoSignatures.let { on -> Thread { Root.setPhotoSignatures(on) }.start() }
        // First launch after the rename: bring over the island settings from HyperCapsule.
        if (!ConfigStore.hasSaved(this)) Thread {
            val json = Root.readOldHyperCapsuleConfig() ?: return@Thread
            ConfigStore.save(this, com.omnipixel.shared.Config.fromJson(json))
            runOnUiThread {
                Toast.makeText(this, "Imported your HyperCapsule settings", Toast.LENGTH_SHORT).show()
                recreate()
            }
        }.start()
        enableEdgeToEdge()
        setContent {
            val dark = isSystemInDarkTheme()
            MaterialTheme(colorScheme = if (dark) dynamicDarkColorScheme(this) else dynamicLightColorScheme(this)) {
                SettingsScreen(
                    initial = ConfigStore.load(this),
                    status = status,
                    safeMode = safeMode,
                    cutout = remember { runCatching { IslandGeometry.holeRect(display?.cutout) }.getOrNull() },
                    statusBarPx = remember { statusBarHeightPx() },
                    onChange = { c ->
                        val oldCfg = ConfigStore.load(this)
                        val old = oldCfg.noPipApps
                        ConfigStore.save(this, c)
                        if (old != c.noPipApps) Thread { Root.setPip(c.noPipApps - old, old - c.noPipApps) }.start()
                        if (oldCfg.photoSignatures != c.photoSignatures) Thread { Root.setPhotoSignatures(c.photoSignatures)?.let { msg -> runOnUiThread { Toast.makeText(this, msg, Toast.LENGTH_LONG).show() } } }.start()
                    },
                    onPing = ::ping,
                    onPreview = { ConfigStore.broadcast(this, Ipc.ACTION_PREVIEW, it) },
                    onRestartSystemUi = { restartSystemUi() },
                    onRearm = {
                        ConfigStore.broadcast(this, Ipc.ACTION_REARM)
                        // Give SystemUI a moment to receive the re-arm broadcast before killing it.
                        restartSystemUi(delayMs = 750)
                    },
                    font = font,
                    onFont = ::setFont,
                )
            }
        }
    }

    override fun onStart() {
        super.onStart()
        registerReceiver(statusReceiver, IntentFilter(Ipc.ACTION_STATUS), RECEIVER_EXPORTED)
        ping()
        refreshFont()
    }

    private fun refreshFont() {
        thread(name = "font-state") { Root.fontState().let { s -> runOnUiThread { font = s } } }
    }

    private fun setFont(on: Boolean) {
        thread(name = "font-set") {
            val error = Root.setFont(on)
            runOnUiThread {
                Toast.makeText(this, error ?: if (on) "Google Sans Flex after the next reboot" else "Stock font after the next reboot",
                    if (error != null) Toast.LENGTH_LONG else Toast.LENGTH_SHORT).show()
            }
            refreshFont()
        }
    }

    override fun onStop() {
        unregisterReceiver(statusReceiver)
        super.onStop()
    }

    private fun statusBarHeightPx(): Int = runCatching {
        val id = resources.getIdentifier("status_bar_height", "dimen", "android")
        if (id != 0) resources.getDimensionPixelSize(id) else 0
    }.getOrDefault(0)

    private fun restartSystemUi(delayMs: Long = 0) {
        Toast.makeText(this, "Restarting SystemUI…", Toast.LENGTH_SHORT).show()
        thread(name = "restart-systemui") {
            if (delayMs > 0) Thread.sleep(delayMs)
            val error = Root.restartSystemUi()
            if (error != null) runOnUiThread { Toast.makeText(this, error, Toast.LENGTH_LONG).show() }
        }
    }

    private fun ping() {
        status = null
        ConfigStore.broadcast(this, Ipc.ACTION_PING)
    }
}
