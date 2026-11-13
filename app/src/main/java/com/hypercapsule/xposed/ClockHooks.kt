package com.hypercapsule.xposed

import android.app.AlarmManager
import android.app.Application
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import com.hypercapsule.shared.Ipc
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import java.util.Collections
import java.util.WeakHashMap

/**
 * Google Clock: tells SystemUI when a timer is running, so swiping home from the Clock right
 * after starting a timer in it can fly into the island. (The Clock only posts its timer
 * notification once it's fully in the background, which is too late for the launcher.)
 *
 * The Clock's code is obfuscated, so this only uses framework calls made inside its process:
 * PendingIntent creation (to recognise the "timer expired" alarm by its action) and
 * AlarmManager set/cancel (to see when that alarm is scheduled and for when). Every hook is
 * wrapped; failing means just the old behaviour (works from the second swipe).
 */
object ClockHooks {
    private const val TIMER_EXPIRED = "com.android.deskclock.action.TIMER_EXPIRED"

    @Volatile private var app: Context? = null
    /** PendingIntents the Clock created for its "timer expired" alarm. */
    private val timerIntents = Collections.synchronizedSet(Collections.newSetFromMap(WeakHashMap<PendingIntent, Boolean>()))
    /** When the scheduled timer alarm goes off (elapsedRealtime), or 0 if none. */
    @Volatile private var until = 0L

    fun install() {
        safely("context") {
            XposedHelpers.findAndHookMethod(android.app.Instrumentation::class.java, "callApplicationOnCreate",
                Application::class.java, after { p -> if (app == null) app = p.args[0] as Context; send() })
        }
        safely("pendingIntents") {
            for (name in listOf("getBroadcast", "getService", "getForegroundService", "getActivity")) {
                XposedBridge.hookAllMethods(PendingIntent::class.java, name, after { p ->
                    val intent = p.args.firstOrNull { it is Intent } as? Intent ?: return@after
                    val pi = p.result as? PendingIntent ?: return@after
                    if (intent.action == TIMER_EXPIRED) timerIntents += pi
                })
            }
        }
        safely("alarms") {
            AlarmManager::class.java.declaredMethods
                .filter { it.name.startsWith("set") && it.parameterTypes.any { t -> t == PendingIntent::class.java } }
                .forEach { m ->
                    XposedBridge.hookMethod(m, after { p ->
                        val pi = p.args.firstOrNull { it is PendingIntent } as? PendingIntent ?: return@after
                        if (pi !in timerIntents) return@after
                        onScheduled(p.args)
                    })
                }
            XposedBridge.hookAllMethods(AlarmManager::class.java, "cancel", after { p ->
                val pi = p.args.firstOrNull() as? PendingIntent ?: return@after
                if (pi in timerIntents) { until = 0L; send() }
            })
        }
        log("installed")
    }

    /** set*(type, triggerAtMillis, …) or setAlarmClock(info, …). */
    private fun onScheduled(args: Array<Any?>) {
        val type = args.getOrNull(0) as? Int
        val at = args.getOrNull(1) as? Long
        until = when {
            type != null && at != null -> when (type) {
                AlarmManager.ELAPSED_REALTIME, AlarmManager.ELAPSED_REALTIME_WAKEUP -> at
                else -> SystemClock.elapsedRealtime() + (at - System.currentTimeMillis())
            }
            args.getOrNull(0) is AlarmManager.AlarmClockInfo -> {
                val info = args[0] as AlarmManager.AlarmClockInfo
                SystemClock.elapsedRealtime() + (info.triggerTime - System.currentTimeMillis())
            }
            else -> return
        }
        send()
    }

    private fun send() {
        val ctx = app ?: return
        runCatching {
            ctx.sendBroadcast(Intent(Ipc.ACTION_CLOCK_TIMER).setPackage(Ipc.SYSTEMUI_PKG)
                .putExtra(Ipc.EXTRA_UNTIL, until))
        }.onFailure { log("send: $it") }
    }

    private inline fun safely(name: String, fn: () -> Unit) {
        try { fn() } catch (t: Throwable) { log("$name failed: $t") }
    }

    private fun log(msg: String) = XposedBridge.log("HyperCapsule/clock: $msg")

    private fun after(fn: (XC_MethodHook.MethodHookParam) -> Unit) = object : XC_MethodHook() {
        override fun afterHookedMethod(param: MethodHookParam) {
            try { fn(param) } catch (t: Throwable) { log("hook: $t") }
        }
    }
}
