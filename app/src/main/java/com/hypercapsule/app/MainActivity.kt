package com.hypercapsule.app

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.hypercapsule.shared.Ipc

class MainActivity : ComponentActivity() {
    private var status by mutableStateOf<String?>(null)
    private var safeMode by mutableStateOf(false)

    private val statusReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            status = intent.getStringExtra(Ipc.EXTRA_STATUS)
            safeMode = intent.getBooleanExtra(Ipc.EXTRA_SAFE_MODE, false)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            val dark = isSystemInDarkTheme()
            MaterialTheme(colorScheme = if (dark) dynamicDarkColorScheme(this) else dynamicLightColorScheme(this)) {
                SettingsScreen(
                    initial = ConfigStore.load(this),
                    status = status,
                    safeMode = safeMode,
                    onChange = { ConfigStore.save(this, it) },
                    onPing = ::ping,
                    onPreview = { ConfigStore.broadcast(this, Ipc.ACTION_PREVIEW, it) },
                    onRestartSystemUi = { Root.restartSystemUi() },
                    onRearm = {
                        ConfigStore.broadcast(this, Ipc.ACTION_REARM)
                        Root.restartSystemUi()
                    },
                )
            }
        }
    }

    override fun onStart() {
        super.onStart()
        registerReceiver(statusReceiver, IntentFilter(Ipc.ACTION_STATUS), RECEIVER_EXPORTED)
        ping()
    }

    override fun onStop() {
        unregisterReceiver(statusReceiver)
        super.onStop()
    }

    private fun ping() {
        status = null
        ConfigStore.broadcast(this, Ipc.ACTION_PING)
    }
}
