package com.omnipixel.xposed

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.view.SurfaceControl
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers

/**
 * SystemUI (WM Shell) side of the pill app animation (r26): an app's open cut short by a swipe home.
 *
 * The launcher ends the cut launch and keeps the open's pill on the task's own surface (AppMotionHooks "gap"), then moves
 * it onto the recents leash in its onAnimationStart. But the shell applies the recents transition's start transaction
 * (which puts the task back at full screen and hides the home) BEFORE it calls the launcher: one full-screen, sharp frame
 * of the app every time (s6d/g1 1602, s7a/g1 1585). The launcher sends the pill's state (ACTION_GAP) when the launch is
 * cut, ~50 ms before the recents start; here, right before the shell applies that start transaction, the task surface gets
 * the pill's geometry and the home stays visible, in the same transaction. A/B: debug.omnipixel.motion=noshellgap
 * (launcher side: no broadcast).
 */
object PillShell {
    const val ACTION_GAP = "com.omnipixel.PILL_GAP"
    /**
     * r53: the launcher's wallpaper zoom while a close can be cut by a tap. The tap finishes the recents transition at once and
     * WM's finish transaction (this transition's finishT) put the wallpaper token back to 1x in one frame; finishInner now
     * writes the launcher's zoom for the wallpaper into that finishT, and the launcher eases it out from there.
     * A/B: debug.omnipixel.motion=noshellwall (launcher side: nothing sent).
     */
    const val ACTION_WALL = "com.omnipixel.PILL_WALL"
    private class Wall(val s: Float, val cx: Float, val cy: Float, val at: Long)
    @Volatile private var wall: Wall? = null
    @Volatile private var recentsFinishT: SurfaceControl.Transaction? = null
    @Volatile private var recentsWall: SurfaceControl? = null
    /** The launcher's coasting constant for the cut open's pill (AppMotionHooks GAP_TAU). */
    private const val GAP_TAU = 18f

    private class Pending(val task: Int, val at: Long, val t0: Long, val g: FloatArray, val v: FloatArray, val vs: Long = 0L, val iv: Long = 0L, val lag: Long = 0L, val fin: Boolean = false, val cm: Long = 4_000_000L, val po: Long = 0L, val fa: Int = -1)
    @Volatile private var pending: Pending? = null
    /**
     * r61: the cut launch's finish transaction. The launcher puts the pill into the transaction it hands back with
     * onTransitionFinished, but it has to guess when the shell will apply it (it took "now + 6 ms"): the shell's main thread is
     * busy starting the swipe's recents transition right then, so the finish landed a frame earlier or later than guessed in
     * ~1 of 6 cuts (a jump ahead then a held frame, "40 52 -3", s17/cut58d). Here the pill is written into the shell's merged
     * finish transaction at the moment it is applied, on the same frame grid as the recents start (addGap). The launcher's own
     * pill stays underneath as the fallback (state not here yet). A/B: debug.omnipixel.motion=r60cut (launcher sends fin=false).
     */
    @Volatile private var armFin: SurfaceControl.Transaction? = null
    @Volatile private var armFinTarget: Any? = null
    @Volatile private var armFinLeash: SurfaceControl? = null
    @Volatile private var armFinAt = 0L
    @Volatile private var putLandNs = 0L
    @Volatile private var recentsAskedAt = 0L
    private val pendingLock = Any()
    /** The start transaction of the recents transition being started, and what to add to it. */
    @Volatile private var armed: Any? = null
    private var armedTask: SurfaceControl? = null
    private val armedHome = ArrayList<SurfaceControl>()
    @Volatile private var inStart = false
    private val registered = java.util.concurrent.atomic.AtomicBoolean(false)

    private fun log(s: String) = android.util.Log.i("OmniPixel", "shell $s")

