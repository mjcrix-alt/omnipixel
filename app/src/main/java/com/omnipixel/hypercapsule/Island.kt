package com.omnipixel.hypercapsule

import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.service.notification.StatusBarNotification
import com.omnipixel.shared.Ipc
import com.omnipixel.xposed.Hooks
import com.omnipixel.xposed.SafeMode
import de.robv.android.xposed.XposedBridge

/** Static entry points called from the hooks. Everything is forwarded to the main thread. */
object Island {
    @Volatile var notificationListener: Any? = null
    @Volatile var controller: IslandController? = null
        private set
    private val main = Handler(Looper.getMainLooper())
    private var safeMode = false

    fun start(app: Application, safe: Boolean, guard: SafeMode) {
        safeMode = safe
        registerControlReceiver(app, guard)
        main.postDelayed({ guard.markStable() }, SafeMode.STABLE_MS)
        if (safe) return
        // The lock screen takes over before the first keyguard frame.
        runCatching { com.omnipixel.lockscreen.LockScreen.start(app) }.onFailure { Hooks.status["lockScreen"] = "failed: $it" }
        // Let SystemUI finish bringing up the status bar before adding our window.
        main.postDelayed({
            try {
                controller = IslandController(app).also { it.start() }
                com.omnipixel.lockscreen.LockScreen.onIslandReady()
            } catch (t: Throwable) {
                Hooks.status["island"] = "failed: $t"
                XposedBridge.log("OmniPixel: island start failed: $t")
            }
        }, 2500)
    }

    /** @return true if the stock charging animation should be swallowed. */
    fun onChargingStarted(level: Int): Boolean =
        runCatching { controller?.onChargingStarted(level) ?: false }.getOrDefault(false)

    fun onShadeState(shadeOpen: Boolean, keyguard: Boolean, dozing: Boolean, bouncer: Boolean) {
        post { it.onShadeState(shadeOpen, keyguard, dozing, bouncer) }
        main.post { com.omnipixel.lockscreen.LockScreen.onShadeState(shadeOpen, keyguard, dozing, bouncer) }
    }

    /** Called on a binder thread; only the built-in display matters. */
    fun onSystemBars(displayId: Int, requestedVisibleTypes: Int) {
        if (displayId != 0) return
        val hidden = requestedVisibleTypes and STATUS_BARS == 0
        post { it.onAppFullscreen(hidden) }
    }

    fun onTransientBars(displayId: Int, types: Int, shown: Boolean) {
        if (displayId != 0 || types and STATUS_BARS == 0) return
        post { it.onTransientStatusBar(shown) }
    }

    /** WindowInsets.Type.statusBars(). */
    private const val STATUS_BARS = 1

    fun onNotificationPosted(sbn: StatusBarNotification) = post { it.notifications.onPosted(sbn) }
    fun onNotificationRemoved(sbn: StatusBarNotification) = post { it.notifications.onRemoved(sbn) }

    fun handlesNotification(key: String): Boolean = controller?.handlesNotification(key) ?: false
    fun handlesScreenRecord(): Boolean = runCatching { controller?.handlesScreenRecord() ?: false }.getOrDefault(false)
    fun shouldHideIslandIcons(): Boolean = controller?.config?.let { it.enabled && it.hideIslandIcons } ?: false

    fun shouldHideStockChips(): Boolean = controller?.config?.let { it.enabled && it.hideStockChips } ?: false

    private fun post(fn: (IslandController) -> Unit) {
        main.post {
            val c = controller ?: return@post
            try { fn(c) } catch (t: Throwable) { XposedBridge.log("OmniPixel: $t") }
        }
    }

    private fun registerControlReceiver(app: Application, guard: SafeMode) {
        val filter = IntentFilter().apply {
            addAction(Ipc.ACTION_PING)
            addAction(Ipc.ACTION_REARM)
        }
        app.registerReceiver(object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                when (intent.action) {
                    Ipc.ACTION_REARM -> guard.rearm()
                    Ipc.ACTION_PING -> {
                        val report = buildString {
                            appendLine("Build: ${Build.ID} (${Build.VERSION.RELEASE})")
                            Hooks.status.forEach { (k, v) -> appendLine("$k: $v") }
                            controller?.let { c ->
                                appendLine("island: running")
                                appendLine("state: " + runCatching { c.debugState() }.getOrElse { "error: $it" })
                                runCatching { com.omnipixel.lockscreen.LockScreen.debug().chunked(900).forEachIndexed { i, part -> appendLine("lock$i: $part") } }
                            }
                        }
                        report.lines().forEach { Hooks.log("status: $it") }
                        context.sendBroadcast(Intent(Ipc.ACTION_STATUS).setPackage(Ipc.MODULE_PKG)
                            .putExtra(Ipc.EXTRA_STATUS, report.trim())
                            .putExtra(Ipc.EXTRA_SAFE_MODE, safeMode))
                    }
                }
            }
        }, filter, Context.RECEIVER_EXPORTED)
    }
}
