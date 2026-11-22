package com.omnipixel.xposed

import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.RectF
import android.view.Surface
import android.view.WindowManager
import com.omnipixel.shared.IslandGeometry
import com.omnipixel.shared.Ipc
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import java.util.Collections
import java.util.WeakHashMap

/**
 * Pixel Launcher: swiping home from an app that has an activity in the island (music, call,
 * timer…) shrinks the app into the camera instead of into its home-screen icon. SystemUI
 * then pops the island back out of the camera.
 *
 * How: when LauncherSwipeHandlerV2 builds the home animation for such an app, findWorkspaceView
 * is made to return null, so the launcher uses its plain (icon-less) window animation; that
 * factory's target rect is then replaced with the camera hole, and its end corner radius made
 * round. Everything else (springs, fading, the home screen's own animation) is the launcher's.
 *
 * Names are from Pixel Launcher 17 (versionCode 907), read from its dex. Pixel Launcher
 * Enhanced hooks other parts of AbsSwipeUpHandler, not these methods. Every hook is wrapped:
 * on any failure the launcher simply plays its normal animation.
 */
object LauncherHooks {
    private const val HANDLER = "com.android.quickstep.LauncherSwipeHandlerV2"
    private const val SPRING_ANIM = "com.android.quickstep.util.RectFSpringAnim"
    private const val SPRING_CONFIG = "com.android.quickstep.util.RectFSpringAnim\$SpringConfig"
    /** RectFSpringAnim tracking: follow the rect's top edge. */
    private const val TRACKING_TOP = 0
    private const val FACTORY = "com.android.quickstep.SwipeUpAnimationLogic\$HomeAnimationFactory"
    private const val TASK_VIEW = "com.android.quickstep.views.TaskView"
    private const val ANIMATION_TARGET = "android.view.RemoteAnimationTarget"

    /** Apps with an island activity, as last sent by SystemUI. */
    @Volatile private var islandApps: Set<String> = emptySet()
    @Volatile private var app: Context? = null

    /** Home animations we've redirected into the camera (all main thread). */
    private val redirected = Collections.newSetFromMap(WeakHashMap<Any, Boolean>())
    /** Set while createHomeAnimationFactory runs for an app that goes into the island. */
    private var building = false
    private var buildingPkg: String? = null
    /** Redirected animations -> app package; removed once SystemUI has been told to emerge. */
    private val pendingEmerge = WeakHashMap<Any, String>()