    fun install(cl: ClassLoader, report: (String, String) -> Unit) {
        runCatching {
            val rth = XposedHelpers.findClass("com.android.wm.shell.recents.RecentsTransitionHandler", cl)
            // Every swipe home starts here (before the launch is cut): the receiver is up before the first broadcast.
            XposedBridge.hookAllMethods(rth, "startRecentsTransition", object : XC_MethodHook() {
                override fun beforeHookedMethod(p: MethodHookParam) { ensureReceiver(); recentsAskedAt = android.os.SystemClock.uptimeMillis() }
            })
            XposedBridge.hookAllMethods(rth, "startAnimation", object : XC_MethodHook() {
                override fun beforeHookedMethod(p: MethodHookParam) {
                    runCatching { noteRecentsStart(p.args) }.onFailure { log("wall start: $it") }
                    val pd = pending ?: return
                    if (android.os.SystemClock.uptimeMillis() - pd.at > 400L) { pending = null; return }
                    synchronized(this@PillShell) { armedTask = null; armedHome.clear() }
                    inStart = true
                    armed = p.args.getOrNull(2) as? SurfaceControl.Transaction
                }
                override fun afterHookedMethod(p: MethodHookParam) { if (inStart) { inStart = false; armed = null; synchronized(this@PillShell) { armedTask = null; armedHome.clear() } } }
            })
            runCatching {
                XposedBridge.hookAllMethods(XposedHelpers.findClass("com.android.wm.shell.recents.RecentsTransitionHandler\$RecentsController", cl), "finishInner", object : XC_MethodHook() {
                    override fun beforeHookedMethod(p: MethodHookParam) { runCatching { keepWall() }.onFailure { log("wall: $it") } }
                })
                report("pillShellWall", "ok")
            }.onFailure { report("pillShellWall", "failed: $it") }
            val tu = XposedHelpers.findClass("com.android.wm.shell.shared.TransitionUtil", cl)
            XposedBridge.hookAllMethods(tu, "newTarget", object : XC_MethodHook() {
                override fun afterHookedMethod(p: MethodHookParam) {
                    if (!inStart || p.args.size != 6) return
                    val pd = pending ?: return
                    val change = p.args[0] ?: return
                    val ti = runCatching { XposedHelpers.callMethod(change, "getTaskInfo") }.getOrNull() ?: return
                    val id = XposedHelpers.getIntField(ti, "taskId")
                    val type = runCatching { XposedHelpers.getIntField(ti, "topActivityType") }.getOrDefault(0)
                    synchronized(this@PillShell) {
                        if (id == pd.task) armedTask = XposedHelpers.callMethod(change, "getLeash") as? SurfaceControl
                        else if (type == 2) (XposedHelpers.getObjectField(p.result ?: return, "leash") as? SurfaceControl)?.let { armedHome.add(it) }
                    }
                }
            })
            XposedHelpers.findAndHookMethod(SurfaceControl.Transaction::class.java, "apply", object : XC_MethodHook() {
                override fun beforeHookedMethod(p: MethodHookParam) {
                    if (armFin != null && (p.thisObject === armFin || p.thisObject === armFinTarget)) {
                        val leash = armFinLeash
                        armFin = null; armFinTarget = null; armFinLeash = null
                        runCatching { if (leash != null) addFinish(p.thisObject as SurfaceControl.Transaction, leash) }.onFailure { log("fin: $it") }
                    }
                    val a = armed ?: return
                    if (p.thisObject !== a) return
                    armed = null
                    runCatching { addGap(a as SurfaceControl.Transaction) }.onFailure { log("gap: $it") }
                }
            })
            // r61: the finish callback of the launch (remote transition): its finishTransaction is merged into the transaction
            // Transitions.onFinish applies; follow it there.
            runCatching {
                val hook = object : XC_MethodHook() {
                    override fun beforeHookedMethod(p: MethodHookParam) { runCatching { armFinish(p.thisObject) }.onFailure { log("fin arm: $it") } }
                }
                var n = 0
                for (c in listOf("com.android.wm.shell.transition.RemoteTransitionHandler\$1", "com.android.wm.shell.transition.OneShotRemoteHandler\$2"))
                    runCatching { n += XposedBridge.hookAllMethods(XposedHelpers.findClass(c, cl), "onTransitionFinished", hook).size }
                XposedHelpers.findAndHookMethod(SurfaceControl.Transaction::class.java, "merge", SurfaceControl.Transaction::class.java, object : XC_MethodHook() {
                    override fun afterHookedMethod(p: MethodHookParam) {
                        val f = armFin ?: return
                        if (p.args[0] === f || (armFinTarget != null && p.args[0] === armFinTarget)) armFinTarget = p.thisObject
                    }
                })
                report("pillShellFinish", if (n > 0) "ok" else "no callback")
            }.onFailure { report("pillShellFinish", "failed: $it") }
            report("pillShellGap", "ok")
        }.onFailure { report("pillShellGap", "failed: $it"); XposedBridge.log("OmniPixel: pill shell hooks: $it") }
    }

