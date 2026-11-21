package com.omnipixel.hypercapsule.sources

import android.app.ActivityManager
import com.omnipixel.hypercapsule.IslandController
import java.lang.reflect.Proxy

/**
 * Tracks which app is in front, so an app's own activity can be hidden while it's open (no
 * music pill inside the music app) and come out of the camera when you leave it.
 *
 * Uses SystemUI's own task-stack listener (TaskStackChangeListeners, from SystemUI's shared
 * library), registered through a proxy, and asks ActivityManager for the top task on each change.
 */
class ForegroundWatcher(private val c: IslandController) {
    private val am = c.ctx.getSystemService(ActivityManager::class.java)

    fun start() {
        val cl = c.ctx.classLoader
        val listenerClass = cl.loadClass("com.android.systemui.shared.system.TaskStackChangeListener")
        val listenersClass = cl.loadClass("com.android.systemui.shared.system.TaskStackChangeListeners")
        // A static INSTANCE on this build (getInstance() on older ones).
        val listeners = runCatching { listenersClass.getDeclaredField("INSTANCE").apply { isAccessible = true }.get(null) }
            .getOrNull() ?: listenersClass.getMethod("getInstance").invoke(null)
        val proxy = Proxy.newProxyInstance(cl, arrayOf(listenerClass)) { self, method, args ->
            when (method.name) {
                "equals" -> self === args?.getOrNull(0)
                "hashCode" -> System.identityHashCode(self)
                "toString" -> "OmniPixelForegroundWatcher"
                else -> {
                    if (method.name == "onTaskStackChanged" || method.name == "onTaskMovedToFront") {
                        c.main.post { refresh() }
                        // The top task can lag the callback during transitions: look again shortly.
                        c.main.removeCallbacks(late)
                        c.main.postDelayed(late, LATE_CHECK_MS)
                    }
                    // Some callbacks return a boolean ("handled"); never claim to handle them.
                    if (method.returnType == java.lang.Boolean.TYPE) false else null
                }
            }
        }
        listenersClass.getMethod("registerTaskStackListener", listenerClass).invoke(listeners, proxy)
        refresh()
    }

    private val late = Runnable { refresh() }

    fun refresh() = c.onForegroundApp(topPackage())

    /** The app on top right now (asks ActivityManager directly). */
    fun topPackage(): String? = runCatching {
        @Suppress("DEPRECATION")
        am.getRunningTasks(1).firstOrNull()?.topActivity?.packageName
    }.onFailure { c.log("foreground: $it") }.getOrNull()

    companion object { private const val LATE_CHECK_MS = 400L }
}