    fun install(cl: ClassLoader) {
        safely("context") {
            // Instrumentation always runs this for the app's Application (whether or not the
            // launcher's own onCreate calls super).
            XposedHelpers.findAndHookMethod(android.app.Instrumentation::class.java, "callApplicationOnCreate",
                Application::class.java, after { p -> register(p.args[0] as Context) })
        }
        safely("homeAnimation") {
            val handler = XposedHelpers.findClass(HANDLER, cl)
            val taskView = XposedHelpers.findClass(TASK_VIEW, cl)
            val target = XposedHelpers.findClass(ANIMATION_TARGET, cl)
            val factory = XposedHelpers.findClass(FACTORY, cl)

            // createHomeAnimationFactory(launchCookies, duration, isTargetTranslucent,
            //                            appCanEnterPip, runningTaskTarget, targetTaskView)
            XposedHelpers.findAndHookMethod(handler, "createHomeAnimationFactory",
                List::class.java, java.lang.Long.TYPE, java.lang.Boolean.TYPE, java.lang.Boolean.TYPE,
                target, taskView,
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(p: MethodHookParam) {
                        building = try {
                            // Fallback in case the launcher was already running when we hooked it.
                            if (app == null) android.app.AndroidAppHelper.currentApplication()?.let(::register)
                            val pip = p.args[3] as? Boolean ?: false
                            val pkg = taskPackage(p.args[4], p.args[5])
                            val rect = islandRect()
                            val go = !pip && rect != null && pkg != null && pkg in islandApps
                            log("home: pkg=$pkg pip=$pip rect=$rect islandApps=$islandApps -> ${if (go) "island" else "normal"}")
                            buildingPkg = pkg
                            go
                        } catch (t: Throwable) { log("before: $t"); false }
                    }

                    override fun afterHookedMethod(p: MethodHookParam) {
                        try {
                            if (building) p.result?.let {
                                redirected += it
                                buildingPkg?.let { pkg -> pendingEmerge[it] = pkg }
                                log("factory ${it.javaClass.name}")
                            }
                        } catch (t: Throwable) { log("after: $t") }
                        building = false
                    }
                })

            // The factory is built while the finger is still dragging; the flight itself starts on
            // release (playAtomicAnimation). Only then does the island come out of the camera, so
            // it catches the window instead of sitting there while you still hold the app.
            XposedHelpers.findAndHookMethod(factory, "playAtomicAnimation", java.lang.Float.TYPE, after { p ->
                if (p.thisObject in redirected) pendingEmerge.remove(p.thisObject)?.let(::emerge)
            })

            // Island-bound flights get their own springs (see islandSprings).
            XposedHelpers.findAndHookConstructor(XposedHelpers.findClass(SPRING_ANIM, cl),
                XposedHelpers.findClass(SPRING_CONFIG, cl), before { p -> p.args[0]?.let(::islandSprings) })

            // No home-screen icon to fly into: the launcher falls back to its plain window animation.
            XposedHelpers.findAndHookMethod(handler, "findWorkspaceView", List::class.java, taskView,
                before { p -> if (building) p.result = null })

            // Aim at the pill (a capsule around the camera), not the bare hole: the window lands as
            // the island rather than vanishing into a dot.
            XposedHelpers.findAndHookMethod(factory, "getWindowTargetRect", after { p ->
                if (p.thisObject in redirected) pillRect()?.let { p.result = it }
            })
            // Called every frame with the animation's progress. The launcher fades the window out
            // over most of the flight; keep it solid until it's nearly in the camera, so you see
            // it go in. Near the end, tell SystemUI to grow the island back out of the hole.
            XposedHelpers.findAndHookMethod(factory, "getWindowAlpha", java.lang.Float.TYPE, after { p ->
                val anim = p.thisObject
                if (anim !in redirected) return@after
                val progress = p.args[0] as Float
                // Smooth fade over the second half (no pop at the end): by the time it reaches
                // the pill the island, drawn above it, has taken over.
                val f = ((progress - FADE_FROM) / (FADE_TO - FADE_FROM)).coerceIn(0f, 1f)
                p.result = 1f - f * f * (3f - 2f * f)
                if (progress >= EMERGE_AT) pendingEmerge.remove(anim)?.let(::emerge) // (fallback)
            })
            XposedHelpers.findAndHookMethod(factory, "getEndRadius", RectF::class.java, after { p ->
                if (p.thisObject in redirected) {
                    val crop = p.args[0] as? RectF ?: return@after
                    p.result = minOf(crop.width(), crop.height()) / 2f
                }
            })
            log("installed")
        }
    }

    private fun register(ctx: Context) {
        if (app != null) return
        app = ctx
        log("registered in ${ctx.packageName}")
        ctx.registerReceiver(object : BroadcastReceiver() {
            override fun onReceive(context: Context, i: Intent) {
                runCatching {
                    islandApps = i.getStringArrayListExtra(Ipc.EXTRA_PACKAGES)?.toSet().orEmpty()
                    log("islandApps=$islandApps")
                }
            }
        }, IntentFilter(Ipc.ACTION_ISLAND_APPS), Context.RECEIVER_EXPORTED)
        // The launcher may have (re)started after SystemUI: ask for the current list.
        ctx.sendBroadcast(Intent(Ipc.ACTION_REQUEST_ISLAND_APPS).setPackage(Ipc.SYSTEMUI_PKG))
        // OmniPixel settings for launcher-side features (e.g. App animations).
        ctx.registerReceiver(object : BroadcastReceiver() {
            override fun onReceive(context: Context, i: Intent) = loadConfig(context)
        }, IntentFilter(Ipc.ACTION_CONFIG_CHANGED), Context.RECEIVER_EXPORTED)
        loadConfig(ctx)
    }

    private fun loadConfig(ctx: Context) {
        Thread {
            val json = runCatching {
                ctx.contentResolver.query(Ipc.CONFIG_URI, null, null, null, null)?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
            }.onFailure { log("config: $it") }.getOrNull()
            val cfg = com.omnipixel.shared.Config.fromJson(json)
            com.omnipixel.shared.Motion.appMotion = cfg.enabledAppMotion()
            log("config: appMotion=${com.omnipixel.shared.Motion.appMotion}${if (json == null) " (defaults)" else ""}")
        }.start()
    }

    private fun emerge(pkg: String) {
        val ctx = app ?: return
        runCatching {
            // Foreground: background-queue delivery took ~130 ms, so the island came out of the
            // camera after the window had already gone in.
            ctx.sendBroadcast(Intent(Ipc.ACTION_ISLAND_EMERGE).setPackage(Ipc.SYSTEMUI_PKG)
                .addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
                .putExtra(Ipc.EXTRA_PACKAGE, pkg))
        }.onFailure { log("emerge: $it") }
    }

    /** The window fades between these points of the flight (solid until it's close to the pill)… */
    private const val FADE_FROM = 0.6f
    private const val FADE_TO = 0.97f
    /**
     * …and the island pops out of the camera early (ColorOS: the dot appears ≈30 ms after the
     * window starts moving), so the growing pill catches the window instead of appearing after.
     */
    private const val EMERGE_AT = 0.08f

    /** True if this spring config flies a window into the island (its target is our pill rect). */
    fun isIslandTarget(config: Any): Boolean = runCatching {
        val t = XposedHelpers.getObjectField(config, "targetRect") as? RectF ?: return false
        val pill = pillRect() ?: return false
        kotlin.math.abs(t.centerX() - pill.centerX()) < 2f && kotlin.math.abs(t.centerY() - pill.centerY()) < 2f &&
            kotlin.math.abs(t.width() - pill.width()) < 2f
    }.getOrDefault(false)

    /**
     * Springs for a window flying into the island (ColorOS island.md §7b): the top edge stays
     * pinned under the status bar (top tracking) while the window shrinks, position springs are
     * softer and critically damped so it decelerates into the pill instead of snapping up, the
     * fling velocity is capped, and the size spring is a bit stiffer so it shrinks first.
     */
    private fun islandSprings(config: Any) {
        if (!isIslandTarget(config)) return
        runCatching {
            fun f(n: String) = XposedHelpers.getFloatField(config, n)
            val before = "x=${f("stiffnessX")}/${f("dampingX")} y=${f("stiffnessY")}/${f("dampingY")} rect=${f("rectStiffness")} " +
                "maxV=${XposedHelpers.getIntField(config, "maxVelocityPxPerS")} tracking=${XposedHelpers.getIntField(config, "tracking")}"
            XposedHelpers.setFloatField(config, "stiffnessX", f("stiffnessX") * 0.55f)
            XposedHelpers.setFloatField(config, "stiffnessY", f("stiffnessY") * 0.55f)
            XposedHelpers.setFloatField(config, "dampingX", 1f)
            XposedHelpers.setFloatField(config, "dampingY", 1f)
            XposedHelpers.setFloatField(config, "rectStiffness", f("rectStiffness") * 1.25f)
            val maxV = XposedHelpers.getIntField(config, "maxVelocityPxPerS")
            XposedHelpers.setIntField(config, "maxVelocityPxPerS", minOf(maxV, (3200 * (app?.resources?.displayMetrics?.density ?: 2.625f) / 2.625f).toInt()))
            XposedHelpers.setIntField(config, "tracking", TRACKING_TOP)
            log("island springs (stock $before)")
        }.onFailure { log("island springs: $it") }
    }

    /** Capsule around the camera, about the island's resting size. */
    private fun pillRect(): RectF? {
        val hole = islandRect() ?: return null
        val d = app?.resources?.displayMetrics?.density ?: 2.625f
        val h = hole.height() + 10 * d
        val w = hole.width() * 3.5f
        return RectF(hole.centerX() - w / 2, hole.centerY() - h / 2, hole.centerX() + w / 2, hole.centerY() + h / 2)
    }

    /** Package of the app being swiped away. */
    private fun taskPackage(target: Any?, taskView: Any?): String? {
        val info = target?.let { runCatching { XposedHelpers.getObjectField(it, "taskInfo") }.getOrNull() }
            as? android.app.TaskInfo
        info?.let { ti ->
            (ti.topActivity ?: ti.baseActivity ?: ti.baseIntent.component)?.packageName?.let { return it }
        }
        return runCatching {
            val task = XposedHelpers.callMethod(taskView, "getFirstTask")
            val key = XposedHelpers.getObjectField(task, "key")
            (XposedHelpers.callMethod(key, "getPackageName") as? String)
        }.getOrNull()
    }

    /** The camera hole in screen pixels; null when not in the natural (portrait) orientation. */
    private fun islandRect(): RectF? {
        val ctx = app ?: return null
        val wm = ctx.getSystemService(WindowManager::class.java) ?: return null
        @Suppress("DEPRECATION")
        if (wm.defaultDisplay.rotation != Surface.ROTATION_0) return null
        val cutout = wm.currentWindowMetrics.windowInsets.displayCutout
        val hole = IslandGeometry.holeRect(cutout) ?: return null
        return RectF(hole)
    }

    private inline fun safely(name: String, fn: () -> Unit) {
        try { fn() } catch (t: Throwable) { log("$name failed: $t") }
    }

    private fun log(msg: String) = XposedBridge.log("OmniPixel/launcher: $msg")

    private fun before(fn: (XC_MethodHook.MethodHookParam) -> Unit) = object : XC_MethodHook() {
        override fun beforeHookedMethod(p: MethodHookParam) {
            try { fn(p) } catch (t: Throwable) { log("hook: $t") }
        }
    }

    private fun after(fn: (XC_MethodHook.MethodHookParam) -> Unit) = object : XC_MethodHook() {
        override fun afterHookedMethod(p: MethodHookParam) {
            try { fn(p) } catch (t: Throwable) { log("hook: $t") }
        }
    }
}