    private fun addGap(t: SurfaceControl.Transaction) {
        val pd = pending ?: return
        val task: SurfaceControl
        val homes: List<SurfaceControl>
        synchronized(this) { task = armedTask ?: run { log("gap: task ${pd.task} not in the recents start"); return }; homes = armedHome.toList() }
        pending = null
        if (!task.isValid) return
        // r58: a recents start with no home and no wallpaper (a swipe right after a tap that cut a landing, s15/ch ld2/ld4): there
        // is nothing behind the pill but black (1-3 black frames before the launcher finishes the gesture back to the app). Leave
        // the app full screen as the shell set it: the launcher returns to it anyway.
        if (homes.isEmpty() && recentsWall == null) { log("gap: task ${pd.task} recents start has no home: app left full screen"); return }
        val now = android.os.SystemClock.uptimeMillis()
        val q = putPill(t, task, pd)
        // The recents start hides the home until the launcher shows it again: the blurred home stays behind the pill.
        for (hl in homes) if (hl.isValid) { t.setVisibility(hl, true); t.setAlpha(hl, 1f) }
        log("gap: task ${pd.task} w=${q[0].toInt()} cy=${q[1].toInt()} land=${q[2].toLong() % 100000} homes=${homes.size} ${now - pd.at} ms after the cut")
    }

    /** The cut pill for the frame a transaction applied right now makes ([ahead] frames later), written onto [sc]; returns (w, cy,
     *  land ms); its frame time in ns (0 off the grid) goes to [putLandNs]. */
    private fun putPill(t: SurfaceControl.Transaction, sc: SurfaceControl, pd: Pending, ahead: Int = 0): FloatArray {
        val dm = android.content.res.Resources.getSystem().displayMetrics
        val SW = dm.widthPixels.toFloat(); val SH = dm.heightPixels.toFloat()
        // The start transaction goes out at once (~1.5 vsyncs to the glass) while the launcher's pill frames are stamped ~3 vsyncs
        // ahead: r57 takes the pill at NOW (it took now + 8 ms: a jump ahead at the cut).
        val now = android.os.SystemClock.uptimeMillis()
        // r58c: on the launcher's frame grid: the pill of the frame this start transaction makes (first vsync whose compositor commit,
        // ~4 ms after it, is still ahead), the same pill the launcher's gap tick draws for it; at "now" it was up to a frame off.
        var nowNs = System.nanoTime()
        // r61e/g: SurfaceFlinger's commit edge after a vsync drifts: traced (s19/tcut5) a transaction applied 0.1-4.5 ms after a vsync
        // still made that vsync's commit (the pill a frame ahead, then held); untraced (s19/ucut u3, u8) one at 2 ms missed it (held,
        // then a 2-frame jump). Every apply from 5.7 ms on made the next commit. So nothing is applied before [cm] (6 ms) into a frame:
        // earlier, this thread waits until then (<= ~6 ms, once per cut) and the frame it lands in is the next vsync's, as computed.
        if (pd.cm > 0L && pd.vs > 0L && pd.iv in 4_000_000L..40_000_000L && nowNs - pd.vs in 0L..500_000_000L) {
            val ph = (nowNs - pd.vs) % pd.iv
            if (ph < pd.cm + 200_000L && ph >= 0L) {
                val w = pd.cm + 300_000L - ph
                runCatching { Thread.sleep(w / 1_000_000L, (w % 1_000_000L).toInt()) }
                nowNs = System.nanoTime()
                log("pill: stepped ${"%.1f".format(w / 1e6)} ms past the commit edge (phase ${"%.1f".format(ph / 1e6)} ms)")
            }
        }
        var landNs = 0L
        val land = if (pd.vs > 0L && pd.iv in 4_000_000L..40_000_000L && nowNs - pd.vs in 0L..500_000_000L) {
            var k = (nowNs - pd.vs) / pd.iv
            // (r61: the commit offset comes from the launcher: 0 by default. With 4 ms the finish, now placed at its real apply time,
            // showed a frame behind in 2 of 3 traced cuts (s19/tcut t1, t3: a held frame then a jump); the launcher's "now + 6 ms" guess
            // with 4 ms had been right because the two offsets cancelled.)
            while (pd.vs + k * pd.iv + pd.cm <= nowNs) k++
            landNs = pd.vs + (k + ahead) * pd.iv - pd.lag * 1_000_000L
            landNs / 1_000_000L
        } else now
        val e = (land - pd.t0).toFloat()
        // (r56: before the open's last frame time - it was drawn a vsync ahead - the pill is extrapolated back, not held)
        val k = if (e < 0f) e else GAP_TAU * (1f - kotlin.math.exp(-e / GAP_TAU))
        val d = 1f - 0.16f * (e / 200f).coerceIn(0f, 1f).let { it * it * (3f - 2f * it) }
        val w = (pd.g[0] + pd.v[0] * k) * d; val h = (pd.g[1] + pd.v[1] * k) * d
        val cx = pd.g[2] + pd.v[2] * k; val cy = pd.g[3] + pd.v[3] * k
        val r = pd.g[4] * w / pd.g[0].coerceAtLeast(1f)
        // r62: the launcher's window mapping (uniform scale, cropped; its A/B flags read here: SystemUI has no other copy)
        com.omnipixel.shared.PillMotion.setContentFlags(runCatching { XposedHelpers.callStaticMethod(Class.forName("android.os.SystemProperties"), "get", "debug.omnipixel.motion", "") as String }
            .getOrDefault("").split(',').map { it.trim() }.toSet())
        val xf = com.omnipixel.shared.PillMotion.winXf(w, h, cx, cy, SW, SH)
        XposedHelpers.callMethod(t, "setMatrix", sc, xf.m, FloatArray(9))
        XposedHelpers.callMethod(t, "setWindowCrop", sc, xf.crop)
        XposedHelpers.callMethod(t, "setCornerRadius", sc, (r / xf.r).coerceAtMost(minOf(xf.crop.width(), xf.crop.height()) / 2f))
        putLandNs = landNs
        return floatArrayOf(w, cy, land.toFloat())
    }

