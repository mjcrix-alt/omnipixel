package com.hypercapsule.xposed

import com.hypercapsule.shared.Ipc
import de.robv.android.xposed.IXposedHookLoadPackage
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.callbacks.XC_LoadPackage
import java.io.File

class HookEntry : IXposedHookLoadPackage {
    override fun handleLoadPackage(lp: XC_LoadPackage.LoadPackageParam) {
        if (lp.packageName == Ipc.LAUNCHER_PKG) {
            // Pixel Launcher (only if ticked in LSPosed): swipe-home into the island.
            if (lp.processName == Ipc.LAUNCHER_PKG && launcherInstalled.compareAndSet(false, true)) {
                try { LauncherHooks.install(lp.classLoader) } catch (t: Throwable) {
                    XposedBridge.log("HyperCapsule: launcher hooks failed: $t")
                }
            }
            return
        }
        if (lp.packageName == Ipc.CLOCK_PKG) {
            // Google Clock (only if ticked in LSPosed): report running timers.
            if (lp.processName == Ipc.CLOCK_PKG && clockInstalled.compareAndSet(false, true)) {
                try { ClockHooks.install() } catch (t: Throwable) {
                    XposedBridge.log("HyperCapsule: clock hooks failed: $t")
                }
            }
            return
        }
        if (lp.packageName != Ipc.SYSTEMUI_PKG) return
        // SystemUI has helper processes (e.g. :screenshot); only the main one draws the status bar.
        if (lp.processName != Ipc.SYSTEMUI_PKG) return
        // handleLoadPackage can be called more than once in SystemUI's process; only the call
        // whose class loader actually has SystemUI's classes may install hooks, and only once.
        // (A second call would overwrite the hook status and bump the crash-loop counter.)
        val hasSystemUi = runCatching { lp.classLoader.loadClass(Hooks.APPLICATION) }.isSuccess
        if (!hasSystemUi) {
            Hooks.log("skipping load without SystemUI classes (first=${lp.isFirstApplication}, cl=${lp.classLoader})")
            return
        }
        if (!installed.compareAndSet(false, true)) {
            Hooks.log("skipping duplicate load (first=${lp.isFirstApplication})")
            return
        }

        val dir = lp.appInfo?.deviceProtectedDataDir ?: lp.appInfo?.dataDir
        val guard = SafeMode(File(dir ?: "/data/user_de/0/${Ipc.SYSTEMUI_PKG}", "hypercapsule_guard"))
        val safe = guard.enterAndCheck()
        if (safe) XposedBridge.log("HyperCapsule: SystemUI crash loop detected, starting in safe mode")
        Hooks.install(lp.classLoader, safe, guard)
    }

    companion object {
        private val installed = java.util.concurrent.atomic.AtomicBoolean(false)
        private val launcherInstalled = java.util.concurrent.atomic.AtomicBoolean(false)
        private val clockInstalled = java.util.concurrent.atomic.AtomicBoolean(false)
    }
}

/**
 * Crash-loop guard. Each SystemUI start increments a counter; it is reset after
 * [STABLE_MS] of uptime. Three quick starts in a row (i.e. SystemUI keeps crashing)
 * puts the module into safe mode, where only a tiny receiver is installed so the
 * settings app can re-arm it.
 */
class SafeMode(private val file: File) {
    var active = false
        private set

    fun enterAndCheck(): Boolean {
        val count = runCatching { file.readText().trim().toInt() }.getOrDefault(0)
        active = count >= MAX_QUICK_STARTS
        if (!active) runCatching { file.writeText((count + 1).toString()) }
        return active
    }

    /** Called once SystemUI has been up for [STABLE_MS]. */
    fun markStable() {
        if (!active) runCatching { file.writeText("0") }
    }

    fun rearm() {
        runCatching { file.writeText("0") }
    }

    companion object {
        const val MAX_QUICK_STARTS = 3
        const val STABLE_MS = 30_000L
    }
}
