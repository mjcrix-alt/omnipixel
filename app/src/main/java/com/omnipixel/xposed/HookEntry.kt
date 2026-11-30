package com.omnipixel.xposed

import com.omnipixel.shared.Ipc
import de.robv.android.xposed.IXposedHookLoadPackage
import de.robv.android.xposed.IXposedHookZygoteInit
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.callbacks.XC_LoadPackage
import java.io.File

class HookEntry : IXposedHookLoadPackage, IXposedHookZygoteInit {
    /** The module APK path (Photo Signatures reads its LUTs from the APK's assets). */
    override fun initZygote(p: IXposedHookZygoteInit.StartupParam) {
        com.omnipixel.signatures.SignatureStore.modulePath = p.modulePath
    }

    override fun handleLoadPackage(lp: XC_LoadPackage.LoadPackageParam) {
        // Root module kill switch (boot-loop guard or the Action button): stand down everywhere
        // except SystemUI's tiny status receiver, so the app can still show why.
        val rootSafe = KillSwitch.active()
        if (lp.packageName == Ipc.LAUNCHER_PKG) {
            if (rootSafe) return
            // Pixel Launcher (only if ticked in LSPosed): swipe-home into the island.
            if (lp.processName == Ipc.LAUNCHER_PKG && launcherInstalled.compareAndSet(false, true)) {
                try { LauncherHooks.install(lp.classLoader) } catch (t: Throwable) {
                    XposedBridge.log("OmniPixel: launcher hooks failed: $t")
                }
                // App animations (independent of the island).
                try { AppMotionHooks.install(lp.classLoader) } catch (t: Throwable) {
                    XposedBridge.log("OmniPixel: app animation hooks failed: $t")
                }
            }
            return
        }
        if (lp.packageName == Ipc.CLOCK_PKG) {
            if (rootSafe) return
            // Google Clock (only if ticked in LSPosed): report running timers.
            if (lp.processName == Ipc.CLOCK_PKG && clockInstalled.compareAndSet(false, true)) {
                try { ClockHooks.install() } catch (t: Throwable) {
                    XposedBridge.log("OmniPixel: clock hooks failed: $t")
                }
            }
            return
        }
        if (lp.packageName == Ipc.CAMERA_PKG) {
            if (rootSafe) return
            // Pixel Camera (only if ticked in LSPosed): Photo Signatures. Main process only.
            if (lp.processName == Ipc.CAMERA_PKG && cameraInstalled.compareAndSet(false, true)) {
                try { com.omnipixel.signatures.PhotoSignatures.install() } catch (t: Throwable) {
                    XposedBridge.log("OmniPixel: camera hooks failed: $t")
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
        val guard = SafeMode(File(dir ?: "/data/user_de/0/${Ipc.SYSTEMUI_PKG}", "omnipixel_guard"))
        var crashLoop = guard.enterAndCheck()
        // Lock-screen safety net (pass 9): counted before anything of ours runs. If this start may be the
        // third crash in two minutes, only the lock screen goes (LockGuard.confirm checks the exit records),
        // not every hook: the global safe mode stands down this once.
        val lockPending = runCatching { com.omnipixel.lockscreen.LockGuard.onProcessStart(File(dir ?: "/data/user_de/0/${Ipc.SYSTEMUI_PKG}")) }.getOrDefault(false)
        if (crashLoop && lockPending) { guard.cancelSafe(); crashLoop = false; XposedBridge.log("OmniPixel: crash loop with the lock screen on: lock screen safety net instead of safe mode") }
        if (crashLoop) XposedBridge.log("OmniPixel: SystemUI crash loop detected, starting in safe mode")
        if (rootSafe) XposedBridge.log("OmniPixel: hooks switched off by the root module (${KillSwitch.reason()})")
        Hooks.status["rootModule"] = KillSwitch.describe()
        Hooks.install(lp.classLoader, crashLoop || rootSafe, guard)
    }

    companion object {
        private val installed = java.util.concurrent.atomic.AtomicBoolean(false)
        private val launcherInstalled = java.util.concurrent.atomic.AtomicBoolean(false)
        private val clockInstalled = java.util.concurrent.atomic.AtomicBoolean(false)
        private val cameraInstalled = java.util.concurrent.atomic.AtomicBoolean(false)
    }
}

/**
 * The OmniPixel root module's kill switch, set at boot with resetprop: `omnipixel.safe=1` after
 * repeated unfinished boots or when switched off with the module's Action button.
 */
object KillSwitch {
    private fun prop(name: String): String = runCatching {
        Class.forName("android.os.SystemProperties").getMethod("get", String::class.java).invoke(null, name) as String
    }.getOrDefault("")

    fun active() = prop("omnipixel.safe") == "1"
    fun reason() = prop("omnipixel.safe_reason").ifEmpty { "unknown" }
    fun describe() = when (prop("omnipixel.safe")) {
        "1" -> "hooks OFF (${reason()}) — use the Action button in your root manager to turn them back on"
        "0" -> "installed, hooks on"
        else -> "not installed"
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

    /** The lock-screen safety net takes this crash loop (it switches the lock screen off instead). */
    fun cancelSafe() {
        active = false
        runCatching { file.writeText("1") }
    }

    fun rearm() {
        runCatching { file.writeText("0") }
    }

    companion object {
        const val MAX_QUICK_STARTS = 3
        const val STABLE_MS = 30_000L
    }
}