    /** r61: binder thread, the launcher finishing a remote transition: arm its finish transaction if it is the cut launch's. */
    private fun armFinish(cb: Any) {
        // r61c: the launcher's state broadcast goes through the activity manager (2-15 ms) and lost the race with this callback in ~1
        // of 4 cuts (s19/tcut2-3). A swipe asked for a recents transition just now: wait here (binder thread) up to 12 ms for it.
        var pd = pending?.takeIf { android.os.SystemClock.uptimeMillis() - it.at <= 200L }
        if (pd == null && android.os.SystemClock.uptimeMillis() - recentsAskedAt < 300L) {
            val t0 = android.os.SystemClock.uptimeMillis()
            synchronized(pendingLock) {
                while (true) {
                    pd = pending?.takeIf { android.os.SystemClock.uptimeMillis() - it.at <= 200L }
                    val left = 12L - (android.os.SystemClock.uptimeMillis() - t0)
                    if (pd != null || left <= 0L) break
                    (pendingLock as Object).wait(left)
                }
            }
            log("fin: waited ${android.os.SystemClock.uptimeMillis() - t0} ms for the cut state: ${if (pd != null) "got it" else "none"}")
        }
        if (pd == null || !pd.fin) return
        val ft = runCatching { XposedHelpers.getObjectField(cb, "val\$finishTransaction") as? SurfaceControl.Transaction }.getOrNull() ?: return
        val info = runCatching { XposedHelpers.getObjectField(cb, "val\$info") }.getOrNull() ?: return
        val changes = XposedHelpers.callMethod(info, "getChanges") as? List<*> ?: return
        for (c in changes) {
            val ti = runCatching { XposedHelpers.callMethod(c, "getTaskInfo") }.getOrNull() ?: continue
            if (XposedHelpers.getIntField(ti, "taskId") != pd.task) continue
            val leash = XposedHelpers.callMethod(c, "getLeash") as? SurfaceControl ?: return
            armFinLeash = leash; armFinTarget = null; armFinAt = android.os.SystemClock.uptimeMillis(); armFin = ft
            return
        }
    }

