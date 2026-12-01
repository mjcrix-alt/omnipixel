package com.omnipixel.xposed

import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.RectF
import android.view.Surface
import android.view.SurfaceControl
import kotlin.math.ln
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
        // Lock screen pass 9: the ColorOS unlock fly-in of the home-screen items.
        safely("unlockFlyIn") { LauncherUnlock.install(cl) }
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
                                (p.args[4])?.let { t -> runCatching { XposedHelpers.getObjectField(t, "leash") as? SurfaceControl }.getOrNull() }
                                    ?.let { leash -> factoryLeash[it] = leash }
                                buildingPkg?.let { pkg -> pendingEmerge[it] = pkg; factoryPkg[it] = pkg }
                                log("factory ${it.javaClass.name}")
                            }
                        } catch (t: Throwable) { log("after: $t") }
                        building = false
                    }
                })

            // The factory is built while the finger is still dragging; the flight itself starts on
            // release (playAtomicAnimation). Only then does the island come out of the camera, so
            // it catches the window instead of sitting there while you still hold the app.
            // Every frame of the flight: where the window really is. The window fades, and the island
            // takes over, by geometry (how close the window is to the pill), not by progress, which
            // ran ahead of the rect and faded the window while it was still a big card.
            XposedHelpers.findAndHookMethod(XposedHelpers.findClass(SPRING_RUNNER, cl), "onUpdate",
                RectF::class.java, java.lang.Float.TYPE, before { p ->
                    val factoryObj = XposedHelpers.getObjectField(p.thisObject, "mAnimationFactory") ?: return@before
                    if (factoryObj !in redirected) return@before
                    val cur = p.args[0] as? RectF ?: return@before
                    // Per frame: cached target, no allocations beyond the hook itself.
                    val pill = flightPill.getOrPut(factoryObj) { flightTarget() } ?: return@before
                    // A flick's upward speed can carry the rect's top past the pill (and off the
                    // screen, where it was cut flat): never above the pill's top.
                    if (cur.top < pill.top) cur.offset(0f, pill.top - cur.top)
                    // The springs shrink the size faster than they settle the position: the last
                    // hole-sized ball arrived off-centre (beside the island's dot). Over the last 3x of
                    // the shrink, draw it onto the hole's centre.
                    run {
                        val r = maxOf(cur.width() / pill.width(), cur.height() / pill.height())
                        val t = ((3f - r) / 2f).coerceIn(0f, 1f).let { it * it * (3f - 2f * it) }
                        if (t > 0f) cur.offset((pill.centerX() - cur.centerX()) * t, (pill.centerY() - cur.centerY()) * t)
                    }
                    val ratio = maxOf(cur.width() / pill.width(), cur.height() / pill.height())
                    lastRatio[factoryObj] = ratio
                    // The app turns into island black as it flies (a miniature of its UI shrinking
                    // into the camera looks silly): flight fraction by geometry, black from 30 % to
                    // 75 %, pure black capsule from there; the island takes over only then.
                    val r0 = startRatio.getOrPut(factoryObj) { ratio.coerceAtLeast(1.5f) }
                    val f = ((r0 - ratio) / (r0 - 1f)).coerceIn(0f, 1f)
                    val b = ((f - BLACK_FROM) / (BLACK_TO - BLACK_FROM)).coerceIn(0f, 1f)
                    // Never back: the spring's size overshoot would fade the black out again and
                    // show the app's UI inside the capsule.
                    val black = maxOf(b * b * (3f - 2f * b), lastBlack[factoryObj] ?: 0f)
                    blackLayer(factoryObj, black)
                    capsule(p.thisObject, cur, p.args[1] as? Float ?: 0f, f)
                    if (TRACE) runCatching {
                        val o = p.thisObject
                        log("runner p=${p.args[1]} tv=${XposedHelpers.getObjectField(o, "mTargetTaskView") != null} crop=${(XposedHelpers.getObjectField(o, "mCropRectF") as RectF).toShortString()} " +
                            "rad=${XposedHelpers.getFloatField(o, "mStartRadius")}->${XposedHelpers.getFloatField(o, "mEndRadius")} win=${(XposedHelpers.getObjectField(o, "mWindowCurrentRect") as RectF).toShortString()}")
                    }
                    if (TRACE) log("fly r=${"%.2f".format(ratio)} f=${"%.2f".format(f)} black=${"%.2f".format(black)} rect=${cur.toShortString()} emerged=${emergedFrames[factoryObj]} leash=${factoryLeash[factoryObj]?.isValid} layer=${blackLayers[factoryObj]?.isValid}")
                    // Into the camera, then the island grows back out of it (no landing rect: SystemUI's
                    // own expand from the hole). Fallback on progress in case the spring settles short.
                    // Told a little early (it takes the island ~2–3 frames to start), but only once the
                    // window is centred on the hole: its dot appearing beside an off-centre window read
                    // as two blobs.
                    val centred = kotlin.math.hypot(cur.centerX() - pill.centerX(), cur.centerY() - pill.centerY()) < pill.width() * 0.25f
                    val inHole = (ratio <= EMERGE_RATIO && centred) || ratio <= LAND_RATIO || (p.args[1] as? Float ?: 0f) >= 0.97f
                    val justEmerged = inHole &&
                        pendingEmerge.remove(factoryObj)?.let { emerge(it); emergedFrames[factoryObj] = 0; true } == true
                    // (The counter must advance on every later frame: it sat in an else branch of
                    // the emerge condition, which stays true, so the window never went away.)
                    if (!justEmerged) emergedFrames[factoryObj]?.let { n ->
                        emergedFrames[factoryObj] = n + 1
                        // The island's black capsule is on screen at the window's rect now: hide the
                        // window's leash itself too (its content showed as a ghost while the
                        // launcher finished the gesture).
                    }
                })

            // Island-bound flights get their own springs (see islandSprings).
            XposedHelpers.findAndHookConstructor(XposedHelpers.findClass(SPRING_ANIM, cl),
                XposedHelpers.findClass(SPRING_CONFIG, cl), before { p -> p.args[0]?.let(::islandSprings) })

            // No home-screen icon to fly into: the launcher falls back to its plain window animation.
            XposedHelpers.findAndHookMethod(handler, "findWorkspaceView", List::class.java, taskView,
                before { p -> if (building) p.result = null })

            // Aim at the camera hole: the window shrinks into the camera, then the island grows out.
            XposedHelpers.findAndHookMethod(factory, "getWindowTargetRect", after { p ->
                if (p.thisObject in redirected) flightTarget()?.let { p.result = it }
            })
            // Called every frame with the animation's progress. The launcher fades the window out
            // over most of the flight; keep it solid until it's nearly in the camera, so you see
            // it go in. Near the end, tell SystemUI to grow the island back out of the hole.
            XposedHelpers.findAndHookMethod(factory, "getWindowAlpha", java.lang.Float.TYPE, after { p ->
                val anim = p.thisObject
                if (anim !in redirected) return@after
                // Solid until the window is nearly the pill's size, gone exactly as it gets there
                // (the island, drawn above it in solid black, has taken over by then).
                // Solid (turning black) until the island has taken over at the window's rect, then
                // gone within a few frames: the island's identical black capsule is above it, and
                // the window must not outlive its black layer (its content showed again at the end).
                // Until then fully opaque: the stock alpha fades the window out early, which showed
                // the wallpaper through it instead of the island black.
                val n = emergedFrames[anim] ?: run { p.result = 1f; return@after }
                // The island hears about the handover ~30–60 ms later (a broadcast): keep the black
                // window until it has surely drawn its identical black capsule, then go at once.
                // The island was told a little early (it takes ~2–3 frames to hear and start): the window
                // keeps shrinking into the hole and goes only once it's there (or after a safety delay).
                val inHole = (lastRatio[anim] ?: 9f) <= LAND_RATIO
                p.result = if (!inHole && n < HANDOVER_FRAMES) 1f else 0f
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
                    val pkgs = i.getStringArrayListExtra(Ipc.EXTRA_PACKAGES).orEmpty()
                    islandApps = pkgs.toSet()
                    i.getFloatArrayExtra("widths")?.let { w -> pillWidths = pkgs.zip(w.toList()).filter { it.second > 0f }.toMap() }
                    pillH = i.getFloatExtra("pillH", 0f); pillCx = i.getFloatExtra("pillCx", 0f); pillCy = i.getFloatExtra("pillCy", 0f)
                    log("islandApps=$islandApps widths=$pillWidths h=$pillH")
                }
            }
        }, IntentFilter(Ipc.ACTION_ISLAND_APPS), Context.RECEIVER_EXPORTED)
        // Lock screen pass 10: SystemUI's unlock hint for the fly-in (wake-and-unlock skips playUnlockAnimation).
        ctx.registerReceiver(object : BroadcastReceiver() {
            override fun onReceive(context: Context, i: Intent) { runCatching { LauncherUnlock.onUnlockHint() } }
        }, IntentFilter(LauncherUnlock.ACTION_HINT), Context.RECEIVER_EXPORTED)
        // Test hook (adb only, DUMP): `am broadcast -a com.omnipixel.LAUNCHER_DEBUG --es mode flyoff|flyon` toggles the
        // fly-in until the next config load (A/B against stock's own unlock animation).
        ctx.registerReceiver(object : BroadcastReceiver() {
            override fun onReceive(context: Context, i: Intent) {
                runCatching { when (i.getStringExtra("mode")) { "flyoff" -> LauncherUnlock.enabled = false; "flyon" -> LauncherUnlock.enabled = true; "traceon" -> TRACE = true; "traceoff" -> TRACE = false
                    "blurs" -> com.omnipixel.shared.BlurDump.dump().chunked(900).forEach { log("blurs: $it") } }; log("debug fly-in enabled=${LauncherUnlock.enabled}") }
            }
        }, IntentFilter("com.omnipixel.LAUNCHER_DEBUG"), android.Manifest.permission.DUMP, null, Context.RECEIVER_EXPORTED)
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
            com.omnipixel.shared.Motion.setStyle(cfg.motionStyle)
            LauncherUnlock.enabled = cfg.lockScreen && cfg.lockUnlockAnim
            log("config: appMotion=${com.omnipixel.shared.Motion.appMotion}${if (json == null) " (defaults)" else ""}")
        }.start()
    }

    private fun emerge(pkg: String, rect: RectF? = null) {
        val ctx = app ?: return
        runCatching {
            // Foreground: background-queue delivery took ~130 ms, so the island came out of the
            // camera after the window had already gone in.
            ctx.sendBroadcast(Intent(Ipc.ACTION_ISLAND_EMERGE).setPackage(Ipc.SYSTEMUI_PKG)
                .addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
                .putExtra(Ipc.EXTRA_PACKAGE, pkg)
                .apply { rect?.let { putExtra("rect", floatArrayOf(it.left, it.top, it.right, it.bottom)) } })
        }.onFailure { log("emerge: $it") }
    }

    private const val SPRING_RUNNER = "com.android.quickstep.SwipeUpAnimationLogic\$SpringAnimationRunner"
    /** The island takes over when the window is within this factor of the pill's size… */
    private const val EMERGE_RATIO = 1.5f
    /** …and the window is fully opaque until it's within this factor. */
    private const val FADE_RATIO = 1.2f
    private val lastRatio = WeakHashMap<Any, Float>()
    private val startRatio = WeakHashMap<Any, Float>()
    private val factoryLeash = WeakHashMap<Any, SurfaceControl>()
    private val blackLayers = WeakHashMap<Any, SurfaceControl>()
    private val lastBlack = WeakHashMap<Any, Float>()
    private val emergedFrames = WeakHashMap<Any, Int>()
    /** Per-frame flight log; adb: `am broadcast -a com.omnipixel.LAUNCHER_DEBUG --es mode traceon|traceoff` (DUMP). */
    @Volatile private var TRACE = false
    private const val HANDOVER_FRAMES = 18
    /** The window is in the camera hole (its size vs the hole's). */
    private const val LAND_RATIO = 1.1f
    private val flightPill = WeakHashMap<Any, RectF?>()
    private val tx by lazy { SurfaceControl.Transaction() }
    private const val BLACK_FROM = 0.3f
    private const val BLACK_TO = 0.75f

    /**
     * A black layer over the flying window (a child of its leash, so it shares its crop, corner
     * radius and position). Public SurfaceControl API only: a buffer layer filled black once.
     * Removed shortly after the flight; any failure just leaves the plain window.
     */
    private fun blackLayer(anim: Any, alpha: Float) {
        runCatching {
            var sc = blackLayers[anim]
            if (sc == null) {
                if (alpha <= 0f) return
                val leash = factoryLeash[anim]?.takeIf { it.isValid } ?: return
                val dm = app?.resources?.displayMetrics
                val w = maxOf(dm?.widthPixels ?: 1080, dm?.heightPixels ?: 2400)
                sc = SurfaceControl.Builder().setName("OmniPixel island black").setParent(leash)
                    .setBufferSize(16, 16).setFormat(android.graphics.PixelFormat.OPAQUE).build()
                val surface = Surface(sc)
                try {
                    val c = surface.lockHardwareCanvas()
                    c.drawColor(android.graphics.Color.BLACK)
                    surface.unlockCanvasAndPost(c)
                } finally { surface.release() }
                SurfaceControl.Transaction().setLayer(sc, Int.MAX_VALUE).setScale(sc, w / 16f, w / 16f).setAlpha(sc, alpha).setVisibility(sc, true).apply()
                blackLayers[anim] = sc
                val layer = sc
                android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
                    runCatching<Unit> { blackLayers.remove(anim); SurfaceControl.Transaction().reparent(layer, null).apply(); layer.release() }
                }, 2500)
                return
            }
            if (sc.isValid && alpha != lastBlack[anim]) { lastBlack[anim] = alpha; tx.setAlpha(sc, alpha).apply() }
        }.onFailure { log("black: $it"); factoryLeash.remove(anim) }
    }
    private val factoryPkg = WeakHashMap<Any, String>()

    /** Runner -> its original crop (the whole window) and stock start/end corner radius. */
    private class Stock(val crop: RectF, val r0: Float, val r1: Float)
    private val stock = WeakHashMap<Any, Stock>()
    private const val CAPSULE_FROM = 0.35f
    private const val CAPSULE_TO = 0.85f

    /**
     * Keeps the flying window a true capsule. The launcher maps its full-screen crop onto the flight
     * rect with ScaleToFit.FILL, so as the rect turns from portrait to the pill's wide shape the
     * window is squashed unevenly and its (layer-space) corner radius becomes flat ellipses: a
     * rounded box, not a capsule. Each frame: crop the window to the rect's own aspect (top-anchored,
     * so the scale stays uniform) and set the radius by geometry, from the stock radius to half the
     * rect's short side. Runs before the runner reads mCropRectF / mStartRadius / mEndRadius.
     */
    private fun capsule(runner: Any, cur: RectF, progress: Float, f: Float) {
        runCatching {
            if (cur.width() < 1f || cur.height() < 1f) return
            val cropF = XposedHelpers.getObjectField(runner, "mCropRectF") as RectF
            val st = stock.getOrPut(runner) {
                Stock(RectF(cropF), XposedHelpers.getFloatField(runner, "mStartRadius"), XposedHelpers.getFloatField(runner, "mEndRadius"))
                    .also { log("capsule: crop=${it.crop.toShortString()} radius ${it.r0}->${it.r1}") }
            }
            val full = st.crop
            val a = cur.width() / cur.height()
            var cw = full.width(); var ch = cw / a
            if (ch > full.height()) { ch = full.height(); cw = ch * a }
            val left = full.left + (full.width() - cw) / 2f
            cropF.set(left, full.top, left + cw, full.top + ch)
            (XposedHelpers.getObjectField(runner, "mCropRect") as? android.graphics.Rect)?.let { cropF.roundOut(it) }
            val scale = cur.width() / cw
            // Stock radius on screen (as the launcher would have drawn it), blended to a capsule.
            val stockScreen = (st.r0 + (st.r1 - st.r0) * progress.coerceIn(0f, 1f)) * (cur.width() / full.width())
            val t = ((f - CAPSULE_FROM) / (CAPSULE_TO - CAPSULE_FROM)).coerceIn(0f, 1f)
            val k = t * t * (3f - 2f * t)
            val screen = stockScreen + (minOf(cur.width(), cur.height()) / 2f - stockScreen) * k
            val layer = minOf(screen / scale, minOf(cw, ch) / 2f)
            XposedHelpers.setFloatField(runner, "mStartRadius", layer)
            XposedHelpers.setFloatField(runner, "mEndRadius", layer)
        }.onFailure { log("capsule: $it") }
    }
    /**
     * …and the island pops out of the camera early (ColorOS: the dot appears ≈30 ms after the
     * window starts moving), so the growing pill catches the window instead of appearing after.
     */
    @Suppress("unused") private const val EMERGE_AT = 0.45f

    /** True if this spring config flies a window into the island (its target is our pill rect). */
    fun isIslandTarget(config: Any): Boolean = runCatching {
        val t = XposedHelpers.getObjectField(config, "targetRect") as? RectF ?: return false
        val pill = flightTarget() ?: return false
        kotlin.math.abs(t.centerX() - pill.centerX()) < 2f && kotlin.math.abs(t.centerY() - pill.centerY()) < 2f &&
            kotlin.math.abs(t.height() - pill.height()) < 2f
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
            XposedHelpers.setFloatField(config, "stiffnessX", f("stiffnessX") * 0.9f)
            XposedHelpers.setFloatField(config, "stiffnessY", f("stiffnessY") * 0.9f)
            XposedHelpers.setFloatField(config, "dampingX", 1f)
            XposedHelpers.setFloatField(config, "dampingY", 1f)
            XposedHelpers.setFloatField(config, "rectStiffness", f("rectStiffness") * 1.2f)
            val maxV = XposedHelpers.getIntField(config, "maxVelocityPxPerS")
            XposedHelpers.setIntField(config, "maxVelocityPxPerS", minOf(maxV, (3200 * (app?.resources?.displayMetrics?.density ?: 2.625f) / 2.625f).toInt()))
            XposedHelpers.setIntField(config, "tracking", TRACKING_TOP)
            log("island springs (stock $before)")
        }.onFailure { log("island springs: $it") }
    }

    /** The island's real pill per app (from SystemUI), else an estimate around the camera. */
    @Volatile private var pillWidths: Map<String, Float> = emptyMap()
    @Volatile private var pillH = 0f
    @Volatile private var pillCx = 0f
    @Volatile private var pillCy = 0f

    /** Where an island-bound window flies: the camera hole itself (a circle). */
    private fun flightTarget(): RectF? = islandRect()

    @Suppress("unused") private fun pillRect(pkg: String?): RectF? {
        val hole = islandRect() ?: return null
        val d = app?.resources?.displayMetrics?.density ?: 2.625f
        val h = if (pillH > 0f) pillH else hole.height() + 10 * d
        val w = pkg?.let { pillWidths[it] } ?: (hole.width() * 3.5f)
        val cx = if (pillCx > 0f) pillCx else hole.centerX()
        val cy = if (pillCy > 0f) pillCy else hole.centerY()
        return RectF(cx - w / 2, cy - h / 2, cx + w / 2, cy + h / 2)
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