    private fun addFinish(t: SurfaceControl.Transaction, leash: SurfaceControl) {
        val pd = pending ?: return
        val now = android.os.SystemClock.uptimeMillis()
        if (!pd.fin || now - pd.at > 250L || !leash.isValid) return
        // r61c: the finish is stamped for the present of the launcher's gap frame [fa] frames after the earliest it could make, carrying
        // that frame's pill: SurfaceFlinger then applies it in the same commit as that frame whether the shell got here early or late
        // (unstamped, r61b s19/tcut2 t6 still jumped ahead then held once in 6). Only SystemUI's own later transactions wait (<= ~1 frame).
        val stampIt = pd.fa >= 0 && pd.po in 1_000_000L..100_000_000L
        val q = putPill(t, leash, pd, if (stampIt) pd.fa else 0)
        val landNs = putLandNs
        val desired = if (stampIt && landNs > 0L) landNs + pd.po else 0L
        if (desired > 0L) t.setDesiredPresentTimeNanos(desired)
        log("fin: task ${pd.task} w=${q[0].toInt()} cy=${q[1].toInt()} land=${q[2].toLong() % 100000} ${now - pd.at} ms after the cut, ${now - armFinAt} ms after the callback, phase ${"%.1f".format(((System.nanoTime() - pd.vs) % pd.iv.coerceAtLeast(1L)) / 1e6)} ms, stamp +${"%.1f".format(if (desired > 0L) (desired - System.nanoTime()) / 1e6 else 0.0)} ms")
    }

    private fun noteRecentsStart(args: Array<Any?>) {
        val info = args.getOrNull(1) ?: return
        recentsFinishT = args.getOrNull(3) as? SurfaceControl.Transaction
        recentsWall = null
        val changes = XposedHelpers.callMethod(info, "getChanges") as? List<*> ?: return
        for (c in changes) {
            val flags = XposedHelpers.callMethod(c, "getFlags") as Int
            if (flags and 2 != 0) { recentsWall = XposedHelpers.callMethod(c, "getLeash") as? SurfaceControl; break } // FLAG_IS_WALLPAPER
        }
    }

    private fun keepWall() {
        val w = wall ?: return
        val now = android.os.SystemClock.uptimeMillis()
        val ft = recentsFinishT; val wl = recentsWall
        if (now - w.at > 150L || w.s <= 1.001f) return
        if (ft == null || wl == null || !wl.isValid) { log("wall: no ${if (ft == null) "finishT" else "wallpaper leash"} (s=${w.s})"); return }
        wall = null
        XposedHelpers.callMethod(ft, "setMatrix", wl, w.s, 0f, 0f, w.s)
        ft.setPosition(wl, w.cx * (1f - w.s), w.cy * (1f - w.s))
        log("wall: kept zoom ${"%.3f".format(w.s)} in the recents finish (${now - w.at} ms old)")
    }

    private fun ensureReceiver() {
        if (registered.get()) return
        val ctx = runCatching { XposedHelpers.callStaticMethod(Class.forName("android.app.ActivityThread"), "currentApplication") as? Context }.getOrNull() ?: return
        if (!registered.compareAndSet(false, true)) return
        val th = android.os.HandlerThread("OmniPixel pill shell").also { it.start() }
        runCatching {
            ctx.registerReceiver(object : BroadcastReceiver() {
                override fun onReceive(c: Context, i: Intent) {
                    val g = i.getFloatArrayExtra("g") ?: return; val v = i.getFloatArrayExtra("v") ?: return
                    if (g.size < 5 || v.size < 4) return
                    val at = i.getLongExtra("at", 0L)
                    pending = Pending(i.getIntExtra("task", -1), at, i.getLongExtra("t0", 0L), g, v, i.getLongExtra("vs", 0L), i.getLongExtra("iv", 0L), i.getLongExtra("lag", 0L), i.getBooleanExtra("fin", false), i.getLongExtra("cm", 4_000_000L), i.getLongExtra("po", 0L), i.getIntExtra("fa", -1))
                    synchronized(pendingLock) { (pendingLock as Object).notifyAll() }
                    log("gap state for task ${i.getIntExtra("task", -1)}, ${android.os.SystemClock.uptimeMillis() - at} ms after the cut")
                }
            }, IntentFilter(ACTION_GAP), null, android.os.Handler(th.looper), Context.RECEIVER_EXPORTED)
            ctx.registerReceiver(object : BroadcastReceiver() {
                override fun onReceive(c: Context, i: Intent) {
                    wall = Wall(i.getFloatExtra("s", 1f), i.getFloatExtra("cx", 0f), i.getFloatExtra("cy", 0f), i.getLongExtra("at", 0L))
                }
            }, IntentFilter(ACTION_WALL), null, android.os.Handler(th.looper), Context.RECEIVER_EXPORTED)
        }.onFailure { registered.set(false); log("receiver: $it") }
    }
}
