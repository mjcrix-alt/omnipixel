package com.omnipixel.xposed

import android.view.animation.Interpolator
import com.omnipixel.shared.Motion
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers

/**
 * OmniPixel "App animations": ColorOS-style app open and close in Pixel Launcher.
 *
 * Open: the icon launch animation (QuickstepTransitionManager$7, a MultiValueUpdateListener)
 * animates separate values over one progress: position (mDx, mDy, crop centre) and size (icon
 * scale, crop width/height). Giving position a quick curve and size a slower, slightly springy
 * one makes the window reach the middle as a small app card before it fills the screen.
 *
 * Close: RectFSpringAnim takes its springs from a SpringConfig (stiffnessX/Y for position,
 * rectStiffness for size). Stiffer size and softer position make the window shrink first and
 * curve down into its icon.
 *
 * Names are from Pixel Launcher 17 (versionCode 907). Every hook is wrapped; if anything is
 * missing the launcher keeps its own animation.
 */
object AppMotionHooks {
    private const val LAUNCH_LISTENER = "com.android.launcher3.QuickstepTransitionManager\$7"
    private const val SPRING_ANIM = "com.android.quickstep.util.RectFSpringAnim"
    private const val SPRING_CONFIG = "com.android.quickstep.util.RectFSpringAnim\$SpringConfig"

    private val POSITION = listOf("mDx", "mDy", "mCropRectCenterX", "mCropRectCenterY")
    private val SIZE = listOf("mIconScaleToFitScreen", "mCropRectWidth", "mCropRectHeight", "mWindowRadius")

    private var loggedSprings = false

    fun install(cl: ClassLoader) {
        safely("appOpen") {
            val n = XposedBridge.hookAllConstructors(XposedHelpers.findClass(LAUNCH_LISTENER, cl), after { p ->
                if (!Motion.appMotion) return@after
                val l = p.thisObject
                val st = Motion.refreshStyle()
                if (st.name != loggedStyle) { loggedStyle = st.name; log("motion style: ${st.name}") }
                // Pill open: the window's shape is ours (pillOpen below); the stock props only drive the
                // flying icon, which stays on its slot and fades out while the window comes out of it.
                POSITION.forEach { setCurve(l, it, HOLD) }
                SIZE.forEach { setCurve(l, it, HOLD) }
                setCurve(l, "mIconAlpha", android.view.animation.Interpolator { t ->
                    (t * com.omnipixel.shared.PillMotion.OPEN_MS / com.omnipixel.shared.PillMotion.ICON_FADE_MS).coerceIn(0f, 1f) })
                setCurve(l, "mBlurRadius", Motion.openBlur)
                setCurve(l, "mBlurScrimAlpha", Motion.openBlur)
                openListeners.add(l)
                openHomePending = true
            }).size
            check(n > 0) { "launch listener constructor not found" }
            // The launch's ValueAnimator (500 ms) gets our listener right after it is built: shorten it.
            XposedHelpers.findAndHookMethod(android.animation.ValueAnimator::class.java, "addUpdateListener",
                android.animation.ValueAnimator.AnimatorUpdateListener::class.java, after { p ->
                    val l = p.args[0] ?: return@after
                    if (l !in openListeners) return@after
                    val a = p.thisObject as android.animation.ValueAnimator
                    if (!a.isStarted) { trace(); a.duration = com.omnipixel.shared.Life.openEnd(com.omnipixel.shared.PillMotion.OPEN_MS.toFloat()).toLong().coerceAtLeast(com.omnipixel.shared.PillMotion.OPEN_MS) }
                    // r20: a swipe home cancels the launch (StateManager.cancelAnimation from prepareRecentsUI; the launch then
                    // reports itself finished and the app's task goes back to full screen until the recents transition starts).
                    a.addListener(object : android.animation.AnimatorListenerAdapter() {
                        override fun onAnimationCancel(animation: android.animation.Animator) {
                            if (trace()) log("trace open cancelled +${android.os.SystemClock.uptimeMillis() % 100000}")
                            if (Motion.appMotion && (openTickL?.get() === l || pendOpen?.l?.get() === l)) runCatching { startGap() }.onFailure { log("gap: $it") }
                        }
                    })
                    if (!loggedOpen) { loggedOpen = true; log("open: ${Motion.OPEN_MS} ms, icon tile held to ~0.3 width, fast blur") }
                })
        }
        safely("appOpenHome") {
            // Home behind the opening app: Pixel shrinks it (AGGRESSIVE_EASE 350 ms); ColorOS keeps it
            // under the blur and zooms it in a touch. Retarget the content animator's scale.
            val qtm = XposedHelpers.findClass(TRANSITION_MANAGER, cl)
            XposedBridge.hookAllMethods(qtm, "getLauncherContentAnimator", after { p ->
                // Only the icon launch (built right after its listener in getOpeningWindowAnimators).
                if (!Motion.appMotion || !openHomePending || !Motion.OPEN_HOME_ZOOM) return@after
                openHomePending = false
                val pair = p.result as? android.util.Pair<*, *> ?: return@after
                val set = pair.first as? android.animation.AnimatorSet ?: return@after
                var n = 0
                for (a in set.childAnimations) {
                    val oa = a as? android.animation.ObjectAnimator ?: continue
                    val pvh = oa.values?.singleOrNull() ?: continue
                    val pn = (pvh.propertyName.orEmpty() + " " + oa.propertyName.orEmpty()).lowercase()
                    // Pill style: the home stays visible (icons get squished, not faded out).
                    if (pn.contains("alpha")) { oa.setFloatValues(1f, 1f); n++; continue }
                    if (!pn.contains("scale")) continue
                    // Opening (scale going down from 1): zoom in instead.
                    // r20: the home's zoom is the launcher surface's own (homeBlur), frame-timed with the blur.
                    oa.setFloatValues(1f, if (Motion.r19Look) Motion.OPEN_HOME_SCALE else 1f); n++
                }
                if (!loggedHome) { loggedHome = true; log("open home: $n scale animator(s) -> ${Motion.OPEN_HOME_SCALE} (isAppOpening=${p.args.getOrNull(1)})") }
            }).also { check(it.isNotEmpty()) { "getLauncherContentAnimator not found" } }
        }
        safely("backCard") {
            // r18: the back gesture's swipe card (LauncherBackAnimationController.applyTransform, the launcher's own transaction
            // on the predictive-back leash). At release the close started with no app leash for 1-3 frames (Pixel's spring
            // only touches it once the transition hands it over: "tick skipped: leash=false"), so the card held. The close
            // tick now draws on the back leash from its first frame, and the close carries on from the last swipe card
            // (size, position, speed) like a swipe-up. A/B: debug.omnipixel.motion=oldback.
            val bc = XposedHelpers.findClass("com.android.quickstep.LauncherBackAnimationController", cl)
            // r35: a late back card (the main thread ran after our bridge had drawn this vsync, or after the close took the
            // leash) is Pixel's own transaction on the same leash: applied after ours, it put the older card back on screen
            // (s9f/lb1: a held frame, then a 2-step jump), and its sample reset the bridge's card. Dropped.
            // A/B: debug.omnipixel.motion=keepback.
            XposedBridge.hookAllMethods(bc, "applyTransform", before { p ->
                if (!Motion.appMotion || oldBack || keepBack || closeFrame != null) return@before
                val now = if (inFrame()) frameMs() else android.os.SystemClock.uptimeMillis()
                val half = (frameStepMs() * 0.5f).toLong()
                val closing = dragWatchFrom > 0L && closeStartedAt > dragWatchFrom && android.os.SystemClock.uptimeMillis() - closeStartedAt < 600L
                val stale = bridgeBack && bridgeRun > 0 && now < dragLastT + half
                if (closing || stale) {
                    p.result = null
                    p.setObjectExtra("dropped", true)
                    if (trace()) log("trace backcard dropped +${now % 100000} closing=$closing bridged=+${dragLastT % 100000}")
                    return@before
                }
                // r68 (Life, Session 26: the back to home "dips as the finger slows, then eases into the close"): the preview card moves
                // only Life.backShare() of the way from full screen to Pixel's rect, through a Life.backSmooth() ms follower, so the
                // close gathers speed from a nearly still card in one rise (ColorOS holds the window still during the swipe). A/B: bkk100,bks0.
                val k = com.omnipixel.shared.Life.backShare(); val ts = com.omnipixel.shared.Life.backSmooth()
                val r = p.args.getOrNull(0) as? android.graphics.RectF
                if (!r66Lift && r != null && !r.isEmpty && (k < 0.999f || ts > 0f)) {
                    val dm = android.content.res.Resources.getSystem().displayMetrics
                    val SW = dm.widthPixels.toFloat(); val SH = dm.heightPixels.toFloat()
                    val tl = r.left * k; val tt = r.top * k; val tr = SW + (r.right - SW) * k; val tb = SH + (r.bottom - SH) * k
                    if (backSmT == 0L || now - backSmT > 150L) backSm.set(0f, 0f, SW, SH)
                    val a = if (ts <= 0f) 1f else if (now > backSmT) 1f - kotlin.math.exp(-(now - backSmT) / ts) else 0f
                    if (backSmT == 0L || now - backSmT > 150L || now > backSmT) {
                        backSm.set(backSm.left + (tl - backSm.left) * a, backSm.top + (tt - backSm.top) * a, backSm.right + (tr - backSm.right) * a, backSm.bottom + (tb - backSm.bottom) * a)
                        backSmT = now
                    }
                    p.args[0] = android.graphics.RectF(backSm)
                }
            })
            XposedBridge.hookAllMethods(bc, "applyTransform", after { p ->
                if (!Motion.appMotion || closeFrame != null || p.getObjectExtra("dropped") == true) return@after
                val r = p.args.getOrNull(0) as? android.graphics.RectF ?: return@after
                val tgt = runCatching { XposedHelpers.getObjectField(p.thisObject, "mBackTarget") }.getOrNull() ?: return@after
                val leash = runCatching { XposedHelpers.getObjectField(tgt, "leash") as? android.view.SurfaceControl }.getOrNull() ?: return@after
                if (r.isEmpty) return@after
                val now = if (inFrame()) frameMs() else android.os.SystemClock.uptimeMillis()
                val prev = backLast.copyOf(); val prevT = backLastT
                if (now - prevT < 6L && prevT > 0L) { backLast[1] = r.width(); backLast[2] = r.centerX(); backLast[3] = r.centerY() }
                else {
                    backLastT = now; backLast[1] = r.width(); backLast[2] = r.centerX(); backLast[3] = r.centerY()
                    val dt = (now - prevT).toFloat()
                    if (prevT > 0L && dt in 4f..40f) { backVel[0] = (r.width() - prev[1]) / dt; backVel[1] = (r.centerX() - prev[2]) / dt; backVel[2] = (r.centerY() - prev[3]) / dt }
                    else { backVel[0] = 0f; backVel[1] = 0f; backVel[2] = 0f }
                }
                backLeash = leash
                // The release bridge (bridgeFrame) also covers the back gesture: after finger-up no swipe card is built until
                // the shell hands the back over and the close starts (~2 vsyncs, the card held: s4c tb2 "0 0").
                if (inFrame() && !oldBack) synchronized(closeLock) {
                    System.arraycopy(backLast, 0, dragLast, 0, 4); dragLastT = backLastT; System.arraycopy(backVel, 0, dragVel, 0, 3)
                    dragLeash = leash; bridgeBack = true; bridgeRun = 0
                    backRadius = (p.args.getOrNull(1) as? Float) ?: -1f
                    startDragWatch()
                }
                if (trace()) log("trace backcard +${now % 100000} w=${r.width().toInt()} cx=${r.centerX().toInt()} cy=${r.centerY().toInt()} v=${"%.2f".format(backVel[0])}")
            }).also { check(it.isNotEmpty()) { "applyTransform not found" } }
        }
        safely("appClose") {
            val cfgClass = XposedHelpers.findClass(SPRING_CONFIG, cl)
            val springAnim = XposedHelpers.findClass(SPRING_ANIM, cl)
            // ColorOS close: the card shrinks around where it is and glides into its icon; it never
            // shoots up past the icon first. Pixel feeds the whole swipe-up fling velocity into the rect's
            // position springs (the card flew to the top of the screen and dropped back): only a fraction
            // of it is kept for ordinary app closes (island flights keep theirs).
            XposedHelpers.findAndHookConstructor(springAnim, cfgClass, after { p ->
                val c = p.args[0] ?: return@after
                if (Motion.appMotion && !LauncherHooks.isIslandTarget(c)) closeAnims.add(p.thisObject)
            })
            // Any spring (some are built through other constructors): note island flights so the
            // card-width tracking below ignores them.
            XposedBridge.hookAllConstructors(springAnim, after { p ->
                val c = p.args.firstOrNull { it != null && cfgClass.isInstance(it) } ?: return@after
                if (LauncherHooks.isIslandTarget(c)) islandAnims.add(p.thisObject)
            })
            XposedBridge.hookAllMethods(springAnim, "start", before { p ->
                if (!Motion.appMotion || p.thisObject !in closeAnims) return@before
                val v = p.args.lastOrNull() as? android.graphics.PointF ?: return@before
                // r55: the finger's own release velocity (px/ms), before it is cut down for Pixel's springs: closeStep0's hand-off.
                closeFlingV = android.graphics.PointF(v.x, v.y); closeFlingAt = android.os.SystemClock.uptimeMillis()
                // r67 (Life): Pixel's release velocity read ~0 for some quick flicks (s25/a3 d2dg: 0.33 px/ms for a medium diagonal flick
                // that never showed a drag card: the close then crept off at half the curve's speed, -12 -16 -16 ... a hesitation). Our own
                // finger velocity (the last moves, recent-weighted) is the floor, per axis, when the finger lifted within 150 ms.
                if (com.omnipixel.shared.Life.on && !r66Lift && !fIsDown && closeFlingAt - fUpAt < 150L) {
                    val c = closeFlingV!!
                    if (kotlin.math.abs(fVy) > kotlin.math.abs(c.y)) c.y = fVy
                    if (kotlin.math.abs(fVx) > kotlin.math.abs(c.x)) c.x = fVx
                    if (trace()) log("trace fling floor pixel=${v.x},${v.y} own=$fVx,$fVy")
                }
                v.x *= Motion.CLOSE_FLING_KEEP_X; v.y *= Motion.CLOSE_FLING_KEEP_Y
            })
            XposedHelpers.findAndHookConstructor(springAnim, cfgClass, before { p ->
                if (!Motion.appMotion) return@before
                val c = p.args[0] ?: return@before
                // Flights into the island have their own springs (LauncherHooks).
                if (LauncherHooks.isIslandTarget(c)) return@before
                fun f(name: String) = XposedHelpers.getFloatField(c, name)
                if (!loggedSprings) {
                    loggedSprings = true
                    log("stock springs: x=${f("stiffnessX")}/${f("dampingX")} y=${f("stiffnessY")}/${f("dampingY")} size=${f("rectStiffness")}")
                }
                Motion.refreshStyle()
                // Debug tuning: setprop debug.omnipixel.close "pos,size,damping" (with the trace on).
                val o = if (trace()) runCatching {
                    (XposedHelpers.callStaticMethod(Class.forName("android.os.SystemProperties"), "get", "debug.omnipixel.close", "") as String)
                        .split(",").map { it.trim().toFloat() }.takeIf { it.size == 3 }
                }.getOrNull() else null
                val pos = o?.get(0) ?: Motion.CLOSE_POSITION_STIFFNESS
                val size = o?.get(1) ?: Motion.CLOSE_SIZE_STIFFNESS
                val damp = o?.get(2) ?: Motion.CLOSE_DAMPING
                XposedHelpers.setFloatField(c, "dampingX", f("dampingX") * damp)
                XposedHelpers.setFloatField(c, "dampingY", f("dampingY") * damp)
                XposedHelpers.setFloatField(c, "stiffnessX", f("stiffnessX") * pos)
                XposedHelpers.setFloatField(c, "stiffnessY", f("stiffnessY") * pos)
                XposedHelpers.setFloatField(c, "rectStiffness", f("rectStiffness") * size)
            })
        }
        safely("appCloseShape") {
            // ColorOS close: the card's height shrinks faster than its width (it crops to a squarer
            // card early: 0.80 w x 0.69 h, 0.64 x 0.43, 0.43 x 0.27), and home stays blurred until the
            // icon is nearly landed. Pixel maps width and height with one progress (the card keeps
            // the screen's aspect) and un-blurs home ~25 ms in. Width and height both come from
            // mStartRect/mTargetRect in onUpdate: for one call, give the start rect a height that puts
            // the card's height on the faster curve, and keep the depth (blur) up while we fly.
            val springAnim = XposedHelpers.findClass(SPRING_ANIM, cl)
            XposedHelpers.findAndHookMethod(springAnim, "onUpdate", object : XC_MethodHook() {
                override fun beforeHookedMethod(p: MethodHookParam) {
                    try {
                        val o = p.thisObject
                        if (!Motion.appMotion || o !in closeAnims) return
                        if (directOn()) { redirecting++; p.setObjectExtra("redirect", true) }
                        if (closeAnim?.get() !== o) {
                            closeAnim = java.lang.ref.WeakReference(o)
                            closeSizeRatio = 10f; closeHeldK = 1f
                            closeStartDepth = depthCtl?.let { runCatching { XposedHelpers.getFloatField(it, "mDepth") }.getOrNull() } ?: 0f
                        }
                        var now = frameMs()
                        val lockT0 = System.nanoTime(); var inT0 = 0L
                        val f = synchronized(closeLock) {
                            inT0 = System.nanoTime(); stepDesiredNs = desiredNsForMainFrame()
                            // r63i (s21/tbk63h b17, "-21 0 -64"): the main thread's FIRST close step came ~10 ms late for the release vsync,
                            // which the bridge had already drawn, with the pre card queued for the next one. Its frame for the old vsync
                            // (el 0: the bridge card again) landed with the next commit, after the pre card: the bridge card showed twice.
                            // A first step for a vsync already bridged, with a pre card queued, is now taken for the pre card's vsync (the
                            // close's frame there replaces the pre card, one step on). OFF by default: untraced s21/ubk63i + ubk63i2 (48 + 47
                            // backs) held 3 releases with it vs 1 without (noise either way, no gain shown). On: debug.omnipixel.motion=r63i.
                            val pc = preCardT; val half = (frameStepMs() * 0.5f).toLong()
                            if (r63Pre && closeTraj[o] == null && pc > now + half && kotlin.math.abs(bridgedT - now) <= half && pc - now < 3L * half) {
                                if (stepDesiredNs > 0L) stepDesiredNs += (pc - now) * 1_000_000L
                                if (trace()) log("trace mainStep first for a bridged vsync +${now % 100000}: taken at the pre card's +${pc % 100000}")
                                now = pc
                            }
                            closeStep(o, now)
                        }
                        // (s20: a back release held a frame when the close thread's bridge waited on this lock; timings for the trace)
                        if (trace()) { val t1 = System.nanoTime(); if (t1 - lockT0 > 3_000_000L) log("trace mainStep slow +${now % 100000} wait=${"%.1f".format((inT0 - lockT0) / 1e6)} step=${"%.1f".format((t1 - inT0) / 1e6)} ms") }
                        if (f == null) return
                        val st = closeTraj[o] ?: return
                        closeFrame = f
                        XposedHelpers.setFloatField(o, "mCurrentScaleProgress", st.tp)
                        XposedHelpers.setFloatField(o, "mCurrentCenterX", st.cxNow)
                        XposedHelpers.setFloatField(o, "mCurrentY", when (XposedHelpers.getIntField(o, "mTracking")) { 0 -> st.cyNow - st.hNow / 2; 2 -> st.cyNow + st.hNow / 2; else -> st.cyNow })
                        scheduleCloseTick(o)
                        val target = XposedHelpers.getObjectField(o, "mTargetRect") as android.graphics.RectF
                        val start0 = XposedHelpers.getObjectField(o, "mStartRect") as android.graphics.RectF
                        val tp = st.tp
                        val prog = tp
                        closeProgress = prog; lastCloseFrame = now
                        if (prog <= 0.001f || prog >= 0.98f) return
                        val start = start0
                        val h0 = start.height(); val h1 = target.height()
                        if (h0 <= h1) return
                        val hs = (st.hNow - h1 * prog) / (1f - prog)
                        if (hs <= 0f) return
                        p.setObjectExtra("start", android.graphics.RectF(start))
                        start.bottom = start.top + hs
                    } catch (t: Throwable) { log("close shape: $t") }
                }
                override fun afterHookedMethod(p: MethodHookParam) {
                    if (p.getObjectExtra("redirect") == true) {
                        redirecting--
                        // One close transaction per frame: Pixel calls onUpdate ~3x a frame (+ our tick), all with the
                        // same frame; extra applies only pushed the first past SurfaceFlinger's latch (traced r4).
                        // The close thread (closeTick) may have applied this vsync (or a later one) already.
                        val fm = frameMs()
                        synchronized(closeLock) {
                            val st = closeTraj[p.thisObject]
                            // r14: the close thread draws every close frame (it ticks every vsync, paced to that vsync's
                            // present). The main thread's applies (late ones, out-of-frame ones without a present time at the
                            // close's start) raced it into SurfaceFlinger and one of the two was lost: a merged frame right
                            // after a back gesture's release and now and then mid-close (r14 tb1, b1, b2). Its frames still
                            // compute the geometry Pixel's own state reads. A/B: debug.omnipixel.motion=mainapply.
                            // Only a timely first frame (in a frame, started within ~6 ms of its vsync) is still the main
                            // thread's to apply.
                            val timely = inFrame() && android.os.SystemClock.uptimeMillis() - fm < 6L
                            val skip = !mainApply && st != null && !noThread && directOn() && (st.appliedAt >= 0L || !timely)
                            if (skip || closeFlushedAt == fm || (st != null && st.appliedAt >= fm)) pending.clear()
                            else { closeFlushedAt = fm; st?.appliedAt = fm; runCatching { flushDirect() }.onFailure { log("close direct: $it") } }
                        }
                    }
                    closeFrame = null
                    try {
                        if (p.thisObject in islandAnims) islandAt = android.os.SystemClock.uptimeMillis()
                        else {
                            val cur = XposedHelpers.getObjectField(p.thisObject, "mCurrentRect") as android.graphics.RectF
                            cardW = cur.width() / android.content.res.Resources.getSystem().displayMetrics.widthPixels.coerceAtLeast(1)
                            if (android.os.SystemClock.uptimeMillis() - cardWAt > 300L) releaseW = cardW
                            cardWAt = android.os.SystemClock.uptimeMillis()
                        }
                        if (trace() && p.thisObject !in islandAnims) {
                            val c = XposedHelpers.getObjectField(p.thisObject, "mCurrentRect") as android.graphics.RectF
                            val now = android.os.SystemClock.uptimeMillis()
                            if (now - closeT0 > 1500L) closeT0 = now
                            log("trace close +${now - closeT0} id=${System.identityHashCode(p.thisObject) % 1000} prog=${XposedHelpers.getFloatField(p.thisObject, "mCurrentScaleProgress")} w=${c.width().toInt()} h=${c.height().toInt()} cx=${c.centerX().toInt()} cy=${c.centerY().toInt()} blurK=$closeHeldK alpha=$lastAlpha ${homeState()}")
                        }
                        val saved = p.getObjectExtra("start") as? android.graphics.RectF
                        if (saved != null) (XposedHelpers.getObjectField(p.thisObject, "mStartRect") as android.graphics.RectF).set(saved)
                        if (p.thisObject === closeAnim?.get()) {
                            val cur = XposedHelpers.getObjectField(p.thisObject, "mCurrentRect") as android.graphics.RectF
                            val tgt = XposedHelpers.getObjectField(p.thisObject, "mTargetRect") as android.graphics.RectF
                            if (tgt.width() > 1f) closeSizeRatio = cur.width() / tgt.width()
                            val h = android.content.res.Resources.getSystem().displayMetrics.heightPixels.coerceAtLeast(1)
                            val dist = kotlin.math.hypot(cur.centerX() - tgt.centerX(), cur.centerY() - tgt.centerY()) / h
                            closeHeldK = closeTraj[p.thisObject]?.blurK
                                ?: (1f - Motion.closeBlurOut(closeSizeRatio) * Motion.closeBlurNear(dist))
                            depthCtl?.let { XposedHelpers.callMethod(it, "applyDepthAndBlur") }
                            scheduleBlurFade()
                        }
                    } catch (t: Throwable) { log("close shape: $t") }
                }
            })
            val depth = XposedHelpers.findClass("com.android.quickstep.util.BaseDepthControllerImpl", cl)
            XposedBridge.hookAllMethods(depth, "applyDepthAndBlur", object : XC_MethodHook() {
                override fun beforeHookedMethod(p: MethodHookParam) {
                    try {
                        if (p.args.size != 3) return
                        val o = p.thisObject
                        if (o.javaClass.name.endsWith("DepthController")) depthCtl = o
                        // r30: the same depth zooms the wallpaper out. A launch tapped while a close's depth was still ~0.15
                        // reset it to 0 in one call (s8f/op200 trace: d .152 -> 0 at the launch): the blurred wallpaper
                        // visibly jumped under the held home blur (s8g/op200 1852 -> 1863). While our home blur is up, depth
                        // only falls at <= 2.5 per second (a 0.15 step over ~60 ms; a close's own fall is ~1.5/s); restored after the call.
                        if (Motion.appMotion && !oldIconZoom) {
                            val d = XposedHelpers.getFloatField(o, "mDepth")
                            val now = android.os.SystemClock.uptimeMillis()
                            val lim = depthOut - (now - depthOutAt).coerceIn(0L, 100L) * 0.0025f
                            // (and while our open blur runs, the wallpaper zoom-out it sets (setOpenBlur: k) and this depth's must
                            // agree, else the two writers alternate within the launch's first frames)
                            val want = maxOf(if (homeBlurR > 0 && d < lim && now - depthOutAt < 200L) lim else d, if (openBlurOn && !oldDepth && closeBlurOwned()) openBlurK else 0f)
                            if (want > d + 0.0005f) {
                                p.setObjectExtra("depth", d); XposedHelpers.setFloatField(o, "mDepth", want)
                                depthOut = want
                            } else depthOut = d
                            depthOutAt = now
                        }
                        // One blur for the whole drag and close: our compositor layer (homeBlur) over the home,
                        // wallpaper included, fading with the close's curve. Holding Pixel's depth blur as well
                        // blurred the wallpaper twice: it stepped blurrier at release (the hold switched on), and
                        // when the hold let go the wallpaper went from blurred to sharp in one frame (7a, r1).
                        // While a close runs (and its tail), Pixel's own blur stays at 0.
                        if (Motion.appMotion && !oldDepth && closeBlurOwned()) {
                            p.setObjectExtra("max", XposedHelpers.getIntField(o, "mMaxBlurRadius"))
                            XposedHelpers.setIntField(o, "mMaxBlurRadius", 0)
                            return
                        }
                        val hold = closeHoldDepth()
                        if (hold <= 0f) return
                        // Hold the BLUR only: the same depth also sets the wallpaper zoom (first thing in
                        // this method), so raising mDepth kept the wallpaper zoomed out and it snapped back
                        // when the hold ended (owner, 7a). Scale the blur radius for this one call instead.
                        val d = XposedHelpers.getFloatField(o, "mDepth")
                        // BaseDepthControllerImpl.mapDepthToBlur: linear, full at depth 0.3.
                        val bd = (d / 0.3f).coerceIn(0f, 1f)
                        // Hold the blur's STRENGTH directly (depth -> blur is flat above 0.3, so a held
                        // depth only cleared the blur in the last frame).
                        val bh = closeHoldBlur()
                        // While held the result is exactly bh (stock would be 0: the gesture pauses blur).
                        if (bd > 0.01f && kotlin.math.abs(bh - bd) > 0.005f) {
                            val max = XposedHelpers.getIntField(o, "mMaxBlurRadius")
                            p.setObjectExtra("max", max)
                            XposedHelpers.setIntField(o, "mMaxBlurRadius", (max * bh / bd).toInt().coerceAtMost(max * 8))
                        }
                        // The gesture pauses launcher blurs (blur 0) for the whole swipe home; un-pause
                        // while we hold, so the blur clears as the icon lands instead of at once.
                        if (XposedHelpers.getBooleanField(o, "mPauseBlurs")) { p.setObjectExtra("pause", true); XposedHelpers.setBooleanField(o, "mPauseBlurs", false) }
                    } catch (t: Throwable) { log("close blur: $t") }
                }
                override fun afterHookedMethod(p: MethodHookParam) {
                    if (trace() && p.args.size == 3) runCatching {
                        log("trace depth d=${"%.3f".format(XposedHelpers.getFloatField(p.thisObject, "mDepth"))} blur=${XposedHelpers.getIntField(p.thisObject, "mCurrentBlur")} pause=${XposedHelpers.getBooleanField(p.thisObject, "mPauseBlurs")} owned=${closeBlurOwned()} hb=$homeBlurR")
                    }
                    (p.getObjectExtra("max") as? Int)?.let { runCatching { XposedHelpers.setIntField(p.thisObject, "mMaxBlurRadius", it) } }
                    (p.getObjectExtra("depth") as? Float)?.let { runCatching { XposedHelpers.setFloatField(p.thisObject, "mDepth", it) } }
                    if (p.getObjectExtra("pause") == true) runCatching { XposedHelpers.setBooleanField(p.thisObject, "mPauseBlurs", true) }
                }
            }).also { check(it.isNotEmpty()) { "applyDepthAndBlur not found" } }
        }
        safely("appCloseIcon") {
            // ColorOS close (notes_close): the app turns into its icon EARLY: by ~0.4 of the screen wide
            // the card is already the icon's tile with a big glyph, and that tile is what flies home.
            // Pixel keeps the window opaque until ~85 % of the way (ACCELERATE_1_5 to mAlphaEndProgress),
            // so the app's screen flew almost all the way and swapped at the last moment.
            val f = XposedHelpers.findClass("com.android.quickstep.SwipeUpAnimationLogic\$HomeAnimationFactory", cl)
            XposedHelpers.findAndHookMethod(f, "getWindowAlpha", Float::class.javaPrimitiveType, object : XC_MethodHook() {
                override fun beforeHookedMethod(p: MethodHookParam) {
                    try {
                        // Driven by the factory's own progress: mid-close the launcher can hand over to a
                        // second spring (a size ratio taken from the first said "full size" and left the
                        // app's screen sitting over its icon, 7a).
                        if (!Motion.appMotion) return
                        val prog = (p.args[0] as? Float) ?: return
                        // A flight into the island keeps its window (LauncherHooks).
                        if (android.os.SystemClock.uptimeMillis() - islandAt < 200L) return
                        // The card's real width on screen (it is already ~half the screen when the finger
                        // lets go, so progress alone swapped too late); progress if no spring is running.
                        val fresh = android.os.SystemClock.uptimeMillis() - cardWAt < 60L
                        // Our icon face on the pill does the crossfade (opaque, above the home's blur).
                        if (fresh && iconFaceAt > cardWAt - 60L) { p.result = 1f; lastAlpha = 1f; return }
                        p.result = 1f - (if (fresh) com.omnipixel.shared.PillMotion.closeIconIn(cardW, closeIconW) else Motion.closeIconIn(prog))
                        lastAlpha = p.result as Float
                    } catch (t: Throwable) { log("close icon: $t") }
                }
            })
        }
        safely("wallpaperZoom") {
            // ColorOS never zooms the wallpaper: dragging an app up shows the home wallpaper at its own
            // framing, blurred. Pixel zooms it in with the launcher's depth (app open = fully zoomed)
            // and zooms it back out as the app lands on home, which read as the wallpaper snapping
            // into place (owner, 7a, 2026-12-01). With App animations on, keep it at rest.
            XposedHelpers.findAndHookMethod(android.app.WallpaperManager::class.java, "setWallpaperZoomOut",
                android.os.IBinder::class.java, Float::class.javaPrimitiveType, before { p ->
                    if (trace()) log("trace zoom ${p.args[1]}")
                    // Pill style: the wallpaper zooms with the home (left phone), so Pixel's zoom stays.
                })
        }
        safely("appLaunchBlur") {
            // ColorOS blurs the home screen behind an opening app (and un-blurs it as the app flies home).
            // Pixel Launcher has exactly that built in ("App launch background scrim": a scrim layer with a
            // background blur ramped by the launch and return animations), switched off by a framework
            // config bool (mIsAppLaunchBlurEnabled). With App animations on, switch it on; the launcher's
            // own SystemUI-state check (blur disabled: battery saver etc.) still applies.
            val qtm = XposedHelpers.findClass(TRANSITION_MANAGER, cl)
            XposedBridge.hookAllMethods(qtm, "isAppLaunchBlurEnabled", before { p ->
                val o = p.thisObject
                val stock = stockBlur.getOrPut(o) { XposedHelpers.getBooleanField(o, "mIsAppLaunchBlurEnabled") }
                // Off with App animations: the launch scrim is black and darkened the home towards black
                // (ColorOS keeps it bright, just blurred); the home blur is ours (appOpenHomeBlur).
                val want = stock && !Motion.appMotion
                if (XposedHelpers.getBooleanField(o, "mIsAppLaunchBlurEnabled") != want) {
                    XposedHelpers.setBooleanField(o, "mIsAppLaunchBlurEnabled", want)
                    log("app launch blur ${if (want) "on" else "stock"} (stock=$stock, max radius=${XposedHelpers.getIntField(o, "mMaxBlurRadius")} px)")
                }
            }).also { check(it.isNotEmpty()) { "isAppLaunchBlurEnabled not found" } }
        }
        safely("pillOpen") {
            // The close/vsync thread exists before the first gesture (made lazily, it was made on an open's first frame).
            runCatching { closeHandler }
            // Every launch frame the listener writes the app window's matrix, crop, alpha and corner
            // radius into a SurfaceTransaction. While it runs, replace those for the app's leash with the
            // pill geometry (PillMotion): the whole window squeezed into a rect that grows from the icon.
            val listener = XposedHelpers.findClass(LAUNCH_LISTENER, cl)
            XposedBridge.hookAllMethods(listener, "onUpdate", object : XC_MethodHook() {
                override fun beforeHookedMethod(p: MethodHookParam) {
                    pillFrame = null
                    try {
                        if (!Motion.appMotion) return
                        probePresentOffset()
                        pillFrame = pillGeometry(p.thisObject, (p.args[0] as? Float) ?: return)
                    } catch (t: Throwable) { log("pill open: $t") }
                }
                override fun afterHookedMethod(p: MethodHookParam) {
                    // The pill goes to the compositor in a transaction of its own, applied now, instead of
                    // riding on Pixel's, which waits for the launcher's next frame: whenever that frame ran
                    // late (the home redrawing behind the blur), the pill froze for a frame. The home and the
                    // pill may now differ by a frame; the pill never stalls.
                    val f = pillFrame
                    pillFrame = null
                    if (f == null) return
                    // r15: the close thread draws the open's frames (openTick) once it has drawn one; the main thread
                    // only applies its own while that hasn't happened yet and it is on time.
                    val l = p.thisObject
                    if (gapOpen?.get() === l) return
                    val t0 = pillT0[l]
                    if (t0 != null && !mainApply && !noThread) {
                        startOpenTick(l, t0)
                        if (openTickApplied >= 0L || !(inFrame() && android.os.SystemClock.uptimeMillis() - frameMs() < 6L)) return
                    }
                    runCatching {
                        val leash = f.leash as? android.view.SurfaceControl ?: return
                        if (!leash.isValid) return
                        val t = android.view.SurfaceControl.Transaction()
                        XposedHelpers.callMethod(t, "setMatrix", leash, f.matrix, FloatArray(9))
                        XposedHelpers.callMethod(t, "setWindowCrop", leash, f.crop)
                        XposedHelpers.callMethod(t, "setCornerRadius", leash, f.radius)
                        t.setAlpha(leash, f.appA)
                        applyRim(t, leash, f)
                        if (f.icon != null) runCatching { applyIconFace(t, leash, f) }
                        // Paced like the close (see recordOffset): shown at this frame's present time, not raced.
                        val des = desiredNsForMainFrame()
                        stamp(t, des)
                        t.apply()
                        val fm = frameMs()
                        noteOpenFrame(f, fm)
                        // r61f: and the next vsync's frame, queued now (the pill is a function of time). The open's 2nd frame held in ~1
                        // of 30 opens ("12 0 80", s17/s18): the close thread's first open tick, which draws it, ran late (runnable behind
                        // other threads right at the launch, like the close's release vsync in Session 12). If the tick is on time it
                        // simply doesn't redraw this frame (openTickApplied). A/B: debug.omnipixel.motion=r60open2.
                        if (t0 != null && des > 0L && !r60Open2 && !mainApply && !noThread) {
                            val step = frameStepMs().toLong()
                            val f2 = pillGeometry(l, 1f, fm + step, t0)
                            val l2 = f2?.leash as? android.view.SurfaceControl
                            if (f2 != null && l2 === leash) {
                                val t2 = android.view.SurfaceControl.Transaction()
                                XposedHelpers.callMethod(t2, "setMatrix", leash, f2.matrix, FloatArray(9))
                                XposedHelpers.callMethod(t2, "setWindowCrop", leash, f2.crop)
                                XposedHelpers.callMethod(t2, "setCornerRadius", leash, f2.radius)
                                t2.setAlpha(leash, f2.appA)
                                runCatching { applyRim(t2, leash, f2); if (f2.icon != null) applyIconFace(t2, leash, f2) }
                                stamp(t2, des + frameIntervalNs())
                                t2.apply()
                                if (openTickApplied < fm + step) openTickApplied = fm + step
                                noteOpenFrame(f2, fm + step)
                                if (trace()) log("trace open 2nd frame queued from main +${fm + step - t0}")
                            }
                        }
                    }.onFailure { if (!loggedDirect) { loggedDirect = true; log("pill direct: $it") } }
                }
            })
            val props = XposedHelpers.findClass("com.android.quickstep.util.SurfaceTransaction\$SurfaceProperties", cl)
            fun mine(p: XC_MethodHook.MethodHookParam): PillFrame? {
                // Close: every window the home animation moves this frame is the closing app.
                closeFrame?.let {
                    // The back gesture also moves the home's own task in this transaction: leave it alone
                    // (it got the pill's matrix and alpha, and the home showed only its wallpaper).
                    val sf = XposedHelpers.getObjectField(p.thisObject, "mSurface") ?: return null
                    if (trace()) log("trace close surface home=${isHomeSurface(sf)} task=${runCatching { (launcherRef?.get() as? android.app.Activity)?.taskId }.getOrNull()} $sf")
                    if (isHomeSurface(sf)) return null
                    return it
                }
                val f = pillFrame ?: return null
                return if (XposedHelpers.getObjectField(p.thisObject, "mSurface") === f.leash) f else null
            }
            // Open: the pill's own transaction sets these (see onUpdate's after hook); leave them out of Pixel's.
            fun openSkip(p: XC_MethodHook.MethodHookParam): Boolean {
                if (closeFrame != null || mine(p) == null) return false
                p.result = p.thisObject; return true
            }
            XposedHelpers.findAndHookMethod(props, "setMatrix", android.graphics.Matrix::class.java, before { p ->
                if (openSkip(p)) return@before
                val f = mine(p)
                if (f != null) p.args[0] = f.matrix
                if (redirect(p) { it.matrix = android.graphics.Matrix(p.args[0] as android.graphics.Matrix); if (f != null) it.frame = f }) return@before
                if (f == null) return@before
                runCatching {
                    val leash = XposedHelpers.getObjectField(p.thisObject, "mSurface") as android.view.SurfaceControl
                    val st = XposedHelpers.getObjectField(p.thisObject, "this\$0")
                    val tx = XposedHelpers.getObjectField(st, "mTransaction") as android.view.SurfaceControl.Transaction
                    applyRim(tx, leash, f)
                    applyIconFace(tx, leash, f)
                }.onFailure { if (!loggedRim) { loggedRim = true; log("rim: $it") } }
            })
            XposedHelpers.findAndHookMethod(props, "setWindowCrop", android.graphics.Rect::class.java, before { p ->
                if (openSkip(p)) return@before
                mine(p)?.let { p.args[0] = it.crop }
                redirect(p) { it.crop = android.graphics.Rect(p.args[0] as android.graphics.Rect) }
            })
            XposedHelpers.findAndHookMethod(props, "setCornerRadius", Float::class.javaPrimitiveType, before { p ->
                if (openSkip(p)) return@before
                mine(p)?.let { p.args[0] = it.radius }
                redirect(p) { it.radius = p.args[0] as Float }
            })
            XposedHelpers.findAndHookMethod(props, "setAlpha", Float::class.javaPrimitiveType, before { p ->
                val cf = closeFrame
                // Close with our icon face: the app fades out under it (Pixel's own alpha is held at 1).
                if (cf != null) {
                    val sf = XposedHelpers.getObjectField(p.thisObject, "mSurface")
                    if (cf.icon != null && sf is android.view.SurfaceControl && (faces.containsKey(sf) || (directOn() && cf.icon.sc != null && mine(p) != null))) p.args[0] = appUnderFace(cf.iconK)
                    redirect(p) { it.alpha = p.args[0] as Float }
                }
                else if (!openSkip(p)) redirect(p) { it.alpha = p.args[0] as Float }
            })
        }
        safely("pillDrag") {
            // While the finger is down Pixel draws the app as a cropped card (TaskViewSimulator); draw
            // the same card as the pill instead (whole window squeezed in, narrowing as it shrinks), so
            // letting go continues without a jump into the close's pill.
            val tvs = XposedHelpers.findClass("com.android.quickstep.util.TaskViewSimulator", cl)
            XposedBridge.hookAllMethods(tvs, "onBuildTargetParams", object : XC_MethodHook() {
                override fun beforeHookedMethod(p: MethodHookParam) {
                    // Direct: this card's geometry goes to the compositor in a transaction of its own (see redirect).
                    if (Motion.appMotion && closeFrame == null && directOn()) { redirecting++; p.setObjectExtra("redirect", true) }
                }
                override fun afterHookedMethod(p: MethodHookParam) {
                    val inFrame = inFrame()
                    try { dragCard(p, inFrame) } catch (t: Throwable) { log("drag card: $t") }
                    if (p.getObjectExtra("redirect") == true) {
                        redirecting--
                        // Finger-up: Pixel rebuilds the card 2-3 times outside any frame (traced: 787 -> 749 -> 741 -> 667 px
                        // in 4 ms, shown as one -120 px jump at 2.4x the finger's speed). Mid-drag, those are dropped: the
                        // close's first frame carries on from the last frame-aligned card instead.
                        if (!inFrame && Motion.appMotion && frameMs() - dragLastT < 50L) { pending.clear(); if (trace()) log("trace drop out-of-frame card") }
                        else flushDirect()
                    }
                }
            }).also { check(it.isNotEmpty()) { "onBuildTargetParams not found" } }
        }
        safely("launcherRecreate") {
            // r28: the launcher activity is recreated on configuration changes: follow the new one (see launcherRef).
            XposedBridge.hookAllMethods(XposedHelpers.findClass("com.android.launcher3.Launcher", cl), "onCreate", after { p ->
                val old = launcherRefRaw?.get()
                if (old === p.thisObject) return@after
                launcherRefRaw = java.lang.ref.WeakReference(p.thisObject)
                if (old == null) return@after
                log("launcher recreated: home blur and the prepared face start over")
                removeHomeBlur(); mainHandler.post { removeRecentsBlur() }
                preparedFace?.second?.sc?.let { sc -> runCatching { val t = android.view.SurfaceControl.Transaction(); if (sc.isValid) t.reparent(sc, null); t.apply(); sc.release() } }
                preparedFace = null
            })
        }
        safely("endTargetBlur") {
            // r55d (owner: "sometimes the screen stays blurred when swiping in between apps"): a swipe that ends anywhere but HOME
            // (quick switch to another app, recents, back to the same app) never starts a close, so the drag's home blur and zoom
            // stayed until the layer's 3 s safety timer, over the recents cards too (the layer tops the launcher window). They now
            // fade out over 150 ms at the end target. A/B: debug.omnipixel.motion=keepblur.
            val gs = XposedHelpers.findClass("com.android.quickstep.GestureState", cl)
            XposedBridge.hookAllMethods(gs, "setEndTarget", after { p ->
                val tgt = p.args.firstOrNull()?.toString() ?: return@after
                gestureEndAt = android.os.SystemClock.uptimeMillis(); endNotHome = tgt != "HOME"
                if (trace()) log("trace end target $tgt blur=${homeBlurLayer != null} k=${"%.2f".format(homeBlurK)}")
                if (tgt != "HOME" && !keepBlur && Motion.appMotion) mainHandler.post { startBlurFadeOut() }
                // r72 (Session 30, ColorOS recents_hold): letting go into recents keeps the wallpaper blurred behind the cards. A/B: rhold / norhold.
                if (tgt == "RECENTS" && Motion.appMotion && com.omnipixel.shared.Life.recentsHold()) mainHandler.post { startRecentsBlur() }
                if (tgt != "HOME") restoreSideCards()
                // r63f (s21/st63e chain 10, s21/rep10: a hidden "OmniPixel pill icon" left after chains with quick switches): a quick switch
                // to another app leaves the app just opened in the background; the face prepared for it (650 ms after its open) was kept,
                // hidden, until some later close. It is dropped (and a pending prepare cancelled). A/B: debug.omnipixel.motion=r63face.
                if (tgt == "NEW_TASK" && !r63Face) mainHandler.post { runCatching {
                    mainHandler.removeCallbacks(prepareFaceLater)
                    val pf = preparedFace; preparedFace = null
                    pf?.second?.sc?.let { sc -> if (faces.values.none { it === sc }) { val t = android.view.SurfaceControl.Transaction(); if (sc.isValid) t.reparent(sc, null); t.apply(); sc.release() } }
                    if (trace()) log("trace quick switch: prepared face dropped=${pf != null}")
                }.onFailure { log("drop face: $it") } }
                // r59: a swipe home: the recents cards beside the closing app stay laid out next to PIXEL's card (bigger than our pill)
                // inside the launcher window, i.e. under our home blur: one showed as a big white blurred block beside the pill for the
                // whole flight (s17/base/tif1 1562..1698). They are hidden until the close has landed. A/B: showside.
                if (tgt == "HOME" && !showSide && Motion.appMotion) mainHandler.post { hideSideCards() }
            })
        }
        safely("sideCards") {
            // r59: neighbours held hidden during a swipe home (see hideSideCards).
            val tvc = XposedHelpers.findClass("com.android.quickstep.views.TaskView", cl)
            XposedHelpers.findAndHookMethod(tvc, "setAlpha", Float::class.javaPrimitiveType, before { p ->
                val v = p.thisObject as android.view.View
                if (!sideHold(v)) return@before
                sideWanted[v] = p.args[0] as Float
                p.args[0] = 0f
            })
        }
        safely("inputLinger") {
            // r27: taps 150-185 ms after a flick's lift were lost (s6c k1/k3/k4, s6e p4/p5): our early end finishes Pixel's recents
            // transition ~125-135 ms after the lift, the launcher drops its recents input consumer's listener at once
            // (InputConsumerProxy.destroy), but WM keeps the recents_animation_input_consumer window up until it has finished the
            // transition on its side (~40 ms): touches in between reach a consumer nobody reads. After an early end the proxy now
            // lingers ~150 ms (keeps forwarding to the launcher's drag layer), unless a newer gesture has its own proxy by then.
            val icp = XposedHelpers.findClass("com.android.quickstep.util.InputConsumerProxy", cl)
            XposedBridge.hookAllMethods(icp, "enable", after { p -> lastProxy = java.lang.ref.WeakReference(p.thisObject) })
            XposedBridge.hookAllMethods(icp, "destroy", before { p ->
                if (!Motion.appMotion || noLinger || noEarly) return@before
                if (android.os.SystemClock.uptimeMillis() - earlyEndAt > 150L) return@before
                val proxy = p.thisObject
                if (XposedHelpers.getAdditionalInstanceField(proxy, "omniLinger") != null) return@before
                XposedHelpers.setAdditionalInstanceField(proxy, "omniLinger", true)
                p.result = null
                if (trace()) log("trace input linger +${android.os.SystemClock.uptimeMillis() - earlyEndAt}")
                mainHandler.postDelayed({
                    runCatching {
                        if (lastProxy?.get() === proxy) XposedBridge.invokeOriginalMethod(p.method, proxy, p.args)
                        else XposedHelpers.setBooleanField(proxy, "mDestroyed", true)
                        if (trace()) log("trace input linger end newer=${lastProxy?.get() !== proxy}")
                    }.onFailure { log("input linger: $it") }
                }, 150L)
            })
        }
        safely("openInterrupt") {
            // r20 (see Gap): the launch's task surfaces (each launch target's leash wraps one), the cut, and the recents start.
            val tc = XposedHelpers.findClass("com.android.systemui.animation.RemoteAnimationTargetCompat", cl)
            XposedBridge.hookAllMethods(tc, "wrapApps", after { p ->
                if (!Motion.appMotion) return@after
                val map = p.args.getOrNull(2) as? Map<*, *> ?: return@after
                val targets = p.result as? Array<*> ?: return@after
                recordTaskSurfaces(map, targets)
            }).also { check(it.isNotEmpty()) { "wrapApps not found" } }
            // r20: the wallpaper's own surface (its window token), zoomed with the home (homeBlur).
            XposedBridge.hookAllMethods(tc, "wrapNonApps", after { p ->
                if (!Motion.appMotion || p.args.getOrNull(1) != true) return@after
                val map = p.args.getOrNull(3) as? Map<*, *> ?: return@after
                val targets = p.result as? Array<*> ?: return@after
                val leashes = targets.mapNotNull { runCatching { XposedHelpers.getObjectField(it, "leash") }.getOrNull() }
                for ((k, v) in map) {
                    val change = k as? android.view.SurfaceControl ?: continue
                    if (leashes.none { it === v } || !change.isValid) continue
                    if (!change.toString().contains("Wallpaper")) continue
                    val copy = runCatching { XposedHelpers.newInstance(android.view.SurfaceControl::class.java, change, "OmniPixel wallpaper") as android.view.SurfaceControl }.getOrNull() ?: continue
                    synchronized(closeLock) { val old = wallSurface; wallSurface = copy; if (old != null && old !== zoomWall) runCatching { old.release() } }
                    if (trace()) log("trace wallpaper surface $change")
                    // r30: a launch started while the home was still zoomed (a tap during a close's landing holds the zoom): the
                    // transition's start transaction resets the wallpaper token's transform, so the blurred wallpaper jumped from
                    // the held zoom (1.3) to 1.0 under the home (s8g/s8h op200 1870 -> 1881). Put the zoom back right away.
                    val S = if (oldWallCap) homeZoomS else homeWallS
                    // (into the transition's own start transaction, which the launcher applies after this: a separate transaction
                    // applied here was overridden by it, s8j/op200)
                    if (!oldIconZoom && !noWallZoom && S > 1.0005f) runCatching {
                        val st = p.args.firstOrNull { it is android.view.SurfaceControl.Transaction } as? android.view.SurfaceControl.Transaction
                        val t = st ?: android.view.SurfaceControl.Transaction()
                        XposedHelpers.callMethod(t, "setMatrix", copy, S, 0f, 0f, S)
                        t.setPosition(copy, homeZoomC[0] * (1f - S), homeZoomC[1] * (1f - S))
                        if (st == null) t.apply(); zoomWall = copy
                        if (trace()) log("trace wallpaper re-zoomed S=$S inStart=${st != null}")
                    }
                    break
                }
            })
            val rc = XposedHelpers.findClass("com.android.systemui.animation.RemoteAnimationRunnerCompat\$1", cl)
            XposedBridge.hookAllMethods(rc, "mergeAnimation", before { p ->
                val fr = runCatching { XposedHelpers.getObjectField(p.thisObject, "mFinishRunnables") as Map<*, *> }.getOrNull()
                val cut = fr != null && synchronized(fr) { fr.containsKey(p.args.getOrNull(3)) }
                if (trace()) log("trace merge +${android.os.SystemClock.uptimeMillis() % 100000} type=${runCatching { XposedHelpers.callMethod(p.args[1], "getType") }.getOrNull()} cuts=$cut")
                if (cut && Motion.appMotion) runCatching { startGap() }.onFailure { log("gap: $it") }
            }).also { check(it.isNotEmpty()) { "mergeAnimation not found" } }
            // r26: the cut launch's finish. WM's finish transaction for the launch puts the task surface back to identity: one
            // full-screen frame of the app (s7a/g3 1679) before the gap tick re-applied the pill. The shell merges the
            // transaction we send with the finish on top of WM's, so the pill goes in there.
            runCatching {
                val fcb = XposedHelpers.findClass("android.window.IRemoteTransitionFinishedCallback\$Stub\$Proxy", cl)
                XposedBridge.hookAllMethods(fcb, "onTransitionFinished", before { p ->
                    val g = gap ?: return@before
                    if (noShellGap || g.finishSent || g.recents != null || g.done || android.os.SystemClock.uptimeMillis() - g.at > 150L) return@before
                    val t = p.args.getOrNull(1) as? android.view.SurfaceControl.Transaction ?: return@before
                    synchronized(closeLock) {
                        if (!g.task.isValid) return@before
                        g.finishSent = true
                        // r57: this finish is applied AS SOON AS POSSIBLE (~1.5 vsyncs to the glass), while our own pill frames are
                        // stamped ~3 vsyncs ahead (desired present): the frame on screen when it lands has a frame time of about NOW
                        // minus a frame. It took now + 1 frame: the cut jumped ~2 frames ahead (+111 px, s16/go: 5 of 6 runs, "a merged
                        // frame") and then held while our queued frames caught up. A/B: debug.omnipixel.motion=r56cut.
                        // (cf<ms> in debug.omnipixel.motion tunes the offset; s16/go: -1 frame gave hold-then-jump, so 0 by default)
                        // r58c: on the frame grid: the pill of the frame this finish will make (the shell applies it ~6 ms from here), the
                        // same pill our gap tick draws for that frame; at "now" it was up to ~1 frame off either way (jump-then-hold in ~5 of
                        // 16 cuts, s17/cut58b). A/B: r58cut.
                        // (r58d: minus the grid lag: our timed frame for vsync v is latched one commit after v (present offset ~3 vsyncs at 90 Hz),
                        // so a transaction that makes the commit after vsync v' shows with our frame for v' - 1 frame; r58c without it: 6 of 8
                        // cuts jumped ahead, s17/cut58c)
                        val land = if (r58Cut || r56Cut || cutOffsetMs != 0L) -1L else landMs(System.nanoTime() + 6_000_000L).let { if (it > 0L) it - gridLagMs() else it }
                        val fAt = if (land > 0L) land else android.os.SystemClock.uptimeMillis() + (if (r56Cut) frameStepMs().toLong() else cutOffsetMs)
                        gapTx(t, g.task, g.geo(fAt))
                        // (r58 tried stamping this transaction for a definite vsync ~12+ ms ahead with that vsync's pill: the shell drops the
                        // stamp when it merges it, so it went out at once with a future pill: 3 of 8 cuts jumped ~2 frames ahead then held,
                        // s17/cut58 a1/a2/a6, against 0 of 8 for this one.)
                        // ... and WM's finish hides the home task and the wallpaper (the launch had sent them to the back): the pill
                        // showed on black for a frame (s7a/g7 1565) until the recents start showed them again.
                        launchHome?.takeIf { it.isValid }?.let { t.setVisibility(it, true); t.setAlpha(it, 1f) }
                        wallSurface?.takeIf { it.isValid }?.let { t.setVisibility(it, true)
                            // r48: ... and resets its transform: the blurred wallpaper flashed unzoomed for a frame or two (go150 top-strip
                            // luma 122 -> 175 -> 123, in ~2 of 3 swipes into an open, r43 and r47 alike). Keep the zoom in the same
                            // transaction. A/B: debug.omnipixel.motion=nogapwall.
                            val S = homeWallS
                            if (!noGapWall && !noWallZoom && !oldIconZoom && S > 1.0005f) {
                                XposedHelpers.callMethod(t, "setMatrix", it, S, 0f, 0f, S)
                                t.setPosition(it, homeZoomC[0] * (1f - S), homeZoomC[1] * (1f - S))
                            }
                        }
                    }
                    if (trace()) log("trace gap -> launch finish wallS=$homeWallS at=${android.os.SystemClock.uptimeMillis() % 100000} guess=${landMs(System.nanoTime() + 6_000_000L).let { if (it > 0L) (it - gridLagMs()) % 100000 else it }}")
                })
            }.onFailure { log("gap finish hook: $it") }
            val cb = XposedHelpers.findClass("com.android.quickstep.RecentsAnimationCallbacks", cl)
            XposedBridge.hookAllMethods(cb, "onAnimationStart", before { p ->
                val apps = p.args.getOrNull(1) as? Array<*>
                if (trace()) log("trace recents start +${android.os.SystemClock.uptimeMillis() % 100000} apps=${apps?.size} homes=${apps?.count { a -> runCatching { (XposedHelpers.callMethod(XposedHelpers.getObjectField(a, "windowConfiguration"), "getActivityType") as Int) == 2 }.getOrDefault(false) }} walls=${(p.args.getOrNull(2) as? Array<*>)?.size} gap=${gap != null}")
                restoreSideCards()
                if (apps != null && Motion.appMotion) runCatching { gapToRecents(apps, p.args.getOrNull(2) as? Array<*>) }.onFailure { log("gap recents: $it") }
                // r58c: the gesture's one app leash: the close's fallback when it starts with no drag card and no leash of Pixel's yet.
                if (apps != null) runCatching {
                    val ls = apps.filter { a -> runCatching { (XposedHelpers.callMethod(XposedHelpers.getObjectField(a, "windowConfiguration"), "getActivityType") as Int) != 2 }.getOrDefault(false) }
                        .mapNotNull { a -> XposedHelpers.getObjectField(a, "leash") as? android.view.SurfaceControl }
                    recentsLeash = ls.singleOrNull(); recentsLeashAt = android.os.SystemClock.uptimeMillis()
                }
            }).also { check(it.isNotEmpty()) { "RecentsAnimationCallbacks.onAnimationStart not found" } }
            // r56 (owner: "it can break when i swipe in and out of apps super fast"; s14 chain c3): a swipe right after a tap
            // that cut a landing sometimes gets a recents transition with NO home and NO wallpaper target from WM: the whole
            // screen behind the card is black, the card flies home over black, and the app comes back anyway. Such a gesture
            // can't reach the home, so it is finished back to the app at once (no black screen; the next swipe works).
            // A/B: debug.omnipixel.motion=blackok.
            XposedBridge.hookAllMethods(cb, "onAnimationStart", after { p ->
                if (!Motion.appMotion || blackOk) return@after
                val apps = p.args.getOrNull(1) as? Array<*> ?: return@after
                val walls = p.args.getOrNull(2) as? Array<*>
                if (!walls.isNullOrEmpty() || apps.isEmpty()) return@after
                val homes = apps.count { a -> runCatching { (XposedHelpers.callMethod(XposedHelpers.getObjectField(a, "windowConfiguration"), "getActivityType") as Int) == 2 }.getOrDefault(true) }
                if (homes > 0) return@after
                val cbs = p.thisObject
                log("recents start with no home and no wallpaper (apps=${apps.size}): finishing back to the app")
                mainHandler.post {
                    runCatching {
                        val ctl = XposedHelpers.getObjectField(cbs, "mController") ?: return@runCatching
                        val cs = XposedHelpers.newInstance(XposedHelpers.findClass("com.android.quickstep.util.ActiveGestureLog\$CompoundString", cl), "OmniPixel: no home target", arrayOf<Any>())
                        XposedHelpers.callMethod(ctl, "finishAnimationToApp", cs)
                        removeHomeBlur()
                    }.onFailure { log("no-home finish: $it") }
                }
            })
        }
        safely("appOpenHomeBlur") {
            // ColorOS blurs the home (icons and all) within ~40 ms of the launch, with the growing icon
            // tile sharp on top. Pixel's launch blur is a surface above the launcher window, so it
            // blurred the tile too and had to wait until the app covered it (~110 ms of sharp home).
            // Blur the launcher's own views instead, everything in the drag layer except the flying
            // icon, and let the launch blur take over once the app has covered the tile.
            XposedBridge.hookAllMethods(XposedHelpers.findClass(LAUNCH_LISTENER, cl), "onUpdate", after { p ->
                if (!Motion.appMotion) return@after
                val l = p.thisObject
                val fv = runCatching { XposedHelpers.getObjectField(l, "val\$floatingView") }.getOrNull() as? android.view.View ?: return@after
                val dl = fv.parent as? android.view.ViewGroup ?: return@after
                if (launcherRef?.get() == null) launcherRef = java.lang.ref.WeakReference(XposedHelpers.callMethod(fv, "getContext").let {
                    var c: android.content.Context? = it as android.content.Context
                    while (c is android.content.ContextWrapper && c !is android.app.Activity) c = c.baseContext
                    c ?: it })
                val prog = (p.args[0] as? Float) ?: return@after
                // r20: an open cut short by a swipe: its home blur is the gap's (and the drag's) now.
                if (gapOpen?.get() === l) return@after
                // Pixel sends a few frames at progress 0 (~30 ms) before the launch moves: the reference's
                // home starts blurring ~35 ms before its pill shows, so the blur starts with those.
                // r37: only a live hold (a tap during a landing, no launch yet) is handed to this launch. A stale one (any earlier
                // interruption) was re-armed by every later open: the home jumped to full blur and zoom in one frame at the tap
                // and sat there ~45 ms before the pill showed (s9v/o2, since r30). A/B: debug.omnipixel.motion=stalehold.
                val t0 = openBlurT0[l] ?: frameMs().also { openBlurT0[l] = it; val nowU = android.os.SystemClock.uptimeMillis()
                    if (holdTapAt != 0L) { if (staleHold || holdActive(nowU)) holdOpenAt = nowU else holdTapAt = 0L }
                    }
                // Kept for the whole launch: Pixel's launch blur (a BLACK scrim fading in) is off, ColorOS
                // keeps a bright blurred home behind the growing app.
                if (prog >= 1f) {
                    clearOpenBlur()
                    // Build the close's icon face now, while the app sits open (not on the close's first frames).
                    dl.removeCallbacks(prepareFaceLater); dl.postDelayed(prepareFaceLater, 500L)
                    return@after
                }
                // r69 (Session 27, s26/fin fod vs ColorOS open_dock_messages: the whole home, the tapped icon too, went from sharp to ~20 %
                // sharpness in ONE frame with no pill on screen yet (Pixel's progress-0 frames), and the pill came a frame later: a blink of
                // a blurred, empty home. ColorOS's blur steps in with its growing tile on screen. Under Life the blur's clock starts at the
                // pill's own first frame. A/B: r68oblur.
                val tB = if (com.omnipixel.shared.Life.on && !r68OBlur) (pillT0[l] ?: return@after) else t0
                // (r66y: on the card's own relaxed clock, Life.openEl, so the home's blur and zoom keep pace with the card)
                val elB = com.omnipixel.shared.Life.openEl((frameMs() - tB).toFloat()).toLong()
                val r = Motion.openHomeBlur(elB) *
                    Motion.OPEN_HOME_BLUR_PX * dl.width.coerceAtLeast(1) / 1080f
                setOpenBlur(dl, fv, r, Motion.openHomeZoom(elB))
            })
        }
        safely("dragFollow") {
            // ColorOS drag: the card keeps shrinking with the finger the whole way (1.0 -> 0.93 at 60 px,
            // 0.65 at 430 px, 0.55 at 1000 px of travel). Pixel maps travel linearly onto "shrink to
            // the recents card" and stops once it gets there (~0.45 wide), so the card parked near the
            // top after a short drag. Remap travel -> progress onto the ColorOS curve.
            val logic = XposedHelpers.findClass("com.android.quickstep.SwipeUpAnimationLogic", cl)
            XposedHelpers.findAndHookMethod(logic, "getShiftFromDisplacement", Float::class.javaPrimitiveType, after { p ->
                if (!Motion.appMotion) return@after
                val d = (p.args[0] as Float).coerceAtLeast(0f)
                val h = android.content.res.Resources.getSystem().displayMetrics.heightPixels.coerceAtLeast(1)
                val target = Motion.dragShift(d * 2400f / h)
                // ColorOS: the card trails the finger a little, so a quick flick lets go of a big card
                // and the whole shrink plays after release (OppoMotion.DRAG_LAG_MS).
                val now = frameMs()  // vsync clock: the lag filter stepped unevenly on the callback time
                val dt = (now - dragAt).toFloat()
                // Pick-up: the card only shows once Pixel's recents transition hands over the app's leash (~30-80 ms
                // into a swipe); the filter ran on before that, so the first card on screen was already 0.89..0.53 wide
                // (one-frame jump from full screen, r12 tf4 / r11 f1). Hold the shift at 0 until the card has been
                // built, then follow from there (the reference's card leaves full size smoothly).
                val fresh = dragAt == 0L || dt > 200f
                if (fresh) dragCardSince = 0L
                // r61: the target's own speed (firstCardVel), one sample per frame
                if (fresh) shiftTargetV = 0f else if (dt in 4f..40f) shiftTargetV = (target - shiftTarget) / dt
                shiftTarget = target
                val shift = if (d < 4f || (noPickup && fresh)) target.also { dragShiftV = 0f }
                    // (a hair above 0 that still changes with d: Pixel only rebuilds the card when the shift changes)
                    else if (!noPickup && (fresh || dragCardSince == 0L)) (0.0005f + d * 1e-6f).also { dragShiftV = 0f; shiftHeld = it }
                    else if (expLag) dragShift + (target - dragShift) * (1f - kotlin.math.exp(-dt / com.omnipixel.shared.OppoMotion.DRAG_LAG_MS))
                    else {
                        // r29: critically damped follow. The first-order lag above starts at its top speed the moment the card is
                        // picked up (the card left full size at -0.06 width per frame from its first frame); the reference's card
                        // eases out of full size over ~60 ms (1.0 .97 .93 .88 .78 per 17 ms) and trails the finger more.
                        val w = 1f / (if (dragFollowMs > 0f) dragFollowMs else com.omnipixel.shared.Motion.DRAG_FOLLOW_MS)
                        // r61i: the first step off the held (full) card starts from rest; when Pixel skipped a frame while the card
                        // was held, dt spanned 2+ frames and the first visible step came out ~3x the next ("-64 -32", "-80 -48": ~1 in
                        // 10 flicks, s19/ifl both arms). The time the card sat still doesn't count. A/B: r60pick.
                        val dt = if (!r60Pick && dragShiftV == 0f && dragShift == shiftHeld) minOf(dt, frameStepMs()) else dt
                        val e = dragShift - target
                        val c = dragShiftV + w * e
                        val k = kotlin.math.exp(-w * dt)
                        dragShiftV = (dragShiftV - c * w * dt) * k
                        target + (e + c * dt) * k
                    }
                dragShift = shift; dragAt = now
                if (trace()) log("trace drag d=${d.toInt()} stock=${p.result} -> $shift L=${XposedHelpers.getIntField(p.thisObject, "mTransitionDragLength")}")
                p.result = shift
            })
        }
        safely("homeStill") {
            // ColorOS keeps the home at full size behind an app (blurred); Pixel shrinks it to ~0.85 in
            // the "app in front" state and zooms it back over ~500 ms on every close, so the icon slot
            // drifted under the landing tile. Full size, no shift, for that state.
            val sat = XposedHelpers.findClass("com.android.launcher3.LauncherState\$ScaleAndTranslation", cl)
            val hook = after { p ->
                if (!Motion.appMotion || p.thisObject.javaClass.simpleName != "BackgroundAppState") return@after
                p.result = XposedHelpers.newInstance(sat, 1f, 0f)
            }
            var n = 0
            for (c in listOf("com.android.launcher3.LauncherState", "com.android.launcher3.uioverrides.states.OverviewState"))
                for (m in listOf("getWorkspaceScaleAndTranslation", "getHotseatScaleAndTranslation"))
                    n += XposedBridge.hookAllMethods(XposedHelpers.findClass(c, cl), m, hook).size
            check(n > 0) { "scale-and-translation methods not found" }
        }
        safely("homeNoZoom") {
            // The zoom itself is ScalingWorkspaceRevealAnim (every swipe home): workspace and hotseat
            // 0.85 -> 1 over ~1 s. Keep the from-value at the to-value while it is being built.
            val reveal = XposedHelpers.findClass("com.android.quickstep.util.ScalingWorkspaceRevealAnim", cl)
            XposedBridge.hookAllConstructors(reveal, object : XC_MethodHook() {
                override fun beforeHookedMethod(p: MethodHookParam) { buildingReveal = Motion.appMotion }
                override fun afterHookedMethod(p: MethodHookParam) {
                    buildingReveal = false
                    if (!Motion.appMotion) return
                    // Pill style: the home's icons show (blurred) behind the closing app from the start,
                    // instead of fading in from transparent at the end.
                    runCatching {
                        val l = XposedHelpers.getObjectField(p.thisObject, "launcher")
                        val ws = XposedHelpers.getObjectField(l, "mWorkspace")
                        val hs = XposedHelpers.getObjectField(l, "mHotseat")
                        XposedHelpers.callMethod(XposedHelpers.callMethod(XposedHelpers.getObjectField(ws, "mMultiValueAlpha"), "get", 0), "setValue", 1f)
                        XposedHelpers.callMethod(XposedHelpers.callMethod(XposedHelpers.getObjectField(hs, "mHotseatAlphaChannels"), "get", 0), "setValue", 1f)
                    }.onFailure { log("reveal alpha: $it") }
                }
            })
            val pending = XposedHelpers.findClass("com.android.launcher3.anim.PendingAnimation", cl)
            XposedBridge.hookAllMethods(pending, "addFloat", before { p ->
                if (!buildingReveal || p.args.size != 5) return@before
                val prop = p.args[1] as? android.util.Property<*, *> ?: return@before
                if (!prop.name.orEmpty().contains("scale", ignoreCase = true)) return@before
                if (!loggedReveal) { loggedReveal = true; log("home reveal: ${prop.name} ${p.args[2]} -> ${p.args[3]} held at ${p.args[3]}") }
                // No zoom on the way home: the reveal's 1.05 -> 1 ran ~1 s, so the home kept creeping after the
                // icon had landed (and re-rendered every glass icon each frame meanwhile). The reference's
                // home is still once it clears.
                p.args[2] = p.args[3]
            })
        }
        safely("backScrim") {
            // Back to home: Pixel fills its "Back to launcher background scrim" with black (80 % in dark
            // theme) over the blur, so the home went near black behind the shrinking app. ColorOS shows
            // the home bright and blurred. Skip the colour fill on that layer: it stays a pure blur.
            XposedHelpers.findAndHookMethod(android.view.SurfaceControl.Transaction::class.java, "setColor",
                android.view.SurfaceControl::class.java, FloatArray::class.java, before { p ->
                    if (!Motion.appMotion) return@before
                    if (p.args[0]?.toString()?.contains("Back to launcher background scrim") != true) return@before
                    p.result = p.thisObject
                })
        }
        safely("homeDuringDrag") {
            // Pill style: the home's pages stay visible (blurred) behind the card while the finger is
            // down, like the reference; Pixel's "app in front" state fades them to 0.
            val ls = XposedHelpers.findClass("com.android.launcher3.LauncherState", cl)
            val def = XposedHelpers.getStaticObjectField(ls, "DEFAULT_ALPHA_PROVIDER")
            var n = 0
            for (c in listOf("com.android.launcher3.uioverrides.states.OverviewState", "com.android.launcher3.uioverrides.states.BackgroundAppState"))
                n += runCatching { XposedBridge.hookAllMethods(XposedHelpers.findClass(c, cl), "getWorkspacePageAlphaProvider", after { p ->
                    if (Motion.appMotion && p.thisObject.javaClass.simpleName == "BackgroundAppState") p.result = def
                }).size }.getOrDefault(0)
            check(n > 0) { "getWorkspacePageAlphaProvider not found" }
            // ...and the dock (LauncherState.HOTSEAT_ICONS = 1).
            XposedBridge.hookAllMethods(XposedHelpers.findClass("com.android.launcher3.uioverrides.states.BackgroundAppState", cl), "getVisibleElements", after { p ->
                if (Motion.appMotion) p.result = (p.result as Int) or 1
            })
        }
        safely("tileShape") {
            // The flying icon keeps the icon's own shape (ColorOS: the squircle grows into a rounded
            // card). With a path-based icon shape (the owner's rounded squares) Pixel's reveal morphed
            // the tile into a CIRCLE as it grew. Use Pixel's rounded-square reveal instead, with the
            // corner radius measured from the icon shape itself.
            val generic = XposedHelpers.findClass("com.android.launcher3.graphics.ShapeDelegate\$GenericPathShape", cl)
            val rounded = XposedHelpers.findClass("com.android.launcher3.graphics.ShapeDelegate\$RoundedSquare", cl)
            XposedBridge.hookAllMethods(generic, "createRevealAnimator", before { p ->
                if (!Motion.appMotion) return@before
                val ratio = shapeRatio.getOrPut(p.thisObject) { measureCornerRatio(p.thisObject) }
                if (ratio <= 0f) return@before
                val rs = XposedHelpers.newInstance(rounded, ratio)
                p.result = XposedHelpers.callMethod(rs, "createRevealAnimator", *p.args)
                if (!loggedShape) { loggedShape = true; log("tile shape: rounded square, corner ratio $ratio") }
            }).also { check(it.isNotEmpty()) { "createRevealAnimator not found" } }
        }
        safely("proxyZoom") {
            // r23: while a recents transition runs, Pixel forwards taps to the drag layer itself (proxyTouchEvent) in screen
            // coordinates, bypassing the root view: with the home zoomed as a root-view transform (r22) a tap on the dock went
            // ~100 px low and missed (s6d/p1, p2: Opera tapped during a flick's landing never opened; surfzoom / r19look fine).
            // Map the event through the root's inverse zoom first.
            val bdl = XposedHelpers.findClass("com.android.launcher3.views.BaseDragLayer", cl)
            // r36: the offset is the drag layer's on-screen location that RecentsViewContainerInputConsumer stored ONCE, when it
            // was made (mLocationOnScreen, subtracted from every event). r27 rebuilt it from the zoom at each event's arrival;
            // the home un-zooms during the landing, so a tap's UP was mapped with a different offset from its DOWN (s9h/re150:
            // DOWN 668,879, UP 704,959: past touch slop, no click) or not at all once the zoom reached 1. Now each event gets
            // back exactly the location its consumer took off. A/B: debug.omnipixel.motion=proxys (r27's mapping).
            runCatching {
                val rc = XposedHelpers.findClass("com.android.quickstep.inputconsumers.RecentsViewContainerInputConsumer", cl)
                XposedBridge.hookAllMethods(rc, "onMotionEvent", object : XC_MethodHook() {
                    override fun beforeHookedMethod(p: MethodHookParam) {
                        proxyLoc = runCatching { (XposedHelpers.getObjectField(p.thisObject, "mLocationOnScreen") as IntArray).copyOf() }.getOrNull()
                    }
                    override fun afterHookedMethod(p: MethodHookParam) { proxyLoc = null }
                })
            }.onFailure { log("proxy consumer: $it") }
            XposedHelpers.findAndHookMethod(bdl, "proxyTouchEvent", android.view.MotionEvent::class.java, Boolean::class.javaPrimitiveType, before { p ->
                val loc = proxyLoc
                if (loc != null && !proxyS && !oldProxy && android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) {
                    if (loc[0] == 0 && loc[1] == 0) return@before
                    val e = android.view.MotionEvent.obtain(p.args[0] as android.view.MotionEvent)
                    e.offsetLocation(loc[0].toFloat(), loc[1].toFloat())
                    if (trace() && e.actionMasked != android.view.MotionEvent.ACTION_MOVE) log("trace proxy map ${e.actionMasked} ${(p.args[0] as android.view.MotionEvent).x.toInt()},${(p.args[0] as android.view.MotionEvent).y.toInt()} -> ${e.x.toInt()},${e.y.toInt()} loc=${loc[0]},${loc[1]}")
                    p.args[0] = e
                    return@before
                }
                val root = (p.thisObject as android.view.View).rootView ?: return@before
                val S = root.scaleX
                if (kotlin.math.abs(S - 1f) < 0.0005f || root === p.thisObject) return@before
                val e = android.view.MotionEvent.obtain(p.args[0] as android.view.MotionEvent)
                // r27: the forwarded events are not screen coordinates: they come offset by the zoomed root's on-screen origin
                // (translation only): raw - tap = (S - 1) * pivot at every zoom (s7a p140-p190, s6e: 1.036 -> (20,44) ... 1.195 ->
                // (105,234), pivot 540,1200). r24's inverse scale left taps ~20-60 px off. A/B: debug.omnipixel.motion=oldproxy.
                val m = if (oldProxy) android.graphics.Matrix().apply { postTranslate(-root.pivotX, -root.pivotY); postScale(1f / S, 1f / root.scaleY); postTranslate(root.pivotX, root.pivotY) }
                    else android.graphics.Matrix().apply { postTranslate(-(S - 1f) * root.pivotX, -(root.scaleY - 1f) * root.pivotY) }
                e.transform(m)
                if (trace() && e.actionMasked == android.view.MotionEvent.ACTION_DOWN) log("trace proxy down ${(p.args[0] as android.view.MotionEvent).x.toInt()},${(p.args[0] as android.view.MotionEvent).y.toInt()} -> ${e.x.toInt()},${e.y.toInt()} S=${"%.3f".format(S)}")
                p.args[0] = e
            })
            // Trace only (r32, the tap lost ~200 ms after a lift): every forwarded event, whether views may take it, and who did.
            XposedHelpers.findAndHookMethod(bdl, "proxyTouchEvent", android.view.MotionEvent::class.java, Boolean::class.javaPrimitiveType, after { p ->
                if (!trace()) return@after
                val e = p.args[0] as android.view.MotionEvent
                if (e.actionMasked == android.view.MotionEvent.ACTION_MOVE) return@after
                fun cls(n: String) = runCatching { XposedHelpers.getObjectField(p.thisObject, n)?.javaClass?.simpleName }.getOrNull()
                log("trace proxy ev ${e.actionMasked} ${e.x.toInt()},${e.y.toInt()} views=${p.args[1]} result=${p.result} state=${runCatching { XposedHelpers.getIntField(p.thisObject, "mTouchDispatchState") }.getOrNull()} proxyCtl=${cls("mProxyTouchController")} activeCtl=${cls("mActiveController")} t=${e.eventTime % 100000}")
            })
        }
        safely("fingerTrack") {
            // r65: the finger of a swipe up from an app (screen coordinates), for the drag card that follows it (fingerRect).
            val oc = XposedHelpers.findClass("com.android.quickstep.inputconsumers.OtherActivityInputConsumer", cl)
            XposedBridge.hookAllMethods(oc, "onMotionEvent", before { p ->
                val e = p.args.firstOrNull() as? android.view.MotionEvent ?: return@before
                when (e.actionMasked) {
                    android.view.MotionEvent.ACTION_DOWN -> { fDownX = e.rawX; fDownY = e.rawY; fX = e.rawX; fY = e.rawY; fIsDown = true; fDownT = e.eventTime; endNotHome = false
                        fT = e.eventTime; fPX = fX; fPY = fY; fPT = fT - 8L; fVx = 0f; fVy = 0f }
                    android.view.MotionEvent.ACTION_MOVE -> { if (e.eventTime > fT) { val dt = (e.eventTime - fT).toFloat()
                            if (dt <= 40f) { fVx = 0.4f * fVx + 0.6f * (e.rawX - fX) / dt; fVy = 0.4f * fVy + 0.6f * (e.rawY - fY) / dt }
                            fPX = fX; fPY = fY; fPT = fT }; fX = e.rawX; fY = e.rawY; fT = e.eventTime }
                    android.view.MotionEvent.ACTION_UP, android.view.MotionEvent.ACTION_CANCEL -> { fX = e.rawX; fY = e.rawY; if (fIsDown) fUpAt = android.os.SystemClock.uptimeMillis(); fIsDown = false }
                }
            })
        }
        safely("touchTrace") {
            // Trace only: where a tap during/after a close goes (the drag layer gets it? which controller takes it?).
            XposedHelpers.findAndHookMethod(android.app.Activity::class.java, "dispatchTouchEvent", android.view.MotionEvent::class.java, object : XC_MethodHook() {
                override fun afterHookedMethod(p: MethodHookParam) {
                    val e = p.args[0] as android.view.MotionEvent
                    if (e.actionMasked == android.view.MotionEvent.ACTION_MOVE) return
                    if (!trace()) return
                    val dl = runCatching { XposedHelpers.callMethod(p.thisObject, "getDragLayer") }.getOrNull()
                    val ac = dl?.let { runCatching { XposedHelpers.getObjectField(it, "mActiveController")?.javaClass?.simpleName }.getOrNull() }
                    log("trace activity touch ${e.actionMasked} ${e.x.toInt()},${e.y.toInt()} handled=${p.result} controller=$ac")
                }
            })
        }
        safely("iconPress") {
            // ColorOS touch feedback: the icon darkens (~35 %) as soon as the finger is down and
            // brightens back on release (~100 ms) as the launch starts. Pixel shows nothing on a tap.
            val btv = XposedHelpers.findClass("com.android.launcher3.BubbleTextView", cl)
            XposedHelpers.findAndHookMethod(btv, "onTouchEvent", android.view.MotionEvent::class.java, before { p ->
                if (!Motion.appMotion) return@before
                val v = p.thisObject as android.widget.TextView
                when ((p.args[0] as android.view.MotionEvent).actionMasked) {
                    android.view.MotionEvent.ACTION_DOWN -> { iconDownAt = android.os.SystemClock.uptimeMillis(); if (trace()) log("trace icon down"); pressIcon(v, true); runCatching { noteLaunchTap() }; runCatching { prepareOpenFace(v) }.onFailure { log("open face: $it") } }
                    android.view.MotionEvent.ACTION_UP, android.view.MotionEvent.ACTION_CANCEL -> pressIcon(v, false)
                }
            })
        }
        safely("floatingIconGhost") {
            // Back gesture home: Pixel's own flying icon (a view in the launcher, under our blur) followed
            // Pixel's rect, not our pill, and showed as a blurred second icon beside our landing icon.
            // While our icon face is on the pill, it isn't drawn.
            val fiv = XposedHelpers.findClass("com.android.launcher3.views.FloatingIconView", cl)
            XposedBridge.hookAllMethods(fiv, "dispatchDraw", before { p ->
                if (!Motion.appMotion || faces.isEmpty()) return@before
                if (android.os.SystemClock.uptimeMillis() - iconFaceAt < 150L) p.result = null
            }).also { check(it.isNotEmpty()) { "FloatingIconView.dispatchDraw not found" } }
        }
        safely("motionTrace") {
            // Debug (setprop debug.omnipixel.motion 1): per-frame open/close geometry for comparing with
            // the ColorOS measurements (reference/coloros/notes/launcher.md).
            XposedBridge.hookAllMethods(XposedHelpers.findClass(LAUNCH_LISTENER, cl), "onUpdate", after { p ->
                if (!trace()) return@after
                val l = p.thisObject
                fun v(n: String) = runCatching { XposedHelpers.getFloatField(XposedHelpers.getObjectField(l, n), "value") }.getOrDefault(Float.NaN)
                val t0 = openT0.getOrPut(l) { android.os.SystemClock.uptimeMillis() }
                log("trace open +${android.os.SystemClock.uptimeMillis() - t0} p=${p.args[0]} scale=${v("mIconScaleToFitScreen")} cw=${v("mCropRectWidth")} ch=${v("mCropRectHeight")} dx=${v("mDx")} dy=${v("mDy")} ia=${v("mIconAlpha")} blur=${v("mBlurRadius")} depth=${depthCtl?.let { runCatching { XposedHelpers.getFloatField(it, "mDepth") }.getOrNull() }} cb=${depthCtl?.let { runCatching { XposedHelpers.getIntField(it, "mCurrentBlur") }.getOrNull() }} ${homeState()} ${homeState()}")
            })
        }
        log("installed")
    }

    private val homeSurfaces = java.util.WeakHashMap<Any, Boolean>()
    @Volatile private var homeTaskIds: Set<Int> = emptySet()
    /** The launcher's task and its home root task (the back gesture's transaction moves the root too). */
    private fun homeTasks(): Set<Int> {
        if (homeTaskIds.isNotEmpty()) return homeTaskIds
        val a = launcherRef?.get() as? android.app.Activity ?: return emptySet()
        val ids = mutableSetOf(a.taskId)
        runCatching {
            val am = a.getSystemService(android.app.ActivityManager::class.java)
            for (t in am.appTasks) {
                val info = t.taskInfo
                for (f in listOf("parentTaskId", "mParentTaskId", "rootTaskId")) runCatching { XposedHelpers.getIntField(info, f) }.getOrNull()?.let { if (it > 0) ids.add(it) }
            }
        }
        if (ids.size < 2) runCatching {
            // Fallback: the home root task from the system's task list.
            val tasks = XposedHelpers.callMethod(XposedHelpers.callStaticMethod(Class.forName("android.app.ActivityTaskManager"), "getService"), "getAllRootTaskInfos") as List<*>
            for (r in tasks) if (XposedHelpers.callMethod(XposedHelpers.getObjectField(r, "configuration"), "toString").toString().contains("mActivityType=home"))
                ids.add(XposedHelpers.getIntField(r, "taskId"))
        }
        log("home tasks: $ids")
        homeTaskIds = ids
        return ids
    }
    private fun isHomeSurface(sf: Any): Boolean = homeSurfaces.getOrPut(sf) {
        val name = sf.toString()
        homeTasks().any { name.contains("Task=$it#") }
    }

    /**
     * The current frame's vsync time (ms). Geometry from the callback's wall clock jittered by however
     * late the main thread ran that frame, so equal frames got unequal steps (judder); the vsync clock
     * steps exactly one frame (11.1 ms at 90 Hz) every frame.
     */
    private fun frameMs(): Long = runCatching { (XposedHelpers.callMethod(android.view.Choreographer.getInstance(), "getFrameTimeNanos") as Long) / 1_000_000L }
        .getOrElse { android.os.SystemClock.uptimeMillis() }

    /** The drag card (finger down): Pixel's card, drawn as the pill (whole window squeezed in). */
    /** In a Choreographer frame callback (input, animation, traversal) on this thread. */
    private fun inFrame(): Boolean = runCatching { XposedHelpers.callMethod(android.view.Choreographer.getInstance(), "getFrameTimeNanos"); true }.getOrDefault(false)
    private fun dragCard(p: XC_MethodHook.MethodHookParam, inFrame: Boolean = true) {
        if (!Motion.appMotion || closeFrame != null || p.args.size < 1) return
        val b = p.args[0] ?: return
        val o = p.thisObject
        val m = XposedHelpers.getObjectField(o, "mMatrix") as android.graphics.Matrix
        val crop = XposedHelpers.getObjectField(o, "mTmpCropRect") as android.graphics.Rect
        if (crop.isEmpty) return
        if (inFrame && dragCardSince == 0L) { dragCardSince = frameMs(); startDragWatch(); dragStretch.reset(); catchT0 = 0L; if (trace()) log("trace drag card up")
            // r59b: the neighbours show under the home blur during the drag as well (s18/ab59 aiflick6: a white column from the drag on);
            // hidden from the first card, back at once for any end target but HOME (quick switch / recents animate them). A/B: showside.
            if (!showSide && Motion.appMotion) hideSideCards(5000L) }
        val dm = android.content.res.Resources.getSystem().displayMetrics
        val SW = dm.widthPixels.toFloat(); val SH = dm.heightPixels.toFloat()
        val rPx = android.graphics.RectF(crop); m.mapRect(rPx)
        val pm = com.omnipixel.shared.PillMotion
        // r67 (Life): a quick switch (mostly sideways from the start, or already ended elsewhere) before any card of ours was shown:
        // Pixel's own card, untouched. Pixel slides the full-size card sideways itself, and our first card (the catch's
        // "full screen" start, centred) pulled it back ~450 px for a frame, then Pixel's switch went on (s25/a5 f3qs).
        // r68 (Session 26, s26/a4/q q4qs: the Phone card back at full screen for 1-2 frames mid-switch, ~1 switch in 3): the finger-up's
        // out-of-frame build went past this check to r59's "kept full screen" below. Now any build of a sideways swipe keeps Pixel's card.
        // A/B: r67qs.
        if ((inFrame || !r67Qs) && com.omnipixel.shared.Life.on && !r66Lift && !cardShown() && gap == null &&
            (endNotHome || kotlin.math.abs(fX - fDownX) > (fDownY - fY) + 40f)) { if (sideHideOn) restoreSideCards(); if (trace()) log("trace dragcard sideways: Pixel's card"); return }
        // r65: the card follows the finger (fingerRect), not Pixel's own card
        val r0 = fingerRect(rPx, SW, SH)
        // r66y (Life): the first card only shows ~60-80 ms into a swipe (Pixel's recents transition hands the leash over late); by
        // then a medium flick's finger has gone ~500 px and the finger-tied card jumped from full screen to ~0.5 wide in ONE frame
        // (s24/r fmd: 0.996 -> 0.470; l66md 0.996 -> 0.633). It now eases from full screen onto the finger's card over ~3 frames
        // (first-order, tau 34 ms, half a frame of it in the first card: .16 / .39 / .53 / .64 / .74 ...; s24/r2 at tau 30: hard flick still .996 -> .885). A/B: nocatch.
        // (timed from the first card actually drawn, catchT0: dragCardSince is set by Pixel's first build, often while its card is
        // still full screen and skipped below: s24/r3 lmd then caught nothing, full -> 0.84 in a frame. Not for a pick-up of a cut
        // open's pill (gap): that card starts from the pill.)
        val catching = r0 != null && com.omnipixel.shared.Life.on && !noCatch && inFrame && gap == null
        if (catching && catchT0 == 0L && rPx.width() < SW * 0.995f) { catchT0 = frameMs()
            // (r67i tried starting from Pixel's card rPx, for s25/a9 h6dg where a 1046 px card of Pixel's showed first: "-32 -12 -80".
            // But rPx is usually already well under what is on screen (full), so the first frame jumped instead: s25/a10 "-80 -64 -76"
            // in 4 of 6 diagonal flicks. Full screen it stays; cfpx = from rPx.)
            catchFrom.set(if (catchFromPx) rPx else android.graphics.RectF(0f, 0f, SW, SH)) }
        catchNext = null
        val r = if (catching && catchT0 > 0L) {
            val e = (frameMs() - catchT0).toFloat().coerceAtLeast(0f)
            val k = 1f - kotlin.math.exp(-(e + 6f) / 34f)
            // r67: the catch's own next step (finger held where it is), for the first card's carry-on speed (bridge / pre card):
            // Pixel's old follow model guessed -12 px/ms there, and a bridged first frame overshot the next real card (s25/a1 n1md:
            // bridge 893 px for a real 932).
            val F = catchFrom
            fun at(q: Float) = android.graphics.RectF(F.left + (r0.left - F.left) * q, F.top + (r0.top - F.top) * q, F.right + (r0.right - F.right) * q, F.bottom + (r0.bottom - F.bottom) * q)
            if (k < 0.995f && !r66Lift && kotlin.math.abs(fX - fDownX) < (fDownY - fY)) { val iv = frameStepMs(); val kN = 1f - kotlin.math.exp(-(e + iv + 6f) / 34f)
                val a = at(k); val b = at(kN)
                catchNext = floatArrayOf((b.width() - a.width()) / iv, (b.centerX() - a.centerX()) / iv, (b.centerY() - a.centerY()) / iv) }
            if (k >= 0.995f) r0 else at(k)
        } else r0 ?: rPx
        // r20: an open cut short by this swipe: the card picks the pill up where the open left it (Gap), the offset fading out.
        val pk = pickupFor(r, SW, SH, if (inFrame) frameMs() else android.os.SystemClock.uptimeMillis())
        if (rPx.width() >= SW * 0.995f && pk == null) return
        // r59: finger-up before any card was shown in a frame (cold first gesture, very fast flick): Pixel's out-of-frame build is its
        // start rect (~0.88 wide); the app is still full screen, and the close now starts from there (closeStep fromFull). A/B: r58tick.
        if (!inFrame && !cardShown() && pk == null && !r58Tick) {
            XposedHelpers.callMethod(b, "setMatrix", android.graphics.Matrix())
            XposedHelpers.callMethod(b, "setWindowCrop", android.graphics.Rect(0, 0, SW.toInt(), SH.toInt()))
            XposedHelpers.callMethod(b, "setCornerRadius", pm.closeRadius(SW, SH, SW).coerceAtMost(minOf(SW, SH) / 2f))
            if (trace()) log("trace dragcard (out of frame, none shown yet): kept full screen")
            return
        }
        val w0 = r.width(); val h0 = w0 * pm.dragAspect(SW, SH)
        val w = (w0 + (pk?.get(0) ?: 0f)).coerceIn(1f, SW); val h = (h0 + (pk?.get(1) ?: 0f)).coerceIn(1f, SH)
        val cxS = r.centerX() + (pk?.get(2) ?: 0f); val cyS = r.centerY() + (pk?.get(3) ?: 0f)
        // r62b (s20/r62b/qs_sheet.jpg): a quick switch (the card carried sideways while still big) showed the home where the incoming
        // app's card should be for ~120 ms: r59's side-card hold (for swipes home) kept it at alpha 0 until the end target. The
        // neighbours come back as soon as the card is carried sideways. A/B: debug.omnipixel.motion=r61qs.
        if (sideHideOn && !r61Qs && kotlin.math.abs(cxS - SW / 2f) > 0.10f * SW && w > 0.6f * SW) { if (trace()) log("trace side cards back: sideways"); restoreSideCards() }
        // r66 (Life): the dragged card stretches a little along the finger's travel with its speed (and tilts with sideways
        // speed under the tilt flag); the close picks this state up at the lift (no step in shape).
        val lf = if (com.omnipixel.shared.Life.on) (if (inFrame) dragStretch.step(cxS, cyS, frameMs(), SW, com.omnipixel.shared.Life.closeStretchK()) else dragStretch.out) else null
        // r62: uniform scale, cropped to the card (PillMotion.winXf; A/B squeeze)
        val xf = if (lf != null) pm.winXf(w * lf[0], h * lf[1], cxS, cyS, SW, SH) else pm.winXf(w, h, cxS, cyS, SW, SH)
        if (lf != null && lf[2] != 0f) xf.m.postRotate(lf[2], cxS, cyS)
        XposedHelpers.callMethod(b, "setMatrix", xf.m)
        XposedHelpers.callMethod(b, "setWindowCrop", xf.crop)
        XposedHelpers.callMethod(b, "setCornerRadius", (pm.closeRadius(w, h, SW) / xf.r).coerceAtMost(minOf(xf.crop.width(), xf.crop.height()) / 2f))
        if (inFrame) probePresentOffset()
        // r20: the reference home is fully pushed back (blurred, zoomed) as soon as the card has left full screen (~0.9 wide).
        val dk = if (Motion.r19Look) ((1f - w / SW) / 0.25f).coerceIn(0f, 1f) else smooth01((1f - w / SW) / 0.1f)
        // r22: the zoom peaks just off full screen and settles back to ~.65 as the card shrinks (Motion.dragZoom).
        val dz = if (Motion.r19Look || tauFadeOff) dk else Motion.dragZoom(w / SW)
        // (r55d: not while the blur fades out after a non-home end: Pixel keeps building the card as it flies to recents / the app)
        // r67: and never once the gesture has ended anywhere but HOME: after the end-target fade-out had finished, Pixel's later
        // cards (flying to recents) put the full home blur back over everything, recents card included, until the 1.5 s
        // watchdog (s25/a7 g1rc: the whole screen blurred for ~1.4 s after letting go into recents). A/B: r66lift.
        if ((blurFadeOutAt == 0L || gestureEndAt < dragCardSince) && !(endNotHome && !r66Lift)) { blurFadeOutAt = 0L; openBlurOn = false; homeBlur(maxOf(dk, pk?.get(4) ?: 0f), if (inFrame) desiredNsForMainFrame() else 0L, maxOf(dz, pk?.get(4) ?: 0f)) }
        // The card's motion, so the close can carry on at the same speed when the finger lets go: one
        // sample per frame (Pixel builds the card 2-3 times a frame), velocity over the last ~3 frames.
        // Only frame-aligned builds count (finger-up's out-of-frame builds are dropped, see onBuildTargetParams).
        if (!inFrame) { if (trace()) log("trace dragcard (out of frame) w=${w.toInt()} cy=${cyS.toInt()}"); return }
        val now = frameMs()
        // (times relative to the first sample: uptime in ms as a Float steps by 4 ms after ~9 h: r20)
        var last = dragHist.lastOrNull()
        if (last != null && now - (last[0].toLong() + dragHistBase) > 80L) { dragHist.clear(); last = null }
        if (last == null) dragHistBase = now
        // (updates within 6 ms of the last are the same frame: outside a frame callback the clock falls
        // back to the wall clock, and the release frame's extra update read as a -73 px/ms fling)
        if (last != null && now - (last[0].toLong() + dragHistBase) < 6L) { last[1] = w; last[2] = cxS; last[3] = cyS }
        else dragHist.addLast(floatArrayOf((now - dragHistBase).toFloat(), w, cxS, cyS))
        while (dragHist.size > 4) dragHist.removeFirst()
        if (dragHist.size >= 2) {
            val a = dragHist.first(); val z = dragHist.last(); val dt = (z[0] - a[0]).coerceAtLeast(1f)
            dragVel[0] = (z[1] - a[1]) / dt; dragVel[1] = (z[2] - a[2]) / dt; dragVel[2] = (z[3] - a[3]) / dt
            // r67 (Life): the speed the card is carried on at (bridge, pre card, close hand-off) is its LAST step's, i.e. what is on screen:
            // the 3-frame mean of a card easing off ran ~50 % faster than its last step (l2hdg: last step -47 px, mean -70: "-46 -76").
            val y = dragHist[dragHist.size - 2]; val dl = z[0] - y[0]
            if (com.omnipixel.shared.Life.on && !r66Lift && dl in 6f..30f) { dragVel[0] = (z[1] - y[1]) / dl; dragVel[1] = (z[2] - y[2]) / dl; dragVel[2] = (z[3] - y[3]) / dl }
        } else {
            // r61: the first card shown: the follow filter's next step (firstCardVel), if the card was held full a frame or two ago
            val fv = catchNext ?: if (pk == null && dragCardSince > 0L && now - dragCardSince in 5L..40L) firstCardVel(w, cxS, cyS, SW, SH) else null
            dragVel[0] = fv?.get(0) ?: 0f; dragVel[1] = fv?.get(1) ?: 0f; dragVel[2] = fv?.get(2) ?: 0f
            if (fv != null && trace()) log("trace first card v=${"%.2f".format(fv[0])},${"%.2f".format(fv[1])},${"%.2f".format(fv[2])} shift=$dragShift tgtV=$shiftTargetV")
        }
        bridgeBack = false; bridgeRun = 0
        // r59: under closeLock: the bridge (close thread, holding it) read the new card's width with the previous card's time and
        // carried it on a whole frame too far (s17 tif2 pick-up: bridge 885 px over a real 924 then 877: "-89 -8"). A/B: r58tick.
        if (r58Tick) { dragLastT = now; dragLast[1] = w; dragLast[2] = cxS; dragLast[3] = cyS }
        else synchronized(closeLock) { dragLastT = now; dragLast[1] = w; dragLast[2] = cxS; dragLast[3] = cyS }
        if (trace()) log("trace dragcard +${now % 100000} w=${w.toInt()} cx=${cxS.toInt()} cy=${cyS.toInt()} v=${"%.2f".format(dragVel[0])}${if (pk != null) " pickup" else ""}")
    }
    /**
     * Direct leash updates (drag and close): while Pixel builds a frame, the app leash's matrix, crop, radius and alpha
     * are taken out of Pixel's transaction (which is applied with the launcher's next drawn frame, and waits whenever
     * that frame's buffer is latched late, e.g. as the blurs start at release: the card froze for 2-3 frames) and sent
     * in a transaction of our own as soon as the frame is built. debug.omnipixel.motion=nodirect: Pixel's path (A/B).
     */
    private class Direct { var matrix: android.graphics.Matrix? = null; var crop: android.graphics.Rect? = null
        var radius: Float? = null; var alpha: Float? = null; var frame: PillFrame? = null }
    private val pending = java.util.LinkedHashMap<android.view.SurfaceControl, Direct>()
    private var redirecting = 0
    private fun directOn(): Boolean { trace(); return !noDirect }
    /** Captures one leash property into the direct transaction instead of Pixel's ([set]); false: not redirected. */
    private fun redirect(p: XC_MethodHook.MethodHookParam, set: (Direct) -> Unit): Boolean {
        if (redirecting <= 0 || !Motion.appMotion) return false
        val sf = XposedHelpers.getObjectField(p.thisObject, "mSurface") as? android.view.SurfaceControl ?: return false
        // The back gesture moves the home's own task in the same transaction: that one stays Pixel's.
        if (closeFrame != null && isHomeSurface(sf)) return false
        val d = pending.getOrPut(sf) { Direct() }
        set(d)
        // The close's own frame tick needs the app's leash (and its last alpha) for frames Pixel skips.
        closeFrame?.let { cf -> closeTraj[cf.leash]?.let { t -> t.leash = sf; d.alpha?.let { a -> t.alpha = a } } }
        p.result = p.thisObject
        return true
    }
    private var closeFlushedAt = -1L
    private fun flushDirect() {
        if (pending.isEmpty()) return
        android.os.Trace.beginSection("OmniPixel flush")
        try { flushDirect0() } finally { android.os.Trace.endSection() }
    }
    private fun flushDirect0() {
        val t = android.view.SurfaceControl.Transaction()
        stamp(t, desiredNsForMainFrame())
        for ((sc, d) in pending) {
            if (!sc.isValid) continue
            if (closeFrame == null && d.matrix != null) dragLeash = sc
            d.matrix?.let { XposedHelpers.callMethod(t, "setMatrix", sc, it, FloatArray(9)) }
            d.crop?.let { XposedHelpers.callMethod(t, "setWindowCrop", sc, it) }
            d.radius?.let { XposedHelpers.callMethod(t, "setCornerRadius", sc, it) }
            d.alpha?.let { t.setAlpha(sc, it) }
            d.frame?.let { f -> runCatching { applyRim(t, sc, f); applyIconFace(t, sc, f) }.onFailure { if (!loggedRim) { loggedRim = true; log("rim: $it") } } }
        }
        pending.clear()
        t.apply()
    }

    /**
     * One close frame at vsync time [now]: the pill's geometry from the measured curve, plus the home's blur and the
     * neighbours' push. Run from Pixel's onUpdate and from our own frame tick (whichever comes first in a frame; the
     * other reuses it), so the close moves every frame even when Pixel's springs skip one (traced on the 7a: no
     * onUpdate at all for a frame right after release, and again mid-close).
     */
    private fun closeStep(o: Any, now: Long): PillFrame? {
        // ColorOS close: drive size and position from the measured curve (OppoMotion.close),
        // starting where this card's width sits on it, instead of Pixel's springs.
        val st = closeTraj.getOrPut(o) {
            val sr = XposedHelpers.getObjectField(o, "mStartRect") as android.graphics.RectF
            // The clock starts one frame back: the first close frame is one step on from the drag's last frame
            // (starting at 0 showed the drag's last size again: a frozen frame at every release).
            // A release bridge frame (bridgeFrame) may already have shown this vsync's card: then start from it (el 0).
            val dl = dragLastT
            // r59: the close thread's vsync callback reads closeStartedAt without the lock and then needs tickAnim: set it first,
            // else the watch saw "close started", found no animation (tickAnim still null or the previous close's), drew nothing
            // for that vsync and switched itself off (s17 tif2: the release vsync after the bridge showed only the pre card, the
            // tick's first frame came a vsync later and repeated it: "-49 -8 -60"). A/B: r58tick.
            if (!r58Tick && directOn() && !noThread && tickAnim?.get() !== o) tickAnim = java.lang.ref.WeakReference(o)
            val full = !r58Tick && !cardShown() && gap == null && android.os.SystemClock.uptimeMillis() - backLastT > 400L
            closeStartedAt = android.os.SystemClock.uptimeMillis()
            gap = null
            Traj(if (cardBase(now, dl)) dl else now - frameStepMs().toLong(), 0f, 0f, sr.centerX(), sr.centerY()).also { it.fromFull = full }
        }
        if (st.stepAt >= now) return st.frame
        st.stepAt = now
        android.os.Trace.beginSection("OmniPixel closeStep")
        try { return closeStep0(o, st, now) } finally { android.os.Trace.endSection() }
    }
    private fun closeStep0(o: Any, st: Traj, now: Long): PillFrame? {
        val pm = com.omnipixel.shared.PillMotion
        // r66y (Life, relaxed): the close's clock eases from 1x at the lift to 1 / closeScale (~0.82x) within ~50 ms: the same
        // path, unhurried (release -> settled ~450-550 ms even for a hard flick), with no brake at the hand-off.
        val el = com.omnipixel.shared.Life.closeEl((now - st.t0).toFloat())
        val dm = android.content.res.Resources.getSystem().displayMetrics
        val SW = dm.widthPixels.toFloat().coerceAtLeast(1f); val SH = dm.heightPixels.toFloat().coerceAtLeast(1f)
        val target = XposedHelpers.getObjectField(o, "mTargetRect") as android.graphics.RectF
        val start0 = XposedHelpers.getObjectField(o, "mStartRect") as android.graphics.RectF
        // The home icon this lands on: its drawable becomes the pill's face, its tile sets the end size.
        if (!st.iconTried) {
            st.iconTried = true
            mainHandler.removeCallbacks(prepareFaceLater); closeSeenAt = android.os.SystemClock.uptimeMillis()
            val pf = preparedFace
            if (pf != null && kotlin.math.abs(pf.first.centerX() - target.centerX()) < target.width() / 2f &&
                kotlin.math.abs(pf.first.centerY() - target.centerY()) < target.height() / 2f && pf.second.sc?.isValid == true) {
                st.icon = pf.second; preparedFace = null
            } else {
                // r56f (stress chains s15/st: a hidden "OmniPixel pill icon" layer was left over after 8 of 12 chains): a face
                // prepared for another target, or prepared after a short open had already closed, is dropped here, and a pending
                // prepare is cancelled (it would make a face for an app that is no longer open).
                mainHandler.removeCallbacks(prepareFaceLater)
                if (pf != null) { preparedFace = null; pf.second.sc?.let { sc -> if (faces.values.none { it === sc }) runCatching { val t = android.view.SurfaceControl.Transaction(); if (sc.isValid) t.reparent(sc, null); t.apply(); sc.release() } } }
                if (trace()) log("trace face not prepared: pf=${pf?.first} valid=${pf?.second?.sc?.isValid} target=$target last=$lastOpenIcon")
                // r63b (s21/tbk a4, a13: back-release holds): this ran inside the main thread's first closeStep, i.e. under closeLock,
                // and took 7-11 ms (home icon search, wallpaper colours): the close thread's bridge / first tick waited for the lock
                // (7.7 ms) and missed the release vsync's commit ("-44 0 -84"). The face is made on its own thread anyway and is needed
                // only at the tile turn (~150 ms on), so the lookup now runs on the main thread right after this step, off the lock.
                // A/B: debug.omnipixel.motion=r62icon.
                if (r62Icon) {
                    val n0 = System.nanoTime()
                    closeIcon(target) { st.icon = it }
                    if (trace()) log("trace closeIcon on ${Thread.currentThread().name}: ${(System.nanoTime() - n0) / 1000} us")
                } else {
                    val tg = android.graphics.RectF(target)
                    mainHandler.post {
                        val n0 = System.nanoTime()
                        if (st.icon == null && !st.ended) closeIcon(tg) { st.icon = it }
                        if (trace()) log("trace closeIcon later: ${(System.nanoTime() - n0) / 1000} us")
                    }
                }
            }
        }
        val ic = st.icon
        val tile = target.width() * (ic?.tileFrac ?: 0.905f)
        // Continue exactly from the drag's pill: the last frame-aligned drag card when there is one (what is on
        // screen), else Pixel's start rect (width, squat height).
        val freshDrag = st.tau0 == null && now - dragLastT < 50L && dragLast[1] > 1f
        if (freshDrag) { st.cx = dragLast[2]; st.cy = dragLast[3] }
        // r59: no card was ever on screen (cold first gesture after a launcher restart, or a flick that lifted before Pixel built a card
        // in a frame): the app is still full screen, so the close starts there, not at Pixel's start rect (s17 cold1/cold2: a -127 px
        // jump at the lift). A/B: r58tick.
        else if (st.fromFull && st.tau0 == null) { st.cx = SW / 2f; st.cy = SH / 2f }
        val w0 = if (freshDrag) dragLast[1] else if (st.fromFull) SW else start0.width() * pm.narrow(start0.width() / SW)
        val hS0 = w0 * pm.dragAspect(SW, SH)
        val tau0 = st.tau0 ?: pm.closeTau0(w0, SW, tile).also {
            st.tau0 = it; st.a0 = hS0 / w0
            if (trace()) log("trace handoff from ${if (freshDrag) "drag" else "start"} w0=${w0.toInt()} pixelStart=${start0.width().toInt()} face=${if (ic != null) "prepared" else "pending"}")
            // No drag before it (back gesture): the blur comes in over the first frames instead (k0 < 0 marks it).
            st.blurK0 = if (homeBlurR > 0) homeBlurK else -1f
            st.zoomK0 = if (homeBlurR > 0) homeZoomZ else -1f
            st.backA = bridgeBack
            // r71 (Session 29): the hand-off blend's start (see below): the last card on screen, its time and its speed (px/ms).
            st.hb = if (com.omnipixel.shared.Life.on && !r70Ho && freshDrag && !bridgeBack && hbMs > 0f && w0 > 1f)
                floatArrayOf(w0, hS0, st.cx, st.cy, dragVel[0], dragVel[0] * hS0 / w0, dragVel[1], dragVel[2]) else null
            st.hbT = dragLastT
            // Hand-off: start at the dragged card's own speed (size and position), easing into
            // the curve's over ~30 ms, instead of the curve's speed from a standstill or a jump.
            val fresh = now - dragLastT < 50L
            val cw = (pm.closeWidth(it + 4f, SW, tile) - pm.closeWidth(it, SW, tile)) / 4f
            val c0 = pm.closeCentre(it); val c1 = pm.closeCentre(it + 4f)
            val cprog = ((c1 - c0) / (1f - c0).coerceAtLeast(0.01f)) / 4f
            // Bounded: never more than the curve's own speed again (a noisy last drag frame
            // must not fling the pill past its path).
            fun lim(d: Float, ref: Float) = d.coerceIn(-maxOf(kotlin.math.abs(ref), 0.5f), maxOf(kotlin.math.abs(ref), 0.5f))
            val vx = (target.centerX() - st.cx) * cprog; val vy = (target.centerY() - st.cy) * cprog
            // Time-warp, not an offset: the close's clock runs (1 + k) times as fast at first, k
            // easing to 0, so the pill leaves at the card's speed and simply arrives a little sooner
            // (an offset that had to be given back made the pill shrink, grow again, then shrink).
            // No swipe-up drag to carry on from (back gesture, back key): ease in from half the curve's speed. The back
            // swipe's own card moves ~16-24 px/frame; starting at the curve's full -56..-72 was a visible kick (r10).
            if (r54Close) {
                st.dvw = if (fresh && cw < -0.1f && dragVel[0] < 0f) (dragVel[0] / cw - 1f).coerceIn(-0.6f, 1.2f) else if (!fresh) -0.5f else 0f
                st.dvx = if (fresh) (dragVel[1] - vx).coerceIn(-6f, 6f) else 0f
                st.dvy = if (fresh) (dragVel[2] - vy).coerceIn(-6f, 6f) else 0f
            } else {
                // r55 (owner: "not dynamic at all"): the close's clock starts at the card's own speed at the lift, over a wide
                // range (0 = the card was still: it pulls away from rest; ~4x = a hard flick), and relaxes onto the curve's own
                // speed like a critically damped spring (w0 = sqrt(260): the research recipe's close stiffness). r54's warp was
                // clamped to 0.4..2.2x and gone in ~45 ms, so every close took about the same time and slow or hard lifts got a
                // speed step. Size and centre stay on this one clock (one arc). The time a hard flick gains is used up before the
                // tile turn, so the landing (hover, blur clearing) plays at its own pace.
                val r = if (fresh && cw < -0.1f) (dragVel[0] / cw).coerceAtLeast(0f) else if (!fresh) 0.5f else 1f
                // (r55d: the card's own speed is kept exactly at the lift (continuity); only the speed it is carried at is capped)
                st.r0 = if (r55cRate) adjustRate(r) else r.coerceIn(0f, 4.5f)
                // The finger's fling (swipe-up only, not a back): the card trails the finger (drag follow) and a hard flick is often
                // picked up only a frame or two before the lift (s14 n_hard: one card, dragV 0), so the card's speed undersells it.
                // The clock then catches up with the finger's rate within ~20 ms from the card's own speed (no step at the lift).
                val fv = closeFlingV
                val rf = if (fv != null && cw < -0.1f && android.os.SystemClock.uptimeMillis() - closeFlingAt < 150L && now - backLastT > 300L)
                    FLING_K * maxOf(-fv.y, 0f) * (w0 / SW) / -cw else 0f
                // r55d (owner: "snaps home too quick when i hard swipe"): the carried rate eases to at most ~1.8x the curve (was 4.5x:
                // a hard flick reached the tile ~78 ms after the lift at ~200 px a frame); a faster card is braked onto it in ~20 ms.
                // r67 (Life): a flick that never showed a drag card (st.fromFull) leaves at the curve's own pace when the finger was moving,
                // not at the back gesture's half pace (s25/a3 d2dg crept off at -12 px a frame).
                if (st.fromFull && com.omnipixel.shared.Life.on && !r66Lift && rf > 0f) st.r0 = maxOf(st.r0, minOf(1f, rf))
                st.rb = if (r55cRate) maxOf(st.r0, adjustRate(rf)) else boostCap(maxOf(st.r0, rf))
                // r66y (Life): a fast finger adds a little more pace than a medium one, not a lot more (saturating)
                st.rb = com.omnipixel.shared.Life.rate(st.rb)
                val gainMax = ((if (r55cRate) 0.7f else 0.45f) * (PATH_END_TAU - it)).coerceAtLeast(0f)
                // (slower lifts relax more slowly too: a card let go of gently drifts before it is pulled home; T 62 -> 124 ms at
                // a quarter of the curve's speed. Hard flicks: at least 30 ms of throw before the brake, 12 braked ~200 -> 10 px per
                // frame within 4 frames in a simulation.)
                st.warpT = if (st.rb > 1f) minOf(CLOSE_SPRING_T, gainMax / (2f * (st.rb - 1f)).coerceAtLeast(1e-3f)).coerceAtLeast(if (r55cRate) 30f else 50f)
                    else CLOSE_SPRING_T / kotlin.math.sqrt(st.r0.coerceAtLeast(0.25f)) *
                        // r69 (s27/tr t11, j1 n21/n23/n33: a finger easing off before the lift left the card at ~0.8 of the curve's pace;
                        // the close then sped back up onto the curve: "-72 -56 -64 -58"): under Life a slow-ish lift (r0 0.5..1) relaxes
                        // onto the curve over twice the time, so its speed keeps falling instead of rising again. A/B: r68slow (r68lift).
                        (if (com.omnipixel.shared.Life.on && !r68Slow && fresh && st.r0 in 0.5f..0.999f) SLOW_LIFT_K else 1f)
                // The centre carries the finger's momentum on top of the path (same spring: offset dv t e^(-t/T)): the path's own
                // speed at the lift is the curve's times r0.
                val cp0 = closeCentreProg(it, it, SW, tile, target); val cp1 = closeCentreProg(it + 4f, it, SW, tile, target)
                val pv = (cp1 - cp0) / 4f * st.r0
                st.dvx = if (fresh) softCap(dragVel[1] - (target.centerX() - st.cx) * pv, 3f, 8f) else 0f
                st.dvy = if (fresh) softCap(dragVel[2] - (target.centerY() - st.cy) * pv, 3f, 8f) else 0f
                // r65 (owner: "the icon should be flung with your finger rather than shrinking down into the app icon"): a swipe home's
                // centre leaves at the card's / finger's own velocity (the larger of the card's and FLING_SHARE x the finger's, per axis)
                // and is pulled to the slot by its own spring, ahead of the size (see the centre below). A/B: r64close.
                st.fling = !r64Close && fresh && !bridgeBack && now - backLastT > 300L
                if (st.fling) {
                    val fv = closeFlingV?.takeIf { android.os.SystemClock.uptimeMillis() - closeFlingAt < 150L }
                    fun pick(card: Float, finger: Float?): Float { val f = (finger ?: 0f) * FLING_SHARE; return if (kotlin.math.abs(f) > kotlin.math.abs(card)) f else card }
                    st.fvx = softCap(pick(dragVel[1], fv?.x), 5f, 10f); st.fvy = softCap(pick(dragVel[2], fv?.y), 5f, 10f)
                    // r66y (Life): the thrown centre's speed squashed (Vs tanh(v / Vs)): momentum grows less and less with the finger
                    floatArrayOf(st.fvx, st.fvy).also { com.omnipixel.shared.Life.flingV(it); st.fvx = it[0]; st.fvy = it[1] }
                    // (Apple: momentum earns the overshoot: a gentle release docks with ~60 % of the pulse, a flick with all of it)
                    st.landAmp = 0.6f + 0.4f * (kotlin.math.hypot(st.fvx, st.fvy) / 2.5f).coerceIn(0f, 1f)
                    if (trace()) log("trace fling v=${"%.2f".format(st.fvx)},${"%.2f".format(st.fvy)} card=${"%.2f".format(dragVel[1])},${"%.2f".format(dragVel[2])} finger=${fv?.x},${fv?.y}")
                }
                // r58 (hard flicks): Pixel often builds only one drag card before a hard flick's lift (s17 thd1: dragV 0), and the curve
                // above 0.90 wide is slow (-2 px/ms): the card sat nearly still for ~4 frames after the finger had gone, then rushed to
                // -9 px/ms through the curve's own acceleration (video -24 0 -8 -21 -31 -37 -52 -76 -93 ...: float, then snap). When
                // the throw (finger fling, or the card's own speed) is faster than the curve's top speed, the card now leaves at the
                // throw's speed (reached from the card's own in ~20 ms) and slows evenly onto the curve at its fastest point, where the
                // clock is back at 1x: speed falls monotonically from the lift, and the tile arrives about as soon as before.
                // A/B: debug.omnipixel.motion=r57throw.
                st.throwTau = null
                if (!r57Throw && (fresh || rf > 0f) && cw < -0.1f) runCatching {
                    var tauP = it; var sp = 0f
                    var tt = it
                    while (tt < 150f) { val s = (pm.closeWidth(tt, SW, tile) - pm.closeWidth(tt + 2f, SW, tile)) / 2f; if (s > sp) { sp = s; tauP = tt }; tt += 2f }
                    val card0 = if (fresh) maxOf(-dragVel[0], 0f) else 0f
                    val vf = maxOf(rf * -cw, card0)
                    val v0 = com.omnipixel.shared.Life.throwV(if (vf <= THROW_V) vf else THROW_V + (THROW_VMAX - THROW_V) * (1f - kotlin.math.exp(-(vf - THROW_V) / (THROW_VMAX - THROW_V))), sp)
                    // r69 (Session 27, s27/tr: medium flicks lifted at tau ~47-54 with the card at 7.6-9.8 px/ms, the curve's peak 6.5 at
                    // tau ~70): the throw braked the card onto the curve's peak within 16 ms: "-108 -106 -72", "-84 -84 -64" (a 20-35 px a frame
                    // drop right after the lift). Now the throw leaves at the card's own speed (or the throw's, whichever is faster), holds it a
                    // little and eases onto the curve's own speed over at least [THROW_JOIN_MS] (smoothstep: no kink at either end), past the
                    // curve's peak if need be. A/B: r68throw.
                    val join69 = com.omnipixel.shared.Life.on && !r68Throw
                    if (v0 > sp * 1.08f && (tauP - it > 12f || (join69 && card0 > sp * 1.08f))) {
                        // r58e: a card that reads still at a hard flick's lift was still only because Pixel had built no moving card yet
                        // (s17/r58d cold1/cold2: "-24 0 0 -28 -68": from 0 the first frame barely moved): start at least half way to the throw.
                        val card0 = maxOf(card0, THROW_START * v0)
                        val arr = FloatArray(400); var tau = it; var e = 0
                        val vS = maxOf(v0, card0); val dJ = maxOf(THROW_JOIN_MS, tauP - it)
                        while (e < arr.size) {
                            arr[e] = tau
                            val c = ((pm.closeWidth(tau, SW, tile) - pm.closeWidth(tau + 1f, SW, tile))).coerceAtLeast(0.3f)
                            val s = if (join69) {
                                if (e >= dJ) break
                                val x = (e / dJ).coerceIn(0f, 1f)
                                c + (vS - c) * (1f - x * x * (3f - 2f * x)) - maxOf(0f, v0 - card0) * kotlin.math.exp(-e / throwCatchMs())
                            } else {
                                if (tau >= tauP) break
                                val target0 = v0 + (sp - v0) * ((tau - it) / (tauP - it)).coerceIn(0f, 1f)
                                target0 - (v0 - card0) * kotlin.math.exp(-e / throwCatchMs())
                            }
                            tau += (s / c).coerceIn(0f, 8f); e++
                        }
                        if (e in 2 until arr.size) { st.throwTau = arr.copyOf(e + 1); st.rb = 1f; st.r0 = 1f }
                    }
                    if (trace()) log("trace throw v0=${"%.2f".format(v0)} vf=${"%.2f".format(vf)} card=${"%.2f".format(card0)} curvePeak=${"%.2f".format(sp)}@${tauP.toInt()} join=${st.throwTau?.size?.minus(1)}ms")
                }.onFailure { log("throw: $it") }
            }
            if (trace()) log("trace handoff tau0=$it dragV=${dragVel.joinToString { "%.2f".format(it) }} curveVw=${"%.2f".format(cw)} dv=${"%.2f".format(st.dvw)},${"%.2f".format(st.dvx)},${"%.2f".format(st.dvy)} r0=${"%.2f".format(st.r0)} rb=${"%.2f".format(st.rb)} fling=${closeFlingV?.y} T=${"%.0f".format(st.warpT)} fresh=$fresh")
        }
        val tau = tauAt(st, el, tau0)
        st.tau = tau
        val u = (tau / pm.CLOSE_END_TAU).coerceIn(0f, 1f)
        val wD = pm.closeWidth(tau, SW, tile)
        // r71: the monotone flight (see monoHull), worked out once at the hand-off.
        if (!st.hullTried) { st.hullTried = true
            st.hull = if (com.omnipixel.shared.Life.mono() && !r70Ho && !st.backA) runCatching { monoHull(st, tau0, SW, tile) }.onFailure { log("hull: $it") }.getOrNull() else null
            if (trace()) log("trace hull ${st.hull?.let { h -> "n=${h.size} min=${"%.2f".format(h.minOrNull() ?: 1f)}" } ?: "off"}") }
        return closeStep1(o, st, now, el, tau, tau0, u, wD, SW, SH, target, ic, tile)
    }
    /** The close's clock: curve ms (tau) at the close's (relaxed) ms [el] from its start (r55 / r58 throw / r62e / r69). */
    private fun tauAt(st: Traj, el: Float, tau0: Float): Float {
        val thr = st.throwTau
        return if (thr != null) {
            // r62e (owner: a hard flick "snaps home too quick"; s20 traces: a card let go ~0.9 wide reached the tile 167 ms after the
            // lift, ~185 ms after leaving full, vs ~220 for an ICE-matched flick and ~240 for ICE's own): a throw from near full size
            // runs its clock down to [hardSlow] mid-flight (rate 1 - (1 - hardSlow) 4x(1 - x), x = el / HARD_SLOW_MS: 1x at the lift, so no
            // dip there, and 1x again by the turn; adds (1 - hardSlow) x 120 ms; the landing hover is untouched). A/B: debug.omnipixel.motion=hs100 (off), hs<pct>.
            val elR = el.toFloat().coerceAtLeast(0f)
            val e = if (tau0 < 30f && hardSlow < 0.999f) { val x = (elR / HARD_SLOW_MS).coerceIn(0f, 1f)
                elR - (1f - hardSlow) * HARD_SLOW_MS * (2f * x * x - 4f * x * x * x / 3f) } else elR
            val n = thr.size - 1
            if (e >= n) thr[n] + (e - n) else { val i = e.toInt(); thr[i] + (thr[minOf(i + 1, n)] - thr[i]) * (e - i) }
        } else if (r54Close) tau0 + el + st.dvw * 45f * (1f - kotlin.math.exp(-el / 45f))
            // (a lift slower than the curve: first-order, so the card pulls away at once; the critically damped form starts with
            // zero acceleration and sat nearly still for ~3 frames. Faster: critically damped, the throw carries on, then brakes.)
            else if (st.rb <= 1f) tau0 + el + (st.r0 - 1f) * st.warpT * (1f - kotlin.math.exp(-el / st.warpT))
            // (rate 1 + (rb - 1)(1 + t/T)e^(-t/T) - (rb - r0)e^(-t/20): r0 at the lift, up to the finger's rb in ~20 ms, then home)
            else tau0 + el + (st.rb - 1f) * (2f * st.warpT - (2f * st.warpT + el) * kotlin.math.exp(-el / st.warpT)) -
                (st.rb - st.r0) * flingCatchMs() * (1f - kotlin.math.exp(-el / flingCatchMs()))
    }
    /**
     * r71 (Session 29, traced s29/w1): the drawn tile's width per frame was not monotone in speed mid-flight. Lively: "-51 -45 -37 -26
     * -18 -9 -7 -6 -5 -6 -9 -10 -12 -14 -15" px a frame: the curve's hover plus the big tile's give-back (tau 175..262) slowed the tile
     * almost to a stop at ~0.3 of the screen and then sped it up again into the slot; coloros (its tile grown over 110 ms): "-70 -59
     * -32 -11 -18 -22 -21 ... -28". ColorOS's tile slows evenly all the way in (~3 px/ms from ~0.6 wide down to the slot). The drawn
     * width over the flight (the close's clock, curve and big tile, sampled every 4 ms of [el] from the hand-off to the landing at
     * Life.LAND_T0) is replaced, from its fastest point on, by its lower convex hull: the speed then only ever falls (never slows and
     * speeds up again), it touches the real curve where that is already slowing evenly, and the tile is only ever drawn smaller, never
     * bigger. Returns the width factor per 4 ms of el (1 = as before), or null. A/B: mono / nomono; r70ho (lively70 / coloros70) = off.
     */
    private fun monoHull(st: Traj, tau0: Float, SW: Float, tile: Float): FloatArray? {
        val pm = com.omnipixel.shared.PillMotion
        val n = 220; val F = FloatArray(n); var last = n
        val rr = if (st.throwTau != null) 1.5f else st.r0
        for (i in 0 until n) { val e = i * 4f; val t = tauAt(st, e, tau0)
            F[i] = pm.closeWidth(t, SW, tile) * com.omnipixel.shared.Life.bigTileK(t, e, rr)
            if (t >= com.omnipixel.shared.Life.LAND_T0) { last = i + 1; break } }
        if (last < 10) return null
        // (from the fastest point in the first 120 ms: before it the card may still be catching up with the finger's throw)
        var ip = 0; var best = -1f
        for (i in 1 until minOf(last - 1, 31)) { val s = F[i - 1] - F[i + 1]; if (s > best) { best = s; ip = i } }
        val hx = IntArray(last); var m = 0
        for (i in ip until last) {
            while (m >= 2) { val a = hx[m - 2]; val b = hx[m - 1]
                val cr = (b - a).toFloat() * (F[i] - F[a]) - (F[b] - F[a]) * (i - a).toFloat()
                if (cr <= 0f) m-- else break }
            hx[m++] = i }
        val R = FloatArray(last) { 1f }
        for (j in 0 until m - 1) { val a = hx[j]; val b = hx[j + 1]
            for (i in a..b) { val h = F[a] + (F[b] - F[a]) * (i - a) / (b - a).toFloat(); R[i] = (h / F[i].coerceAtLeast(1f)).coerceIn(0.5f, 1f) } }
        return R
    }
    private fun closeStep1(o: Any, st: Traj, now: Long, el: Float, tau: Float, tau0: Float, u: Float, wD: Float, SW: Float, SH: Float,
                           target: android.graphics.RectF, ic: CloseIcon?, tile: Float): PillFrame? {
        val pm = com.omnipixel.shared.PillMotion
        // r19: Pixel's close cut short by a touch (its transition finished, the app's window gone): the face shows at once.
        // r70 (Life coloros / ixf): ColorOS turns the app into its solid icon tile ~65..125 ms after the lift and flies home as that.
        // (a face that arrives late, mid-close, comes in over 40 ms from its arrival, never as a pop)
        if (!st.forceFace && ic != null) { if (st.faceEl < 0f) st.faceEl = el.toFloat()
            st.earlyK = maxOf(st.earlyK, minOf(com.omnipixel.shared.Life.earlyIconK(el.toFloat(), wD / SW), smooth01((el - st.faceEl) / 40f))) }
        val iconKNow = if (st.forceFace) 1f else maxOf(pm.closeIconK(tau), st.earlyK)
        // (a hold keeps it down too: the shell's finish comes after the tap; the next launch brings it back, see homeBlur)
        // r45: taps that cut the close short (< ~130 ms after the lift) bring the shell's finish with the touch itself, which
        // resets the wallpaper token: one frame of unzoomed wallpaper (r43 note, re100/op120). The wallpaper's share now leaves
        // over tau 60..140 (~10-90 ms after a flick's release, under the full blur), so only taps in the first ~60 ms can
        // still catch it zoomed. A/B: r43close (140..195).
        if (!openBlurOn) wallCapTarget = if (st.forceFace && !Motion.r43Close) 0f else if (Motion.r43Close) 1f - smooth01((tau - 140f) / 55f) else 1f - smooth01((tau - 60f) / 80f)
        // From the card's own shape into the curve's over the first ~25 ms.
        // (over ~90 ms: in 25 ms the height dropped 3x faster than the width for two frames)
        val ka = (el / 90f).coerceIn(0f, 1f)
        val asp = st.a0 + ((if (oldShape) pm.closeAspectOld(tau) else pm.closeAspect(tau)) - st.a0) * ka * ka * (3f - 2f * ka)
        val hD = wD * asp
        val c0 = pm.closeCentre(tau0)
        val tp1 = ((pm.closeCentre(tau) - c0) / (1f - c0).coerceAtLeast(0.01f)).coerceIn(0f, 1f)
        // r17: a long way to the slot (dock icon after a back gesture: ~1000 px) left half of it for after the pill had
        // turned into the icon, which then floated ~500 px down on its own over ~200 ms (s4b/dock1). For long paths the
        // centre follows the width instead (moves as the card shrinks: arrives as the width reaches the icon's, tau ~176),
        // blended in by the distance (none under 0.08 of the screen height, full from 0.25: Phone-icon flicks travel ~0.08).
        // A/B: debug.omnipixel.motion=oldpath.
        if (!st.pathSet) {
            st.pathSet = true
            dropOpenFaces()
            val d = kotlin.math.hypot(target.centerX() - st.cx, target.centerY() - st.cy) / SH
            // r54 (owner: the card shrank in place, then slid to the icon as a tile: a bend in its path and speed). The centre now
            // rides the width's own progress at every distance: one straight move, arriving as the card turns into the tile.
            // A/B: r50path (the old distance blend).
            st.pathL = if (oldPath) 0f else if (!r50Path) 1f else ((d - 0.08f) / 0.17f).coerceIn(0f, 1f).let { it * it * (3f - 2f * it) }
            st.pathW0 = pm.closeWidth(tau0, SW, tile); st.pathW1 = pm.closeWidth(PATH_END_TAU, SW, tile)
            if (trace()) log("trace path d=${"%.2f".format(d)} L=${"%.2f".format(st.pathL)}")
        }
        val tp = if (st.pathL > 0f && st.pathW0 - st.pathW1 > 1f) {
            val pw = ((st.pathW0 - wD) / (st.pathW0 - st.pathW1)).coerceIn(0f, 1f)
            tp1 + (maxOf(pw, tp1) - tp1) * st.pathL
        } else tp1
        val coast = el * kotlin.math.exp(-el / (if (r54Close) 40f else CLOSE_SPRING_T))
        // r66: x leads y on the way home (Life.arcX / arcY: a curved path; r65f = straight)
        var cx = st.cx + (target.centerX() - st.cx) * com.omnipixel.shared.Life.arcX(tp, false) + st.dvx * coast
        var cy0 = st.cy + (target.centerY() - st.cy) * com.omnipixel.shared.Life.arcY(tp, false) + st.dvy * coast
        if (st.fling) {
            // r65: the centre on its own critically damped spring on the size's clock (s = tau - tau0; flingTp ~ 1/5 of the size's
            // way to the tile, so it leads), plus the throw: the release velocity decaying in real time (v el e^(-el / flingTv)): the
            // card carries on along the finger, curves round and dives for the slot while still big; it joins the width-tied path
            // over the last third of the shrink so it lands in the slot exactly as before (the hover / landing are unchanged).
            val sP = (tau - tau0).coerceAtLeast(0f) / (flingTp * com.omnipixel.shared.Life.flingT())
            val cp = 1f - (1f + sP) * kotlin.math.exp(-sP)
            val mv = el.coerceAtLeast(0f) * kotlin.math.exp(-el.coerceAtLeast(0f) / (flingTv * com.omnipixel.shared.Life.flingT()))
            val fx = st.cx + (target.centerX() - st.cx) * com.omnipixel.shared.Life.arcX(cp, false) + st.fvx * mv
            val fy = st.cy + (target.centerY() - st.cy) * com.omnipixel.shared.Life.arcY(cp, false) + st.fvy * mv
            val g = smooth01((tp - 0.6f) / 0.4f)
            val px = st.cx + (target.centerX() - st.cx) * com.omnipixel.shared.Life.arcX(tp, false); val py = st.cy + (target.centerY() - st.cy) * com.omnipixel.shared.Life.arcY(tp, false)
            cx = fx + (px - fx) * g; cy0 = fy + (py - fy) * g
        }
        // r17: the tall pill heading for a dock icon ran off the bottom of the screen (s4c/dock2): its bottom edge stays
        // on screen (soft limit, released as it shrinks into the icon, whose own bottom is well inside).
        val cy = if (oldPath) cy0 else pm.softMin(cy0, maxOf(SH - hD / 2f - 0.01f * SH, target.centerY() + 0.03f * SH), 0.03f * SH)
        closeIconW = target.width() / SW
        st.tp = tp; st.cxNow = cx; st.cyNow = cy; st.hNow = hD
        // r30: a tap on another icon during the landing holds the home's blur AND zoom (holdK) for the next launch: the home
        // zoomed back in around the face, which stayed at the unzoomed slot and so looked shrunken and off its icon (s8e/op200,
        // re200). The face (and pill) follows that extra zoom about the screen centre, as if it were part of the home.
        val hs = if (surfZoom || oldIconZoom || Motion.r19Look || tauFadeOff) 1f else {
            val zt = Motion.closeZoomTau(tau)
            val zNoHold = if (st.zoomK0 < 0f) zt * smooth01(el / 60f) else zt + (st.zoomK0 - zt) * (1f - smooth01(el / 70f))
            val zHeld = maxOf(zNoHold, holdK(now, true))
            (1f + Motion.HOME_ZOOM * zHeld) / (1f + Motion.HOME_ZOOM * zNoHold)
        }
        val zcx = SW / 2f; val zcy = SH / 2f
        var cxF = zcx + (cx - zcx) * hs; var cyF = zcy + (cy - zcy) * hs
        // The window, squeezed whole into the card (crop -> full window, non-uniform scale).
        val sx = wD * hs / SW; val sy = hD * hs / SH
        // r28: the frosted rim from ~0.9 wide (full under 0.55, like the open's) instead of 0.65 / 0.35: the reference's card edge
        // reads as a light band through most of the flight (s6d/rim_ref1 at ~0.5 wide; ours had none until ~0.6). A/B: oldrim.
        val rimK = (if (oldRim) 1f - ((wD / SW - 0.35f) / 0.3f).coerceIn(0f, 1f).let { it * it * (3f - 2f * it) }
            else (1f - ((wD / SW - 0.55f) / 0.35f).coerceIn(0f, 1f).let { it * it * (3f - 2f * it) }) * smooth01(el / 80f)) * (1f - iconKNow)
        // Shape: the card's corners, a stadium as it narrows, the icon's own rounded square at the end.
        val sq = ((1.35f - asp) / 0.35f).coerceIn(0f, 1f).let { it * it * (3f - 2f * it) }
        val rScreen0 = pm.closeRadius(wD, hD, SW) * (1f - sq) + (ic?.radiusFrac ?: 0.3f) * wD * sq
        // r68 (Life): the flying tile stays bigger mid-flight (ColorOS); drawn size only, the clock and the path are unchanged
        val bigK = com.omnipixel.shared.Life.bigTileK(tau, el, if (st.throwTau != null) 1.5f else st.r0)
        val bigH = com.omnipixel.shared.Life.bigTileH(bigK)
        var wF = wD * hs * bigK; var hF = hD * hs * bigH
        st.hull?.let { R -> val x = el / 4f; if (x >= 0f && x < R.size - 1) { val i = x.toInt(); val k = R[i] + (R[i + 1] - R[i]) * (x - i); wF *= k; hF *= k } }
        // r70 (coloros): while the icon tile is in, a squarer tile (ColorOS h/w ~1.6 -> 1.45 -> 1.3 in flight) with the icon's own
        // corners (about the slot icon's radius, x ~1.2) instead of a stadium. Drawn shape only.
        val tAsp = com.omnipixel.shared.Life.tileAspect()
        if (tAsp > 0f && iconKNow > 0f && wF > 1f) { val a = hF / wF; if (a > tAsp) hF = wF * (a + (tAsp - a) * iconKNow) }
        val bigR = minOf(bigK, bigH)
        val rScreen = if (com.omnipixel.shared.Life.tileCorner() && iconKNow > 0f && ic != null) {
            val rT = ic.radiusFrac * minOf(wD * bigR, target.width() * 1.2f)
            rScreen0 + (minOf(rT / bigR, minOf(wD, hD) / 2f) - rScreen0) * iconKNow
        } else rScreen0
        // r71 (Session 29, the 12-20 px a frame drop two frames after a medium flick's lift): the bridge and pre card carry the last
        // drag card on at exactly its speed, then the close braked from its very first frame (the throw's join, the relaxed clock, the
        // big tile's growth): constant speed, then a step in deceleration. The drawn card now starts as that constant-speed card and
        // blends into the close over [hbMs] (smootherstep: zero 1st and 2nd derivative at the start), so speed and deceleration are
        // both continuous through the hand-off and the brake comes in over ~5 frames. A/B: r70ho (lively70 / coloros70), hb<ms>.
        st.hb?.let { b ->
            val tr = (now - st.hbT).toFloat()
            if (tr in 0f..hbMs) {
                val x = tr / hbMs; val h = 1f - x * x * x * (x * (x * 6f - 15f) + 10f)
                wF += ((b[0] + b[4] * tr).coerceAtLeast(1f) - wF) * h; hF += ((b[1] + b[5] * tr).coerceAtLeast(1f) - hF) * h
                cxF += (b[2] + b[6] * tr - cxF) * h; cyF += (b[3] + b[7] * tr - cyF) * h
            } else if (tr > hbMs) st.hb = null
        }
        // r66 (Life): the card / icon stretches along its travel with speed and relaxes as it slows; the landing icon docks
        // 1.0 -> ~1.06 -> ~0.98 -> 1.0 (the slot icon under it does the same, see below); optional tilt with sideways speed.
        var tiltDeg = 0f; var landK = 1f
        if (com.omnipixel.shared.Life.on && !st.backA) {
            // (the first close frame carries on from the drag card's stretch: no step in shape at the lift)
            if (st.life.lx.isNaN() && dragCardSince > 0L) { st.life.vx = dragStretch.vx; st.life.vy = dragStretch.vy; st.life.sm = dragStretch.sm; st.life.smT = dragStretch.smT }
            val f = st.life.step(cxF, cyF, now, SW, com.omnipixel.shared.Life.closeStretchK())
            landK = 1f + (com.omnipixel.shared.Life.landPulse(tau) - 1f) * st.landAmp
            wF *= f[0] * landK; hF *= f[1] * landK; tiltDeg = f[2]
        }
        val xf = pm.winXf(wF, hF, cxF, cyF, SW, SH, if (st.backA) pm.contentA * smooth01(el / 150f) else pm.contentA)
        if (tiltDeg != 0f) xf.m.postRotate(tiltDeg, cxF, cyF)
        val frame = PillFrame(o, xf.m,
            xf.crop, (rScreen * hs * minOf(bigK, bigH) / xf.r).coerceAtMost(minOf(xf.crop.width(), xf.crop.height()) / 2f), xf.sx, xf.sy, rimK,
            ic, iconKNow, android.graphics.RectF(cxF - wF / 2, cyF - hF / 2, cxF + wF / 2, cyF + hF / 2), rScreen * hs * minOf(bigK, bigH))
        closeHD = hD
        // r25: the landing. The face sat still in the slot for ~100 ms, was removed, and the slot icon (hidden since the early
        // end, re-shown in the same step) took ~3 frames to be drawn again: bright tile -> empty slot -> the glass icon
        // (s6d/f1 1733-1867). Reference: the tile simply is the icon. Now the slot icon is shown again once the home is
        // still (zoom and blur done by tau ~315) and the face is ~1.05x over it, and the face fades into it over 340..410. The slot fades in too (over 90 ms from tau 295, ~2 frames of draw latency): it is brighter than the
        // home behind it, and switched on at once it brightened the face for a frame.
        // A/B: debug.omnipixel.motion=oldland.
        if (!oldLand) {
            frame.faceOnBlur = st.earlyEnded
            frame.faceA = 1f - smooth01((tau - LAND_FADE_TAU) / LAND_FADE_MS)
            frame.faceBlurK = 1f - smooth01((tau - (LAND_SHOW_TAU - 50f)) / 45f)
            if (tau >= LAND_SHOW_TAU && !st.slotShown) { st.slotShown = true; mainHandler.post { st.slot?.get()?.let { v -> v.animate().cancel(); v.animate().alpha(1f).setDuration(90L).setInterpolator(null).start() } } }
        }
        // r66 (Life): the slot icon breathes with the face (same pulse), its neighbours ripple out as it docks, its label fades in after.
        if (com.omnipixel.shared.Life.on && st.earlyEnded) {
            if (tau > com.omnipixel.shared.Life.LAND_T0 && landK != st.slotK) { st.slotK = landK; val k = landK; mainHandler.post { st.slot?.get()?.let { v -> v.scaleX = k; v.scaleY = k } } }
            if (tau >= com.omnipixel.shared.Life.LAND_T0 + 15f && !st.rippled) { st.rippled = true; val tg = android.graphics.RectF(target); mainHandler.post { rippleNeighbours(tg, st.slot?.get()) } }
        }
        st.frame?.let { pf -> st.prevPill = pf.pill; st.prevAt = st.frameAt }
        st.frame = frame; st.frameAt = now
        if (st.target == null) st.target = android.graphics.RectF(target)
        if (trace()) log("trace pillc +${el.toInt()} tau=${tau.toInt()} w=${wD.toInt()} wF=${wF.toInt()} h=${hD.toInt()} cy=${cy.toInt()} iconK=${iconKNow} face=${faces.size} at=${now % 100000} cx=${cx.toInt()}")
        closeHeldK = if (oldDepth) pm.closeBlurK(tau)
            else if (st.blurK0 < 0f) (if (oldBlurFade) pm.closeBlurFadeOld(el, 1f) else pm.closeBlurFade(el, 1f)) * (el / 60f).coerceIn(0f, 1f).let { it * it * (3f - 2f * it) }
            else if (oldBlurFade) pm.closeBlurFadeOld(el, st.blurK0)
            else pm.closeBlurFade(el, st.blurK0)
        // r22: blur keyed to tau (the icon turn), not to ms after release (r20's fade cleared ~50 ms before the icon turned).
        if (!oldDepth && !oldBlurFade && !Motion.r19Look && !tauFadeOff) {
            // r51: past the tile turn the close's k is the blur's opacity (cross-fade, Motion.closeBlurA); A/B r50blur.
            val bt = if (Motion.r50Blur || Motion.r43Close || Motion.oldBlurTail) Motion.closeBlurTau(tau) else Motion.closeBlurA(tau)
            closeHeldK = if (st.blurK0 < 0f) bt * smooth01(el / 60f)
                else if (st.blurK0 >= 1f) bt
                else minOf(bt, st.blurK0 + (1f - st.blurK0) * smooth01(el / 70f))
        }
        // r20: a tap on an icon during the close holds the home blur for the launch that follows.
        closeHeldK = maxOf(closeHeldK, holdK(now))
        st.blurK = closeHeldK
        // r19: one shared home blur: a launch that started while this close's face still flies keeps its own blur.
        // r20: the home zooms back out from where the drag left it (reference: 1.3 -> 1.0 by ~+185 ms); a back gesture zooms in first.
        val zk0 = if (Motion.r19Look || tauFadeOff) maxOf(if (st.zoomK0 < 0f) Motion.closeHomeZoom(el) * smooth01(el / 60f) else st.zoomK0 * Motion.closeHomeZoom(el), holdK(now, true))
            else {
                // r22: from the release's zoom onto the tau curve over ~70 ms (a back gesture zooms in first).
                val zt = Motion.closeZoomTau(tau)
                maxOf(if (st.zoomK0 < 0f) zt * smooth01(el / 60f) else zt + (st.zoomK0 - zt) * (1f - smooth01(el / 70f)), holdK(now, true))
            }
        // r66 (Life): the home's zoom springs back with a little give (dips just under its rest size and returns)
        val zk = if (com.omnipixel.shared.Life.on && holdK(now, true) <= 0f) zk0 + com.omnipixel.shared.Life.zoomGive(tau) else zk0
        val cFade = tau >= 150f && !oldDepth && !oldBlurFade && !Motion.r19Look && !tauFadeOff && !Motion.r43Close && !Motion.oldBlurTail
        if (st.earlyEnded && openBlurOn) homeBlur(maxOf(closeHeldK, openBlurK), stepDesiredNs, maxOf(zk, openZoomK), cFade && closeHeldK >= openBlurK) else { openBlurOn = false; homeBlur(closeHeldK, stepDesiredNs, zk, cFade) }
        // Squish the icons around the pill as it comes in; they settle as it lands.
        val big = 1f - ((wD / SW - 0.45f) / 0.25f).coerceIn(0f, 1f).let { it * it * (3f - 2f * it) }
        // (sqrt(1 - tp) had an infinite slope at the end: the neighbours snapped home)
        val pushRect = android.graphics.RectF(cx - wD / 2, cy - hD / 2, cx + wD / 2, cy + hD / 2)
        val pushK = big * (1f - tp).coerceIn(0f, 1f).let { it * it * (3f - 2f * it) }
        onMain { pushIcons(pushRect, pushK); if (tp >= 1f) resetIcons() }
        // r19 (parallel animations): once the app has turned into its icon face, Pixel's close (and with it the recents
        // transition, which swallowed every touch until it ended ~360 ms after release) is ended right away; the face flies
        // the rest of the way on its own (close thread), with the home icon it lands on hidden until it arrives. A tap on
        // the home now works while the icon is still landing: the next app opens alongside. A/B: debug.omnipixel.motion=noearly.
        if (!st.earlyEnded && !noEarly && !st.ended && iconKNow >= 1f && tau < pm.CLOSE_END_TAU - 20f && ic?.sc != null && faces.containsValue(ic.sc)) {
            st.earlyEnded = true; flyingClose = true; earlyEndAt = android.os.SystemClock.uptimeMillis()
            if (trace()) log("trace early end tau=${tau.toInt()} el=${el.toInt()}")
            hideSlot(st, target)
            mainHandler.post { runCatching { if (!(XposedHelpers.callMethod(o, "isEnded") as Boolean)) XposedHelpers.callMethod(o, "end") }.onFailure { log("early end: $it") } }
        }
        if (tau >= pm.CLOSE_END_TAU && !st.ended) {
            st.ended = true; flyingClose = false; wallCapTarget = 1f
            if (com.omnipixel.shared.Life.screenCol()) mainHandler.post { mainHandler.removeCallbacks(screenSample); mainHandler.postDelayed(screenSample, 900L) }
            if (eWake) { mainHandler.removeCallbacks(eWakeEnd); mainHandler.postDelayed(eWakeEnd, 250L + LAND_TAIL) }
            android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({ synchronized(rims) { rims.keys.toList() }.forEach { removeRim(it) }; faces.keys.toList().forEach { removeIconFace(it) }; st.slot?.get()?.let { v -> v.alpha = 1f; if (st.slotK != 1f) settleSlot(v); labelIn(v) } }, if (oldLand) 60L else 60L + LAND_TAIL)
            android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
                runCatching { if (!(XposedHelpers.callMethod(o, "isEnded") as Boolean)) XposedHelpers.callMethod(o, "end") }
            }, 24L)
        }
        lastCloseFrame = now
        return frame
    }

    /**
     * Our own per-frame driver for the close (see closeStep), on a thread of its own with its own Choreographer: the
     * launcher's main thread skips whole frames now and then (traced on the 7a, untraced runs: no frame at +33/+44 ms
     * after release, then a 2-frame jump), and the pill must not stall with it. For each vsync, whichever of this
     * tick and Pixel's onUpdate comes first applies the frame (closeLock, Traj.appliedAt); never an older one.
     */
    /** r19: hides the home icon the close lands on (the face flies in on its own) until the close ends (or 900 ms). */
    @Volatile private var anySlot = false
    @Volatile private var blackOk = false
    private fun hideSlot(st: Traj, target: android.graphics.RectF) {
        val tgt = android.graphics.RectF(target)
        mainHandler.post {
            runCatching {
                fun d2(v: android.view.View): Float { val loc = IntArray(2); v.getLocationOnScreen(loc)
                    val dx = loc[0] - v.translationX + v.width / 2f - tgt.centerX(); val dy = loc[1] - v.translationY + v.height / 2f - tgt.centerY(); return dx * dx + dy * dy }
                // r56: only the icon the face really lands on. With no icon at the target (app not on this home page, drawer-only,
                // in a folder: Pixel lands on a fallback rect) the NEAREST icon anywhere was hidden for up to 900 ms: a
                // neighbour or dock icon blinked out while the face landed elsewhere. A/B: debug.omnipixel.motion=anyslot.
                homeIcons().minByOrNull { d2(it) }
                    ?.takeIf { v -> anySlot || d2(v) <= (0.6f * maxOf(v.width, v.height, 1)).let { it * it } }
                    ?.let { v -> v.alpha = 0f; st.slot = java.lang.ref.WeakReference(v)
                        // r66 (Life): the label comes back after the icon has docked (labelIn), not with it
                        if (com.omnipixel.shared.Life.on && setLabelAlpha(v, 0f)) mainHandler.postDelayed({ setLabelAlpha(v, 1f) }, 1100L) }
                    ?: run { if (trace()) log("trace hide slot: no icon at the target ${tgt.toShortString()}") }
            }.onFailure { log("hide slot: $it") }
            mainHandler.postDelayed({ st.slot?.get()?.let { v -> v.alpha = 1f; if (v.scaleX != 1f && st.slotK != 1f) { v.scaleX = 1f; v.scaleY = 1f } } }, 900L)
        }
    }
    private val closeLock = Any()
    @Volatile private var tickAnim: java.lang.ref.WeakReference<Any>? = null
    private val tickScheduled = java.util.concurrent.atomic.AtomicBoolean(false)
    private val closeHandler: android.os.Handler by lazy {
        val t = android.os.HandlerThread("OmniPixel close"); t.start()
        android.os.Handler(t.looper).also { h -> h.post { runCatching { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_DISPLAY) }.onFailure { log("close thread priority: $it") } } }
    }
    private val mainHandler by lazy { android.os.Handler(android.os.Looper.getMainLooper()) }
    /**
     * Present-time pacing: every pill transaction (drag, close, home blur) asks to be shown at its frame's expected
     * present time (frame time + this offset, from Choreographer's FrameData), so the geometry for frame time T is on
     * screen at T + offset, every frame. Applied "as soon as possible", each one raced SurfaceFlinger's commit (as
     * early as ~4 ms after the app vsync): the release frame's apply missed it (a held vsync), and two later ones
     * merged into one commit (a 2-frame jump). A/B: debug.omnipixel.motion=nodesired.
     */
    @Volatile private var presentOffsetNs = 0L
    @Volatile private var offsetProbeAt = 0L
    /** The present time the close step being computed is for (0: as soon as possible); set under closeLock. */
    private var stepDesiredNs = 0L
    /**
     * The present time asked for: half a vsync before the frame's expected present. SurfaceFlinger latches a timed
     * transaction once its own frame's expected present reaches it; asking for exactly the expected present sat on that
     * edge (+-0.1 ms vsync prediction jitter) and now and then waited a vsync, then merged with the next (r7: a hold,
     * then a 2-frame jump, about once per close).
     */
    private fun recordOffset(fd: android.view.Choreographer.FrameData): Long {
        val present = fd.preferredFrameTimeline.expectedPresentationTimeNanos - frameIntervalNs() / 2
        val off = present - fd.frameTimeNanos
        if (off in 1_000_000L..100_000_000L) { presentOffsetNs = off; lastVsyncNs = fd.frameTimeNanos }
        return present
    }
    /** r58c: the close thread's last vsync (frame time, ns): the frame grid for transactions the shell applies as soon as possible. */
    @Volatile private var lastVsyncNs = 0L
    @Volatile private var r58Cut = false
    /** r59 A/B: debug.omnipixel.motion=r58tick (close-start race and pre-card rebase as in r58e). */
    @Volatile private var r58Tick = false
    @Volatile private var showSide = false
    /** r58c: SurfaceFlinger's commit comes ~4 ms after the app vsync (r6): a transaction applied before it makes that vsync's frame. */
    private const val COMMIT_NS = 4_000_000L
    /** r58c: the frame time (ms) of the frame a transaction applied at [atNs] makes (first vsync v with v + COMMIT_NS > atNs); -1 unknown. */
    private fun landMs(atNs: Long): Long {
        val vs = lastVsyncNs; val iv = frameIntervalNs()
        if (vs <= 0L || iv <= 0L || atNs - vs !in 0L..500_000_000L) return -1L
        var k = (atNs - vs) / iv
        while (vs + k * iv + COMMIT_NS <= atNs) k++
        return (vs + k * iv) / 1_000_000L
    }
    /** r58d: grid lag (ms) of a transaction applied as soon as possible vs our timed frames: one frame (cg<ms> tunes it). */
    @Volatile private var gridLagOverride = -1L
    private fun gridLagMs(): Long = if (gridLagOverride >= 0L) gridLagOverride else (frameIntervalNs() / 1_000_000L)
    private fun probePresentOffset() {
        val now = android.os.SystemClock.uptimeMillis()
        if (now - offsetProbeAt < 1000L) return
        offsetProbeAt = now
        closeHandler.post { runCatching { android.view.Choreographer.getInstance().postVsyncCallback { fd -> recordOffset(fd) } } }
    }
    /**
     * This thread's current frame's present time (see recordOffset), from Choreographer's own vsync data (hidden
     * getExpectedPresentationTimeNanos / getFrameIntervalNanos: right at 60 and 90 Hz alike; the 7a idles at 60);
     * else frame time + the last offset seen; 0 outside a frame.
     */
    private fun desiredNsForMainFrame(): Long {
        if (noDesired) return 0L
        val ch = android.view.Choreographer.getInstance()
        val exp = runCatching { XposedHelpers.callMethod(ch, "getExpectedPresentationTimeNanos") as Long }.getOrDefault(0L)
        val f = runCatching { XposedHelpers.callMethod(ch, "getFrameTimeNanos") as Long }.getOrDefault(0L)
        if (f <= 0L) return 0L
        if (exp > f && exp - f < 100_000_000L) return exp - frameIntervalNs() / 2
        val off = presentOffsetNs; if (off <= 0L) return 0L
        return f + off
    }
    private fun frameIntervalNs(): Long {
        val n = runCatching { XposedHelpers.callMethod(android.view.Choreographer.getInstance(), "getFrameIntervalNanos") as Long }.getOrDefault(0L)
        if (n in 4_000_000L..40_000_000L) { if (!r60Rate) { loopIntervalNs = n; loopIntervalAt = android.os.SystemClock.uptimeMillis() }; return n }
        return (frameStepMs() * 1_000_000f).toLong()
    }
    /**
     * r61: the display's frame interval as last seen by a thread with a Choreographer (main / close thread). Binder threads have no
     * looper, so frameIntervalNs() fell back to frameStepMs(), which kept the refresh rate of its FIRST call for good: 16.7 ms (60 Hz,
     * the 7a idles there) while the phone ran at 90 Hz. The cut's frame grid (launch finish guess, PillShell's start/finish frames,
     * grid lag) was then built on 16.7 ms steps (s19/tcut3: shell frames 16 ms apart on an 11 ms grid). A/B: r60rate.
     */
    @Volatile private var loopIntervalNs = 0L
    @Volatile private var loopIntervalAt = 0L
    @Volatile private var frameStepAt = 0L
    private fun stamp(t: android.view.SurfaceControl.Transaction, ns: Long) { if (ns > 0L) t.setDesiredPresentTimeNanos(ns) }
    /** View work from the close (icon push): on the main thread; the latest one only. */
    @Volatile private var mainWork: (() -> Unit)? = null
    private val mainWorkRun = Runnable { mainWork?.let { mainWork = null; runCatching { it() }.onFailure { e -> log("close main: $e") } } }
    private fun onMain(w: () -> Unit) {
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) { mainWork = null; w(); return }
        val had = mainWork != null
        mainWork = w
        if (!had) mainHandler.post(mainWorkRun)
    }
    private fun scheduleCloseTick(o: Any) {
        if (!directOn() || noThread) return
        if (tickAnim?.get() !== o) tickAnim = java.lang.ref.WeakReference(o)
        if (!tickScheduled.compareAndSet(false, true)) return
        closeHandler.post {
            runCatching { android.view.Choreographer.getInstance().postVsyncCallback(closeTick) }.onFailure { tickScheduled.set(false); log("close tick: $it") }
        }
    }
    private val closeTick = android.view.Choreographer.VsyncCallback { fd ->
        tickScheduled.set(false)
        if (tickFrame(fd)) tickAnim?.get()?.let { scheduleCloseTick(it) }
    }
    /** One close-thread frame at [fd] (see closeTick); true while the close runs on. */
    private fun tickFrame(fd: android.view.Choreographer.FrameData): Boolean = tickAt(fd.frameTimeNanos, recordOffset(fd))
    /** [tickFrame] for the vsync at [nanos] presenting at [present]; [onlyNow]: just that vsync's frame (no look-ahead). */
    private fun tickAt(nanos: Long, present: Long, onlyNow: Boolean = false): Boolean {
        var again = false
        runCatching {
            val o = tickAnim?.get() ?: return@runCatching
            val st = closeTraj[o] ?: return@runCatching
            // r20: the same app reopened from the flying face: the open's pill has taken the face over.
            if (st.reopen) return@runCatching
            val now0 = nanos / 1_000_000L
            if (st.ended && st.tau >= com.omnipixel.shared.PillMotion.CLOSE_END_TAU + 30f + (if (oldLand) 0f else LAND_TAIL.toFloat())) {
                // r20: landed, but a tap on an icon holds the home blur until the launch takes over (holdK).
                if (holdActive(now0)) { if (r57GapZoom || gap.let { it == null || it.done || it.picked != null }) homeBlur(holdK(now0), present, holdK(now0, true), homeBlurFade); again = true }
                return@runCatching
            }
            if (XposedHelpers.callMethod(o, "isEnded") as Boolean && !st.earlyEnded) {
                // r19: Pixel ended it before our early end: a touch during the close (ResetGestureInputConsumer finishes the
                // recents transition at once; s4g/k60: the pill vanished and the blur popped). Fly on with the face.
                if (noEarly || st.ended || st.icon?.sc == null) return@runCatching
                st.earlyEnded = true; st.forceFace = true; flyingClose = true; earlyEndAt = android.os.SystemClock.uptimeMillis()
                hideSlot(st, XposedHelpers.getObjectField(o, "mTargetRect") as android.graphics.RectF)
                if (trace()) log("trace close cut short tau=${st.tau.toInt()}: face flies on")
                // r45: the touch brought the shell's finish, which put the wallpaper back to 1x: follow it at once (the fade
                // would put the zoom back for a frame or two: re100/re70 top-strip luma 125 -> 178 -> 144 -> 170). A/B: r43close.
                // r53: SystemUI (PillShell) now keeps the wallpaper's zoom in that finish (the launcher sends it while a close can be
                // cut), so the wallpaper zooms out over ~140 ms from where it is instead. A/B: noshellwall (r45-r52: at once).
                if (!Motion.r43Close && !openBlurOn) { if (noShellWall) { wallCapTarget = 0f; wallCap = 0f } else { wallCutFrom = wallCap; wallCutAt = android.os.SystemClock.uptimeMillis(); wallCapTarget = 0f } }
            }
            val now = nanos / 1_000_000L
            synchronized(closeLock) {
                // Nothing of the close shown yet (its start came late or outside a frame): its clock starts one frame
                // back from here, so the first frame on screen is one step on, not two or three (r14b backs: -160).
                // r55: ...unless the drag's last card (or the release bridge's) was shown at this vsync or the one before: then the
                // clock runs from that card, so the first close frame is exactly one step on from it (the bridge had drawn this very
                // vsync's card at el 0, the rebase then put the next frame at el 22: a double step at a back's lift, s14 n_back).
                if (st.appliedAt < 0L && !mainApply) {
                    val dl = dragLastT
                    val t0 = if (!r54Close && cardBase(now, dl)) dl else now - frameStepMs().toLong()
                    if (t0 != st.t0) { st.t0 = t0; st.stepAt = -1L }
                }
                // r14: one frame ahead. A tick applied for this vsync's own present had ~5 ms before SurfaceFlinger
                // latched it; a tick ~4 ms late (thread jitter) missed it and merged with the next (a held frame
                // mid-close, r14c b2). The close is a canned curve after release, so each tick also queues the NEXT
                // vsync's frame for its present: a whole extra frame of margin. The first tick draws both.
                val stepMs = frameStepMs().toLong()
                // r16: this vsync too whenever it has no frame yet (not only on the close's first tick): when the main
                // thread applied a timely first close frame for the vsync before, the first tick queued only the one after
                // and this vsync showed that first frame again (a held frame, then a 2-step jump: s4a at1/at3, ~1 in 3
                // untraced flicks, more often the faster the main thread ran).
                val targets = if (noLookahead || onlyNow) longArrayOf(now) else longArrayOf(now, now + stepMs)
                val half = (frameStepMs() * 0.5f).toLong()
                for (target in targets) {
                    // (same vsync within half a frame: the main thread's frame times run ~2 ms off this thread's)
                    if (st.appliedAt >= target - half) continue
                    val pNs = present + (target - now) * 1_000_000L
                    stepDesiredNs = if (noDesired) 0L else pNs
                    // r63 (s20/tbk tb13, the back-release hold): the main thread, a vsync late at the release, had computed the close for
                    // ITS frame time (one vsync ahead of this target) first; closeStep's cache ("stepAt >= now") then handed this earlier
                    // vsync that later frame, so it showed a frame early and the next vsync showed it again (video "-16 0 -44", trace
                    // "tick +0 tau=27, tick +11 tau=27"). The close is a function of time: an earlier vsync gets its own frame.
                    // A/B: debug.omnipixel.motion=r62stale.
                    if (!r62Stale && st.stepAt > target + half) { if (trace()) log("trace tick recompute +${target - st.t0} (cached +${st.stepAt - st.t0})"); st.stepAt = -1L }
                    val f = closeStep(o, target)
                    // r18: a back gesture's close has no leash of Pixel's yet for its first frames: the back leash is the same.
                    if (st.leash == null && !oldBack) backLeash?.takeIf { it.isValid && now - backLastT in 0L..400L }?.let { st.leash = it }
                    // r55: a swipe-up's close has no leash of Pixel's for its first frame or two either (s14 n_slow: "tick skipped:
                    // leash=false", one held frame at the lift): the drag's leash is the same app surface.
                    if (st.leash == null && !r54Close) dragLeash?.takeIf { it.isValid && now - dragLastT in 0L..100L }?.let { st.leash = it }
                    // r58c: no drag card at all (a hard flick lifted before Pixel built one; s17/r58b thd1, first gesture after a launcher
                    // restart): the tick had nothing to draw on for 2-3 vsyncs (the same frame computed three times: a -59 0 0 start).
                    if (st.leash == null && !r57Throw) recentsLeash?.takeIf { it.isValid && android.os.SystemClock.uptimeMillis() - recentsLeashAt < 5000L }?.let { st.leash = it }
                    val leash = st.leash
                    if (f != null && leash != null && !leash.isValid && st.earlyEnded) {
                        // r19: after the early end the app's leash is gone; only the face (and the home) move on.
                        val t = android.view.SurfaceControl.Transaction()
                        runCatching { applyIconFace(t, leash, f) }
                        stamp(t, stepDesiredNs); t.apply()
                        st.appliedAt = target
                    } else if (f != null && leash != null && leash.isValid) {
                        android.os.Trace.beginSection("OmniPixel tick apply")
                        try {
                            val t = android.view.SurfaceControl.Transaction()
                            XposedHelpers.callMethod(t, "setMatrix", leash, f.matrix, FloatArray(9))
                            XposedHelpers.callMethod(t, "setWindowCrop", leash, f.crop)
                            XposedHelpers.callMethod(t, "setCornerRadius", leash, f.radius)
                            t.setAlpha(leash, if (f.icon?.sc != null) appUnderFace(f.iconK) else st.alpha)
                            runCatching { applyRim(t, leash, f); applyIconFace(t, leash, f) }.onFailure { if (!loggedRim) { loggedRim = true; log("rim: $it") } }
                            stamp(t, stepDesiredNs)
                            t.apply()
                        } finally { android.os.Trace.endSection() }
                        st.appliedAt = target; st.tickOwned = true
                        if (trace()) log("trace tick +${target - st.t0} tau=${st.tau.toInt()} off=${presentOffsetNs / 100_000L / 10f}ms")
                    } else { if (trace()) log("trace tick skipped: frame=${f != null} leash=${leash != null} valid=${leash?.isValid}"); break }
                }
            }
            again = st.tau < com.omnipixel.shared.PillMotion.CLOSE_END_TAU + 30f + (if (oldLand) 0f else LAND_TAIL.toFloat()) || holdActive(now)
        }.onFailure { log("close tick: $it") }
        return again
    }
    /**
     * Open on the close thread (r15): the first open after a launcher restart held pill frames (+44, +66: the main thread
     * was busy with first-use work, r15/o1). The pill is a function of time only, so the close thread draws it every
     * vsync, one frame ahead (like the close), from the open's first frame on; the main thread keeps the rest of the
     * launch (Pixel's state, the home). A/B: debug.omnipixel.motion=mainapply (main thread applies, as before).
     */
    @Volatile private var openTickL: java.lang.ref.WeakReference<Any>? = null
    @Volatile private var openTickT0 = 0L
    @Volatile private var openTickFrom = 0L
    /** The last frame time the open tick applied (-1: none yet for this open). */
    @Volatile private var openTickApplied = -1L
    private val openTickScheduled = java.util.concurrent.atomic.AtomicBoolean(false)
    private fun startOpenTick(l: Any, t0: Long) {
        if (openTickL?.get() === l) return
        openTickL = java.lang.ref.WeakReference(l); openTickT0 = t0; openTickApplied = -1L
        openLast = null; openPrev = null; gap = null
        openTickFrom = android.os.SystemClock.uptimeMillis()
        if (trace()) log("trace open tick start t0=${t0 % 100000} scheduled=${openTickScheduled.get()}")
        scheduleOpenTick()
    }
    private fun scheduleOpenTick() {
        if (!openTickScheduled.compareAndSet(false, true)) return
        closeHandler.post { runCatching { android.view.Choreographer.getInstance().postVsyncCallback(openTick) }.onFailure { openTickScheduled.set(false); log("open tick: $it") } }
    }
    private val openTick: android.view.Choreographer.VsyncCallback = android.view.Choreographer.VsyncCallback { fd ->
        openTickScheduled.set(false)
        var again = false
        runCatching {
            val l = openTickL?.get() ?: return@runCatching
            val present = recordOffset(fd)
            val now = fd.frameTimeNanos / 1_000_000L
            val t0 = openTickT0
            // Past the curve's end (and a frame): Pixel's own end state takes over.
            if (now - t0 > com.omnipixel.shared.Life.openEnd(com.omnipixel.shared.PillMotion.openEndMs).toLong() + 12L) { if (trace()) log("trace open tick end +${now - t0}"); return@runCatching }
            // A swipe or a close took the app over mid-open: hands off.
            if (dragCardSince > t0 || closeStartedAt > openTickFrom || gapOpen?.get() === l) { if (trace()) log("trace open tick off: drag=${dragCardSince > t0} close=${closeStartedAt > openTickFrom} gap=${gapOpen?.get() === l}"); return@runCatching }
            again = true
            val stepMs = frameStepMs().toLong()
            val targets = if (openTickApplied < 0L) longArrayOf(now, now + stepMs) else longArrayOf(now + stepMs)
            val half = stepMs / 2
            for (target in targets) {
                if (openTickApplied >= target - half) continue
                val f = pillGeometry(l, 1f, target, t0) ?: run { if (trace()) log("trace open tick: no frame"); null } ?: break
                val leash = f.leash as? android.view.SurfaceControl ?: break
                if (!leash.isValid) { again = false; break }
                val t = android.view.SurfaceControl.Transaction()
                XposedHelpers.callMethod(t, "setMatrix", leash, f.matrix, FloatArray(9))
                XposedHelpers.callMethod(t, "setWindowCrop", leash, f.crop)
                XposedHelpers.callMethod(t, "setCornerRadius", leash, f.radius)
                t.setAlpha(leash, f.appA)
                runCatching { applyRim(t, leash, f); if (f.icon != null) applyIconFace(t, leash, f) }
                stamp(t, if (noDesired) 0L else present + (target - now) * 1_000_000L)
                t.apply()
                openTickApplied = target
                noteOpenFrame(f, target)
                // (s21/tcut b6: a held open frame ~100 ms in with no trace of the close thread's open ticks: their timing, for the next hunt)
                if (trace()) log("trace open tick +${target - t0} late=${android.os.SystemClock.uptimeMillis() - now} ms")
            }
        }.onFailure { log("open tick: $it") }
        if (again) scheduleOpenTick()
    }
    /** The open's last two frames on screen (frame ms; w, h, cx, cy, rScreen) and its leash (see Gap). */
    @Volatile private var openLast: FloatArray? = null
    @Volatile private var openLastT = 0L
    @Volatile private var openPrev: FloatArray? = null
    @Volatile private var openPrevT = 0L
    @Volatile private var openLeash: android.view.SurfaceControl? = null
    private fun noteOpenFrame(f: PillFrame, t: Long) {
        val p = f.pill ?: return
        if (openLast != null && t <= openLastT) return
        openPrev = openLast; openPrevT = openLastT
        openLast = floatArrayOf(p.width(), p.height(), p.centerX(), p.centerY(), f.rScreen); openLastT = t
        openLeash = f.leash as? android.view.SurfaceControl
    }

    /**
     * r20: an open cut short by a swipe home. Pixel's launch cannot merge the swipe's recents transition, so it ends the
     * launch at once (RemoteAnimationRunnerCompat.mergeAnimation: "legacy cancel"); the app's task goes back to its own
     * parent at full screen, and the recents transition (its leash, then the first drag card) only starts 3-4 frames later:
     * the 0.75-wide pill snapped to full screen for those frames (s4g/pop.jpg). Now the pill stays where the open left it
     * (coasting to rest) on the task's own surface, moves onto the recents leash when that transition starts, and the first
     * drag cards pick it up from there (pickupFor). A/B: debug.omnipixel.motion=nogap.
     */
    private class Gap(val task: android.view.SurfaceControl, val taskId: Int, val at: Long, val t0: Long, val g0: FloatArray, val v: FloatArray, val blurK: Float, val zoomK: Float = blurK) {
        @Volatile var recents: android.view.SurfaceControl? = null
        @Volatile var done = false
        /** r26: the pill went out with the launch's finish transaction. */
        @Volatile var finishSent = false
        @Volatile var picked: FloatArray? = null
        @Volatile var pickedAt = 0L
        var applied = -1L
        /** w, h, cx, cy, rScreen at frame time [t]: the open's last frame, coasting to rest. */
        fun geo(t: Long): FloatArray {
            // r56: the open's last frame was drawn a vsync AHEAD (open tick look-ahead), so a frame before t0 is extrapolated
            // back along v; holding g0 there showed the next frame early (s15/go: +80 px step at the cut, then ~0 0).
            val e = if (r55Gap) (t - t0).toFloat().coerceAtLeast(0f) else (t - t0).toFloat()
            val tau = if (r55Gap) 30f else GAP_TAU
            val k = if (e < 0f) e else tau * (1f - kotlin.math.exp(-e / tau))
            // r56: after the open's coast the pill starts to give way to the finger (shrinks a little, eased in) instead of
            // sitting still until Pixel's first drag card moves (s14 go150: ~90 ms with no motion). A/B: r55gap.
            val d = 1f - gapDrift(e)
            val w = (g0[0] + v[0] * k) * d
            return floatArrayOf(w, (g0[1] + v[1] * k) * d, g0[2] + v[2] * k, g0[3] + v[3] * k, g0[4] * w / g0[0].coerceAtLeast(1f))
        }
    }
    /** r56: 18 (was 30; PillShell's copy too): the open's growth coasts ~70 px instead of ~120 before the drift takes over. */
    private const val GAP_TAU = 18f
    private const val PICK_TAU = 45f
    @Volatile private var r55Gap = false
    /** r56: the share a cut open's pill has shrunk by [e] ms after the cut while no drag card moves it (eased in, up to 16%;
     *  PillShell uses the same curve for the recents start frame). Steps ~ +32 +14 +4 -2 -5 -8 -10 px per frame. */
    private fun gapDrift(e: Float): Float = if (r55Gap) 0f else 0.16f * smooth01(e / 200f)
    @Volatile private var gap: Gap? = null
    @Volatile private var gapOpen: java.lang.ref.WeakReference<Any>? = null
    /** Launch leash -> (a handle on the task surface it wraps, task id), from the last wrapApps. */
    private val taskSurfaces = java.util.HashMap<android.view.SurfaceControl, Pair<android.view.SurfaceControl, Int>>()
    /** The last launch's home task surface (one of taskSurfaces' handles). */
    @Volatile private var launchHome: android.view.SurfaceControl? = null
    private fun recordTaskSurfaces(map: Map<*, *>, targets: Array<*>) {
        synchronized(taskSurfaces) {
            val keep = gap?.task
            for ((_, v) in taskSurfaces) if (v.first !== keep) runCatching { v.first.release() }
            taskSurfaces.clear(); launchHome = null
            for ((k, v) in map) {
                val change = k as? android.view.SurfaceControl ?: continue
                val leash = v as? android.view.SurfaceControl ?: continue
                val tgt = targets.firstOrNull { runCatching { XposedHelpers.getObjectField(it, "leash") }.getOrNull() === leash } ?: continue
                val id = runCatching { XposedHelpers.getIntField(tgt, "taskId") }.getOrDefault(-1)
                if (id < 0 || !change.isValid) continue
                // (our own handle: Pixel releases the transition's once it is done with it)
                val copy = runCatching { XposedHelpers.newInstance(android.view.SurfaceControl::class.java, change, "OmniPixel task") as android.view.SurfaceControl }
                    .onFailure { log("task surface: $it") }.getOrNull() ?: continue
                taskSurfaces[leash] = copy to id
                // r26: the home task (the launch's closing target): kept shown in a cut launch's finish.
                if (runCatching { (XposedHelpers.callMethod(XposedHelpers.getObjectField(tgt, "windowConfiguration"), "getActivityType") as Int) == 2 }.getOrDefault(false)) launchHome = copy
            }
        }
    }
    /** Binder thread, in Pixel's merge (before it ends the launch). */
    private class PendOpen(val l: java.lang.ref.WeakReference<Any>, val leash: android.view.SurfaceControl, val at: Long, val g: FloatArray)
    @Volatile private var pendOpen: PendOpen? = null
    @Volatile private var noPreGap = false
    private fun startGap() {
        trace()
        dropOpenFaces()
        if (noGap || noThread) return
        val now = android.os.SystemClock.uptimeMillis()
        // r55d: cut before the open's first pill frame: the gap starts from that first frame's geometry, at rest.
        val pd = pendOpen?.takeIf { !noPreGap && now - it.at < 400L && it.l.get() != null && it.l.get() !== openTickL?.get() && it.leash.isValid }
        val l = pd?.l?.get() ?: openTickL?.get() ?: return
        if (pd == null && now - openTickT0 > com.omnipixel.shared.Life.openEnd(com.omnipixel.shared.PillMotion.openEndMs).toLong() - 20L) return
        val last = pd?.g ?: openLast ?: return
        val lt = if (pd != null) now else openLastT
        if (now - lt > 60L) return
        val leash = pd?.leash ?: openLeash ?: return
        if (pd != null) { pendOpen = null; if (trace()) log("trace gap before the first pill frame") }
        val ts = synchronized(taskSurfaces) { taskSurfaces[leash] } ?: run { if (trace()) log("trace gap: no task surface"); return }
        if (!ts.first.isValid) return
        val prev = if (pd != null) null else openPrev
        val dt = (lt - openPrevT).toFloat()
        val v = if (prev != null && dt in 4f..40f) FloatArray(4) { (last[it] - prev[it]) / dt } else FloatArray(4)
        if (gapOpen?.get() === l) return
        val g = Gap(ts.first, ts.second, now, lt, last.copyOf(), v, maxOf(openBlurK, homeBlurK).coerceIn(0f, 1f), if (r57GapZoom) maxOf(openBlurK, homeBlurK).coerceIn(0f, 1f) else homeZoomZ.coerceIn(0f, 1f))
        synchronized(closeLock) {
            gap = g; gapOpen = java.lang.ref.WeakReference(l); openBlurOn = false
            // The pill moves from the launch's leash (which still holds the task until the launch is finished) onto the task's
            // own surface: the launch leash goes to identity, so the task shows the pill under either parent.
            runCatching {
                val t = android.view.SurfaceControl.Transaction()
                if (leash.isValid) { XposedHelpers.callMethod(t, "setMatrix", leash, android.graphics.Matrix(), FloatArray(9)); XposedHelpers.callMethod(t, "setCornerRadius", leash, 0f) }
                rims[leash]?.forEach { if (it.isValid) t.setAlpha(it, 0f) }
                // r57: queued behind our timed frames (same apply token), it lands with the open's last (look-ahead) frame
                gapTx(t, g.task, g.geo(if (r56Cut) now else maxOf(now, lt)))
                t.apply()
            }.onFailure { log("gap start: $it") }
        }
        if (trace()) log("trace gap start w=${last[0].toInt()} h=${last[1].toInt()} cy=${last[3].toInt()} v=${"%.2f".format(v[0])} task=${ts.second} el=${now - openTickT0}")
        // r26: the shell applies the recents start (the task back at full screen, the home hidden) before it tells us: one
        // full-screen sharp frame. SystemUI (PillShell) puts the pill into that start transaction from this state.
        if (!noShellGap) runCatching {
            (launcherRef?.get() as? android.content.Context)?.sendBroadcast(android.content.Intent(PillShell.ACTION_GAP)
                .setPackage(com.omnipixel.shared.Ipc.SYSTEMUI_PKG).addFlags(android.content.Intent.FLAG_RECEIVER_FOREGROUND)
                .putExtra("task", ts.second).putExtra("at", now).putExtra("t0", lt).putExtra("g", last.copyOf()).putExtra("v", v)
                .putExtra("vs", if (r58Cut) 0L else lastVsyncNs).putExtra("iv", frameIntervalNs()).putExtra("lag", gridLagMs())
                // r61: the shell also writes the pill into the cut launch's finish when it applies it (PillShell.addFinish). A/B: r60cut.
                .putExtra("fin", !r60Cut && !r58Cut && !r56Cut && cutOffsetMs == 0L)
                // r61: the compositor commit offset after a vsync for the shell's frame grid (cm<ms> tunes it; r60cut keeps r58c's 4 ms)
                .putExtra("cm", if (r60Cut) COMMIT_NS else shellCommitMs * 1_000_000L)
                // r61c (experiment, off): fa<n> = the shell stamps the finish for our gap frame n frames later (presentOffsetNs = our
                // frames' present - frame time). WORSE as default (s19/tcut4: 4 of 8): a timed transaction holds back every later one of
                // SystemUI, so an early recents start waited behind it while the launcher's reaction to it went out at once.
                .putExtra("po", presentOffsetNs).putExtra("fa", if (r61bCut) -1 else finAhead))
        }.onFailure { log("gap to shell: $it") }
        scheduleGapTick()
    }
    private val gapScheduled = java.util.concurrent.atomic.AtomicBoolean(false)
    private fun scheduleGapTick() {
        if (!gapScheduled.compareAndSet(false, true)) return
        closeHandler.post { runCatching { android.view.Choreographer.getInstance().postVsyncCallback(gapTick) }.onFailure { gapScheduled.set(false); log("gap tick: $it") } }
    }
    private val gapTick: android.view.Choreographer.VsyncCallback = android.view.Choreographer.VsyncCallback { fd ->
        gapScheduled.set(false)
        var again = false
        runCatching {
            val g = gap ?: return@runCatching
            val present = recordOffset(fd)
            val now = fd.frameTimeNanos / 1_000_000L
            synchronized(closeLock) {
                if (g.done || g.picked != null) return@runCatching
                val up = android.os.SystemClock.uptimeMillis()
                // Nothing took it over (no recents start / no drag card): give the app its full screen back.
                if ((g.recents == null && up - g.at > 300L) || up - g.at > 700L) { endGap(g); return@runCatching }
                again = true
                val step = frameStepMs().toLong()
                // (no look-ahead: a timed transaction holds back every later one of this process until its time, and the
                // hand-off to the recents leash must go out at once; the pill hardly moves while it waits)
                if (g.applied < now - step / 2) applyGap(g, now, if (noDesired) 0L else present)
            }
        }.onFailure { log("gap tick: $it") }
        if (again) scheduleGapTick()
    }
    private fun gapTx(t: android.view.SurfaceControl.Transaction, sc: android.view.SurfaceControl, q: FloatArray) {
        val dm = android.content.res.Resources.getSystem().displayMetrics
        val SW = dm.widthPixels.toFloat(); val SH = dm.heightPixels.toFloat()
        val xf = com.omnipixel.shared.PillMotion.winXf(q[0], q[1], q[2], q[3], SW, SH)
        XposedHelpers.callMethod(t, "setMatrix", sc, xf.m, FloatArray(9))
        XposedHelpers.callMethod(t, "setWindowCrop", sc, xf.crop)
        XposedHelpers.callMethod(t, "setCornerRadius", sc, (q[4] / xf.r).coerceAtMost(minOf(xf.crop.width(), xf.crop.height()) / 2f))
    }
    /** Under closeLock. */
    private fun applyGap(g: Gap, target: Long, presentNs: Long) {
        val sc = g.recents ?: g.task
        if (!sc.isValid) { g.done = true; return }
        val t = android.view.SurfaceControl.Transaction()
        gapTx(t, sc, g.geo(target))
        stamp(t, presentNs); t.apply()
        g.applied = target
        // r58: the gap keeps the home's zoom where the cut found it (it used the blur's share: an open cut right after a tap that
        // held a landing's zoom at 0.63 jumped to full zoom), and it is the only writer while a landing's hold is also live: the close
        // tick's hold and the gap wrote 1.19x / 1.30x on alternate calls, every frame (s17/nh58 ld5 trace). A/B: r57gapzoom.
        val up = android.os.SystemClock.uptimeMillis()
        if (r57GapZoom) homeBlur(g.blurK, presentNs)
        else if (holdActive(up)) homeBlur(maxOf(g.blurK, holdK(up)), presentNs, maxOf(g.zoomK, holdK(up, true)))
        else homeBlur(g.blurK, presentNs, g.zoomK)
        if (trace()) log("trace gap +${target - g.t0} on=${if (g.recents != null) "recents" else "task"} w=${g.geo(target)[0].toInt()}")
    }
    /** The task surface back to its own state (the recents leash, or nothing, carries the pill). */
    private fun resetTask(t: android.view.SurfaceControl.Transaction, sc: android.view.SurfaceControl) {
        if (!sc.isValid) return
        XposedHelpers.callMethod(t, "setMatrix", sc, android.graphics.Matrix(), FloatArray(9))
        XposedHelpers.callMethod(t, "setCornerRadius", sc, 0f)
        XposedHelpers.callMethod(t, "setWindowCrop", sc, -1, -1)
    }
    private fun endGap(g: Gap) {
        g.done = true
        if (gap === g) gap = null
        if (g.recents == null) runCatching { val t = android.view.SurfaceControl.Transaction(); resetTask(t, g.task); t.apply() }
        if (trace()) log("trace gap end (nothing took over) recents=${g.recents != null}")
        removeHomeBlur()
    }
    /** Binder thread, the swipe's recents transition starting: the pill moves from the task's surface to the recents leash. */
    private fun noHomeIn(apps: Array<*>, walls: Array<*>?): Boolean = walls.isNullOrEmpty() && apps.isNotEmpty() &&
        apps.none { a -> runCatching { (XposedHelpers.callMethod(XposedHelpers.getObjectField(a, "windowConfiguration"), "getActivityType") as Int) == 2 }.getOrDefault(true) }
    private fun gapToRecents(apps: Array<*>, walls: Array<*>?) {
        val g = gap ?: return
        synchronized(closeLock) {
            if (g.done || g.recents != null) return
            val tgt = apps.firstOrNull { runCatching { XposedHelpers.getIntField(it, "taskId") }.getOrDefault(-2) == g.taskId }
                ?: run { if (trace()) log("trace gap: task ${g.taskId} not in recents"); return }
            val L = XposedHelpers.getObjectField(tgt, "leash") as? android.view.SurfaceControl ?: return
            if (!L.isValid) return
            val t = android.view.SurfaceControl.Transaction()
            resetTask(t, g.task)
            // r58: no home and no wallpaper in this recents start (see the no-home finish below): the pill would sit on black until
            // the gesture is finished back to the app. The app stays full screen (PillShell leaves it so in the start, too).
            if (!blackOk && noHomeIn(apps, walls)) {
                resetTask(t, L); t.setAlpha(L, 1f); t.apply()
                g.done = true; if (gap === g) gap = null
                if (trace()) log("trace gap: recents start has no home: app left full screen")
                return
            }
            // r61h: on the frame grid: this hand-off went out at once with the pill at "now" (wall clock, mid-frame), which lands with
            // a timed frame about one frame older: the pill a frame ahead, then held while the gap's frames caught up ("40 52 -3" in ~4
            // of 10 cuts, s19/ucut2, s19/cg). Now it is the gap's NEXT frame, stamped for that frame's present like the gap tick's own,
            // so it lands right after the gap frames already queued on the task surface. A/B: debug.omnipixel.motion=r61recents.
            val upNow = android.os.SystemClock.uptimeMillis()
            val gridT = if (!r61Recents && g.applied > 0L && presentOffsetNs > 0L && !noDesired) g.applied + frameStepMs().toLong() else -1L
            gapTx(t, L, g.geo(if (gridT > 0L) gridT else maxOf(upNow, g.applied)))
            if (gridT > 0L) { stamp(t, gridT * 1_000_000L + presentOffsetNs); g.applied = gridT }
            // The recents start hides the home task until the launcher shows it again (a frame of bare, sharp wallpaper
            // around the pill, s5b/g1 1570-1581; stock never shows it: the app is full screen then).
            for (a in apps) {
                val home = runCatching { (XposedHelpers.callMethod(XposedHelpers.getObjectField(a, "windowConfiguration"), "getActivityType") as Int) == 2 }.getOrDefault(false)
                if (!home) continue
                (runCatching { XposedHelpers.getObjectField(a, "leash") }.getOrNull() as? android.view.SurfaceControl)?.takeIf { it.isValid }?.let { t.setVisibility(it, true); t.setAlpha(it, 1f) }
            }
            t.apply()
            g.recents = L
            if (trace()) log("trace gap -> recents leash")
        }
    }
    /** Main thread, a drag card: offsets (dw, dh, dx, dy, home blur floor) that put it where the cut open's pill is. */
    private fun pickupFor(r: android.graphics.RectF, SW: Float, SH: Float, now: Long): FloatArray? {
        val g = gap ?: return null
        val asp = com.omnipixel.shared.PillMotion.dragAspect(SW, SH)
        var pk = g.picked
        if (pk == null) {
            synchronized(closeLock) {
                if (g.done) return null
                val q = g.geo(maxOf(now, g.applied))
                pk = floatArrayOf(r.width(), r.width() * asp, r.centerX(), r.centerY(), q[0], q[1], q[2], q[3])
                g.pickedAt = now; g.picked = pk; g.done = true
                // (the recents start was missed: the task's own surface must not keep the pill on top of the card's)
                if (g.recents == null) runCatching { val t = android.view.SurfaceControl.Transaction(); resetTask(t, g.task); t.apply() }
            }
            if (trace()) log("trace gap pickup card w=${r.width().toInt()} pill w=${pk!![4].toInt()}")
        }
        val o = pk ?: return null
        // The pill follows the card's own shrink in proportion (a time-decaying offset grew the pill back while the card was
        // still shrinking slowly: 385 -> 345 -> 369 px, s5b/g1) and becomes the card as that shrinks towards ~0.4 wide.
        val c0 = o[0].coerceAtLeast(1f)
        val s = smooth01((c0 - r.width()) / (c0 - 0.4f * SW).coerceAtLeast(1f))
        val e = (now - g.pickedAt).toFloat().coerceAtLeast(0f)
        if (s >= 0.999f && e > 300f) { if (gap === g) gap = null; return null }
        // r56: the gap's drift goes on (fading as the card takes over) while Pixel's card is still near full.
        val dr = (1f - gapDrift((now - g.t0).toFloat())) / (1f - gapDrift((g.pickedAt - g.t0).toFloat())).coerceAtLeast(0.5f)
        val rw = o[4] / c0 * dr; val rh = o[5] / o[1].coerceAtLeast(1f) * dr
        val w = r.width(); val h = w * asp
        return floatArrayOf(w * (rw + (1f - rw) * s) - w, h * (rh + (1f - rh) * s) - h, (o[6] - o[2]) * (1f - s), (o[7] - o[3]) * (1f - s),
            g.blurK * kotlin.math.exp(-e / 150f))
    }

    /**
     * Release bridge (r13): finger-up arrives at a vsync and Pixel's UP handling (building the home animation, ~9-11 ms on
     * the main thread) made that frame late, so it showed the last drag card again (a held frame, then a merged 2-step
     * jump; r12b f1/f4: 2 in 5 flicks). While a drag card is up, the close thread watches every vsync: if no card for
     * that vsync has been applied ~5 ms in, it draws the card itself, carried on at the drag's speed (one frame at
     * most; only for a card that moved fast on the previous vsync: a resting finger builds no cards). The close then starts
     * from that card (closeStep t0). A/B: debug.omnipixel.motion=nobridge.
     */
    @Volatile private var dragLeash: android.view.SurfaceControl? = null
    @Volatile private var closeStartedAt = 0L
    @Volatile private var mainFrameAt = 0L
    @Volatile private var dragWatchOn = false
    private val mainFrameCb = object : android.view.Choreographer.FrameCallback {
        override fun doFrame(ns: Long) {
            mainFrameAt = ns / 1_000_000L
            if (dragWatchOn) android.view.Choreographer.getInstance().postFrameCallback(this)
        }
    }
    private val dragWatchCb: android.view.Choreographer.VsyncCallback = android.view.Choreographer.VsyncCallback { fd ->
        runCatching {
            if (!dragWatchOn) return@runCatching
            val present = recordOffset(fd)
            val ft = fd.frameTimeNanos / 1_000_000L
            if (trace()) { val lt = android.os.SystemClock.uptimeMillis() - ft; if (lt > 4L) log("trace watch late +${ft % 100000}: $lt ms") }
            // Watch ends with the close, or once the drag has gone quiet for a while.
            // The close has started: this thread draws its first frame now (the main thread's own first close frame
            // was the one lost after a bridge frame, r13c f2/f6), then the close tick carries on.
            if (closeStartedAt > dragWatchFrom) {
                dragWatchOn = false
                val late = android.os.SystemClock.uptimeMillis() - ft; val n0 = System.nanoTime()
                if (r58Tick) tickFrame(fd) else synchronized(closeLock) {
                    val w = System.nanoTime() - n0
                    if (trace() && (late > 3L || w > 1_000_000L)) log("trace first tick late +${ft % 100000}: ${late} ms after its vsync, lock wait ${"%.1f".format(w / 1e6)} ms")
                    tickFrame(fd)
                }
                return@runCatching
            }
            if (ft - maxOf(dragLastT, dragCardSince) > 400L) { dragWatchOn = false; return@runCatching }
            // r31: ~2 ms in, if the launcher's main thread has not even started this vsync's frame (it was ~25 ms late at
            // about half the back releases, s8l/ab4: its late frame applied after SurfaceFlinger's commit), draw it now.
            if (!lateBridge) closeHandler.postDelayed({ runCatching { bridgeFrame(ft, present, early = true) }.onFailure { log("bridge: $it") } }, bridgeEarlyMs)
            closeHandler.postDelayed({ runCatching { bridgeFrame(ft, present) }.onFailure { log("bridge: $it") } }, 5L)
            val preAt = android.os.SystemClock.uptimeMillis() + (frameStepMs() * 0.6f).toLong()
            if (!noPre) closeHandler.postDelayed({ runCatching {
                val runAt = android.os.SystemClock.uptimeMillis(); val n0 = System.nanoTime()
                if (r58Tick) preBridge(ft, present) else synchronized(closeLock) {
                    val w = System.nanoTime() - n0
                    if (trace() && (runAt - preAt > 2L || w > 1_000_000L)) log("trace pre late +${ft % 100000}: ran ${runAt - preAt} ms late, lock wait ${"%.1f".format(w / 1e6)} ms")
                    preBridge(ft, present)
                }
            }.onFailure { log("pre bridge: $it") } }, (frameStepMs() * 0.6f).toLong())
            android.view.Choreographer.getInstance().postVsyncCallback(dragWatchCallback())
        }.onFailure { dragWatchOn = false; log("drag watch: $it") }
    }
    private fun dragWatchCallback(): android.view.Choreographer.VsyncCallback = dragWatchCb
    @Volatile private var dragWatchFrom = 0L
    /**
     * r68 A/B (Session 26, the rare held frame mid-flight): ewake asks SurfaceFlinger for its early wake-up offsets (more time to
     * composite the blurred home) from a swipe's first card until shortly after the close ends.
     */
    @Volatile private var eWake = false
    private var eWakeOn = false
    private val eWakeEnd = Runnable { setEarlyWake(false) }
    private fun setEarlyWake(on: Boolean) {
        if (on == eWakeOn) return
        eWakeOn = on
        runCatching { val t = android.view.SurfaceControl.Transaction(); XposedHelpers.callMethod(t, if (on) "setEarlyWakeupStart" else "setEarlyWakeupEnd"); t.apply() }
            .onFailure { log("early wake: $it") }
        if (trace()) log("trace early wake $on")
    }
    /** On the main thread, when a swipe's first card is built. */
    private fun startDragWatch() {
        if (!Motion.appMotion || !directOn() || noThread || noBridge) return
        dragWatchFrom = android.os.SystemClock.uptimeMillis()
        endNotHome = false
        // r71 (Session 29, coloros md: "face not prepared", the close made its face ~45 ms after the lift and the early tile came in at
        // +69 instead of +15 ms; ColorOS is the tile ~1 frame sooner): while the app sat open the launcher had no surface, so only a recipe
        // was kept. The swipe's first card brings the launcher back: the face is made now, during the drag. A/B: r70prep (and r70ho).
        if (com.omnipixel.shared.Life.on && !r70Ho && !r70Prep && preparedFace == null) mainHandler.post { runCatching { prepareFace() }.onFailure { log("drag face: $it") } }
        if (eWake) { setEarlyWake(true); mainHandler.removeCallbacks(eWakeEnd); mainHandler.postDelayed(eWakeEnd, 1500L) }
        mainChoreo = android.view.Choreographer.getInstance()
        // r32: URGENT_DISPLAY (nice -8): at DISPLAY (-4) the close thread sat runnable ~1-3 ms behind ordinary (nice 0)
        // threads right at release (s9b/tb2: the bridge woke on time, ran 0.9 ms late, then waited 3 ms after its apply).
        // r64: nice -16. The back-release holds left after r63b were the close thread itself running 5-10 ms late at finger-up
        // (s21/tbk63g a10: its pre card and first tick after SurfaceFlinger's commit). Untraced interleaved backs (s22/ubk64,
        // ubk64b, ubk64c): 0 holds in 71 at -16 vs 4 in 72 at -8. A/B: debug.omnipixel.motion=r63prio (-8, as before).
        val prio = if (oldPrio) android.os.Process.THREAD_PRIORITY_DISPLAY else if (r63Prio) android.os.Process.THREAD_PRIORITY_URGENT_DISPLAY else -16
        if (prio != closePrio) { closePrio = prio; closeHandler.post { runCatching { android.os.Process.setThreadPriority(prio) }.onFailure { log("close thread priority: $it") } } }
        if (dragWatchOn) return
        dragWatchOn = true
        android.view.Choreographer.getInstance().postFrameCallback(mainFrameCb)
        closeHandler.post { runCatching { android.view.Choreographer.getInstance().postVsyncCallback(dragWatchCb) }.onFailure { dragWatchOn = false; log("drag watch: $it") } }
    }
    /** The launcher main thread's Choreographer (its mLastFrameTimeNanos is set as a frame starts, before input). */
    @Volatile private var mainChoreo: android.view.Choreographer? = null
    @Volatile private var closePrio = android.os.Process.THREAD_PRIORITY_DISPLAY
    /** Frame time (ms) of the main thread's latest started frame; -1 if unknown. */
    private fun mainStartedMs(): Long {
        val c = mainChoreo ?: return -1L
        return runCatching { XposedHelpers.getLongField(c, "mLastFrameTimeNanos") / 1_000_000L }.getOrDefault(-1L)
    }
    /**
     * The card speed (px/ms) from which a missed vsync is bridged. r63e: the drag right after a swipe home during an open (the gap's
     * pickup) moves at ~1-1.5 px/ms while the launcher's main thread is busiest (the launch finishing, the recents start): its missed
     * vsyncs fell under 1.5 and showed the same card twice (s21/cut63d a5, a10: "-19 -12 0 -24"). There the follow filter keeps the
     * card moving, so it is bridged from 0.6 like a back swipe's. A/B: debug.omnipixel.motion=r63cut.
     */
    // r66z6 (Life): any moving card is bridged. A slow release (s24/sr/a asr, the finger still going ~1 px/ms, the card ~0.3 px/ms in
    // width) held the last drag card for 3 frames at the lift: Pixel's last builds came out of frame (dropped) and the bridge skipped
    // the release vsyncs as "too slow", so nothing was drawn until the close's first tick. A/B: nocatch.
    private fun bridgeMinV(): Float = if (com.omnipixel.shared.Life.on && !noCatch) 0.05f else if (bridgeBack) 0.5f else if (!r63Cut && gap?.picked != null) 0.6f else 1.5f
    private fun bridgeFrame(ft: Long, present: Long, early: Boolean = false) {
        val lockT0 = System.nanoTime()
        synchronized(closeLock) {
            val waited = System.nanoTime() - lockT0
            if (waited > 2_000_000L && trace()) log("trace bridge lock wait +${ft % 100000} ${"%.1f".format(waited / 1e6)} ms")
            if (!dragWatchOn) return
            // r31 early check: only when the main thread has not started a frame for this vsync (a healthy one starts
            // ~0.3 ms after it); otherwise the +5 ms check below decides as before.
            // r32: the same test as at +5 ms (nothing applied for this vsync yet), not "main has not started": at release
            // the main thread's frame usually starts on time and then spends it on finger-up, and the +5 ms draw missed
            // SurfaceFlinger's commit (~5.5 ms after the app vsync; s9d/lb2). bdmain = r31's "main not started" test.
            if (early) {
                val ms = mainStartedMs()
                if (bdMain && (ms < 0L || ft - ms < (frameStepMs() * 0.5f).toLong())) return
                if (trace()) log("trace bridge early +${ft % 100000} main=+${ms % 100000}")
            }
            if (closeStartedAt > dragWatchFrom) {
                // r18: the close started (out of frame, right after this vsync) but has drawn nothing for it yet: the close
                // thread draws this vsync's close frame now, else the last card showed twice (s4d tb4/tb8: back releases
                // whose close began 1 ms after the vsync, just before this check). The next tick carries on.
                if (oldBack) return
                val st = tickAnim?.get()?.let { closeTraj[it] } ?: return
                // r34: and the NEXT vsync's frame too, even when the main thread drew this one: the close thread's first own
                // tick (next vsync) ran ~6 ms late in s9f/lb8 (after SurfaceFlinger's commit), so that vsync showed the
                // first close frame again and the whole close ran a frame late. Queued now, it has a frame of margin.
                // A/B: debug.omnipixel.motion=nobridgeahead (r33: this vsync only, when nothing was drawn for it).
                val ahead = !noBridgeAhead && !noLookahead
                if ((st.appliedAt < 0L || ahead) && (st.leash != null || backLeash != null)) {
                    if (trace()) log("trace bridge close +${ft % 100000}${if (early) " early" else ""} applied=${st.appliedAt % 100000}")
                    android.os.Trace.beginSection(if (early) "OmniPixel bridge close early" else "OmniPixel bridge close")
                    try { tickAt(ft * 1_000_000L, present, onlyNow = !ahead) } finally { android.os.Trace.endSection() }
                }
                return
            }
            // r15: the test is whether this vsync's card has been APPLIED ~5 ms in, not whether the main thread's frame
            // started: a frame that started on time but spent ~10 ms handling finger-up missed SurfaceFlinger's latch
            // just the same (untraced flicks: 4-7 in 11 held a frame at release). Only for a card that moved on the
            // previous vsync and fast (a resting finger builds no cards: nothing to carry on).
            // (frame times of the same vsync differ by ~2 ms between the main thread's Choreographer and this one: r15c t1
            // bridged a vsync whose card was already up; anything within half a frame is the same vsync)
            val last = dragLastT
            if (endNotHome && !r66Lift) return
            if (ft - last < (frameStepMs() * 0.5f).toLong() || ft - last > (frameStepMs() * 1.6f).toLong()) return
            // (a back swipe's card moves slower: -1.4..-2.5 px/ms at release; at most 4 bridged frames in a row)
            if (kotlin.math.abs(dragVel[0]) < bridgeMinV() || bridgeRun >= 4) return
            val leash = dragLeash ?: return
            if (!leash.isValid) return
            val dm = android.content.res.Resources.getSystem().displayMetrics
            val SW = dm.widthPixels.toFloat(); val SH = dm.heightPixels.toFloat()
            val pm = com.omnipixel.shared.PillMotion
            val dt = (ft - last).toFloat()
            val w = (dragLast[1] + dragVel[0] * dt).coerceIn(dragLast[1] * 0.75f, dragLast[1])
            val cx = dragLast[2] + dragVel[1] * dt; val cy = dragLast[3] + dragVel[2] * dt
            val h = w * pm.dragAspect(SW, SH)
            val xf = pm.winXf(w, h, cx, cy, SW, SH, if (bridgeBack) 0f else pm.contentA)
            val t = android.view.SurfaceControl.Transaction()
            XposedHelpers.callMethod(t, "setMatrix", leash, xf.m, FloatArray(9))
            XposedHelpers.callMethod(t, "setWindowCrop", leash, xf.crop)
            XposedHelpers.callMethod(t, "setCornerRadius", leash, if (bridgeBack && backRadius >= 0f) backRadius else (pm.closeRadius(w, h, SW) / xf.r).coerceAtMost(minOf(xf.crop.width(), xf.crop.height()) / 2f))
            stamp(t, if (noDesired) 0L else present)
            bridgeRun++
            android.os.Trace.beginSection(if (early) "OmniPixel bridge early" else "OmniPixel bridge")
            try { t.apply() } finally { android.os.Trace.endSection() }
            dragLastT = ft; dragLast[1] = w; dragLast[2] = cx; dragLast[3] = cy; bridgedT = ft
            if (trace()) log("trace bridge +${ft % 100000} w=${w.toInt()} dt=$dt mainAt=+${mainFrameAt % 100000} v=${dragVel[0]}")
        }
    }
    /**
     * r49: the NEXT vsync's frame, queued during this one (~0.6 frame in: after SurfaceFlinger's commit for this vsync, so
     * it never shows early), stamped for the next vsync's present. s12/tb traces of held back releases: the close thread was
     * woken on time for the release vsync but sat RUNNABLE 5-9 ms (other processes' nice 0..10 threads ran on its CPU: t3
     * 9.3 ms, b2 5.7 ms), or waited on the main thread's first closeStep (b1), so the frame for that vsync came after
     * SurfaceFlinger's commit: the last card showed again, then a double step. Queued a vsync early, there is a whole frame of
     * slack: if the main thread or the close thread draws that vsync on time, its later transaction wins (same commit,
     * applied in order); if not, this one shows and the motion goes on. Before the close starts: the card extrapolated at
     * its speed (dragLast is not moved: it may never show); after: the close's own frame for that vsync. A/B: nopre.
     */
    private fun preBridge(ft: Long, present: Long) {
        if (!dragWatchOn && closeStartedAt <= dragWatchFrom) return
        val step = frameStepMs(); val stepL = step.toLong()
        val target = ft + stepL
        val pNs = if (noDesired) 0L else present + stepL * 1_000_000L
        if (closeStartedAt > dragWatchFrom) {
            if (oldBack || noLookahead) return
            val st = tickAnim?.get()?.let { closeTraj[it] } ?: return
            if (st.appliedAt >= target - stepL / 2 || (st.leash == null && backLeash == null)) return
            if (trace()) log("trace pre close +${target % 100000} applied=${st.appliedAt % 100000}")
            android.os.Trace.beginSection("OmniPixel pre close")
            try { tickAt(target * 1_000_000L, pNs, onlyNow = true) } finally { android.os.Trace.endSection() }
            return
        }
        // Cards only after a vsync the main thread already missed (this one was bridged: finger-up / back hand-over). While
        // the main thread keeps up, Pixel builds a card only when the finger moved, and an extrapolated card in a vsync
        // without one overshot the next real card (s12/ab49 aflick1 at the pick-up: -92 then 0).
        if (bridgedT < ft - (step * 0.5f).toLong()) return
        if (endNotHome && !r66Lift) return
        val last = dragLastT
        if (last <= 0L || target - last < (step * 0.5f).toLong() || target - last > (step * 2.7f).toLong()) return
        if (kotlin.math.abs(dragVel[0]) < bridgeMinV() || bridgeRun >= 4) return
        val leash = dragLeash ?: return
        if (!leash.isValid) return
        val dm = android.content.res.Resources.getSystem().displayMetrics
        val SW = dm.widthPixels.toFloat(); val SH = dm.heightPixels.toFloat()
        val pm = com.omnipixel.shared.PillMotion
        val dt = (target - last).toFloat()
        val w0 = dragLast[1]
        val w = (w0 + dragVel[0] * dt).coerceIn(w0 * 0.7f, w0)
        val cx = dragLast[2] + dragVel[1] * dt; val cy = dragLast[3] + dragVel[2] * dt
        val h = w * pm.dragAspect(SW, SH)
        val xf = pm.winXf(w, h, cx, cy, SW, SH, if (bridgeBack) 0f else pm.contentA)
        val t = android.view.SurfaceControl.Transaction()
        XposedHelpers.callMethod(t, "setMatrix", leash, xf.m, FloatArray(9))
        XposedHelpers.callMethod(t, "setWindowCrop", leash, xf.crop)
        XposedHelpers.callMethod(t, "setCornerRadius", leash, if (bridgeBack && backRadius >= 0f) backRadius else (pm.closeRadius(w, h, SW) / xf.r).coerceAtMost(minOf(xf.crop.width(), xf.crop.height()) / 2f))
        stamp(t, pNs)
        android.os.Trace.beginSection("OmniPixel pre card")
        try { t.apply() } finally { android.os.Trace.endSection() }
        preCardT = target
        if (trace()) log("trace pre card +${target % 100000} w=${w.toInt()} dt=$dt v=${dragVel[0]}")
    }
    /**
     * r59: recents cards beside the closing app, hidden for a swipe home (hideSideCards). TaskView sets its own alpha from several
     * sources (MultiValueAlpha: Pixel fades the neighbours in during the drag), so while hidden every TaskView.setAlpha of a
     * neighbour is held at 0 (hook in install) and the alpha Pixel wanted is kept for the restore.
     */
    @Volatile private var sideHideOn = false
    private var sideRun: java.lang.ref.WeakReference<android.view.View>? = null
    private val sideWanted = java.util.WeakHashMap<android.view.View, Float>()
    private var sideSetting = false
    private val restoreSide = Runnable { restoreSideCards() }
    private fun sideHold(v: android.view.View): Boolean = sideHideOn && !sideSetting && v !== sideRun?.get()
    private fun hideSideCards(restoreMs: Long = 900L) { runCatching {
        val rv = XposedHelpers.callMethod(liveContainer(launcherRef?.get()) ?: return, "getOverviewPanel") as? android.view.ViewGroup ?: return
        val run = runCatching { XposedHelpers.callMethod(rv, "getRunningTaskView") as? android.view.View }.getOrNull()
        sideRun = run?.let { java.lang.ref.WeakReference(it) }
        sideHideOn = true
        val n = XposedHelpers.callMethod(rv, "getTaskViewCount") as Int
        var shown = 0
        for (i in 0 until n) {
            val tv = XposedHelpers.callMethod(rv, "getTaskViewAt", i) as? android.view.View ?: continue
            if (tv === run) continue
            if (!sideWanted.containsKey(tv)) sideWanted[tv] = tv.alpha
            if (tv.alpha > 0f) shown++
            sideSetting = true; try { tv.alpha = 0f } finally { sideSetting = false }
        }
        if (trace()) log("trace side cards hidden: $shown shown of $n")
        // Back once the close has landed (~600 ms incl. the tail), at the next recents start, or at any end target but HOME.
        mainHandler.removeCallbacks(restoreSide); mainHandler.postDelayed(restoreSide, restoreMs)
    }.onFailure { log("side cards: $it") } }
    private fun restoreSideCards() {
        if (android.os.Looper.myLooper() != android.os.Looper.getMainLooper()) { mainHandler.post { restoreSideCards() }; return }
        mainHandler.removeCallbacks(restoreSide)
        sideHideOn = false
        for ((v, a) in sideWanted.entries.toList()) runCatching { if (v.alpha == 0f) v.alpha = a }
        sideWanted.clear(); sideRun = null
    }
    /** r59f: an in-frame drag card smaller than full screen has been shown in this swipe (dragCardSince is set by the first in-frame
     *  build even when that build was still full size: s18/tr55 tr1 then applied Pixel's out-of-frame start rect at the lift, -136 px). */
    private fun cardShown(): Boolean = dragCardSince != 0L && dragLastT >= dragCardSince
    /** r59: the vsync (ms) the last pre card was queued for (preBridge), 0 none. */
    @Volatile private var preCardT = 0L
    /**
     * Whether the close clock may start from the card shown at [dl] when its first frame is for vsync [now]: that card was this
     * vsync's or the one before (r55), or (r59) the one two back with a pre card queued for the vsync in between (that pre card is
     * the card at dl carried on one frame, so the close's frame here is one step on from it; rebasing to now - 1 frame drew the
     * pre card's position again: a held frame, s17 tif2).
     */
    private fun cardBase(now: Long, dl: Long): Boolean {
        val step = frameStepMs(); val d = now - dl
        if (d in -(step * 0.5f).toLong()..(step * 1.5f).toLong()) return true
        val p = preCardT
        return !r58Tick && dl > 0L && p - dl in (step * 0.5f).toLong()..(step * 1.5f).toLong() && d <= (step * 2.6f).toLong()
    }
    /** One display frame (ms), from the drag's own frame times (90 Hz on the 7a: ~11.1). */
    private var frameStep = 0f
    private fun frameStepMs(): Float {
        val now = android.os.SystemClock.uptimeMillis()
        if (!r60Rate && loopIntervalNs > 0L && now - loopIntervalAt < 400L) return loopIntervalNs / 1_000_000f
        if (frameStep <= 0f || (!r60Rate && now - frameStepAt > 300L)) {
            frameStepAt = now
            frameStep = runCatching { 1000f / (launcherRef?.get() as android.app.Activity).display!!.refreshRate }.getOrDefault(frameStep)
        }
        return if (frameStep in 4f..40f) frameStep else 11.1f
    }

    /** The back gesture's last swipe card (time, width, cx, cy), its velocity (px/ms) and leash (r18). */
    private val backLast = FloatArray(4)
    private val backVel = FloatArray(3)
    @Volatile private var backLeash: android.view.SurfaceControl? = null
    /** The bridge is carrying a back swipe's card (else a swipe-up's); bridged frames in a row; Pixel's last back card radius. */
    @Volatile private var bridgeBack = false
    /** r68: the back preview's follower state (see the backCard hook). */
    private val backSm = android.graphics.RectF()
    @Volatile private var backSmT = 0L
    @Volatile private var bridgeRun = 0
    /** The last vsync whose card the bridge drew (the main thread missed it). */
    @Volatile private var bridgedT = 0L
    @Volatile private var backRadius = -1f
    /** Last drag frame (time, width, cx, cy) and the card's velocity (px/ms: width, cx, cy). */
    private val dragLast = FloatArray(4)
    private val dragHist = ArrayDeque<FloatArray>()
    private var dragHistBase = 0L
    /**
     * Times of [dragLast] / [backLast] (frame ms). r20: they were kept in the float arrays' [0]: uptime in ms as a Float only
     * resolves 2 ms after ~4.7 h and 4 ms after ~9.3 h of uptime (the 7a: 15 h), which bent every "same vsync" (< 6 ms,
     * half a frame) test and the release velocity by up to +-30 %.
     */
    @Volatile private var dragLastT = 0L
    @Volatile private var backLastT = 0L
    private val dragVel = FloatArray(3)

    private val openT0 = java.util.WeakHashMap<Any, Long>()

    private val HOLD = android.view.animation.Interpolator { 0f }

    /** Home icons being pushed, with their resting centres on screen. */
    private val pushed = java.util.WeakHashMap<android.view.View, FloatArray>()
    private var pushCollectedAt = 0L
    private var loggedPush = false
    private var loggedRim = false
    @Volatile private var launcherRefRaw: java.lang.ref.WeakReference<Any>? = null
    /**
     * The launcher activity (r28: never a destroyed one). A configuration change (dark mode, wallpaper colours, font size)
     * recreates it; the old activity stayed referenced here (it was only replaced when null), so the home blur went onto the
     * dead activity's window and every drag/close after it showed a SHARP home (s7a dk_s1, lt_s1: dock sharpness 4.5 vs 0.4).
     */
    private var launcherRef: java.lang.ref.WeakReference<Any>?
        get() = launcherRefRaw?.takeIf { (it.get() as? android.app.Activity)?.isDestroyed != true }
        set(v) { launcherRefRaw = v }
    private fun liveContainer(o: Any?): Any? = o?.takeIf { (it as? android.app.Activity)?.isDestroyed != true }
    /** r28: the launcher window surface the home blur layer hangs off (a recreated launcher has a new one). */
    @Volatile private var homeBlurParent: android.view.SurfaceControl? = null

    private fun homeIcons(hidden: Boolean = false): List<android.view.View> {
        val l = launcherRef?.get() ?: liveContainer(depthCtl?.let { runCatching { XposedHelpers.getObjectField(it, "mContainer") }.getOrNull() }) ?: return emptyList()
        val out = ArrayList<android.view.View>()
        fun addFrom(container: Any?) {
            val g = container as? android.view.ViewGroup ?: return
            for (i in 0 until g.childCount) g.getChildAt(i)?.let { if (hidden || it.visibility == android.view.View.VISIBLE) out.add(it) }
        }
        runCatching {
            // Fields, not getters: this launcher build has no getWorkspace()/getHotseat() (renamed).
            val ws = XposedHelpers.getObjectField(l, "mWorkspace") as android.view.ViewGroup
            val cur = runCatching { XposedHelpers.callMethod(ws, "getCurrentPage") as Int }.getOrElse { XposedHelpers.getIntField(ws, "mCurrentPage") }
            val page = ws.getChildAt(cur) as android.view.ViewGroup
            addFrom(page.getChildAt(0))
        }.onFailure { if (!loggedPush || trace()) log("push ws: $it (${l.javaClass.name})") }
        runCatching { addFrom((XposedHelpers.getObjectField(l, "mHotseat") as android.view.ViewGroup).getChildAt(0)) }
            .onFailure { if (!loggedPush || trace()) log("push hs: $it") }
        return out
    }

    /** r66 (Life): the slot icon's label alpha (BubbleTextView.setTextAlpha); false when the launcher has no such method. */
    private fun setLabelAlpha(v: android.view.View, a: Float): Boolean =
        runCatching { XposedHelpers.callMethod(v, "setTextAlpha", a); true }.getOrElse { if (!loggedLabel) { loggedLabel = true; log("label alpha: $it") }; false }
    private var loggedLabel = false
    /** r66 (Life): fade the docked icon's label in (180 ms). */
    private fun labelIn(v: android.view.View) {
        if (!com.omnipixel.shared.Life.on) { setLabelAlpha(v, 1f); return }
        android.animation.ValueAnimator.ofFloat(0f, 1f).apply { duration = 180L
            addUpdateListener { a -> setLabelAlpha(v, a.animatedValue as Float) }
            addListener(object : android.animation.AnimatorListenerAdapter() { override fun onAnimationCancel(animation: android.animation.Animator) { setLabelAlpha(v, 1f) } })
            start() }
    }
    /** r66: the slot icon's pulse ran past the close thread's end: ease what is left back to 1. */
    private fun settleSlot(v: android.view.View) {
        v.animate().scaleX(1f).scaleY(1f).setDuration(120L).setInterpolator(android.view.animation.DecelerateInterpolator()).start()
    }
    private var rippleAnim: android.animation.ValueAnimator? = null
    private val rippleViews = java.util.WeakHashMap<android.view.View, FloatArray>()
    private fun stopRipple() {
        rippleAnim?.cancel(); rippleAnim = null
        for ((v, _) in rippleViews) { v.translationX = 0f; v.translationY = 0f; v.scaleX = 1f; v.scaleY = 1f }
        rippleViews.clear()
    }
    /**
     * r66 (Life): the icons around the slot are nudged outward and swell a little as the icon docks, then spring back
     * (ColorOS ItemsRippleAnimator: 30 ms a level, nearby scale-out <= 1.07). Strength Life.p.ripple; flag noripple.
     */
    private fun rippleNeighbours(target: android.graphics.RectF, slot: android.view.View?) {
        val lp = com.omnipixel.shared.Life
        if (!lp.on || lp.noRipple || lp.p.ripple <= 0f || noPush) return
        runCatching {
            stopRipple()
            val sw = android.content.res.Resources.getSystem().displayMetrics.widthPixels.toFloat()
            val cell = maxOf(target.width(), 0.2f * sw) * 1.25f
            for (v in homeIcons()) {
                if (v === slot || v.width <= 0) continue
                if (pushed.containsKey(v)) continue
                val loc = IntArray(2); v.getLocationOnScreen(loc)
                val dx = loc[0] - v.translationX + v.width / 2f - target.centerX(); val dy = loc[1] - v.translationY + v.height / 2f - target.centerY()
                val d = kotlin.math.sqrt(dx * dx + dy * dy)
                if (d < 1f || d > cell * 2.3f) continue
                val lvl = d / cell
                val fall = kotlin.math.exp(-(lvl - 1f).coerceAtLeast(0f) * 1.1f)
                rippleViews[v] = floatArrayOf(dx / d, dy / d, fall, (lvl - 1f).coerceAtLeast(0f) * 30f)
            }
            if (rippleViews.isEmpty()) return
            val amp = lp.p.ripple
            val rd = (700f * lp.p.rippleT).toLong()
            rippleAnim = android.animation.ValueAnimator.ofFloat(0f, rd.toFloat()).apply {
                duration = rd; interpolator = null
                addUpdateListener { a ->
                    val t = a.animatedValue as Float
                    for ((v, r) in rippleViews) {
                        val e = lp.rippleAt(t - r[3]) * r[2] * amp
                        v.translationX = r[0] * 0.013f * sw * e; v.translationY = r[1] * 0.013f * sw * e
                        val sc = 1f + 0.03f * e; v.scaleX = sc; v.scaleY = sc
                    }
                }
                addListener(object : android.animation.AnimatorListenerAdapter() {
                    override fun onAnimationEnd(animation: android.animation.Animator) { if (rippleAnim === animation) { rippleAnim = null; for ((v, _) in rippleViews) { v.translationX = 0f; v.translationY = 0f; v.scaleX = 1f; v.scaleY = 1f }; rippleViews.clear() } }
                })
                start()
            }
        }.onFailure { log("ripple: $it") }
    }
    /** Push the home's icons away from [pill] (screen px) by [amount] (0..1). */
    private fun pushIcons(pill: android.graphics.RectF, amount: Float) {
        trace(); if (noPush) return
        if (!pill.isEmpty && amount > 0.001f) {
            if (rippleAnim != null) stopRipple()
            val now = android.os.SystemClock.uptimeMillis()
            if (pushed.isEmpty() || now - pushCollectedAt > 2000L) {
                pushCollectedAt = now
                for (v in homeIcons()) if (v !in pushed) {
                    val loc = IntArray(2); v.getLocationOnScreen(loc)
                    pushed[v] = floatArrayOf(loc[0] - v.translationX + v.width / 2f, loc[1] - v.translationY + v.height / 2f)
                }
            }
        }
        if (pushed.isEmpty()) { if (!loggedPush) { loggedPush = true; log("push: no home icons found (depthCtl=${depthCtl != null})") }; return }
        if (!loggedPush) { loggedPush = true; log("push: ${pushed.size} icons") }
        val pm = com.omnipixel.shared.PillMotion
        val sw = android.content.res.Resources.getSystem().displayMetrics.widthPixels.toFloat()
        val hw = (pill.width() / 2f).coerceAtLeast(1f); val hh = (pill.height() / 2f).coerceAtLeast(1f)
        for ((v, c) in pushed) {
            val dx = c[0] - pill.centerX(); val dy = c[1] - pill.centerY()
            // Distance from the pill's edge, in screen widths.
            val gx = (kotlin.math.abs(dx) - hw).coerceAtLeast(0f); val gy = (kotlin.math.abs(dy) - hh).coerceAtLeast(0f)
            val gap = kotlin.math.sqrt(gx * gx + gy * gy) / sw
            val f = if (amount <= 0.001f) 0f else pm.pushAt(gap) * amount * pushScale
            val len = kotlin.math.sqrt(dx * dx + dy * dy).coerceAtLeast(1f)
            v.translationX = dx / len * pm.PUSH * sw * f
            v.translationY = dy / len * pm.PUSH * sw * f
            val sq = (1f - pm.PUSH_SQUASH * f) * (presses[v]?.dip ?: 1f)
            v.scaleX = sq; v.scaleY = sq
        }
    }

    /** Reference landing: the icon arrives ~1.35x its slot and shrinks back into it. */
    private fun settleIcon(target: android.graphics.RectF) {
        runCatching {
            val v = homeIcons().minByOrNull { v ->
                val loc = IntArray(2); v.getLocationOnScreen(loc)
                val dx = loc[0] + v.width / 2f - target.centerX(); val dy = loc[1] + v.height / 2f - target.centerY()
                dx * dx + dy * dy
            } ?: return
            val loc = IntArray(2); v.getLocationOnScreen(loc)
            val dx = loc[0] + v.width / 2f - target.centerX(); val dy = loc[1] + v.height / 2f - target.centerY()
            if (dx * dx + dy * dy > v.width * v.width) return
            val pm = com.omnipixel.shared.PillMotion
            v.animate().cancel()
            v.scaleX = pm.LAND_SCALE; v.scaleY = pm.LAND_SCALE
            v.animate().scaleX(1f).scaleY(1f).setDuration(pm.LAND_MS).setInterpolator(android.view.animation.DecelerateInterpolator(1.6f)).start()
        }.onFailure { log("settle: $it") }
    }

    /**
     * Blur the home (icons, dock, wallpaper) by [k] during the drag and the close: one compositor blur
     * layer on top of the launcher's own content (cheap; a view blur re-rendered the home every frame).
     */
    @Volatile private var homeBlurLayer: android.view.SurfaceControl? = null
    private var homeBlurR = -1
    /** The share of the full home blur last set (homeBlur's k). */
    private var homeBlurK = 0f
    /** r51: the blur layer draws a blur region at opacity [homeBlurA] (< 1: the close's cross-fade to the sharp home, Motion.closeBlurA). */
    private var homeBlurA = 1f
    private var homeBlurRegion = false
    /** The last homeBlur call was a close's cross-fade ([fade]): a hold / launch taking over keeps reading k the same way. */
    @Volatile private var homeBlurFade = false
    private var blurRegionObj: Any? = null
    private fun blurRegionList(r: Int, a: Float, w: Int, h: Int): java.util.ArrayList<Any> {
        // (one region object, its setters per frame: the transaction copies it when setBlurRegions is called)
        val o = blurRegionObj ?: XposedHelpers.newInstance(Class.forName("android.view.RoundedRectBlurRegion")).also {
            XposedHelpers.callMethod(it, "setCornerRadii", 0f); blurRegionObj = it }
        XposedHelpers.callMethod(o, "setBounds", android.graphics.RectF(0f, 0f, w.toFloat(), h.toFloat()))
        XposedHelpers.callMethod(o, "setBlurRadius", r.toFloat())
        XposedHelpers.callMethod(o, "setAlpha", a)
        return java.util.ArrayList<Any>().apply { add(o) }
    }
    private fun homeBlur(k: Float, desiredNs: Long = 0L, zoom: Float = k, fade: Boolean = false) { synchronized(closeLock) {
        runCatching {
            val l = launcherRef?.get() ?: liveContainer(depthCtl?.let { XposedHelpers.getObjectField(it, "mContainer") }) ?: return
            val dl = XposedHelpers.callMethod(l, "getDragLayer") as android.view.View
            // r28: the layer (and the zoom) belong to an old launcher window: start over on the current one.
            val curParent = launcherSurface()
            if (homeBlurLayer != null && curParent != null && homeBlurParent != null && curParent !== homeBlurParent) {
                if (trace()) log("trace home blur: launcher window changed")
                removeHomeBlur()
            }
            // r51: in a close's cross-fade k is the blur's opacity, drawn over a radius of Motion.fadeRadius(k) (A/B: r50blur).
            val fadeOn = fade && !Motion.r50Blur && !Motion.r19Look && !oldBlurFade
            val a = if (fadeOn) k.coerceIn(0f, 1f) else 1f
            val share = if (fadeOn) Motion.fadeRadius(k) else k
            val r = if (k <= 0.002f) 0 else (share * (if (oldBlurFade) Motion.OPEN_HOME_BLUR_PX else Motion.HOME_BLUR_LAYER_PX) * dl.width.coerceAtLeast(1) / 1080f).toInt()
            homeBlurK = k; homeBlurFade = fadeOn; homeBlurAt = android.os.SystemClock.uptimeMillis()
            if (r <= 0) { removeHomeBlur(); return }
            val useRegion = a < 0.999f
            // r20: the home (the launcher's whole window: icons, clock, the blur layer itself) zoomed in about the screen centre.
            val z = if (Motion.r19Look) 0f else zoom.coerceIn(if (com.omnipixel.shared.Life.on) -0.05f else 0f, 1f)
            val S = 1f + Motion.HOME_ZOOM * z
            // r43: the wallpaper's own zoom (see wallCap): down at once, back up over ~140 ms (never a jump)
            run { val nowU = android.os.SystemClock.uptimeMillis()
                if (wallCutAt != 0L && wallCapTarget < wallCap + 0.0005f && !oldWallRamp) {
                    // r53: a cut's eased zoom-out (see the cut in closeStep)
                    wallCap = minOf(wallCap, wallCutFrom * (1f - smooth01((nowU - wallCutAt) / 140f)))
                    if (nowU - wallCutAt >= 140L) { wallCap = wallCapTarget; wallCutAt = 0L }
                } else if (oldWallRamp) { val dt = (nowU - wallCapAt).coerceIn(0L, 50L).toFloat()
                    wallCap = if (wallCapTarget > wallCap) minOf(wallCapTarget, wallCap + dt / 140f) else wallCapTarget }
                else if (wallCapTarget > wallCap + 0.0005f) { wallCutAt = 0L
                    // r50: an eased ramp from where it is, timed from the ramp's own start. The linear one advanced by the time since
                    // the last homeBlur call (up to 50 ms: a 0.36 step when the relaunch after a cut came after a pause) and
                    // started at full speed: the relaunch zoomed the blurred wallpaper in within 1-4 frames (s11 rd70). A/B: oldwallramp.
                    if (wallRampTo != wallCapTarget || wallRampAt == 0L) { wallRampFrom = wallCap; wallRampTo = wallCapTarget; wallRampAt = nowU }
                    wallCap = wallRampFrom + (wallRampTo - wallRampFrom) * smooth01((nowU - wallRampAt) / WALL_RAMP_MS)
                } else { wallCap = wallCapTarget; wallRampAt = 0L }
                wallCapAt = nowU }
            val Sw = (1f + (S - 1f) * (if (oldWallCap) 1f else wallCap)).coerceAtLeast(1f)
            val zoomChanged = kotlin.math.abs(S - homeZoomS) >= 0.0005f || kotlin.math.abs(Sw - homeWallS) >= 0.0005f
            if (trace()) log("trace homeBlur k=${"%.2f".format(k)} r=$r a=${"%.2f".format(a)} zoom=${"%.2f".format(z)} Sw=${"%.3f".format(Sw)} S=${"%.3f".format(S)} was=${"%.3f".format(homeZoomS)} surf=${launcherSurface() != null} r19=${Motion.r19Look}")
            if (r == homeBlurR && !zoomChanged && useRegion == homeBlurRegion && kotlin.math.abs(a - homeBlurA) < 0.002f) return
            var sc = homeBlurLayer
            val t = android.view.SurfaceControl.Transaction()
            if (zoomChanged) {
                val parent = launcherSurface()
                if (parent != null) {
                    val cx = dl.width / 2f; val cy = dl.height / 2f
                    if (surfZoom) {
                        XposedHelpers.callMethod(t, "setMatrix", parent, S, 0f, 0f, S)
                        t.setPosition(parent, cx * (1f - S), cy * (1f - S))
                        zoomSurface = parent
                    } else setViewZoom(dl.rootView, S)
                    homeZoomS = S; homeZoomZ = z; homeZoomC[0] = cx; homeZoomC[1] = cy
                    wallSurface?.takeIf { it.isValid && !noWallZoom }?.let { w ->
                        XposedHelpers.callMethod(t, "setMatrix", w, Sw, 0f, 0f, Sw)
                        t.setPosition(w, cx * (1f - Sw), cy * (1f - Sw))
                        zoomWall = w; homeWallS = Sw
                        sendWallZoom(dl, Sw, cx, cy)
                    }
                }
            }
            if (sc == null || !sc.isValid) {
                val vri = XposedHelpers.callMethod(dl, "getViewRootImpl") ?: return
                val parent = XposedHelpers.callMethod(vri, "getSurfaceControl") as android.view.SurfaceControl
                if (!parent.isValid) return
                val b = android.view.SurfaceControl.Builder().setName("OmniPixel home blur").setParent(parent).setHidden(false)
                XposedHelpers.callMethod(b, "setEffectLayer")
                sc = b.build(); homeBlurLayer = sc; homeBlurParent = parent
                t.setLayer(sc, Int.MAX_VALUE)
                t.setCrop(sc, android.graphics.Rect(0, 0, dl.width, dl.height))
                // Only this layer: a newer one (the next gesture) must not be cut off by this timer.
                val mine = sc
                android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({ if (homeBlurLayer === mine) removeHomeBlur() }, 3000L)
                mainHandler.removeCallbacks(blurWatchdog); mainHandler.postDelayed(blurWatchdog, 100L)
            }
            if (useRegion) {
                if (r != homeBlurR || !homeBlurRegion || kotlin.math.abs(a - homeBlurA) >= 0.002f)
                    XposedHelpers.callMethod(t, "setBlurRegions", sc, blurRegionList(r, a, dl.width, dl.height))
                if (!homeBlurRegion) XposedHelpers.callMethod(t, "setBackgroundBlurRadius", sc, 0)
            } else {
                if (homeBlurRegion) XposedHelpers.callMethod(t, "setBlurRegions", sc, java.util.ArrayList<Any>())
                if (r != homeBlurR || homeBlurRegion) XposedHelpers.callMethod(t, "setBackgroundBlurRadius", sc, r)
            }
            stamp(t, desiredNs)
            t.apply()
            homeBlurR = r; homeBlurA = a; homeBlurRegion = useRegion
        }.onFailure { if (!loggedPush) log("home blur: $it") }
    } }

    @Volatile private var keepBlur = false
    @Volatile private var gestureEndAt = 0L
    /**
     * r67: the last end target was not HOME (quick switch, recents, back to the app). The release bridge / pre card (drag cards
     * carried on at their speed) then stay off: Pixel animates the card to its end itself, and a quick switch's first card read as
     * moving 14 px/ms sideways: 4 bridged cards flew right while Pixel's put it back, every other vsync (s25/a3 d1qs: the Phone card
     * flickering between two places for ~100 ms; s25/t1 l1qs on r66z8 the same). A/B: r66lift.
     */
    @Volatile private var endNotHome = false
    /** r68 A/B: r67qs = the finger-up's out-of-frame build of a quick switch goes to r59's full-screen card again. */
    @Volatile private var r67Qs = false
    @Volatile private var homeBlurAt = 0L
    @Volatile private var blurFadeOutAt = 0L
    private var blurFadeFrom = 0f; private var blurFadeZ = 0f
    /** r55d: fade the home blur and zoom out (main thread), unless a close, an open or a hold takes the home over meanwhile. */
    private fun startBlurFadeOut() {
        if (homeBlurLayer == null || openBlurOn) return
        blurFadeOutAt = android.os.SystemClock.uptimeMillis(); blurFadeFrom = homeBlurK; blurFadeZ = homeZoomZ
        mainHandler.removeCallbacks(blurFadeOut); mainHandler.post(blurFadeOut)
    }
    private val blurFadeOut = object : Runnable { override fun run() {
        val at = blurFadeOutAt; if (at == 0L) return
        val now = android.os.SystemClock.uptimeMillis()
        if (openBlurOn || lastCloseFrame > at || holdActive(now) || homeBlurLayer == null) { blurFadeOutAt = 0L; return }
        val k = 1f - smooth01((now - at) / 150f)
        if (k <= 0.01f) { blurFadeOutAt = 0L; removeHomeBlur(); if (trace()) log("trace blur faded out (end target)"); return }
        homeBlur(blurFadeFrom * k, 0L, blurFadeZ * k)
        mainHandler.postDelayed(this, 11L)
    } }
    /** r55d: a blur layer nothing has refreshed for 300 ms after its gesture ended (no open, close or hold): removed. */
    private val blurWatchdog = object : Runnable { override fun run() {
        if (homeBlurLayer == null) return
        val now = android.os.SystemClock.uptimeMillis()
        val gestureOver = gestureEndAt >= dragLastT || now - dragLastT > 1500L
        if (!keepBlur && gestureOver && now - homeBlurAt > 300L && !openBlurOn && !holdActive(now) && now - lastCloseFrame > 300L && blurFadeOutAt == 0L) {
            if (trace()) log("trace blur watchdog: stale layer removed"); removeHomeBlur(); return
        }
        mainHandler.postDelayed(this, 100L)
    } }
    private fun removeHomeBlur() { synchronized(closeLock) {
        val sc = homeBlurLayer ?: return
        if (trace()) log("trace home blur off " + Throwable().stackTrace.drop(1).take(4).joinToString(" < ") { "${it.methodName}:${it.lineNumber}" })
        homeBlurLayer = null; homeBlurR = -1; homeBlurA = 1f; homeBlurRegion = false
        runCatching {
            val t = android.view.SurfaceControl.Transaction()
            // r25: a face layered relative to this layer is not drawn once it is gone (a one-frame blink as the blur ended):
            // it moves to the top of the launcher window in the same transaction.
            if (!oldLand) for (f in faces.values) if (f.isValid) t.setLayer(f, Int.MAX_VALUE)
            if (sc.isValid) t.reparent(sc, null); resetZoom(t); t.apply(); sc.release()
        }
    } }
    /** The launcher window's zoom (homeBlur): scale S about (homeZoomC), its share z of HOME_ZOOM, and the surface it is on. */
    @Volatile private var homeZoomS = 1f
    @Volatile private var homeZoomZ = 0f
    private val homeZoomC = FloatArray(2)
    @Volatile private var zoomSurface: android.view.SurfaceControl? = null
    @Volatile private var openZoomK = 0f
    private fun resetZoom(t: android.view.SurfaceControl.Transaction) {
        zoomView?.get()?.let { setViewZoom(it, 1f) }
        val zs = zoomSurface
        if (zs == null && zoomWall == null) { homeZoomS = 1f; homeZoomZ = 0f; return }
        if (zs != null && zs.isValid) { XposedHelpers.callMethod(t, "setMatrix", zs, 1f, 0f, 0f, 1f); t.setPosition(zs, 0f, 0f) }
        zoomWall?.let { w -> if (w.isValid) { XposedHelpers.callMethod(t, "setMatrix", w, 1f, 0f, 0f, 1f); t.setPosition(w, 0f, 0f) } }
        zoomSurface = null; zoomWall = null; homeZoomS = 1f; homeZoomZ = 0f; homeWallS = 1f
    }
    /**
     * r43: share of the home zoom the WALLPAPER surface gets. Every close showed one frame of the wallpaper unzoomed (top strip luma
     * 125 -> 165 -> 135, s10e/f1-f3, s10k/re150*; none with noearly or nowallzoom): our early end finishes Pixel's recents
     * transition, and the shell's finish transaction puts the wallpaper token back to identity; our next frame re-zoomed it.
     * The wallpaper now reaches 1.0 by tau ~195 (before the finish, >= ~20 ms after the early end at tau ~170) while the icons
     * keep their own zoom curve (both are blurred then). Not while a hold or a launch keeps the home zoomed. A/B: oldwallcap.
     */
    @Volatile private var wallCap = 1f
    @Volatile private var homeWallS = 1f
    @Volatile private var wallCapAt = 0L
    @Volatile private var wallCapTarget = 1f
    @Volatile private var wallRampFrom = 1f
    @Volatile private var wallRampTo = 1f
    @Volatile private var wallRampAt = 0L
    @Volatile private var oldWallRamp = false
    @Volatile private var wallCutAt = 0L
    @Volatile private var wallCutFrom = 0f
    @Volatile private var noShellWall = false
    private var wallSentS = 1f
    private var wallSentAt = 0L
    /**
     * r53: while a close can still be cut by a tap (released, not yet ended early), SystemUI gets the wallpaper's zoom: a cut
     * finishes the recents transition with the touch itself, and WM's finish transaction put the wallpaper token back to 1x in
     * one frame (top strip luma 127 -> 182, s12/wr); PillShell writes this zoom into that finish transaction instead.
     */
    private fun sendWallZoom(dl: android.view.View, s: Float, cx: Float, cy: Float) {
        if (noShellWall || flyingClose) return
        val now = android.os.SystemClock.uptimeMillis()
        if (now - lastCloseFrame > 60L) return
        if (kotlin.math.abs(s - wallSentS) < 0.003f && (now - wallSentAt < 40L || s <= 1.001f)) return
        wallSentS = s; wallSentAt = now
        // (r53f: sent from its own thread: sendBroadcast is a binder call into system_server, and done inline on the close thread
        // before its transaction's apply it cost frames under load: s13/ab53 aflick4/13 held at tau ~140, 0/16 with noshellwall.)
        val ctx = dl.context
        ipcHandler.post { runCatching {
            ctx.sendBroadcast(android.content.Intent(PillShell.ACTION_WALL).setPackage(com.omnipixel.shared.Ipc.SYSTEMUI_PKG)
                .addFlags(android.content.Intent.FLAG_RECEIVER_FOREGROUND).putExtra("s", s).putExtra("cx", cx).putExtra("cy", cy).putExtra("at", now))
        }.onFailure { log("wall to shell: $it") } }
    }
    private val ipcHandler by lazy { android.os.Handler(android.os.HandlerThread("OmniPixel ipc").also { it.start() }.looper) }
    private const val WALL_RAMP_MS = 200f
    @Volatile private var oldWallCap = false
    /**
     * r22: the launcher's home is zoomed as a view transform of its root view (pivot: its centre), not by scaling its window
     * surface: SurfaceFlinger maps input through the window surface's transform, so a tap during the landing reached the
     * launcher displaced (668,880 -> 700,952 down, 727,1011 up, s6b/k18-k21: moved between down and up, the click on the face's
     * icon could miss or turn into a drag). The wallpaper (no input of ours) keeps its surface zoom. A/B: surfzoom.
     */
    @Volatile private var zoomView: java.lang.ref.WeakReference<android.view.View>? = null
    @Volatile private var viewZoomTarget = 1f
    @Volatile private var surfZoom = false
    private val applyViewZoom = Runnable {
        val v = zoomView?.get() ?: return@Runnable
        val S = viewZoomTarget
        if (v.scaleX != S || v.scaleY != S) { v.pivotX = v.width / 2f; v.pivotY = v.height / 2f; v.scaleX = S; v.scaleY = S }
    }
    private fun setViewZoom(v: android.view.View, S: Float) {
        zoomView = java.lang.ref.WeakReference(v); viewZoomTarget = S
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) applyViewZoom.run()
        else { v.removeCallbacks(applyViewZoom); v.post(applyViewZoom) }
    }
    /** The wallpaper token's surface (a handle of ours, from the last launch's wallpaper target) and the one we zoomed. */
    @Volatile private var wallSurface: android.view.SurfaceControl? = null
    @Volatile private var zoomWall: android.view.SurfaceControl? = null
    private var noWallZoom = false
    @Volatile private var noGapWall = false

    private fun resetIcons() {
        if (pushed.isEmpty()) return
        for (v in pushed.keys) { v.translationX = 0f; v.translationY = 0f; v.scaleX = 1f; v.scaleY = 1f }
        pushed.clear()
    }
    private class PillFrame(val leash: Any, val matrix: android.graphics.Matrix, val crop: android.graphics.Rect, val radius: Float,
        val sx: Float = 1f, val sy: Float = 1f, val rim: Float = 0f,
        val icon: CloseIcon? = null, val iconK: Float = 0f, val pill: android.graphics.RectF? = null, val rScreen: Float = 0f,
        val prepareRim: Boolean = false) {
        /** r25: the landing face's own fade (1 = as iconK says): it cross-fades into the slot icon as it settles. */
        var faceA = 1f
        /** r25: after the early end the face is layered on the home blur layer, not on the app's (detached) leash. */
        var faceOnBlur = false
        /** r38: share of the face's backdrop blur (off before the slot icon shows under it: it blurred the slot's glyph). */
        var faceBlurK = 1f
        /** r70: the app's own alpha on the open (under the open's icon face). */
        var appA = 1f
    }

    /** The frosted glass rim (reference: the pill's edge is a blurred, smeared band): 4 blur strips on the app's leash. */
    private val rims = java.util.Collections.synchronizedMap(java.util.WeakHashMap<android.view.SurfaceControl, Array<android.view.SurfaceControl>>())
    private val rimBuilding = java.util.Collections.synchronizedSet(java.util.Collections.newSetFromMap(java.util.WeakHashMap<android.view.SurfaceControl, Boolean>()))
    private val rimHandler: android.os.Handler by lazy { val t = android.os.HandlerThread("OmniPixel rim"); t.start(); android.os.Handler(t.looper) }
    /** 4 blur strips, then two rings of milky white (wide and narrow: a soft step towards the edge); hidden until placed. */
    private fun buildRim(leash: android.view.SurfaceControl): Array<android.view.SurfaceControl> {
        val strips = Array(12) {
            val b = android.view.SurfaceControl.Builder().setName("OmniPixel pill rim").setParent(leash).setHidden(false)
            XposedHelpers.callMethod(b, "setEffectLayer")
            b.build()
        }
        // (fully transparent until the first frame that places them)
        val t = android.view.SurfaceControl.Transaction(); for (s in strips) t.setAlpha(s, 0f); t.apply()
        rims[leash] = strips
        android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({ removeRim(leash) }, 2500L)
        return strips
    }
    private fun buildRimAsync(leash: android.view.SurfaceControl) {
        if (!rimBuilding.add(leash)) return
        rimHandler.post { runCatching { if (leash.isValid && rims[leash] == null) buildRim(leash) }.onFailure { log("rim build: $it") }; rimBuilding.remove(leash) }
    }

    private fun applyRim(tx: android.view.SurfaceControl.Transaction, leash: android.view.SurfaceControl, f: PillFrame) {
        val pm = com.omnipixel.shared.PillMotion
        var strips = rims[leash]
        // Built while the pill is still hidden (Pixel's progress-0 frames, rim 0): building 12 layers in the
        // pill's first frame made that frame late, and it stayed on screen for two frames.
        if (f.rim <= 0.01f && (strips != null || !f.prepareRim)) { if (strips != null) for (s in strips) tx.setAlpha(s, 0f); return }
        if (strips == null) {
            if (!leash.isValid) return
            // r32: built on a worker thread (12 synchronous createSurface calls took 14 ms when a back gesture's close needed
            // them on the close thread, s9b/tb3: that tick's frames merged, a held frame mid-close); the rim joins a frame or
            // two later (it ramps in over 80 ms anyway). A/B: debug.omnipixel.motion=syncrim.
            if (!syncRim) { buildRimAsync(leash); return }
            strips = buildRim(leash)
            if (f.rim <= 0.01f) { for (s in strips) tx.setAlpha(s, 0f); return }
        }
        val W = f.crop.width().toFloat(); val H = f.crop.height().toFloat()
        // (r62: the crop no longer starts at 0, 0: the rim follows it)
        val ox = f.crop.left; val oy = f.crop.top
        fun ring(px: Float): Array<android.graphics.Rect> {
            val rw = (px / f.sx).coerceAtMost(W / 3f); val rh = (px / f.sy).coerceAtMost(H / 3f)
            return arrayOf(
                android.graphics.Rect(0, 0, rw.toInt(), H.toInt()),
                android.graphics.Rect((W - rw).toInt(), 0, W.toInt(), H.toInt()),
                android.graphics.Rect(rw.toInt(), 0, (W - rw).toInt(), rh.toInt()),
                android.graphics.Rect(rw.toInt(), (H - rh).toInt(), (W - rw).toInt(), H.toInt())).also { a -> for (r in a) r.offset(ox, oy) }
        }
        val rects = ring(pm.RIM_PX) + ring(pm.RIM_PX) + ring(pm.RIM_PX * 0.5f)
        val white = floatArrayOf(1f, 1f, 1f)
        for (i in 0 until 12) {
            val s = strips[i]
            if (!s.isValid) continue
            tx.setCrop(s, rects[i])
            tx.setLayer(s, 1000 + i)
            if (i < 4) {
                tx.setAlpha(s, f.rim)
                XposedHelpers.callMethod(tx, "setBackgroundBlurRadius", s, if (noRimBlur) 0 else pm.RIM_BLUR_PX.toInt())
            } else {
                XposedHelpers.callMethod(tx, "setColor", s, white)
                tx.setAlpha(s, f.rim * pm.RIM_WHITE)
            }
        }
    }

    /** The closing app's icon, drawn for the pill's face: on a buffer twice the icon's size, filled with the tile's colour. */
    private class CloseIcon(val bitmap: android.graphics.Bitmap, val iconPx: Int, val tileFrac: Float, val radiusFrac: Float) {
        /** r71: an opaque tile (Life.opaqueTile) rather than the glass tint (see makeFace). */
        var opaque = false
        /** Its layer (hidden until placed), made off the main thread. */
        @Volatile var sc: android.view.SurfaceControl? = null
    }

    /** Prepares the landing icon off the main thread (its first frames must not wait on it); [done] gets it. */
    /**
     * r53e: the slow part of closeIcon's main-thread work (finding the home icon among all views, the wallpaper colours: a binder
     * call) done while the app is up. Neither the face's layer (the launcher's window has no surface while it is stopped:
     * prepareFace's closeIcon returned at launcherSurface()) nor the icon's Picture (a glass icon drawn while the home is
     * hidden reads as a solid blue tile: its glyph came out as a filled square, s13/r53d) can be made then. A/B: lateface.
     */
    private class FaceRecipe(val r: android.graphics.RectF, val v: java.lang.ref.WeakReference<android.widget.TextView>, val rgb: Int, val solid: Boolean = false, val dock: Boolean = false)
    @Volatile private var faceRecipe: FaceRecipe? = null
    private fun closeIcon(target: android.graphics.RectF, done: (CloseIcon) -> Unit) { runCatching {
        val fr = faceRecipe?.takeIf { !lateFace && kotlin.math.abs(it.r.centerX() - target.centerX()) < target.width() / 2f &&
            kotlin.math.abs(it.r.centerY() - target.centerY()) < target.height() / 2f }
        val vr = fr?.v?.get()?.takeIf { it.isAttachedToWindow }
        if (vr != null && trace()) log("trace face from recipe")
        val all = if (vr != null) emptyList() else homeIcons(hidden = true)
        if (vr == null && all.isEmpty()) { log("icon face: no home icons (launcher=${launcherRef?.get()?.javaClass?.simpleName})"); return }
        val v = vr ?: all.minByOrNull { v ->
            val loc = IntArray(2); v.getLocationOnScreen(loc)
            val dx = loc[0] - v.translationX + v.width / 2f - target.centerX(); val dy = loc[1] - v.translationY + v.height / 2f - target.centerY()
            dx * dx + dy * dy
        } as? android.widget.TextView ?: run { log("icon face: nearest is not a TextView"); return }
        val d = runCatching { XposedHelpers.getObjectField(v, "mIcon") as android.graphics.drawable.Drawable }.getOrNull() ?: v.compoundDrawables.getOrNull(1)
            ?: run { log("icon face: no drawable on ${v.javaClass.simpleName}"); return }
        // r69 (Session 27): in dark mode the dock's icons are opaque themed tiles (dark lavender ~(78,71,156) on the 7a), not the grid's
        // glass: the face's glass tint (82 % over its own backdrop blur of the bright dock) landed lighter and settled into the icon.
        // A dock face in night mode takes the icon's own tile colour (see makeFace). A/B: r68dock.
        val solid = fr?.solid ?: (!r68Dock && isNight(v.context) && generateSequence(v.parent) { it.parent }.any { it.javaClass.name.contains("Hotseat") })
        val dock = fr?.dock ?: generateSequence(v.parent) { it.parent }.any { it.javaClass.name.contains("Hotseat") }
        if (trace()) log("trace face night=${isNight(v.context)} solid=$solid chain=${generateSequence(v.parent) { it.parent }.take(4).joinToString(">") { it.javaClass.simpleName }} cf=${d.colorFilter} da=${d.alpha} va=${v.alpha} d=${d.javaClass.simpleName}")
        val b = target.width().toInt().coerceIn(48, 512)
        // The icon holds hardware bitmaps: record it, render on the GPU, copy back for reading.
        val pic = android.graphics.Picture()
        // A fresh copy: the flying icon's own drawable is hidden (alpha 0) while the close runs.
        // r71 (Session 29): drawn from a FRESH copy of the drawable (constantState.newDrawable): made during a swipe (r71's face at the
        // drag's start) or at a touch, the live drawable came out as a dark filled square in the tile (s29/w2 md_rows.jpg, s28/life1 g2.jpg).
        val fresh = if (r70Prep && r70Face) null else runCatching { d.constantState?.newDrawable(v.resources)?.mutate() }.getOrNull()
        if (fresh != null) { fresh.setBounds(0, 0, b, b); fresh.alpha = 255; fresh.colorFilter = if (solid) d.colorFilter else null
            fresh.draw(pic.beginRecording(b, b)); pic.endRecording() }
        else run { val old = android.graphics.Rect(d.bounds); val a = d.alpha; val cf = d.colorFilter
            // (r69: a solid dock tile keeps the launcher's own colour filter: without it the themed tile read (58,19,130), on screen (75,69,153))
            d.setBounds(0, 0, b, b); d.alpha = 255; if (!solid) d.colorFilter = null
            d.draw(pic.beginRecording(b, b)); pic.endRecording()
            d.alpha = a; d.colorFilter = cf; d.bounds = old }
        val tileRgb = fr?.rgb ?: faceTileRgb(v.context)
        val parent = launcherSurface() ?: run { faceRecipe = FaceRecipe(android.graphics.RectF(target), java.lang.ref.WeakReference(v), tileRgb, solid, dock); if (trace()) log("trace face recipe kept"); return }
        val night = isNight(v.context); val tg = android.graphics.RectF(target)
        val scr = screenColFor(tg, night)
        Thread({ runCatching { makeFace(pic, b, parent, tileRgb, solid, dock, scr)?.let { cacheFace(tg, it, night); done(it) } }.onFailure { log("icon face: $it") } }, "OmniPixel icon").start()
    }.onFailure { log("icon face: $it") } }

    /**
     * r38: the glass tile's colour. On the 7a (Mt Fuji wallpaper) the slot icons read ~(84,143,210): ~65% of a light blue
     * (~124,179,255) over the blurred home. Not the drawable's own lavender (e4dfff, drawn alone = system_accent1_100: the
     * glass brightens the wallpaper behind it, which a lavender tint can't do with plain alpha blending). So: the wallpaper's
     * primary hue as a light pastel (saturation 0.5, value 1: 7cb3ff-ish for this wallpaper). fc<RRGGBB> overrides it.
     */
    private fun faceTileRgb(ctx: android.content.Context): Int {
        faceRgbOverride?.let { return it }
        val prim = runCatching { android.app.WallpaperManager.getInstance(ctx).getWallpaperColors(android.app.WallpaperManager.FLAG_SYSTEM)?.primaryColor?.toArgb() }.getOrNull()
        if (prim != null) wallPrim = prim
        val rgb = if (prim == null) 0xFF7CB3FF.toInt() else {
            val hsv = FloatArray(3); android.graphics.Color.colorToHSV(prim, hsv)
            // r68 (Session 26, s26/life1d dark grid: the landed face read (85,137,206) over a slot icon of (22,70,164) in dark mode, then
            // darkened into it over ~100 ms): in dark mode Pixel's glass tile is darker and more saturated (fill ~ (31,63,190) for this
            // wallpaper). A/B: r67tile.
            val night = !r67Tile && isNight(ctx)
            hsv[1] = if (hsv[1] < 0.08f) hsv[1] else if (night) FACE_TILE_SAT_NIGHT else FACE_TILE_SAT; hsv[2] = if (night) FACE_TILE_VAL_NIGHT else 1f
            android.graphics.Color.HSVToColor(hsv)
        }
        if (!loggedPal || trace()) { loggedPal = true; log("face tile: wallpaper primary ${prim?.let { Integer.toHexString(it) }} -> ${Integer.toHexString(rgb)}") }
        return rgb
    }
    private var loggedPal = false
    /** r71: the wallpaper's primary colour (last read), the backdrop the opaque tile is mixed with. */
    @Volatile private var wallPrim: Int? = null
    @Volatile private var faceRgbOverride: Int? = null
    private const val FACE_TILE_SAT = 0.5f
    private const val FACE_TILE_SAT_NIGHT = 0.84f
    private const val FACE_TILE_VAL_NIGHT = 0.74f
    /** r68 A/B: r67tile = the light-mode face tile in dark mode too. */
    @Volatile private var r67Tile = false
    /** r69 A/B: r68oblur = the open's home blur starts with Pixel's progress-0 frames (a frame before the pill). */
    @Volatile private var r68OBlur = false
    /** r69 A/B: r68dock = the glass face tile on the dock in dark mode too. */
    @Volatile private var r68Dock = false
    /** r69: the dark dock face tile's alpha over its backdrop blur (sa<pct>). */
    @Volatile private var solidA = 0.55f
    // (s27/dock2: the launcher view's own context still read day after `cmd uimode night yes`; any of the configurations counts)
    private fun isNight(ctx: android.content.Context): Boolean {
        fun n(c: android.content.res.Configuration?) = c != null && (c.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK) == android.content.res.Configuration.UI_MODE_NIGHT_YES
        return n(ctx.resources.configuration) || n(runCatching { ctx.applicationContext.resources.configuration }.getOrNull()) ||
            n(android.content.res.Resources.getSystem().configuration) ||
            runCatching { (ctx.getSystemService(android.content.Context.UI_MODE_SERVICE) as android.app.UiModeManager).nightMode == android.app.UiModeManager.MODE_NIGHT_YES }.getOrDefault(false)
    }

    /** r72: the commonest opaque colour (4-bit bins, then their mean) of the drawable pixels [px] (b x b) inside the tile; null if none. */
    private fun dominantTile(px: IntArray, b: Int, inside: (Float, Float) -> Boolean): Int? {
        val hist = HashMap<Int, Int>()
        for (i in px.indices) { val c0 = px[i]; if (android.graphics.Color.alpha(c0) < 250 || !inside((i % b) + 0.5f, (i / b) + 0.5f)) continue
            val q = c0 and 0xF0F0F0; hist[q] = (hist[q] ?: 0) + 1 }
        val q = hist.maxByOrNull { it.value }?.key ?: return null
        var rs = 0L; var gs = 0L; var bs = 0L; var cn = 0L
        for (c0 in px) if (android.graphics.Color.alpha(c0) >= 250 && (c0 and 0xF0F0F0) == q) { rs += android.graphics.Color.red(c0); gs += android.graphics.Color.green(c0); bs += android.graphics.Color.blue(c0); cn++ }
        return if (cn > 0) android.graphics.Color.rgb((rs / cn).toInt(), (gs / cn).toInt(), (bs / cn).toInt()) else null
    }
    @Volatile private var iconColRaw = false
    /**
     * r73 (Session 31, Life.screenCol): the home icons' on-screen tile colours. ~0.9 s after a close has landed (the home idle, no icon
     * touched, nothing flying) the display is captured once (android.window.ScreenCapture, API 37; the launcher holds
     * READ_FRAME_BUFFER) and every grid icon's tile is sampled on a ring between its glyph and its edge (commonest 4-bit colour, then
     * its mean). The themed grid icons are glass over the wallpaper here, so neither the drawable (lavender) nor the wallpaper estimate
     * is what lands; this is. Kept per icon rect and light / dark mode; a capture that overlapped a touch or a close is dropped.
     */
    private class ScrCol(val r: android.graphics.RectF, val rgb: Int, val night: Boolean)
    private val scrCols = ArrayList<ScrCol>()
    @Volatile private var iconDownAt = 0L
    /** r73 A/B: iscrraw = the sampled on-screen colour as the fill, without the face layer's alpha compensation. */
    @Volatile private var scrRaw = false
    /** r73e: the backdrop share in the compensation (scb<pct>, 35). */
    @Volatile private var scrBk = 0.35f
    private var loggedScr = false
    private val screenSample = Runnable { runCatching { sampleScreen() }.onFailure { log("screen colour: $it") } }
    private fun screenColFor(r: android.graphics.RectF, night: Boolean): Int? {
        if (!com.omnipixel.shared.Life.screenCol()) return null
        return synchronized(scrCols) { scrCols.lastOrNull { it.night == night && kotlin.math.abs(it.r.centerX() - r.centerX()) < r.width() / 2f &&
            kotlin.math.abs(it.r.centerY() - r.centerY()) < r.height() / 2f }?.rgb }
    }
    private fun sampleScreen() {
        if (!Motion.appMotion || !com.omnipixel.shared.Life.screenCol()) return
        val t0 = android.os.SystemClock.uptimeMillis()
        if (flyingClose || openBlurOn || t0 - lastCloseFrame < 500L || t0 - iconDownAt < 900L) return
        val icons = homeIcons().filterIsInstance<android.widget.TextView>().filter { v -> v.isShown && v.alpha > 0.99f &&
            generateSequence(v.parent) { it.parent }.none { it.javaClass.name.contains("Hotseat") } }
        if (icons.isEmpty()) return
        val ctx = icons[0].context; val night = isNight(ctx)
        val rects = icons.mapNotNull { v -> val d = v.compoundDrawables.getOrNull(1) ?: return@mapNotNull null
            val loc = IntArray(2); v.getLocationOnScreen(loc); val sz = d.bounds.width().toFloat(); if (sz < 16f) return@mapNotNull null
            val cx = loc[0] + v.width / 2f; val cy = loc[1] + v.paddingTop + d.bounds.height() / 2f
            android.graphics.RectF(cx - sz / 2f, cy - sz / 2f, cx + sz / 2f, cy + sz / 2f) }
        val disp = runCatching { ctx.display?.displayId }.getOrNull() ?: 0
        val pb = Class.forName("android.window.ScreenCapture\$ScreenCaptureParams\$Builder").getConstructor(Int::class.javaPrimitiveType).newInstance(disp)
        val params = pb.javaClass.getMethod("build").invoke(pb)
        val cap = Class.forName("android.window.ScreenCapture").getMethod("capture", params.javaClass, java.util.concurrent.Executor::class.java, android.os.OutcomeReceiver::class.java)
        val ex = java.util.concurrent.Executor { r -> Thread(r, "OmniPixel screen").start() }
        cap.invoke(null, params, ex, object : android.os.OutcomeReceiver<Any, Throwable> {
            override fun onResult(res: Any) { runCatching {
                val hb = res.javaClass.getMethod("getHardwareBuffer").invoke(res) as android.hardware.HardwareBuffer
                val cs = res.javaClass.getMethod("getColorSpace").invoke(res) as? android.graphics.ColorSpace
                val bmp = try { android.graphics.Bitmap.wrapHardwareBuffer(hb, cs)?.copy(android.graphics.Bitmap.Config.ARGB_8888, false) } finally { hb.close() } ?: return@runCatching
                val t1 = android.os.SystemClock.uptimeMillis()
                if (iconDownAt >= t0 || lastCloseFrame >= t0 || flyingClose || openBlurOn) { log("screen colour: dropped (home not idle)"); bmp.recycle(); return@runCatching }
                val out = ArrayList<ScrCol>()
                for (r in rects) {
                    val hist = HashMap<Int, IntArray>()
                    val n = 24
                    for (j in 0 until n) for (i in 0 until n) {
                        val u = (i + 0.5f) / n * 2f - 1f; val w = (j + 0.5f) / n * 2f - 1f
                        val m = maxOf(kotlin.math.abs(u), kotlin.math.abs(w))
                        if (m < 0.58f || m > 0.82f || (kotlin.math.abs(u) > 0.6f && kotlin.math.abs(w) > 0.6f)) continue
                        val x = (r.centerX() + u * r.width() / 2f).toInt(); val y = (r.centerY() + w * r.height() / 2f).toInt()
                        if (x < 0 || y < 0 || x >= bmp.width || y >= bmp.height) continue
                        val c = bmp.getPixel(x, y); val q = c and 0xF0F0F0
                        val a = hist.getOrPut(q) { IntArray(4) }; a[0]++; a[1] += android.graphics.Color.red(c); a[2] += android.graphics.Color.green(c); a[3] += android.graphics.Color.blue(c)
                    }
                    val best = hist.values.maxByOrNull { it[0] } ?: continue
                    if (best[0] < 6) continue
                    // (r73b, s31/a2: used as is the tile landed ~15 luma DARKER than the icon: the face layer is drawn at FACE_LAYER_ALPHA
                    // (0.79, touch occlusion) over the wallpaper behind the hidden slot. So the fill is S' = (S - (1 - a) B) / a, B = the
                    // wallpaper around the icon (above and beside it, clear of the label).)
                    var bn = 0; var br = 0; var bg = 0; var bb = 0
                    for (j in 0 until 32) for (i in 0 until 32) {
                        val u = (i + 0.5f) / 32f * 3.2f - 1.6f; val w = (j + 0.5f) / 32f * 3.2f - 1.6f
                        val m = maxOf(kotlin.math.abs(u), kotlin.math.abs(w)); if (m < 1.15f || m > 1.5f || w > 0.3f) continue
                        val x = (r.centerX() + u * r.width() / 2f).toInt(); val y = (r.centerY() + w * r.height() / 2f).toInt()
                        if (x < 0 || y < 0 || x >= bmp.width || y >= bmp.height) continue
                        val c = bmp.getPixel(x, y); bn++; br += android.graphics.Color.red(c); bg += android.graphics.Color.green(c); bb += android.graphics.Color.blue(c)
                    }
                    val sr = best[1] / best[0]; val sg = best[2] / best[0]; val sb = best[3] / best[0]
                    val a = if (scrRaw || bn < 8) 1f else FACE_LAYER_ALPHA
                    // (r73e, s31/a3: with B = the wallpaper ring the tile still landed ~12 luma darker than the icon (the home under the face
                    // is still blurred and darker than the clear wallpaper beside the icon): B is taken at scrBk (35 %) of the ring.)
                    fun comp(sv: Int, bv: Int) = ((sv - (1f - a) * scrBk * bv / bn.coerceAtLeast(1)) / a).toInt().coerceIn(0, 255)
                    out.add(ScrCol(r, android.graphics.Color.rgb(comp(sr, br), comp(sg, bg), comp(sb, bb)), night))
                }
                bmp.recycle()
                synchronized(scrCols) { for (c in out) { scrCols.removeAll { kotlin.math.abs(it.r.centerX() - c.r.centerX()) < c.r.width() / 2f &&
                    kotlin.math.abs(it.r.centerY() - c.r.centerY()) < c.r.height() / 2f && it.night == c.night }; scrCols.add(c) }
                    while (scrCols.size > 64) scrCols.removeAt(0) }
                log("screen colour: ${out.size} icons in ${t1 - t0} ms" + if (!loggedScr || trace()) " " + out.joinToString(" ") { "${it.r.centerX().toInt()},${it.r.centerY().toInt()}=${Integer.toHexString(it.rgb)}" } else "")
                loggedScr = true
            }.onFailure { log("screen colour: $it") } }
            override fun onError(error: Throwable) { log("screen colour: capture failed $error") }
        })
    }
    @Volatile private var iconColMix = false

    private fun makeFace(pic: android.graphics.Picture, b: Int, parent: android.view.SurfaceControl, tileRgb: Int, solid: Boolean = false, dock: Boolean = false, scr: Int? = null): CloseIcon? {
        val hw = android.graphics.Bitmap.createBitmap(pic, b, b, android.graphics.Bitmap.Config.ARGB_8888)
        val ib = hw.copy(android.graphics.Bitmap.Config.ARGB_8888, false) ?: return null
        // The opaque tile inside the drawable (it has a transparent margin) and its corner radius.
        val mid = b / 2
        var l = 0; while (l < mid && android.graphics.Color.alpha(ib.getPixel(l, mid)) < 128) l++
        var t = 0; while (t < mid && android.graphics.Color.alpha(ib.getPixel(mid, t)) < 128) t++
        if (l >= mid || t >= mid) { log("icon face: icon not opaque ($l,$t)"); return null }
        val tileW = (b - 2 * l).toFloat()
        var k = 0; while (k < mid && android.graphics.Color.alpha(ib.getPixel(l + k, t + k)) < 128) k++
        val r = (k / (1f - 0.70710677f)).coerceAtMost(tileW / 2f)
        var bg = ib.getPixel(mid, t + (tileW * 0.06f).toInt().coerceAtLeast(2))
        val n = 2 * b
        // This launcher's icons are "clear": a glass tile (the home behind it, blurred, lightly tinted) with an
        // opaque glyph. Keep the glyph, turn the tile into a light tint over whatever is behind the pill.
        val px = IntArray(b * b); ib.getPixels(px, 0, b, 0, 0, b, b)
        // r20: the landing face is the home icon itself (reference: the real, opaque icon tile lands ~1.3x); r19: a pale glass tint.
        // (r22: the tile is opaque in the bitmap; the layer's alpha is capped at FACE_LAYER_ALPHA, see applyIconFace)
        // (r38: the glass tile: [faceTileA] of the tile colour over the face layer's own backdrop blur, see oldFace)
        var tint = ((if (Motion.r19Look) com.omnipixel.shared.PillMotion.ICON_TINT else if (oldFace) 1f else faceTileA) * 255).toInt()
        var fill = if (oldFace || Motion.r19Look) bg else tileRgb
        // Only the glyph inside the tile counts: the tile's own edge (its rim highlight / antialiasing) drew a
        // faint rounded square inside the landing stadium. Inside = the tile inset by a few px.
        val e = 0.04f * tileW; val x0 = l + e; val x1 = b - l - e; val y0 = t + e; val y1 = b - t - e; val rr = (r - e).coerceAtLeast(0f)
        fun inside(x: Float, y: Float): Boolean {
            if (x < x0 || x > x1 || y < y0 || y > y1) return false
            val cx = x.coerceIn(x0 + rr, x1 - rr); val cy = y.coerceIn(y0 + rr, y1 - rr)
            return (x - cx) * (x - cx) + (y - cy) * (y - cy) <= rr * rr
        }
        // r69: a solid (dock, dark mode) tile: its colour is the commonest opaque colour inside the tile (the 6 % sample can hit a
        // themed icon's rim, e.g. the Phone icon's light ring), drawn at [solidA] over the face's backdrop blur.
        // r71 (Session 29, coloros: ColorOS flies home as an OPAQUE coloured icon tile; ours was the launcher's light glass): the tile is
        // drawn opaque in the colour the glass icon shows on screen (its tint over the blurred home ~ the wallpaper's primary colour),
        // so the flying tile reads as the slot icon from its first frame. A/B: otile / nootile (coloros: on).
        val opaque = !solid && com.omnipixel.shared.Life.opaqueTile() && !oldFace && !Motion.r19Look
        if (opaque) {
            val bk = wallPrim ?: 0xFF0A4C7E.toInt(); val a = faceTileA
            // r72 (Session 30, Life.iconCol: icol / noicol; coloros): the tile's colour is sampled from the slot icon's drawable: its dominant
            // tile colour (the commonest opaque colour inside the tile, i.e. not the glyph). Used as it is when the icon shows its own colour:
            // a dock icon (drawn over the dock's light frosted backdrop it reads as the drawable, lavender here: r71's wallpaper-blue tile
            // landed into a lavender icon) or a coloured (unthemed) icon. A themed pastel grid icon is drawn by the launcher as glass over the
            // wallpaper: its on-screen colour comes from the wallpaper, so r71's estimate stays (mixed with the drawable's tint: icolmix).
            var src = tileRgb; var raw = false
            val dom = if (com.omnipixel.shared.Life.iconCol()) dominantTile(px, b, ::inside) else null
            if (dom != null) {
                val hsv = FloatArray(3); android.graphics.Color.colorToHSV(dom, hsv)
                if (dock || hsv[1] > 0.25f || iconColRaw) { src = dom; raw = true } else if (iconColMix) src = dom
            }
            // r73 (Session 31, Life.screenCol: iscr / noiscr; coloros): a themed glass grid icon's tile takes the colour the icon really
            // shows on screen, sampled from a display capture of the idle home (see sampleScreen); r72's wallpaper estimate otherwise.
            if (scr != null && !dock && !(raw && !iconColRaw)) { src = scr; raw = true }
            fun mx(s: Int) = if (raw) (src shr s and 255) else ((src shr s and 255) * a + (bk shr s and 255) * (1f - a)).toInt().coerceIn(0, 255)
            fill = (0xFF shl 24) or (mx(16) shl 16) or (mx(8) shl 8) or mx(0); tint = 255
            if (trace() || dom != null) log("face opaque tile ${Integer.toHexString(fill)} (drawable ${dom?.let { Integer.toHexString(it) }}, screen ${scr?.let { Integer.toHexString(it) }}, dock=$dock, as is=$raw, wallpaper tile ${Integer.toHexString(tileRgb)})")
        }
        if (solid) {
            val hist = HashMap<Int, Int>()
            for (i in px.indices) { val c0 = px[i]; if (android.graphics.Color.alpha(c0) < 250 || !inside((i % b) + 0.5f, (i / b) + 0.5f)) continue
                val q = c0 and 0xF0F0F0; hist[q] = (hist[q] ?: 0) + 1 }
            hist.maxByOrNull { it.value }?.key?.let { q ->
                var rs = 0L; var gs = 0L; var bs = 0L; var cn = 0L
                for (c0 in px) if (android.graphics.Color.alpha(c0) >= 250 && (c0 and 0xF0F0F0) == q) { rs += android.graphics.Color.red(c0); gs += android.graphics.Color.green(c0); bs += android.graphics.Color.blue(c0); cn++ }
                // (s27/dock4: drawn alone the tile is (58,19,130); on screen (~77,70,155) = ~55 % of it over the dock's frosted backdrop
                // (~(100,125,185)): the dock icon is itself see-through. So: its colour at [solidA] over the face's own backdrop blur.)
                if (cn > 0) { bg = android.graphics.Color.rgb((rs / cn).toInt(), (gs / cn).toInt(), (bs / cn).toInt()); fill = bg; tint = (solidA * 255).toInt() }
            }
            if (trace()) log("trace face solid tile ${Integer.toHexString(bg)}")
        }
        val br = android.graphics.Color.red(bg); val bgG = android.graphics.Color.green(bg); val bb = android.graphics.Color.blue(bg)
        // The glyph's own colour: the pixel inside the tile farthest from the tile colour.
        var glyphRgb = bg; var glyphDist = 1f
        for (i in px.indices) {
            val c0 = px[i]
            if (android.graphics.Color.alpha(c0) < 200 || !inside((i % b) + 0.5f, (i / b) + 0.5f)) continue
            val d0 = (kotlin.math.abs(android.graphics.Color.red(c0) - br) + kotlin.math.abs(android.graphics.Color.green(c0) - bgG) + kotlin.math.abs(android.graphics.Color.blue(c0) - bb)).toFloat()
            if (d0 > glyphDist) { glyphDist = d0; glyphRgb = c0 }
        }
        glyphDist = glyphDist.coerceAtLeast(60f)
        for (i in px.indices) {
            val c0 = px[i]; val a0 = android.graphics.Color.alpha(c0)
            if (!inside((i % b) + 0.5f, (i / b) + 0.5f)) { px[i] = (tint shl 24) or (fill and 0xFFFFFF); continue }
            val dist = kotlin.math.abs(android.graphics.Color.red(c0) - br) + kotlin.math.abs(android.graphics.Color.green(c0) - bgG) + kotlin.math.abs(android.graphics.Color.blue(c0) - bb)
            // Coverage of the glyph by its distance from the tile colour; edge pixels take the glyph's colour
            // (blending the light tile into them left a pale halo around the glyph).
            val g = (dist / glyphDist).coerceIn(0f, 1f)
            px[i] = if (a0 < 128 || g < 0.04f) (tint shl 24) or (fill and 0xFFFFFF)
                else ((tint + (255 - tint) * g).toInt() shl 24) or (glyphRgb and 0xFFFFFF)
        }
        val glyph = android.graphics.Bitmap.createBitmap(px, b, b, android.graphics.Bitmap.Config.ARGB_8888)
        val face = android.graphics.Bitmap.createBitmap(n, n, android.graphics.Bitmap.Config.ARGB_8888)
        val c = android.graphics.Canvas(face)
        c.drawColor((tint shl 24) or (fill and 0xFFFFFF))
        val o = (n - b) / 2f
        c.drawBitmap(glyph, o, o, android.graphics.Paint().apply { xfermode = android.graphics.PorterDuffXfermode(android.graphics.PorterDuff.Mode.SRC) })
        glyph.recycle()
        ib.recycle()
        if (!loggedFace) { loggedFace = true; log("icon face: ${b}px tile ${tileW / b} radius ${r / tileW} bg ${Integer.toHexString(bg)}") }
        val ic = CloseIcon(face, b, tileW / b, r / tileW).also { it.opaque = opaque }
        if (!parent.isValid) return null
        val made = android.view.SurfaceControl.Builder().setName("OmniPixel pill icon").setParent(parent)
            .setBufferSize(n, n).setFormat(android.graphics.PixelFormat.TRANSLUCENT).setHidden(true).build()
        val surface = android.view.Surface(made)
        try {
            val cv = surface.lockHardwareCanvas()
            cv.drawColor(0, android.graphics.PorterDuff.Mode.CLEAR); cv.drawBitmap(face, 0f, 0f, null)
            surface.unlockCanvasAndPost(cv)
        } finally { surface.release() }
        ic.sc = made
        // Never left behind if the close is cut short.
        android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
            if (faces.values.none { it === made } && preparedFace?.second?.sc !== made && openFaces.values.none { it.sc === made } && openFaceIc?.second?.sc !== made) runCatching { val t = android.view.SurfaceControl.Transaction(); if (made.isValid) t.reparent(made, null); t.apply(); made.release() }
        }, 3000L)
        return ic
    }
    private var loggedFace = false
    private var loggedDirect = false
    /** The last opened app's icon face, made while the app sits open so the close needn't build it. */
    @Volatile private var preparedFace: Pair<android.graphics.RectF, CloseIcon>? = null
    @Volatile private var lastOpenIcon: android.graphics.RectF? = null
    @Volatile private var lateFace = false

    // r52: the close's landing face is built ~650 ms after the open's first pill frame (pillGeometry). The launch listener's
    // prog >= 1 call that used to schedule it never came on the 7a: every close in the s12/s13 traces said face=pending, so
    // closeIcon ran on the main thread in the close's first step (2.5-4.5 ms right at the release). A/B: lateface.
    /** r56f: uptime of the last open's first pill frame / the last close's start: no face is prepared for an app already closed. */
    @Volatile private var openSeenAt = 0L
    @Volatile private var closeSeenAt = 0L
    private fun prepareFace() {
        if (closeSeenAt >= openSeenAt) { if (trace()) log("trace prepareFace skipped: closed since the open"); return }
        val r = lastOpenIcon ?: return
        val old = preparedFace
        if (old != null && kotlin.math.abs(old.first.centerX() - r.centerX()) < 8f && kotlin.math.abs(old.first.centerY() - r.centerY()) < 8f &&
            old.second.sc?.isValid == true) return
        preparedFace = null
        old?.second?.sc?.let { sc -> if (faces.values.none { it === sc }) runCatching { val t = android.view.SurfaceControl.Transaction(); if (sc.isValid) t.reparent(sc, null); t.apply(); sc.release() } }
        if (trace()) log("trace prepareFace r=$r")
        val askedAt = android.os.SystemClock.uptimeMillis()
        closeIcon(android.graphics.RectF(r)) { cf ->
            // r63f (s21/rep4 r1): the face can arrive after a close already started without it (a flick 600 ms after the tap) or after
            // a newer prepare; it was then kept, hidden, for good. Such a late face is released. A/B: r63face.
            val cur = preparedFace
            val dup = cur != null && cur.second !== cf && cur.second.sc?.isValid == true &&
                kotlin.math.abs(cur.first.centerX() - r.centerX()) < 8f && kotlin.math.abs(cur.first.centerY() - r.centerY()) < 8f
            if (!r63Face && (closeSeenAt >= askedAt || dup)) {
                // r71: asked for at the swipe's start and done just after the lift: the close that has no face yet takes it.
                val st = if (!dup && !r70Prep && !r70Ho) tickAnim?.get()?.let { closeTraj[it] } else null
                val tg = st?.target
                if (st != null && st.icon == null && !st.ended && tg != null && kotlin.math.abs(tg.centerX() - r.centerX()) < tg.width() / 2f &&
                    kotlin.math.abs(tg.centerY() - r.centerY()) < tg.height() / 2f && cf.sc?.isValid == true) {
                    st.icon = cf; if (trace()) log("trace face prepared late: given to the close"); return@closeIcon }
                cf.sc?.let { sc -> if (faces.values.none { it === sc }) runCatching { val t = android.view.SurfaceControl.Transaction(); if (sc.isValid) t.reparent(sc, null); t.apply(); sc.release() } }
                if (trace()) log("trace face prepared too late: released")
                return@closeIcon
            }
            if (!r63Face && cur != null && cur.second !== cf) cur.second.sc?.let { sc -> if (faces.values.none { it === sc }) runCatching { val t = android.view.SurfaceControl.Transaction(); if (sc.isValid) t.reparent(sc, null); t.apply(); sc.release() } }
            preparedFace = android.graphics.RectF(r) to cf; if (trace()) log("trace face prepared sc=${cf.sc != null}")
        }
    }
    @Volatile private var iconFaceAt = 0L

    /** Icon face layers (children of the closing app's leash, above its content and rim). */
    private val faces = java.util.WeakHashMap<android.view.SurfaceControl, android.view.SurfaceControl>()

    /** The launcher window's own surface (the home blur and the landing icon hang off it). */
    private fun launcherSurface(): android.view.SurfaceControl? = runCatching {
        val l = launcherRef?.get() ?: liveContainer(depthCtl?.let { XposedHelpers.getObjectField(it, "mContainer") }) ?: return null
        val dl = XposedHelpers.callMethod(l, "getDragLayer") as android.view.View
        val vri = XposedHelpers.callMethod(dl, "getViewRootImpl") ?: return null
        (XposedHelpers.callMethod(vri, "getSurfaceControl") as android.view.SurfaceControl).takeIf { it.isValid }
    }.getOrNull()

    /**
     * The landing icon: its own layer just above the closing app's leash (so above the home's blur), with
     * the pill's shape; the app fades out under it. Not a child of the leash: the leash squeezes its
     * children and fades them with itself.
     */
    private fun applyIconFace(tx: android.view.SurfaceControl.Transaction, leash: android.view.SurfaceControl, f: PillFrame) {
        val ic = f.icon ?: return
        val pill = f.pill ?: return
        val sc = ic.sc ?: return
        if (faces[leash] !== sc) {
            if (!leash.isValid) return
            faces[leash] = sc
            android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({ removeIconFace(leash) }, 2500L)
        }
        if (!sc.isValid) return
        val n = ic.bitmap.width.toFloat()
        // The tile is as wide as the pill; the glass tint and glyph keep their shape (uniform scale).
        // (its parent is the launcher window, which may be zoomed (homeBlur): placed in the parent's own coordinates)
        // (r22: with the view zoom the face's parent surface is not scaled: screen coordinates as they are)
        val S = if (zoomSurface != null) homeZoomS else 1f; val zc = homeZoomC
        val scale = pill.width() / (ic.tileFrac * ic.iconPx) / S
        val pcx = zc[0] + (pill.centerX() - zc[0]) / S; val pcy = zc[1] + (pill.centerY() - zc[1]) / S
        val blurL = homeBlurLayer
        // r25: once Pixel's close has ended (early end) WM detaches the app's leash before it is released: a face layered
        // relative to it was not drawn at all for a frame or two (the icon blinked out mid-landing, s6c/s6d/s7a f*).
        if (f.faceOnBlur && !oldLand) { if (blurL != null && blurL.isValid) XposedHelpers.callMethod(tx, "setRelativeLayer", sc, blurL, 10) else tx.setLayer(sc, Int.MAX_VALUE) }
        else if (leash.isValid) XposedHelpers.callMethod(tx, "setRelativeLayer", sc, leash, 10)
        else if (blurL != null && blurL.isValid) XposedHelpers.callMethod(tx, "setRelativeLayer", sc, blurL, 10)
        else tx.setLayer(sc, Int.MAX_VALUE)
        XposedHelpers.callMethod(tx, "setMatrix", sc, scale, 0f, 0f, scale)
        tx.setPosition(sc, pcx - n / 2f * scale, pcy - n / 2f * scale)
        val cw = pill.width() / S / scale; val ch = pill.height() / S / scale
        tx.setCrop(sc, android.graphics.Rect(((n - cw) / 2f).toInt(), ((n - ch) / 2f).toInt(), ((n + cw) / 2f).toInt(), ((n + ch) / 2f).toInt()))
        XposedHelpers.callMethod(tx, "setCornerRadius", sc, f.rScreen / S / scale)
        // r22: never above 0.8. The face is a buffer layer of the launcher's uid; until WM finishes the recents transition
        // a tap goes to the system's recents_animation_input_consumer, and InputDispatcher DROPS a touch occluded by
        // another uid's layers at combined opacity > 0.8 ("Untrusted touch due to occlusion", s6a/k6_in.txt): a tap
        // on the landing face to reopen the app was lost ~1 in 3 times with r20's opaque face.
        tx.setAlpha(sc, f.iconK * f.faceA * FACE_LAYER_ALPHA)
        // r38: the glass: what is behind the face (the blurred home, the app as it fades) frosted, like the slot icon's own tile.
        // (r39: grown with iconK^2: SurfaceFlinger draws a backdrop blur at full strength whatever the layer's alpha, and the
        // face, still at alpha ~0 from tau ~130, frosted the whole app pill before the icon showed: s10d/sbs_f3_mid +102..+119.)
        XposedHelpers.callMethod(tx, "setBackgroundBlurRadius", sc, if (oldFace || Motion.r19Look) 0 else (faceBlurPx * f.faceBlurK * f.iconK * f.iconK).toInt())
        // Shown only together with its first position (its buffer lands in a transaction of its own).
        tx.setVisibility(sc, true)
        iconFaceAt = android.os.SystemClock.uptimeMillis()
    }

    private val FACE_LAYER_ALPHA = 0.79f

    private fun removeIconFace(leash: android.view.SurfaceControl) { synchronized(closeLock) {
        val sc = faces.remove(leash) ?: return
        runCatching { val t = android.view.SurfaceControl.Transaction(); if (sc.isValid) t.reparent(sc, null); t.apply(); sc.release() }
    } }

    private fun removeRim(leash: android.view.SurfaceControl) { synchronized(closeLock) {
        val strips = rims.remove(leash) ?: return
        runCatching { val t = android.view.SurfaceControl.Transaction(); for (s in strips) if (s.isValid) t.reparent(s, null); t.apply(); for (s in strips) s.release() }
    } }
    @Volatile private var pillFrame: PillFrame? = null
    @Volatile private var closeFrame: PillFrame? = null
    @Volatile private var closeHD = 0f
    @Volatile private var closeIconW = 0.2f
    private val pillT0 = java.util.WeakHashMap<Any, Long>()
    private val prePushT0 = java.util.WeakHashMap<Any, Long>()

    /** The app window's geometry for this launch frame (null: leave the stock frame alone). */
    private fun pillGeometry(l: Any, prog: Float, tickNow: Long = -1L, tickT0: Long = -1L): PillFrame? {
        val onTick = tickNow >= 0L
        val surfaces = XposedHelpers.getObjectField(l, "val\$appSurfaces") as? Array<*> ?: return null
        val leash = surfaces.firstOrNull()?.let { XposedHelpers.getObjectField(it, "leash") } ?: return null
        val win = XposedHelpers.getObjectField(l, "val\$windowTargetBounds") as android.graphics.Rect
        val icon = android.graphics.RectF(XposedHelpers.getObjectField(l, "val\$launcherIconBounds") as android.graphics.RectF)
        (XposedHelpers.getObjectField(l, "val\$dragLayerBounds") as? IntArray)?.let { o ->
            // r30: with the home zoomed (a view transform on the root, pivot at its centre: a launch tapped while a close's blur
            // and zoom are held) the drag layer's on-screen origin is the zoomed one, ((1 - S) W/2, (1 - S) H/2), but the icon
            // bounds inside it are not scaled: the pill started ~170-320 px above-left of the icon (s8e/re120: cy 640 vs ~880).
            // S follows from the offset itself; both axes must agree, else it's a real offset.
            val ww = win.width().toFloat(); val hh = win.height().toFloat()
            val sx = if (ww > 0f) 1f - 2f * o[0] / ww else 1f; val sy = if (hh > 0f) 1f - 2f * o[1] / hh else 1f
            // r57: the zoom the home has on screen NOW from a hold / a still-flying close (not this open's own zoom, whose
            // path is tuned): a dock tap ~370 ms after a flick started its pill from the unzoomed slot, ~45 px off the zoomed
            // icon and clamped at the screen bottom (s15 notes). The click-time offset (r30) only knows the zoom at the click;
            // the hold keeps zooming in after it. A/B: debug.omnipixel.motion=r56anchor.
            val sNow = if (oldIconZoom || r56Anchor) 1f else run { val nowU = android.os.SystemClock.uptimeMillis()
                val flying = flyingClose && nowU - lastCloseFrame < 120L
                1f + Motion.HOME_ZOOM * maxOf(holdK(nowU, true), if (flying) homeZoomZ else 0f).coerceIn(0f, 1f) }
            val r30 = !oldIconZoom && sx > 1.002f && sx < 1.6f && kotlin.math.abs(sx - sy) < 0.01f
            if (r30 || sNow > 1.002f) {
                val s = maxOf(if (r30) (sx + sy) / 2f else 1f, sNow)
                // drag-layer coords = unzoomed screen coords when the origin carries the zoom (r30); else the plain offset first
                val bx = if (r30) 0f else o[0].toFloat(); val by = if (r30) 0f else o[1].toFloat()
                val ox = ww / 2f * (1f - s); val oy = hh / 2f * (1f - s)
                icon.set(ox + (icon.left + bx) * s, oy + (icon.top + by) * s, ox + (icon.right + bx) * s, oy + (icon.bottom + by) * s)
                if (trace() && l !in pillT0) log("trace open anchor s=${"%.3f".format(s)} r30=$r30 sNow=${"%.3f".format(sNow)} icon=$icon")
            } else icon.offset(o[0].toFloat(), o[1].toFloat())
        }
        if (win.width() <= 0 || win.height() <= 0 || icon.width() <= 0f) return null
        val now = if (onTick) tickNow else frameMs()
        if (!onTick && prog <= 0f && l !in pillT0) {
            // Before the launch moves: the window stays hidden behind the icon. The neighbours already start
            // to give way (the reference's are ~0.02 out when its pill first shows): that also makes the
            // launcher's heavier frames (redrawing the home every frame) begin here, not with the pill, whose
            // first frame otherwise stayed up for two frames while the pipeline deepened.
            // r55d: a swipe home before the open's first pill frame (owner: "breaks when i swipe in and out of apps super fast";
            // s14/chain c3: Opera tapped 40 ms after a flick, swiped 60 ms later) found no gap state: WM's cancel finish showed the
            // app full screen for a frame and hid the home and wallpaper (black). The open's first-frame pill is kept here so the gap
            // can start from it (startGap). A/B: debug.omnipixel.motion=nopregap.
            (leash as? android.view.SurfaceControl)?.let { sc -> val pm0 = com.omnipixel.shared.PillMotion
                val W0 = win.width().toFloat(); val H0 = win.height().toFloat(); val c0 = pm0.openC(0f); val w0 = W0 * pm0.openW(0f)
                pendOpen = PendOpen(java.lang.ref.WeakReference(l), sc, android.os.SystemClock.uptimeMillis(), floatArrayOf(w0, H0 * pm0.openH(0f),
                    icon.centerX() + (win.exactCenterX() - icon.centerX()) * c0, icon.centerY() + (win.exactCenterY() - icon.centerY()) * c0, w0 / 2f)) }
            val pt = (now - prePushT0.getOrPut(l) { now }).toFloat()
            val k = (pt / 40f).coerceIn(0f, 1f)
            pushIcons(icon, 0.3f * k * k * (3f - 2f * k))
            return PillFrame(leash, android.graphics.Matrix().apply { setScale(0.001f, 0.001f); postTranslate(icon.centerX(), icon.centerY()) },
                android.graphics.Rect(0, 0, win.width(), win.height()), 0f, prepareRim = true)
        }
        val t0 = if (onTick) tickT0 else pillT0.getOrPut(l) { pickOpenFace(l, icon); lastOpenIcon = android.graphics.RectF(icon); openSeenAt = android.os.SystemClock.uptimeMillis(); if (!lateFace) { mainHandler.removeCallbacks(prepareFaceLater); val ok = mainHandler.postDelayed(prepareFaceLater, 650L); if (trace()) log("trace prepareFace posted ok=$ok") }; runCatching { startReopen(l, icon, now) }.onFailure { log("reopen: $it") }; now }
        // The first pill frame stays on screen for two frames (the launcher's pipeline deepens by one as
        // the home blur starts) and every later one shows a frame late: run the clock one frame ahead.
        // The first pill frame stays up for two frames and later ones show ~1 frame late: the clock gains
        // that frame gradually over the first ~120 ms (a jump of a whole frame at once read as a stutter).
        // (r66y, Life relaxed: the curve's clock eases from 1x to 1 / openScale over ~90 ms: a quick start, a longer soft tail)
        val el = com.omnipixel.shared.Life.openEl((now - t0).toFloat()).let { e -> val k = (e / 120f).coerceIn(0f, 1f); e + com.omnipixel.shared.PillMotion.OPEN_LEAD_MS * k * k * (3f - 2f * k) }
        val u = (el / com.omnipixel.shared.PillMotion.openEndMs).coerceIn(0f, 1f)
        val pm = com.omnipixel.shared.PillMotion
        val W = win.width().toFloat(); val H = win.height().toFloat()
        // Absolute screen fractions (never smaller than the icon), centre gliding from the icon to the screen's.
        // (r57: os<permille> lets the card grow a little past full size and settle back)
        val wMax = if (pm.overshootK > 0f) W * 1.05f else W; val hMax = if (pm.overshootK > 0f) H * 1.05f else H
        var w = (W * pm.openW(el)).coerceAtMost(wMax)
        var h = (H * pm.openH(el)).coerceAtMost(hMax)
        val c = pm.openC(el)
        // r66: x leads y (a curved path, Life.arcX / arcY; r65f = straight)
        var cx0 = icon.centerX() + (win.exactCenterX() - icon.centerX()) * com.omnipixel.shared.Life.arcX(c, true)
        var cy0 = icon.centerY() + (win.exactCenterY() - icon.centerY()) * com.omnipixel.shared.Life.arcY(c, true)
        // r20: reopened while its face still flew home: the pill starts as the face (where it is, its size) and joins the
        // open's own curve over ~150 ms (a critically damped offset: the open's own speed from the first frame); the face
        // fades out on top of it over the first ~70 ms. Before, the open started over at the icon slot. A/B: noreopen.
        val ro = if (reopenL?.get() === l) reopenSt else null
        var faceK = 0f; var faceD = 0f
        if (ro != null) {
            val off = ro.off ?: run {
                val c0 = pm.openC(0f)
                floatArrayOf(ro.face.width() - W * pm.openW(0f), ro.face.height() - H * pm.openH(0f),
                    ro.face.centerX() - (icon.centerX() + (win.exactCenterX() - icon.centerX()) * c0),
                    ro.face.centerY() - (icon.centerY() + (win.exactCenterY() - icon.centerY()) * c0)).also { ro.off = it }
            }
            val e = (now - ro.t0).toFloat().coerceAtLeast(0f)
            faceD = (1f + e / REOPEN_TAU) * kotlin.math.exp(-e / REOPEN_TAU)
            // r55: plus (face velocity - the open's own start velocity) * e * exp(-e / tau): the same critically damped spring,
            // started with the face's speed (r20's offset started from the open curve's speed: the face's motion stopped dead).
            val dv = if (r54Close) FloatArray(4) else ro.dv ?: run {
                val c0 = pm.openC(0f); val c4 = pm.openC(4f)
                floatArrayOf(ro.v[0] - W * (pm.openW(4f) - pm.openW(0f)) / 4f, ro.v[1] - H * (pm.openH(4f) - pm.openH(0f)) / 4f,
                    ro.v[2] - (win.exactCenterX() - icon.centerX()) * (c4 - c0) / 4f, ro.v[3] - (win.exactCenterY() - icon.centerY()) * (c4 - c0) / 4f).also { ro.dv = it }
            }
            val dvK = e * kotlin.math.exp(-e / REOPEN_TAU)
            w = (w + off[0] * faceD + dv[0] * dvK).coerceIn(1f, W); h = (h + off[1] * faceD + dv[1] * dvK).coerceIn(1f, H)
            cx0 += off[2] * faceD + dv[2] * dvK; cy0 += off[3] * faceD + dv[3] * dvK
            faceK = 1f - smooth01(e / REOPEN_FACE_MS)
            if (e > REOPEN_FACE_MS + 30f && !ro.faceGone) {
                ro.faceGone = true
                val old = ro.oldLeash; val lsh = leash as? android.view.SurfaceControl
                mainHandler.post { lsh?.let { removeIconFace(it) }; old?.let { removeIconFace(it) } }
            }
        }
        val wp = ((w - icon.width()) / (W - icon.width()).coerceAtLeast(1f)).coerceIn(0f, 1f)
        // Stay on screen (dock icons, edge columns), with soft limits: a hard clamp stopped the dock pill's
        // centre dead for a few frames, then let it go (a kink in its path).
        fun softClamp(v: Float, lo: Float, hi: Float, k: Float): Float {
            val pm2 = com.omnipixel.shared.PillMotion
            if (hi <= lo) return (lo + hi) / 2f  // (r57: a card past full size stays centred)
            // The blend narrows with the room left, so a full-screen pill sits exactly centred.
            val ke = minOf(k, (hi - lo) * 0.5f).coerceAtLeast(0.001f)
            return pm2.softMin(pm2.softMax(v, lo, ke), hi, ke)
        }
        val cx = softClamp(cx0, win.left + w / 2f, win.right - w / 2f, 0.03f * W)
        val cy = softClamp(cy0, win.top + h / 2f, win.bottom - h / 2f, 0.03f * H)
        // r66 (Life): the card's give at the end of the open (grows a touch past full, settles back) and its stretch along
        // the way it travels (relaxing as it slows). The stretch fades out as the card fills the screen.
        if (com.omnipixel.shared.Life.on) {
            val g = com.omnipixel.shared.Life.openGive(el)
            val ls = openStretch.getOrPut(l) { com.omnipixel.shared.Life.Stretch() }
            val f = ls.step(cx, cy, now, W, 1f - smooth01((wp - 0.5f) / 0.4f))
            w = (w + (W - icon.width()) * g) * f[0]; h = (h + (H - icon.height()) * g) * f[1]
        }
        // r62: uniform scale, the pill a crop of the content (PillMotion.winXf; A/B squeeze)
        val xf = pm.winXf(w, h, cx, cy, W, H, sq = pm.squeeze || pm.openSqueeze)
        val sx = xf.sx; val sy = xf.sy
        val m = xf.m
        // Squish the icons around the pill; they settle back as the card covers the home.
        val fadeIn = 0.3f + 0.7f * (el / 24f).coerceIn(0f, 1f).let { it * it * (3f - 2f * it) }
        val cover = 1f - ((wp - 0.55f) / 0.35f).coerceIn(0f, 1f).let { it * it * (3f - 2f * it) }
        val pr = android.graphics.RectF(cx - w / 2, cy - h / 2, cx + w / 2, cy + h / 2)
        if (onTick) onMain { pushIcons(pr, fadeIn * cover) } else pushIcons(pr, fadeIn * cover)
        // Screen radius: a full stadium while narrow, the card radius once wide, the window's own at the end.
        val endR = runCatching { XposedHelpers.getFloatField(XposedHelpers.getObjectField(l, "mWindowRadius"), "endValue") }.getOrDefault(0f)
        val card = pm.CARD_RADIUS * W
        // r54: the corners let go over the last stretch of the size progress (0.90 -> 0.995), not on a clock of their own.
        val k = if (pm.r50Open) ((el - pm.CORNER_HOLD_MS) / pm.CORNER_FADE_MS).coerceIn(0f, 1f) else ((pm.openProgress(el) - 0.90f) / 0.095f).coerceIn(0f, 1f)
        // Soft minimum (stadium -> card corners): a hard min kinked the corner's speed where they cross.
        // r56: Ice Universe's corner course (a brief stadium at ~+30 ms, then the corners square up as it widens); A/B r55shape.
        val rs0 = if (pm.r55Shape) com.omnipixel.shared.PillMotion.softMin(w / 2f, card + (endR - card) * (k * k * (3 - 2 * k)), 0.03f * W)
            else { val rc = W * pm.openCorner(w / W, el); minOf(w / 2f, rc + (endR - rc) * (k * k * (3 - 2 * k))) }
        // (a reopen starts with the face's own corners: its rounded square, not a stadium)
        // r70 (Life coloros, oface): the open starts as the icon's tile (its art scaled with the card, the app hidden under it) and the
        // app fades in over it from ~0.3 of the screen wide, the icon gone by about half way (ColorOS open_notes / OPEN_ICON_STOP_CLIP 0.5).
        val oface = if (ro == null) openFaces[l]?.takeIf { it.sc?.isValid == true } else null
        val ofK = if (oface != null) 1f - smooth01((wp - OPEN_FACE_FROM) / (OPEN_FACE_TO - OPEN_FACE_FROM)) else 0f
        if (oface != null && ofK <= 0f && openFaces.remove(l) != null) (leash as? android.view.SurfaceControl)?.let { sc -> val r = android.graphics.RectF(icon); mainHandler.post { keepOpenFace(sc, oface, r) } }
        val rs1 = if (ro != null) rs0 + (ro.rFrac * w - rs0) * faceD else rs0
        val rs = if (oface != null && ofK > 0f && com.omnipixel.shared.Life.tileCorner())
            rs1 + (minOf(oface.radiusFrac * minOf(w, icon.width() * 1.2f), minOf(w, h) / 2f) - rs1) * ofK else rs1
        val rLayer = (rs / xf.r).coerceAtMost(minOf(xf.crop.width(), xf.crop.height()) / 2f)
        if (u >= 1f) (leash as? android.view.SurfaceControl)?.let { sc -> android.os.Handler(android.os.Looper.getMainLooper()).post { removeRim(sc) } }
        val rim = if (u >= 1f) 0f else 1f - ((wp - 0.55f) / 0.35f).coerceIn(0f, 1f).let { it * it * (3f - 2f * it) }
        if (trace()) log("trace pill${if (onTick) "t" else ""} +${now - t0} prog=$prog w=${w.toInt()} h=${h.toInt()} cy=${cy.toInt()} r=${rs.toInt()} endR=${endR.toInt()}")
        if (oface != null && ofK > 0f) { faceK = ofK }
        val face = if (oface != null && ofK > 0f) oface else if (ro != null && faceK > 0.001f && !ro.faceGone) ro.ic else null
        return PillFrame(leash, m, xf.crop, rLayer, sx, sy, rim, face, faceK, pr, rs).also { if (oface != null && ofK > 0f) it.appA = appUnderFace(ofK) }
    }
    /** r70: open face share from / to (size progress icon -> full). */
    private const val OPEN_FACE_FROM = 0.10f
    private const val OPEN_FACE_TO = 0.55f
    /** r70: the tapped icon's face, built at the touch (see [prepareOpenFace]), and the open it was given to (by launch listener). */
    @Volatile private var openFaceIc: Pair<android.graphics.RectF, CloseIcon>? = null
    private val openFaces = java.util.Collections.synchronizedMap(java.util.WeakHashMap<Any, CloseIcon>())
    private fun releaseFace(ic: CloseIcon?) { val sc = ic?.sc ?: return
        if (faces.values.none { it === sc } && preparedFace?.second?.sc !== sc) runCatching { val t = android.view.SurfaceControl.Transaction(); if (sc.isValid) t.reparent(sc, null); t.apply(); sc.release() } }
    /** r70 (Life openFace): at an icon's touch-down, its face for the open (made on the icon thread; ready well before the launch). */
    private fun prepareOpenFace(v: android.widget.TextView) {
        trace()
        if (!Motion.appMotion || !com.omnipixel.shared.Life.openFace()) return
        val d = v.compoundDrawables.getOrNull(1) ?: return
        val loc = IntArray(2); v.getLocationOnScreen(loc)
        val sz = d.bounds.width().toFloat().coerceAtLeast(8f)
        val cx = loc[0] + v.width / 2f; val cy = loc[1] + v.paddingTop + d.bounds.height() / 2f
        val r = android.graphics.RectF(cx - sz / 2f, cy - sz / 2f, cx + sz / 2f, cy + sz / 2f)
        val old = openFaceIc
        if (old != null && kotlin.math.abs(old.first.centerX() - cx) < 8f && kotlin.math.abs(old.first.centerY() - cy) < 8f &&
            old.second.sc?.isValid == true && faces.values.none { it === old.second.sc } && openFaces.values.none { it === old.second }) return
        openFaceIc = null
        if (old != null && openFaces.values.none { it === old.second }) releaseFace(old.second)
        // (from a face the close path made for this icon earlier: drawn at the touch, the pressed glass icon came out as a dark filled
        // square inside the tile (s28/life1 grid, g2.jpg). No cached face yet (the app's first open since SystemUI started): no open face.)
        val night = isNight(v.context)
        val src = synchronized(faceCache) { faceCache.entries.firstOrNull { (k, e) -> e.second == night &&
            kotlin.math.abs(k.centerX() - cx) < sz / 2f && kotlin.math.abs(k.centerY() - cy) < sz / 2f }?.value?.first }
            ?.takeIf { it.opaque == (com.omnipixel.shared.Life.opaqueTile()) }
            ?: run { if (trace()) log("trace open face: none cached"); if (!r70Face) touchFace(v, r, night); return }
        val parent = launcherSurface() ?: return
        Thread({ runCatching { val ic = CloseIcon(src.bitmap, src.iconPx, src.tileFrac, src.radiusFrac)
            ic.sc = faceSurface(src.bitmap, parent) ?: return@runCatching
            val prev = openFaceIc; openFaceIc = android.graphics.RectF(r) to ic
            if (prev != null && prev.second !== ic && openFaces.values.none { it === prev.second }) releaseFace(prev.second)
            if (trace()) log("trace open face ready") }.onFailure { log("open face: $it") } }, "OmniPixel icon").start()
    }
    /**
     * r71 (Session 29): the icon's first open since the launcher started has no cached face (r70: no icon tile on that open). Built now,
     * at the touch, the same way the close builds its face, but from a FRESH copy of the icon's drawable (constantState.newDrawable):
     * r70e drew the touched icon itself and got a dark filled square in the tile on grid icons (its live drawable was mid press:
     * our press darkening and the launcher's own press state). Made on the icon thread; used if ready by the open's first frame.
     * Not cached (the close's face replaces it). A/B: r70face (coloros70).
     */
    private fun touchFace(v: android.widget.TextView, r: android.graphics.RectF, night: Boolean) {
        val d0 = runCatching { XposedHelpers.getObjectField(v, "mIcon") as android.graphics.drawable.Drawable }.getOrNull() ?: v.compoundDrawables.getOrNull(1) ?: return
        val d = runCatching { d0.constantState?.newDrawable(v.resources)?.mutate() }.getOrNull() ?: run { if (trace()) log("trace touch face: no constant state"); return }
        val dock = generateSequence(v.parent) { it.parent }.any { it.javaClass.name.contains("Hotseat") }
        val solid = !r68Dock && night && dock
        val b = r.width().toInt().coerceIn(48, 512)
        val pic = android.graphics.Picture()
        d.setBounds(0, 0, b, b); d.alpha = 255; if (!solid) d.colorFilter = null
        d.draw(pic.beginRecording(b, b)); pic.endRecording()
        val tileRgb = touchTileRgb?.takeIf { it.first == night && android.os.SystemClock.uptimeMillis() - it.third < 60_000L }?.second
            ?: faceTileRgb(v.context).also { touchTileRgb = Triple(night, it, android.os.SystemClock.uptimeMillis()) }
        val parent = launcherSurface() ?: return
        val rr = android.graphics.RectF(r); val scr = screenColFor(rr, night)
        Thread({ runCatching { val ic = makeFace(pic, b, parent, tileRgb, solid, dock, scr) ?: return@runCatching
            val prev = openFaceIc; openFaceIc = rr to ic
            if (prev != null && prev.second !== ic && openFaces.values.none { it === prev.second }) releaseFace(prev.second)
            if (trace()) log("trace touch face ready opaque=${ic.opaque}") }.onFailure { log("touch face: $it") } }, "OmniPixel icon").start()
    }
    @Volatile private var touchTileRgb: Triple<Boolean, Int, Long>? = null
    /** r71 A/B: r70face = no face built at the touch (r70). */
    @Volatile private var r70Face = false
    /** r70: good faces (made on the close's path) by icon rect, with the night flag they were made in; the last 16. */
    private val faceCache = object : java.util.LinkedHashMap<android.graphics.RectF, Pair<CloseIcon, Boolean>>() {
        override fun removeEldestEntry(e: MutableMap.MutableEntry<android.graphics.RectF, Pair<CloseIcon, Boolean>>?): Boolean = size > 16 }
    private fun cacheFace(r: android.graphics.RectF, ic: CloseIcon, night: Boolean) { synchronized(faceCache) {
        faceCache.keys.filter { kotlin.math.abs(it.centerX() - r.centerX()) < r.width() / 2f && kotlin.math.abs(it.centerY() - r.centerY()) < r.height() / 2f }.forEach { faceCache.remove(it) }
        faceCache[android.graphics.RectF(r)] = ic to night } }
    /** r70: a new face layer (hidden) showing [face] (an n x n face bitmap); released after 3 s unless in use. */
    private fun faceSurface(face: android.graphics.Bitmap, parent: android.view.SurfaceControl): android.view.SurfaceControl? {
        if (!parent.isValid) return null
        val n = face.width
        val made = android.view.SurfaceControl.Builder().setName("OmniPixel pill icon").setParent(parent)
            .setBufferSize(n, n).setFormat(android.graphics.PixelFormat.TRANSLUCENT).setHidden(true).build()
        val surface = android.view.Surface(made)
        try { val cv = surface.lockHardwareCanvas(); cv.drawColor(0, android.graphics.PorterDuff.Mode.CLEAR); cv.drawBitmap(face, 0f, 0f, null); surface.unlockCanvasAndPost(cv) }
        finally { surface.release() }
        android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
            if (faces.values.none { it === made } && preparedFace?.second?.sc !== made && openFaces.values.none { it.sc === made })
                runCatching { if (openFaceIc?.second?.sc === made) openFaceIc = null; val t = android.view.SurfaceControl.Transaction(); if (made.isValid) t.reparent(made, null); t.apply(); made.release() }
        }, 3000L)
        return made
    }
    /** r70: the open's first pill frame takes the touch's face if it is this icon's and ready (never a face popping in mid-open). */
    private fun pickOpenFace(l: Any, icon: android.graphics.RectF) {
        if (!com.omnipixel.shared.Life.openFace()) return
        val of = openFaceIc ?: run { if (trace()) log("trace open face not ready"); return }
        if (of.second.sc?.isValid != true || faces.values.any { it === of.second.sc }) return
        if (kotlin.math.abs(of.first.centerX() - icon.centerX()) > icon.width() * 0.6f || kotlin.math.abs(of.first.centerY() - icon.centerY()) > icon.height() * 0.6f) {
            if (trace()) log("trace open face elsewhere ${of.first} vs $icon"); return }
        openFaceIc = null
        openFaces[l] = of.second
        if (trace()) log("trace open face used")
    }
    /**
     * r70: the open's face, done, is released. (Handing it on as the close's prepared face (hidden, then shown again by the close)
     * left the close with no visible face at all: s28/t3 F vs N. The close's face is prepared as before, 650 ms after the open.)
     */
    @Suppress("UNUSED_PARAMETER")
    private fun keepOpenFace(leash: android.view.SurfaceControl, ic: CloseIcon, r: android.graphics.RectF) { synchronized(closeLock) {
        val sc = ic.sc ?: return
        if (faces[leash] === sc) faces.remove(leash)
        releaseFace(ic)
    } }
    /** r70: a close / cut starting: no open face stays up (it would sit frozen until its 2.5 s watchdog). */
    private fun dropOpenFaces() {
        if (openFaces.isEmpty()) return
        val all = synchronized(openFaces) { openFaces.values.toList().also { openFaces.clear() } }
        mainHandler.post { for (ic in all) { val sc = ic.sc ?: continue; faces.entries.filter { it.value === sc }.map { it.key }.forEach { removeIconFace(it) }; releaseFace(ic) } }
    }
    private const val REOPEN_TAU = 40f
    /** r66y (Life): the first drag card actually drawn (frame ms), for its catch-up onto the finger. */
    @Volatile private var catchT0 = 0L
    /** r66 (Life): the drag card's velocity stretch (handed to the close at the lift). */
    private val dragStretch = com.omnipixel.shared.Life.Stretch()
    private val openStretch = java.util.Collections.synchronizedMap(java.util.WeakHashMap<Any, com.omnipixel.shared.Life.Stretch>())
    private const val REOPEN_FACE_MS = 70f
    private class Reopen(val t0: Long, val face: android.graphics.RectF, val ic: CloseIcon, val rFrac: Float, val oldLeash: android.view.SurfaceControl?, val v: FloatArray = FloatArray(4)) {
        @Volatile var off: FloatArray? = null
        /** r55: face velocity minus the open curve's own at its start (px/ms: w, h, cx, cy). */
        @Volatile var dv: FloatArray? = null
        @Volatile var faceGone = false
    }
    @Volatile private var reopenL: java.lang.ref.WeakReference<Any>? = null
    @Volatile private var reopenSt: Reopen? = null
    /** r20: an open of the app whose face is still flying home (main thread, at the open's first pill frame): see pillGeometry. */
    private fun startReopen(l: Any, icon: android.graphics.RectF, now: Long) {
        reopenL = null; reopenSt = null
        trace()
        if (noReopen || !Motion.appMotion) return
        val o = tickAnim?.get() ?: return
        synchronized(closeLock) {
            val st = closeTraj[o] ?: return
            // (r30: also a close cut short by the tap itself: its face flies on, forceFace)
            if (!(st.earlyEnded || (st.forceFace && !oldIconZoom)) || st.ended || st.reopen) return
            val f = st.frame ?: return
            val pill = f.pill ?: return
            val ic = f.icon ?: return
            if (ic.sc?.isValid != true || pill.width() < 1f) return
            val tg = st.target ?: return
            if (kotlin.math.abs(tg.centerX() - icon.centerX()) > icon.width() * 0.6f || kotlin.math.abs(tg.centerY() - icon.centerY()) > icon.height() * 0.6f) return
            st.reopen = true; flyingClose = false
            st.slot?.get()?.alpha = 1f
            // r55: the face's own velocity (its last two frames) goes with it, so the turnaround continues its motion.
            val pp = st.prevPill; val dtv = (st.frameAt - st.prevAt).toFloat()
            val fv = if (pp != null && st.prevAt > 0L && dtv in 4f..40f) floatArrayOf((pill.width() - pp.width()) / dtv, (pill.height() - pp.height()) / dtv,
                (pill.centerX() - pp.centerX()) / dtv, (pill.centerY() - pp.centerY()) / dtv) else FloatArray(4)
            reopenSt = Reopen(now, android.graphics.RectF(pill), ic, f.rScreen / pill.width(), st.leash, fv)
            reopenL = java.lang.ref.WeakReference(l)
            if (trace()) log("trace reopen from face w=${pill.width().toInt()} h=${pill.height().toInt()} cx=${pill.centerX().toInt()} cy=${pill.centerY().toInt()} tau=${st.tau.toInt()} v=${fv.joinToString { "%.2f".format(it) }}")
        }
    }
    private class Traj(var t0: Long, val u0: Float, val p0: Float, var cx: Float, var cy: Float) {
        /** r59: a swipe-up that never showed a card (lifted before Pixel built one in a frame): the close starts from full screen. */
        var fromFull = false
        var ended = false
        @Volatile var icon: CloseIcon? = null
        var iconTried = false
        var tau0: Float? = null
        var a0 = 2f
        var dvw = 0f; var dvx = 0f; var dvy = 0f
        /** r65: a swipe home thrown along the finger (closeStep0): its release velocity (px/ms) carried by the centre. */
        var fling = false; var fvx = 0f; var fvy = 0f
        /** r66 (Life): velocity stretch state, the slot icon's last pulse scale, the neighbours' ripple started. */
        val life = com.omnipixel.shared.Life.Stretch(); @Volatile var slotK = 1f; var rippled = false; var landAmp = 0.6f
        /** r55: the clock's speed at the lift (x the curve's) and its relaxation time. */
        var r0 = 1f; var warpT = 62f; var rb = 1f
        /** r58: a hard flick's clock (tau per ms after the lift, up to the curve's fastest point; 1x after it), or null. */
        var throwTau: FloatArray? = null
        var pathSet = false; var pathL = 0f; var pathW0 = 0f; var pathW1 = 0f
        /** r19: Pixel's close was ended early (the face flies on by itself) and the home icon it lands on, hidden till then. */
        @Volatile var forceFace = false
        /** r70: the early icon tile's share so far (never goes back). */
        var earlyK = 0f; var faceEl = -1f
        /** r71: the hand-off blend (card w, h, cx, cy and their px/ms at [hbT]), null = off / done. */
        var hb: FloatArray? = null; var hbT = 0L
        /** r71: the monotone flight's width factor per 4 ms of el (monoHull), null = off. */
        var hull: FloatArray? = null; var hullTried = false
        @Volatile var earlyEnded = false; @Volatile var slot: java.lang.ref.WeakReference<android.view.View>? = null
        /** r25: the slot icon has been shown again for the face to fade into. */
        var slotShown = false
        /** r20: the same app was reopened while its face still flew: the open took the face over (the close stops). */
        @Volatile var reopen = false
        /** The icon it lands on (screen), and the face's previous frame (time, rect) for its velocity. */
        @Volatile var target: android.graphics.RectF? = null
        var prevAt = -1L; var prevPill: android.graphics.RectF? = null
        var tau = 0f
        var blurK0 = 1f; var blurK = 1f; var zoomK0 = 1f
        /** r62: a back gesture's close (Pixel's back preview scaled the whole window): the content crop eases in over 150 ms. */
        var backA = false
        var stepAt = -1L; var frame: PillFrame? = null; var frameAt = -1L
        var tp = 0f; var cxNow = 0f; var cyNow = 0f; var hNow = 0f
        @Volatile var leash: android.view.SurfaceControl? = null; var alpha = 1f
        /** The last vsync whose frame went to the compositor (main thread or the close thread; under closeLock). */
        var appliedAt = -1L
        /** The close thread has applied a frame: from then on only it applies (see appCloseShape's after hook). */
        @Volatile var tickOwned = false
    }
    private val closeTraj = java.util.WeakHashMap<Any, Traj>()
    private const val PATH_END_TAU = 176f
    @Volatile private var r50Path = false
    /** r55: A/B, r54's narrow 45 ms close warp (debug.omnipixel.motion=r54close). */
    @Volatile private var r54Close = false
    /** r55: the close clock's relaxation time: 1 / sqrt(260) s (the research recipe's close spring, critically damped). */
    private const val CLOSE_SPRING_T = 62f
    /** r55: finger fling -> width-speed scale (card width speed ~ fling y x card width / screen width; tuning fk<x>) and catch-up time. */
    private val FLING_K get() = flingK
    @Volatile private var flingK = 1f
    private const val FLING_CATCH_MS = 20f
    /** r59d: the lift's catch-up to the finger's rate (ms); fq<ms> in debug.omnipixel.motion tunes it. */
    @Volatile private var flingCatchOverride = -1f
    private fun flingCatchMs(): Float = if (flingCatchOverride > 0f) flingCatchOverride else if (com.omnipixel.shared.Life.on && !r66Lift) FLING_CATCH_LIVE else FLING_CATCH_MS
    /** r67 (Life): the clock's catch-up to the finger's rate at the lift over ~3 frames, not ~2 (no kick right after the lift). */
    private const val FLING_CATCH_LIVE = 36f
    /** r58: a hard flick's throw speed (card width px/ms): linear to THROW_V, then easing to THROW_VMAX (~100 px a 90 Hz frame). */
    private const val THROW_V = 7f
    private const val THROW_VMAX = 9.5f
    /** r58b: the throw is reached from the card's own speed in ~12 ms (20 left a hard flick's peak below a normal flick's). */
    // r59e: 30 (was 12): the card reached the throw's speed within one frame of the lift: drag -36 px/frame, then -92 (the frame before
    // read as a half-stall: "-40 -32 -84", s18/abtq 5 of 16 flicks with a dip at tq12, 1 of 16 at tq30, same peak speed). tq12 = r58e.
    private const val THROW_CATCH_MS = 30f
    /** r59e: tq<ms> in debug.omnipixel.motion tunes the throw's catch-up from the card's speed. */
    @Volatile private var throwCatchOverride = -1f
    private fun throwCatchMs(): Float = if (throwCatchOverride > 0f) throwCatchOverride else THROW_CATCH_MS
    private const val THROW_START = 0.5f
    /** r69: the throw's shortest ease onto the curve's own speed (real ms). tj<ms> tunes it. */
    private val THROW_JOIN_MS get() = throwJoinOverride ?: 70f
    @Volatile private var throwJoinOverride: Float? = null
    /** r69 A/B: r68throw = the throw braked onto the curve's peak (16 ms for a medium flick). */
    @Volatile private var r68Throw = false
    /** r69 A/B: r68slow = a slow-ish lift relaxes onto the curve at r68's pace. (r68lift = r68throw + r68slow) */
    @Volatile private var r68Slow = false
    /** r71 A/B: r70ho = r70's close (no monotone flight, no face made at the drag's start); hb<ms> = the hand-off blend's length (0 =
     *  off, the default: traced s29/w1, it held the card's speed a frame or two longer and the brake came harder after). lively69 /
     *  lively70 / coloros70 imply r70ho. */
    @Volatile private var r70Ho = false
    @Volatile private var hbMs = 0f
    /** r71 A/B: r70prep = the close's face is not made at the swipe's start. */
    @Volatile private var r70Prep = false
    private val SLOW_LIFT_K get() = slowLiftOverride ?: 2f
    @Volatile private var slowLiftOverride: Float? = null
    @Volatile private var r57Throw = false
    @Volatile private var r57GapZoom = false
    @Volatile private var recentsLeash: android.view.SurfaceControl? = null
    @Volatile private var recentsLeashAt = 0L
    /** r55d: A/B r55c's rate caps (debug.omnipixel.motion=r55crate); rc<x> = the carried rate's asymptote (default 1.8). */
    @Volatile private var r55cRate = false
    @Volatile private var rateCap = 1.8f
    private fun boostCap(r: Float): Float = if (r <= 1.3f) r else 1.3f + (rateCap - 1.3f) * (1f - kotlin.math.exp(-(r - 1.3f) / (rateCap - 1.3f).coerceAtLeast(0.05f)))
    @Volatile private var closeFlingV: android.graphics.PointF? = null
    @Volatile private var fDownX = 0f; @Volatile private var fDownY = 0f; @Volatile private var fX = 0f; @Volatile private var fY = 0f
    @Volatile private var fIsDown = false; @Volatile private var fUpAt = 0L
    /** r66y: the finger's last event time and the previous sample (for resampling at the frame time, fingerRect). */
    @Volatile private var fT = 0L; @Volatile private var fPX = 0f; @Volatile private var fPY = 0f; @Volatile private var fPT = 0L
    /** r67: touch-down time, and the drag smoother's state (fingerRect): travel, sideways travel, frame ms, the touch-down it is for. */
    @Volatile private var fDownT = 0L
    /** r67: the finger's own velocity (px/ms, recent-weighted over the moves), the floor for Pixel's release velocity. */
    @Volatile private var fVx = 0f; @Volatile private var fVy = 0f
    private var smD = 0f; private var smX = 0f; private var smT = 0L; private var smDown = -1L
    /** r67 A/B: r66lift = r66z8's lift (no drag smoothing, 3-frame lift velocity, 20 ms fling catch); dsm<ms> = the smoother's tau. */
    @Volatile private var r66Lift = false
    /** (r72: < 0 = the preset's Life.P.dragSmooth; dsm<ms> overrides) */
    @Volatile private var dsmMs = -1f
    private fun dsmTau(): Float = if (dsmMs >= 0f) dsmMs else com.omnipixel.shared.Life.p.dragSmooth
    /** r67: the first-card catch's next step (w, cx, cy px/ms), see dragCard. */
    private var catchNext: FloatArray? = null
    /** r67: the card the first-card catch starts from (Pixel's card when it was first seen moving). */
    private val catchFrom = android.graphics.RectF()
    @Volatile private var catchFromPx = false
    /** r65: off with r64drag (Pixel's card); dsh<pct> = how fast the card shrinks with the finger's travel (x the screen height). */
    @Volatile private var r64Drag = false
    @Volatile private var dragShrink = 1.24f
    /** r65e drag curve (see fingerRect); r65ddrag = the linear r65d mapping. */
    @Volatile private var r65dDrag = false
    private const val DRAG_SAT_W = 0.55f
    private const val DRAG_SAT_H = 0.2f
    private const val DRAG_RISE = 0.25f
    /** r65d: the card's bottom edge rises dyk x the finger's travel, its centre moves dxk x the finger's sideways travel. */
    @Volatile private var dragBottomK = 0.75f
    @Volatile private var dragSideK = 0.5f
    /**
     * r65 (owner: "when swiping home the animation should follow the finger and the icon should be flung with your finger rather
     * than shrinking down into the app icon like the ice universe video"). Pixel's swipe-up card hardly moves or shrinks with the
     * finger (s23/r: ~0.85 wide, bottom near the screen's while the finger was at ~0.68 H). Ice Universe's (s23 iceflick sheet)
     * shrinks with the finger's travel (~1 - 1.1 d / H wide), its bottom edge stays at the fingertip and it moves sideways with it.
     * The drag card is now that: width SW (1 - dragShrink d / SH) (soft floor 0.30), bottom edge at the screen's bottom minus dragBottomK d,
     * centre x following the finger's sideways travel. A mostly sideways swipe (quick switch: the incoming card sits next to
     * Pixel's) and the time after the finger lifts without a close (recents, back to the app) hand back to Pixel's card (150 ms).
     */
    private fun fingerRect(px: android.graphics.RectF, SW: Float, SH: Float): android.graphics.RectF? {
        if (r64Drag || fUpAt == 0L && !fIsDown) return null
        val upK = if (fIsDown) 0f else smooth01((android.os.SystemClock.uptimeMillis() - fUpAt) / 150f)
        if (upK >= 1f) return null
        // r66y (Life): the finger resampled at the frame's time (like Android's own input resampling: 4 ms before the vsync,
        // extrapolated at most 8 ms from the last two samples): a 120 Hz finger on a 90 Hz screen gave the card uneven steps
        // (s24/r2 slow drag: 16 / 8 / 0 / 16 px a frame).
        var fYr = fY; var fXr = fX
        if (fIsDown && com.omnipixel.shared.Life.on && !noCatch && fT > fPT) {
            val tq = frameMs() - 4L; val dt = (fT - fPT).toFloat().coerceAtLeast(2f)
            val a = ((tq - fT).toFloat() / dt).coerceIn(-1f, 8f / dt)
            fYr = fY + (fY - fPY) * a; fXr = fX + (fX - fPX) * a
        }
        var d = (fDownY - fYr).coerceAtLeast(0f); var dx = fXr - fDownX
        // r67 (Life, owner: "coloros level smoothness"): the finger's travel through a one-pole smoother (tau dsmMs, 16 ms) before it
        // shapes the card. The card's width is a saturating curve of the travel, so a finger easing off before the lift (as real
        // flicks do) braked the card's shrink sharply in the last frames (s25/t1 l2hdg: -140 -128 -68 -46, then the close -76 -72:
        // a dip and a kick). Advanced only in a frame (one step per vsync), reset at each touch-down. A/B: r66lift, dsm<ms> (dsm0 off).
        val dsmT = dsmTau()
        if (com.omnipixel.shared.Life.on && !r66Lift && dsmT > 0f) {
            if (smDown != fDownT) { smDown = fDownT; smD = d; smX = dx; smT = 0L }
            if (inFrame()) {
                val t = frameMs()
                if (smT == 0L) { smD = d; smX = dx; smT = t }
                else if (t > smT) { val k = 1f - kotlin.math.exp(-(t - smT) / dsmT); smD += (d - smD) * k; smX += (dx - smX) * k; smT = t }
            }
            d = smD; dx = smX
        }
        val pm = com.omnipixel.shared.PillMotion
        val w: Float; val h: Float; val cx: Float; val cy: Float
        if (r65dDrag) {
            val wf = pm.softMax(1f - dragShrink * d / SH, 0.30f, 0.06f).coerceIn(0.05f, 1f)
            w = SW * wf; h = w * pm.dragAspect(SW, SH)
            // r65d (frame by frame, ICE's flick at d ~0.37 H: .54 wide, .15-.74 H, centre x ~.5)
            cy = SH - dragBottomK * d - h / 2f; cx = SW / 2f + dragSideK * dx
        } else {
            // r65e: one smooth saturating shrink, no limit to hit (ColorOS slow drag .93/.86/.78/.72/.65 at ~60..430 px, ~.55 at
            // 1000 px; ICE .54 at .37 H: both fit 1 - 0.55 (1 - e^(-d / 0.2 H))), and the card is GRABBED: the spot under the finger
            // at touch-down stays under it, sliding to ~75 % down the card as it shrinks (ColorOS: "the finger sits ~75 % down the
            // card"; ICE the same), sideways 1:1. No jump at the first card (d = 0 is the full screen exactly).
            val sat = 1f - kotlin.math.exp(-d / (DRAG_SAT_H * SH))
            val wf = 1f - DRAG_SAT_W * sat
            w = SW * wf * recentsHoldK(d, SH); h = w * pm.dragAspect(SW, SH)
            // (r65f: vertically the card rises steadily, a quarter of the finger's travel, shrinking about its middle: r65e's
            // grab point sank the card ~90 px first, then lifted it: a change of direction, s23/tl/e_slow; ICE's top barely moves
            // while its bottom rises. Sideways it is grabbed 1:1.)
            cy = SH / 2f - DRAG_RISE * d
            cx = fDownX + dx - (fDownX / SW - 0.5f) * w
        }
        val b = maxOf(upK, smooth01((kotlin.math.abs(dx) - d - 40f) / 160f))
        val ww = w + (px.width() - w) * b
        val ccx = cx + (px.centerX() - cx) * b; val ccy = cy + (px.centerY() - cy) * b
        val hh = ww * px.height() / px.width().coerceAtLeast(1f)
        return android.graphics.RectF(ccx - ww / 2f, ccy - hh / 2f, ccx + ww / 2f, ccy + hh / 2f)
    }
    /**
     * r72 (Session 30, ColorOS recents_hold.mp4: held still, its card keeps shrinking slowly, 0.62 -> 0.587 of the screen over ~0.9 s;
     * Pixel's card holds still): while the finger rests well up the screen (a recents hold), the drag card's width eases down to
     * [HOLD_MIN] of the finger's card (time constant [HOLD_TAU] ms, so it starts at ~1 px a frame); it never grows back while the finger
     * is down (a later flick home carries on from it). Reset at each touch-down. Life.recentsHold (rhold / norhold).
     */
    private var holdK = 1f; private var holdT = 0L; private var holdD = 0f; private var holdDown = -1L
    private const val HOLD_MIN = 0.93f
    private const val HOLD_TAU = 420f
    private fun recentsHoldK(d: Float, SH: Float): Float {
        if (!com.omnipixel.shared.Life.recentsHold() || !fIsDown) return if (fIsDown || holdDown != fDownT) 1f else holdK
        if (holdDown != fDownT) { holdDown = fDownT; holdK = 1f; holdT = 0L; holdD = d }
        if (!inFrame()) return holdK
        val t = frameMs()
        if (holdT == 0L || t <= holdT) { if (holdT == 0L) { holdT = t; holdD = d }; return holdK }
        val dt = (t - holdT).toFloat().coerceAtMost(50f)
        val v = kotlin.math.abs(d - holdD) / dt
        // (still: under ~0.35 px/ms of smoothed travel, well up the screen; eased in over 0.15..0.35 px/ms)
        val still = (1f - ((v - 0.15f) / 0.2f).coerceIn(0f, 1f)) * smooth01((d / SH - 0.12f) / 0.06f)
        if (still > 0f) holdK = HOLD_MIN + (holdK - HOLD_MIN) * kotlin.math.exp(-dt * still / HOLD_TAU)
        holdT = t; holdD = d
        return holdK
    }

    /**
     * r72 (Session 30): ColorOS's recents show the wallpaper blurred (no home icons) behind the cards; Pixel's shows it sharp and our drag
     * blur faded out over 150 ms at the release (it sits on top of the launcher window, so it would blur the cards too). At a RECENTS end
     * target a second blur layer goes UNDER the launcher window's content (it blurs only the wallpaper; Pixel's overview hides the
     * home's pages), while the top one fades as before. It stays while the launcher is in overview; leaving to the home it fades over
     * 200 ms; an app launched from recents covers it, and it goes 500 ms after the launcher left overview for it. A/B: rhold / norhold.
     */
    @Volatile private var recBlur: android.view.SurfaceControl? = null
    private var recBlurR = 0; private var recBlurAt = 0L; private var recBlurOutAt = 0L; private var recBlurLeftAt = 0L
    private fun startRecentsBlur() { runCatching {
        val l = launcherRef?.get() ?: return
        val dl = XposedHelpers.callMethod(l, "getDragLayer") as android.view.View
        val vri = XposedHelpers.callMethod(dl, "getViewRootImpl") ?: return
        val parent = XposedHelpers.callMethod(vri, "getSurfaceControl") as android.view.SurfaceControl
        if (!parent.isValid) return
        removeRecentsBlur()
        val b = android.view.SurfaceControl.Builder().setName("OmniPixel recents blur").setParent(parent).setHidden(false)
        XposedHelpers.callMethod(b, "setEffectLayer")
        val sc = b.build()
        val r = (Motion.HOME_BLUR_LAYER_PX * dl.width.coerceAtLeast(1) / 1080f).toInt()
        val t = android.view.SurfaceControl.Transaction()
        t.setLayer(sc, Int.MIN_VALUE)
        t.setCrop(sc, android.graphics.Rect(-dl.width, -dl.height, 2 * dl.width, 2 * dl.height))
        XposedHelpers.callMethod(t, "setBackgroundBlurRadius", sc, r)
        t.apply()
        recBlur = sc; recBlurR = r; recBlurAt = android.os.SystemClock.uptimeMillis(); recBlurOutAt = 0L; recBlurLeftAt = 0L
        if (trace()) log("trace recents blur on r=$r")
        mainHandler.removeCallbacks(recBlurWatch); mainHandler.postDelayed(recBlurWatch, 100L)
    }.onFailure { log("recents blur: $it") } }
    private fun launcherStateName(): String = runCatching {
        XposedHelpers.callMethod(XposedHelpers.callMethod(launcherRef?.get() ?: return "", "getStateManager"), "getState")?.javaClass?.simpleName ?: "" }.getOrDefault("")
    private val recBlurWatch = object : Runnable { override fun run() {
        val sc = recBlur ?: return
        val now = android.os.SystemClock.uptimeMillis()
        if (!sc.isValid) { recBlur = null; return }
        if (recBlurOutAt == 0L) {
            val st = launcherStateName()
            val inOv = st.contains("Overview") || st.contains("Modal")
            val grace = now - recBlurAt < 900L
            if (inOv || (grace && st.contains("BackgroundApp"))) recBlurLeftAt = 0L
            else if (st.contains("BackgroundApp") || st.isEmpty()) {
                // an app launched from recents: it covers the blur by now
                if (recBlurLeftAt == 0L) recBlurLeftAt = now
                if (now - recBlurLeftAt >= 500L) { if (trace()) log("trace recents blur off ($st)"); removeRecentsBlur(); return }
            } else { recBlurOutAt = now; if (trace()) log("trace recents blur fade ($st)") }
            // (a new swipe from an app: its own blur takes over)
            if (dragCardSince > recBlurAt && recBlurLeftAt != 0L) { removeRecentsBlur(); return }
            mainHandler.postDelayed(this, if (recBlurOutAt != 0L) 11L else 100L); return
        }
        val k = 1f - smooth01((now - recBlurOutAt) / 200f)
        if (k <= 0.01f) { removeRecentsBlur(); if (trace()) log("trace recents blur faded"); return }
        runCatching { val t = android.view.SurfaceControl.Transaction(); XposedHelpers.callMethod(t, "setBackgroundBlurRadius", sc, (recBlurR * k).toInt()); t.apply() }
        mainHandler.postDelayed(this, 11L)
    } }
    private fun removeRecentsBlur() {
        val sc = recBlur ?: return
        recBlur = null; recBlurOutAt = 0L; recBlurLeftAt = 0L
        mainHandler.removeCallbacks(recBlurWatch)
        runCatching { val t = android.view.SurfaceControl.Transaction(); if (sc.isValid) t.reparent(sc, null); t.apply(); sc.release() }
    }

    /** r65 thrown close (closeStep0): off with r64close; ctp<tau> = the centre spring's time (size-clock ms), ctv<ms> = the throw's decay. */
    @Volatile private var r64Close = false
    /** r66y A/B: nocatch = the first drag card jumps straight to the finger's card (as r65f). */
    @Volatile private var noCatch = false
    @Volatile private var flingTp = 30f
    @Volatile private var flingTv = 50f
    private const val FLING_SHARE = 0.6f
    @Volatile private var closeFlingAt = 0L
    /** AOSP adjustVelocity-style soft cap on the close clock's start rate: linear to 2.5x, then (r - 2.5)^(1/1.4), at most 4.5x. */
    private fun adjustRate(r: Float): Float = (if (r <= 2.5f) r else 2.5f + Math.pow((r - 2.5f).toDouble(), 1.0 / 1.4).toFloat()).coerceIn(0f, 4.5f)
    private fun softCap(v: Float, max: Float, hard: Float): Float {
        val m = kotlin.math.abs(v)
        val c = if (m <= max) m else max + Math.pow((m - max).toDouble(), 1.0 / 1.4).toFloat()
        return (Math.signum(v) * c.coerceAtMost(hard))
    }
    /** The close centre's progress at [tau] for a close that started at [tau0] (closeStep0's path rule, r54: L = 1). */
    private fun closeCentreProg(tau: Float, tau0: Float, SW: Float, tile: Float, @Suppress("UNUSED_PARAMETER") target: android.graphics.RectF): Float {
        val pm = com.omnipixel.shared.PillMotion
        val c0 = pm.closeCentre(tau0)
        val tp1 = ((pm.closeCentre(tau) - c0) / (1f - c0).coerceAtLeast(0.01f)).coerceIn(0f, 1f)
        if (oldPath) return tp1
        val w0 = pm.closeWidth(tau0, SW, tile); val w1 = pm.closeWidth(PATH_END_TAU, SW, tile)
        if (w0 - w1 <= 1f) return tp1
        val pw = ((w0 - pm.closeWidth(tau, SW, tile)) / (w0 - w1)).coerceIn(0f, 1f)
        return maxOf(pw, tp1)
    }
    private var dragShift = 0f
    private var dragShiftV = 0f
    /** r61: the follow filter's target (shift units) and its speed per ms, and the shift while the card was still held full. */
    private var shiftTarget = 0f
    private var shiftTargetV = 0f
    private var shiftHeld = 0f
    /**
     * r61: the first card's speed (width, cx, cy in px/ms). With one card there is no card history, so a lift one frame after it
     * held the release vsync (the bridge had no speed, the main thread was busy with finger-up: s18/tr55 tr4 "-16 0 -55"). The
     * follow filter's next step is known, though: run it one frame on (target carried on at its own speed) and map shift to width
     * by the first card's own step from full screen. null: no estimate. A/B: debug.omnipixel.motion=r60lift.
     */
    private fun firstCardVel(w: Float, cx: Float, cy: Float, SW: Float, SH: Float): FloatArray? {
        if (expLag || r60Lift) return null
        val ds = dragShift - shiftHeld
        if (kotlin.math.abs(ds) < 1e-4f || SW - w < 2f) return null
        val sl = (w - SW) / ds
        val iv = frameStepMs()
        val wf = 1f / (if (dragFollowMs > 0f) dragFollowMs else com.omnipixel.shared.Motion.DRAG_FOLLOW_MS)
        val tgt = shiftTarget + shiftTargetV * iv
        val e = dragShift - tgt
        val c = dragShiftV + wf * e
        val s2 = tgt + (e + c * iv) * kotlin.math.exp(-wf * iv)
        val vw = (sl * (s2 - dragShift) / iv).coerceIn(-12f, 0f)
        if (vw > -0.3f) return null
        val f = vw / (w - SW)
        return floatArrayOf(vw, (cx - SW / 2f) * f, (cy - SH / 2f) * f)
    }
    @Volatile private var depthOut = 0f
    @Volatile private var depthOutAt = 0L
    private var dragAt = 0L
    /** Frame time the current swipe's card was first built (Pixel has the app's leash); 0: not yet. */
    @Volatile private var dragCardSince = 0L
    @Volatile private var buildingReveal = false
    private var loggedReveal = false

    private fun homeState(): String = runCatching {
        val l = XposedHelpers.getObjectField(depthCtl ?: return "", "mContainer")
        fun d(v: Any?): String = (v as? android.view.View)?.let { "s=${"%.3f".format(it.scaleX)} ty=${it.translationY.toInt()} a=${"%.2f".format(it.alpha)}" } ?: "-"
        "ws[${d(XposedHelpers.getObjectField(l, "mWorkspace"))}] hs[${d(XposedHelpers.getObjectField(l, "mHotseat"))}]"
    }.getOrElse { "home?" }
    private val shapeRatio = java.util.WeakHashMap<Any, Float>()
    private var loggedShape = false

    /** Corner radius / half-size of a path icon shape (rounded-rect fit along the diagonal), 0 if unusable. */
    private fun measureCornerRatio(shape: Any): Float = runCatching {
        val r = 100f
        val path = android.graphics.Path()
        XposedHelpers.callMethod(shape, "addToPath", 0f, 0f, r, path)
        val region = android.graphics.Region()
        region.setPath(path, android.graphics.Region(0, 0, (2 * r).toInt(), (2 * r).toInt()))
        var t = 0
        while (t < r && !region.contains(t, t)) t++
        // Rounded rect of radius R: the boundary on the diagonal is at R(1 - 1/sqrt2) from the corner.
        val rr = t / (1f - 0.70710677f)
        (rr / r).coerceIn(0f, 1f).also { log("icon shape corner: diagonal inset $t of $r -> ratio $it") }
    }.getOrElse { log("shape measure: $it"); 0f }

    private class Press(val icon: android.graphics.drawable.Drawable, val original: android.graphics.ColorFilter?) {
        var k = 0f
        var anim: android.animation.ValueAnimator? = null
        /** r66 (Life): the icon's press dip (scale) and its own animator (in fast, springs back past 1 on release). */
        var dip = 1f
        var dipAnim: android.animation.ValueAnimator? = null
    }
    private val presses = java.util.WeakHashMap<android.view.View, Press>()

    private fun pressIcon(v: android.widget.TextView, down: Boolean) {
        val icon = v.compoundDrawables.getOrNull(1) ?: return
        var st = presses[v]
        if (st == null || st.icon !== icon) {
            if (!down) return
            st = Press(icon, runCatching { icon.colorFilter }.getOrNull()); presses[v] = st
        }
        val s = st
        s.anim?.cancel()
        // r66 (Life): the icon dips (~0.92) under the finger and springs back (a little past 1) as the launch starts.
        val lp = com.omnipixel.shared.Life
        if ((lp.on && !lp.noDip && lp.p.dip < 1f) || s.dip != 1f) {
            s.dipAnim?.cancel()
            val from = s.dip; val dTo = if (down && lp.on && !lp.noDip) lp.p.dip else 1f
            s.dipAnim = android.animation.ValueAnimator.ofFloat(0f, 1f).apply {
                duration = if (down) 110L else 320L
                interpolator = if (down) android.view.animation.DecelerateInterpolator(1.5f) else android.view.animation.OvershootInterpolator(2.2f)
                addUpdateListener { a -> s.dip = from + (dTo - from) * (a.animatedValue as Float)
                    if (!pushed.containsKey(v)) { v.scaleX = s.dip; v.scaleY = s.dip } }
                start()
            }
        }
        val to = if (down) 1f else 0f
        s.anim = android.animation.ValueAnimator.ofFloat(s.k, to).apply {
            duration = if (down) Motion.PRESS_IN_MS else Motion.PRESS_OUT_MS
            interpolator = android.view.animation.DecelerateInterpolator()
            addUpdateListener {
                s.k = it.animatedValue as Float
                val a = (Motion.PRESS_DARKEN * 255 * s.k).toInt()
                s.icon.colorFilter = if (a <= 0) s.original
                    else android.graphics.PorterDuffColorFilter(android.graphics.Color.argb(a, 0, 0, 0), android.graphics.PorterDuff.Mode.SRC_ATOP)
                v.invalidate()
            }
            addListener(object : android.animation.AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: android.animation.Animator) {
                    if (!down && s.anim === animation) { s.icon.colorFilter = s.original; v.invalidate()
                        if (s.dipAnim?.isRunning != true) { presses.remove(v); if (s.dip != 1f && !pushed.containsKey(v)) { v.scaleX = 1f; v.scaleY = 1f } } else s.dipAnim?.addListener(object : android.animation.AnimatorListenerAdapter() {
                            override fun onAnimationEnd(a2: android.animation.Animator) { if (presses[v] === s && s.anim === animation) presses.remove(v); s.dip = 1f; if (!pushed.containsKey(v)) { v.scaleX = 1f; v.scaleY = 1f } } }) }
                }
            })
            start()
        }
    }
    private val openBlurT0 = java.util.WeakHashMap<Any, Long>()
    private var openBlurR = 0f
    private val clearOpenBlurLater = Runnable { clearOpenBlur() }
    private val prepareFaceLater = Runnable { if (trace()) log("trace prepareFace run last=$lastOpenIcon pf=${preparedFace?.first}"); runCatching { prepareFace() }.onFailure { log("prepare face: $it") } }

    @Volatile private var openBlurOn = false
    @Volatile private var openBlurK = 0f
    /** r19: an early-ended close's face is still flying (see closeStep0). */
    @Volatile private var flyingClose = false
    /** r27: when our early end finished Pixel's close (its recents transition). */
    @Volatile private var earlyEndAt = 0L
    /** r27: the input consumer proxy enabled last (a newer gesture's), see the "inputLinger" hooks. */
    @Volatile private var lastProxy: java.lang.ref.WeakReference<Any>? = null
    /** A/B (r27): nolinger = the recents input consumer proxy is destroyed at once after the early end. */
    @Volatile private var noLinger = false
    /** A/B (r27): oldproxy = r24's inverse-zoom mapping of forwarded taps. */
    @Volatile private var oldProxy = false
    /** A/B (r28): oldrim = the close's rim only under 0.65 wide (full at 0.35), as before r28. */
    @Volatile private var oldRim = false

    /**
     * r20: home blur held across a close and the launch that follows it (parallel animations: the Telegram reference stays
     * fully blurred from one app's close into the next app's open; ours cleared about halfway in the ~150 ms between the
     * tap and the new window, s4g/p2d). A tap on a home icon while a close flies (or just landed) brings the blur back up
     * to full and holds it until the launch's own blur has taken over; no launch within ~650 ms: it fades out.
     * A/B: debug.omnipixel.motion=nohold.
     */
    @Volatile private var holdTapAt = 0L
    @Volatile private var holdOpenAt = 0L
    @Volatile private var holdFromK = 0f
    @Volatile private var holdFromZ = 0f
    @Volatile private var oldHoldZoom = false
    private fun smooth01(x: Float): Float { val k = x.coerceIn(0f, 1f); return k * k * (3f - 2f * k) }
    /** The held share of the full home blur at [now] (uptime ms, the vsync clock's base). */
    /**
     * r42: [zoom] = the hold's share of the home ZOOM. It started from the blur's share (holdFromK) too: a tap ~150 ms after a
     * flick's lift (blur still .77, zoom already down to .31) jumped the home from 1.09x to 1.23x in one frame, and untraced the
     * view zoom and the wallpaper's surface zoom landed a frame apart: the home flickered zoomed/unzoomed (s10j/re150*, also
     * r37's s9w/re150). Now it rises from the zoom it had at the tap, over 140 ms. A/B: debug.omnipixel.motion=oldholdzoom.
     */
    private fun holdK(now: Long, zoom: Boolean = false): Float {
        val at = holdTapAt
        if (at == 0L || noHold) return 0f
        val e = (now - at).toFloat().coerceAtLeast(0f)
        val z = zoom && !oldHoldZoom
        val from = if (z) holdFromZ else holdFromK
        // r57: the hold KEEPS the level the home had at the tap; it no longer raises it to full. A dock tap ~370 ms after a flick
        // (close landed: k 0, zoom 0) zoomed the home 1.0 -> 1.3x and blurred it fully in the ~130 ms BEFORE the pill appeared:
        // the dock slid off the bottom of the screen and the pill rose from the screen edge (s16/dk/old1_sheet.jpg). The open's
        // own blur and zoom take over from the held level (max). A/B: debug.omnipixel.motion=r56hold.
        val up = if (r56Hold) from + (1f - from) * smooth01(e / (if (z) 140f else 90f)) else from
        val oa = holdOpenAt
        // The launch's own blur is full ~80 ms after its first frame; until then the hold covers it.
        // r30: since r20 the open's own blur and zoom reach full only at ~270 / 300 ms (OPEN_BLUR / OPEN_ZOOM): letting go at
        // 130 ms stepped the home from fully blurred and zoomed back to ~.5 / .4 (s8g/op200 1852 -> 1863, re200 1811 -> 1822).
        val down = if (oa >= at) (if (now - oa < (if (oldIconZoom) 130L else 320L)) 1f else 0f) else 1f - smooth01((e - 650f) / 250f)
        return (up * down).coerceIn(0f, 1f)
    }
    /** The hold still needs the close thread to drive the blur (no launch has taken over yet). */
    private fun holdActive(now: Long): Boolean { val at = holdTapAt; return at != 0L && !noHold && holdOpenAt < at && now - at < 950L }
    /** A finger down on a home icon (main thread). */
    private fun noteLaunchTap() {
        trace()
        if (noHold || !Motion.appMotion) return
        val now = android.os.SystemClock.uptimeMillis()
        // r37: a close frame in the last 200 ms (a flying face still ticks): flyingClose alone goes stale when a close never ends.
        if ((staleHold && flyingClose) == false && now - lastCloseFrame > 200L) return
        holdFromK = maxOf(homeBlurK, 0f); holdFromZ = maxOf(homeZoomZ, 0f); holdOpenAt = 0L; holdTapAt = now
        if (trace()) log("trace hold tap k=${"%.2f".format(holdFromK)} flying=$flyingClose")
        tickAnim?.get()?.let { scheduleCloseTick(it) }
    }

    private fun setOpenBlur(dl: android.view.ViewGroup, @Suppress("UNUSED_PARAMETER") fv: android.view.View, r: Float, zoom: Float = 0f) {
        // One compositor blur layer over the launcher's content (home and wallpaper), under the app's
        // window. A view blur re-rendered the whole home on every launcher frame (each icon push, each
        // radius step), and the app's leash transactions ride on those frames, so the pill stalled for
        // 2-3 frames as it appeared.
        val k = (r / (Motion.OPEN_HOME_BLUR_PX * dl.width.coerceAtLeast(1) / 1080f)).coerceIn(0f, 1f)
        if (kotlin.math.abs(r - openBlurR) < 0.5f && kotlin.math.abs(zoom - openZoomK) < 0.002f && openBlurOn) return
        openBlurR = r; openBlurOn = true; openBlurK = k; openZoomK = zoom; wallCapTarget = 1f
        val hk = holdK(android.os.SystemClock.uptimeMillis()); val hz = holdK(android.os.SystemClock.uptimeMillis(), true)
        // (a launch from a landing close keeps the home where the close had it: blur and zoom never step back)
        // r22: only a close that is really still flying (a frame in the last ~120 ms): a close that never reached its end left
        // flyingClose set, and every later open started with the home fully blurred and zoomed (s6c/o1-o3: the blur popped on).
        val flying = flyingClose && android.os.SystemClock.uptimeMillis() - lastCloseFrame < 120L
        homeBlur(maxOf(if (flying) maxOf(k, closeHeldK) else k, hk), 0L, maxOf(zoom, hz, if (flying) homeZoomZ else 0f),
            flying && homeBlurFade && maxOf(closeHeldK, hk) >= k)
        // The wallpaper zooms in with the home (left phone: the whole home, wallpaper too).
        runCatching {
            // r30: never below the depth's own wallpaper zoom-out right now (a launch tapped during a close's landing: the close's
            // depth was ~0.15 and this wrote ~0 at the launch's first frames, s8i/op200b 1776 -> 1787).
            val wz = if (oldIconZoom) k else maxOf(k, if (android.os.SystemClock.uptimeMillis() - depthOutAt < 200L) depthOut else 0f)
            XposedHelpers.callMethod(android.app.WallpaperManager.getInstance(dl.context), "setWallpaperZoomOut", dl.windowToken, wz)
        }
        // Never leave the home blurred if the launch is cut short.
        dl.removeCallbacks(clearOpenBlurLater); dl.postDelayed(clearOpenBlurLater, 1500L)
    }

    private fun clearOpenBlur() {
        resetIcons()
        if (!openBlurOn) return
        openBlurOn = false; openBlurR = 0f
        removeHomeBlur()
    }

    private var traceAt = 0L
    private var traceOn = false
    private var noPush = false
    private var noRimBlur = false
    /** A/B: debug.omnipixel.motion=olddepth holds Pixel's depth blur during the close again (before r1). */
    private var oldDepth = false
    private var noDirect = false
    /** A/B: debug.omnipixel.motion=nothread runs no close-thread tick (the close follows Pixel's onUpdate only). */
    private var noThread = false
    /** A/B: debug.omnipixel.motion=nodesired applies the pill's transactions as soon as possible (r6). */
    private var noDesired = false
    /** A/B: nopickup = the drag filter runs from the swipe's first move (r11); oldblur = r10's close blur fade. */
    private var noPickup = false
    /** A/B (r29): explag = the drag card follows with r12's first-order 50 ms lag (hard start) instead of the soft follow. */
    private var expLag = false
    /** Tuning: debug.omnipixel.motion=df<ms> overrides Motion.DRAG_FOLLOW_MS (e.g. df45). */
    private var dragFollowMs = 0f
    /** A/B (r30): r29int = r29's interruptions (icon rect ignores a held home zoom, no reopen from a cut-short close's face, face not
     *  zoomed with a hold, hold let go 130 ms into the next open, wallpaper depth steps to 0 at a launch). */
    @Volatile private var oldIconZoom = false
    private var noBridge = false
    /** A/B (r31): latebridge = only the +5 ms bridge check (no early draw when the main thread hasn't started the vsync); bd<ms> = early check delay. */
    @Volatile private var lateBridge = false
    /** A/B (r32): syncrim = rim layers built on the drawing thread when first needed; oldprio = close thread at DISPLAY priority (not URGENT_DISPLAY). */
    @Volatile private var syncRim = false
    @Volatile private var bdMain = false
    @Volatile private var noBridgeAhead = false
    @Volatile private var keepBack = false
    @Volatile private var proxyS = false
    @Volatile private var staleHold = false
    @Volatile private var proxyLoc: IntArray? = null
    @Volatile private var oldPrio = false
    @Volatile private var bridgeEarlyMs = 2L
    /** A/B (r49): nopre = no next-vsync frame queued during the drag watch (preBridge). */
    @Volatile private var noPre = false
    private var mainApply = false
    private var noLookahead = false
    private var oldBlurFade = false
    private var oldPath = false
    private var oldShape = false
    private var oldBack = false
    private var noEarly = false
    /** A/B (r25): oldland = the face stays solid until it is removed (slot re-shown in the same step). */
    @Volatile private var oldLand = false
    /**
     * r38: the landing face is this launcher's own glass icon (s10a/slot_cmp.png: the slot icon is the home behind it, blurred,
     * under a light lavender tint, with the glyph on top; r20-r37's face was an opaque pale tile that turned blue only as it
     * faded into the slot). Tile alpha [faceTileA] in the bitmap + a backdrop blur on the face layer. And the app stays opaque
     * under the face until the face is half in (the crossfade went see-through: s10a/land_f2 +17..+34, the pill dissolved
     * into the blurred home before the tile showed; the reference's crossfade stays solid).
     * A/B: oldface (r37 face + crossfade); ft<percent> tile alpha, fb<px> backdrop blur.
     */
    @Volatile private var oldFace = false
    private const val FACE_TILE_A = 0.82f
    private const val FACE_BLUR_PX = 40
    @Volatile private var faceTileA = FACE_TILE_A
    @Volatile private var faceBlurPx = FACE_BLUR_PX
    /** The closing app's alpha under its face at [iconK] (r38: held at 1 until the face is ~1/3 in). */
    private fun appUnderFace(iconK: Float): Float = if (oldFace) 1f - iconK else { val a = com.omnipixel.shared.Life.appHold(); 1f - smooth01((iconK - a) / (1f - a)) }
    // r44: the home blur now clears on Ice Universe's schedule (0 at tau ~365, Motion.BLUR_TAU2); its tile hands over to the
    // slot icon as the blur ends (ICE 0.648-0.658 s = tau ~341-351). The slot is under the home blur: shown later, and the face
    // fades once the home is sharp. (A/B r43close: r25-r43 timings.)
    // r47: with the face fading 356..426 while the slot was still fading in (325..415) both were part-transparent: the icon
    // dipped darker for ~50 ms at the hand-over (slotlum 129 -> 118 -> 129, s11/v46/ph2). Slot in a little sooner, face out after it.
    // r51: the tile now hovers ~1.3x until tau ~320 and reaches the slot at ~370 (PillMotion CW2): slot in at 335 (the face is
    // ~1.17x then and still covers it), face out from 390 (the same ~55 ms gap as r47). A/B: r50land.
    private val LAND_SHOW_TAU get() = if (Motion.r43Close) 295f else if (com.omnipixel.shared.PillMotion.r50Land) 316f else 335f
    private val LAND_FADE_TAU get() = if (Motion.r43Close) 340f else if (com.omnipixel.shared.PillMotion.r50Land) 372f else 390f
    private val LAND_FADE_MS = 70f
    /** How much longer the close thread runs for the fade (tau ms past CLOSE_END_TAU + 30). */
    private val LAND_TAIL get() = if (Motion.r43Close) 15L else if (com.omnipixel.shared.PillMotion.r50Land) 47L else 65L
    /** A/B (r20): nohold = no home-blur hold across close -> launch; noreopen = reopen grows from the slot; nogap = no catch of an open cut by a swipe. */
    private var noHold = false
    private var noReopen = false
    private var noGap = false
    /** A/B (r26): noshellgap = the launcher doesn't send the cut open's pill to SystemUI (the recents start shows the app full screen). */
    @Volatile private var noShellGap = false
    /** A/B (debug.omnipixel.motion=elfade): r20/r21's close blur/zoom by ms after release, drag zoom = blur. */
    @Volatile private var tauFadeOff = false
    /** A/B (r57): r56anchor = the open's start rect ignores the hold's / flying close's current home zoom. */
    @Volatile private var r56Anchor = false
    /** A/B (r57): r56hold = a tap during a landing raises the home blur / zoom to full before the launch (r20..r56). */
    @Volatile private var r56Hold = false
    /** A/B (r57): r56cut = the cut open's pill in the launch finish is taken a frame AHEAD (r26..r56), not a frame behind. */
    @Volatile private var r56Cut = false
    @Volatile private var cutOffsetMs = 0L
    /** A/B (r61): r60cut = the cut launch's finish carries only the launcher's guessed pill (no shell-side pill at apply time). */
    @Volatile private var r60Cut = false
    /** A/B (r61): r60lift = no velocity for the first drag card (a lift one frame after it held the release vsync). */
    @Volatile private var r60Lift = false
    @Volatile private var shellCommitMs = 6L
    @Volatile private var r61bCut = false
    @Volatile private var finAhead = -1
    @Volatile private var r60Rate = false
    @Volatile private var r60Open2 = false
    @Volatile private var r61Recents = false
    @Volatile private var r60Pick = false
    @Volatile private var r61Qs = false
    /** r63 A/B: debug.omnipixel.motion=r62stale (a close tick for an earlier vsync reuses a later frame the main thread computed). */
    @Volatile private var r62Stale = false
    /** r63b A/B: debug.omnipixel.motion=r62icon (the close's home-icon lookup inside the first closeStep, under closeLock). */
    @Volatile private var r62Icon = false
    /** r63e A/B: debug.omnipixel.motion=r63cut (the pickup after a cut is bridged only from 1.5 px/ms, as before). */
    @Volatile private var r63Cut = false
    /** r63f A/B: debug.omnipixel.motion=r63face (a face prepared for an app quick-switched away is kept). */
    @Volatile private var r63Face = false
    /** r63i, off by default: debug.omnipixel.motion=r63i takes a late first main close step at the pre card's vsync. */
    @Volatile private var r63Pre = false
    /** r64 A/B: debug.omnipixel.motion=r63prio runs the close thread at nice -8 during gestures (r32-r63), not -16. */
    @Volatile private var r63Prio = false
    /** r62e: a near-full throw's starting clock rate (hs<pct>). */
    @Volatile private var hardSlow = 0.75f
    private const val HARD_SLOW_MS = 180f
    /** r57: pk<pct> scales how far the home icons give way around the opening pill (pushIcons; pk0 = none, pk200 = double). */
    @Volatile private var pushScale = 1f
    private fun trace(): Boolean {
        val now = android.os.SystemClock.uptimeMillis()
        if (now - traceAt > 1000L) {
            traceAt = now
            val v = runCatching { XposedHelpers.callStaticMethod(Class.forName("android.os.SystemProperties"), "get", "debug.omnipixel.motion", "") as String }.getOrDefault("")
            // (several A/B switches at once: comma separated, e.g. "1,nogap")
            val s = v.split(',').map { it.trim() }.toSet()
            traceOn = "1" in s; noPush = "nopush" in s; noRimBlur = "norimblur" in s; oldDepth = "olddepth" in s; noDirect = "nodirect" in s; noThread = "nothread" in s; noDesired = "nodesired" in s; noPickup = "nopickup" in s; oldBlurFade = "oldblur" in s; noBridge = "nobridge" in s; mainApply = "mainapply" in s; noLookahead = "nolookahead" in s; oldPath = "oldpath" in s; oldShape = "oldshape" in s; oldBack = "oldback" in s; noEarly = "noearly" in s; oldLand = "oldland" in s
            noHold = "nohold" in s; noReopen = "noreopen" in s; noGap = "nogap" in s; noShellGap = "noshellgap" in s; noLinger = "nolinger" in s; oldProxy = "oldproxy" in s; oldRim = "oldrim" in s; tauFadeOff = "elfade" in s; expLag = "explag" in s; oldIconZoom = "r29int" in s; dragFollowMs = s.firstOrNull { it.startsWith("df") }?.drop(2)?.toFloatOrNull() ?: 0f; surfZoom = "surfzoom" in s; com.omnipixel.shared.PillMotion.oldTail = "oldtail" in s
            Motion.r19Look = "r19look" in s; Motion.oldBlurTail = "oldblurtail" in s; Motion.r43Close = "r43close" in s; Motion.r43Open = "r43open" in s; noGapWall = "nogapwall" in s; noWallZoom = "nowallzoom" in s
            Motion.oldOpenBlur = "oldopenblur" in s; oldWallCap = "oldwallcap" in s; oldHoldZoom = "oldholdzoom" in s; oldFace = "oldface" in s; faceTileA = s.firstOrNull { it.startsWith("ft") }?.drop(2)?.toFloatOrNull()?.let { it / 100f }?.coerceIn(0f, 1f) ?: FACE_TILE_A
            faceBlurPx = s.firstOrNull { it.startsWith("fb") }?.drop(2)?.toIntOrNull()?.coerceIn(0, 200) ?: FACE_BLUR_PX
            faceRgbOverride = s.firstOrNull { it.startsWith("fc") && it.length == 8 }?.drop(2)?.toIntOrNull(16)?.let { it or 0xFF000000.toInt() }
            lateBridge = "latebridge" in s; syncRim = "syncrim" in s; bdMain = "bdmain" in s; noBridgeAhead = "nobridgeahead" in s; keepBack = "keepback" in s; proxyS = "proxys" in s; staleHold = "stalehold" in s; oldPrio = "oldprio" in s; noPre = "nopre" in s; oldWallRamp = "oldwallramp" in s; lateFace = "lateface" in s; r50Path = "r50path" in s; r54Close = "r54close" in s; noPreGap = "nopregap" in s; keepBlur = "keepblur" in s; r55cRate = "r55crate" in s; rateCap = s.firstOrNull { it.startsWith("rc") }?.drop(2)?.toFloatOrNull()?.coerceIn(1.3f, 4.5f) ?: 1.8f; com.omnipixel.shared.PillMotion.extendFull = !r54Close; flingK = s.firstOrNull { it.startsWith("fk") }?.drop(2)?.toFloatOrNull() ?: 1f; com.omnipixel.shared.PillMotion.r50Open = "r50open" in s; noShellWall = "noshellwall" in s; Motion.r50Blur = "r50blur" in s; com.omnipixel.shared.PillMotion.r50Land = "r50land" in s; bridgeEarlyMs = s.firstOrNull { it.startsWith("bd") }?.drop(2)?.toLongOrNull()?.coerceIn(1L, 4L) ?: 2L
            com.omnipixel.shared.PillMotion.r55Shape = "r55shape" in s; r55Gap = "r55gap" in s; anySlot = "anyslot" in s; blackOk = "blackok" in s
            r56Anchor = "r56anchor" in s; r56Hold = "r56hold" in s; r56Cut = "r56cut" in s; cutOffsetMs = s.firstOrNull { it.startsWith("cf") }?.drop(2)?.toLongOrNull()?.coerceIn(-40L, 40L) ?: 0L
            // r57 feel (see PillMotion.overshootK / softTail, pushScale)
            com.omnipixel.shared.PillMotion.overshootK = s.firstOrNull { it.startsWith("os") }?.drop(2)?.toFloatOrNull()?.let { it / 1000f }?.coerceIn(0f, 0.05f) ?: 0f
            com.omnipixel.shared.PillMotion.softTail = "r56tail" !in s
            r57Throw = "r57throw" in s; r57GapZoom = "r57gapzoom" in s; r58Cut = "r58cut" in s; r58Tick = "r58tick" in s; showSide = "showside" in s; throwCatchOverride = s.firstOrNull { it.startsWith("tq") }?.drop(2)?.toFloatOrNull()?.coerceIn(4f, 120f) ?: -1f; flingCatchOverride = s.firstOrNull { it.startsWith("fq") }?.drop(2)?.toFloatOrNull()?.coerceIn(5f, 120f) ?: -1f; gridLagOverride = s.firstOrNull { it.startsWith("cg") }?.drop(2)?.toLongOrNull()?.coerceIn(0L, 40L) ?: -1L
            pushScale = s.firstOrNull { it.startsWith("pk") }?.drop(2)?.toFloatOrNull()?.let { it / 100f }?.coerceIn(0f, 4f) ?: 1f
            com.omnipixel.shared.Life.setFlags(s); r70Ho = "r70ho" in s || "lively70" in s || "lively69" in s || "coloros70" in s; hbMs = s.firstOrNull { it.startsWith("hb") }?.drop(2)?.toFloatOrNull()?.coerceIn(0f, 200f) ?: 0f; r70Face = "r70face" in s || "coloros70" in s; r70Prep = "r70prep" in s; iconColRaw = "icolraw" in s; scrRaw = "iscrraw" in s; scrBk = s.firstOrNull { it.startsWith("scb") }?.drop(3)?.toFloatOrNull()?.let { it / 100f }?.coerceIn(0f, 1.5f) ?: 0.35f; iconColMix = "icolmix" in s; noCatch = "nocatch" in s; eWake = "ewake" in s; r67Qs = "r67qs" in s; r67Tile = "r67tile" in s; r68Dock = "r68dock" in s || "lively68" in s; solidA = s.firstOrNull { it.startsWith("sa") && it.drop(2).all { c -> c.isDigit() } && it.length > 2 }?.drop(2)?.toFloatOrNull()?.let { it / 100f }?.coerceIn(0.2f, 1f) ?: 0.55f; r68OBlur = "r68oblur" in s || "lively68" in s; r68Throw = "r68throw" in s || "r68lift" in s || "lively68" in s; r68Slow = "r68slow" in s || "r68lift" in s || "lively68" in s; slowLiftOverride = s.firstOrNull { it.startsWith("slk") }?.drop(3)?.toFloatOrNull()?.let { it / 100f }?.coerceIn(0.5f, 5f); throwJoinOverride = s.firstOrNull { it.startsWith("tj") }?.drop(2)?.toFloatOrNull()?.coerceIn(10f, 200f); r66Lift = "r66lift" in s; catchFromPx = "cfpx" in s; com.omnipixel.shared.Life.smoothS = !r66Lift; dsmMs = s.firstOrNull { it.startsWith("dsm") }?.drop(3)?.toFloatOrNull()?.coerceIn(0f, 80f) ?: -1f
            com.omnipixel.shared.PillMotion.setContentFlags(s); r64Close = "r64close" in s; r64Drag = "r64drag" in s; r65dDrag = "r65ddrag" in s; dragShrink = s.firstOrNull { it.startsWith("dsh") }?.drop(3)?.toFloatOrNull()?.let { it / 100f }?.coerceIn(0.2f, 3f) ?: 1.24f; dragBottomK = s.firstOrNull { it.startsWith("dyk") }?.drop(3)?.toFloatOrNull()?.let { it / 100f }?.coerceIn(0f, 1.5f) ?: 0.75f; dragSideK = s.firstOrNull { it.startsWith("dxk") }?.drop(3)?.toFloatOrNull()?.let { it / 100f }?.coerceIn(0f, 1.5f) ?: 0.5f; flingTp = s.firstOrNull { it.startsWith("ctp") }?.drop(3)?.toFloatOrNull()?.coerceIn(5f, 200f) ?: 30f; flingTv = s.firstOrNull { it.startsWith("ctv") }?.drop(3)?.toFloatOrNull()?.coerceIn(5f, 300f) ?: 50f; r61Qs = "r61qs" in s; r62Stale = "r62stale" in s; r62Icon = "r62icon" in s; r63Cut = "r63cut" in s; r63Face = "r63face" in s; r63Pre = "r63i" in s; r63Prio = "r63prio" in s; hardSlow = s.firstOrNull { it.startsWith("hs") }?.drop(2)?.toFloatOrNull()?.let { it / 100f }?.coerceIn(0.4f, 1f) ?: 0.75f
            r60Cut = "r60cut" in s; r60Lift = "r60lift" in s; r61bCut = "r61bcut" in s; r60Rate = "r60rate" in s; r60Open2 = "r60open2" in s; r61Recents = "r61recents" in s; r60Pick = "r60pick" in s; finAhead = s.firstOrNull { it.startsWith("fa") }?.drop(2)?.toIntOrNull()?.coerceIn(0, 3) ?: -1; shellCommitMs = s.firstOrNull { it.startsWith("cm") }?.drop(2)?.toLongOrNull()?.coerceIn(-10L, 10L) ?: 6L
        }
        return traceOn
    }
    private var closeT0 = 0L

    private val stockBlur = java.util.WeakHashMap<Any, Boolean>()
    @Volatile private var depthCtl: Any? = null
    @Volatile private var closeAnim: java.lang.ref.WeakReference<Any>? = null
    @Volatile private var closeStartDepth = 0f
    @Volatile private var closeProgress = 1f
    @Volatile private var lastCloseFrame = 0L

    @Volatile private var closeSizeRatio = 10f

    /** Share of the start depth still held, from the card's size (1 = fully blurred). */
    @Volatile private var closeHeldK = 1f

    /**
     * Depth to hold while a close flies (0 = none): full until the card is ~2x its icon, clearing as
     * it lands (ColorOS). Once the spring stops updating, whatever is left fades out over 80 ms
     * instead of snapping (the gesture's own blur is paused at 0 then).
     */
    private fun closeHoldDepth(): Float {
        if (closeAnim?.get() == null || closeStartDepth <= 0f) return 0f
        val idle = android.os.SystemClock.uptimeMillis() - lastCloseFrame - 24L
        val fade = if (idle <= 0L) 1f else (1f - idle / 80f).coerceAtLeast(0f)
        return closeStartDepth * closeHeldK * fade
    }

    /** A close (or its last ~600 ms) is running: the home's blur is ours alone (homeBlur), Pixel's depth blur stays 0. */
    private fun closeBlurOwned(): Boolean =
        closeAnim?.get() != null || android.os.SystemClock.uptimeMillis() - lastCloseFrame < 600L

    /** Blur strength (0..1 of max) to hold while a close flies. */
    private fun closeHoldBlur(): Float {
        val d = closeHoldDepth()
        if (d <= 0f || closeStartDepth <= 0f) return 0f
        return (closeStartDepth / 0.3f).coerceIn(0f, 1f) * (d / closeStartDepth)
    }

    private val fadeTick = object : android.view.Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            fadeScheduled = false
            val d = depthCtl ?: return
            runCatching { XposedHelpers.callMethod(d, "applyDepthAndBlur") }
            if (closeHoldDepth() > 0f) scheduleBlurFade() else closeAnim = null
        }
    }
    @Volatile private var fadeScheduled = false
    private fun scheduleBlurFade() {
        if (fadeScheduled) return
        fadeScheduled = true
        runCatching { android.view.Choreographer.getInstance().postFrameCallback(fadeTick) }.onFailure { fadeScheduled = false }
    }
    private val openListeners = java.util.Collections.newSetFromMap(java.util.WeakHashMap<Any, Boolean>())
    private var loggedOpen = false
    private var loggedStyle = ""
    private var loggedHome = false
    @Volatile private var openHomePending = false
    private val islandAnims = java.util.Collections.newSetFromMap(java.util.WeakHashMap<Any, Boolean>())
    @Volatile private var lastAlpha = 1f
    @Volatile private var cardW = 1f
    /** The card's width when this close started (the crossfade never starts above it: no jump). */
    @Volatile private var releaseW = 1f
    @Volatile private var cardWAt = 0L
    @Volatile private var islandAt = 0L
    private val closeAnims = java.util.Collections.newSetFromMap(java.util.WeakHashMap<Any, Boolean>())
    private const val TRANSITION_MANAGER = "com.android.launcher3.QuickstepTransitionManager"

    private fun setCurve(listener: Any, field: String, curve: Interpolator) {
        val prop = runCatching { XposedHelpers.getObjectField(listener, field) }.getOrNull() ?: return
        runCatching { XposedHelpers.setObjectField(prop, "interpolator", curve) }
            .onFailure { log("curve $field: $it") }
    }

    private inline fun safely(name: String, fn: () -> Unit) {
        try { fn() } catch (t: Throwable) { log("$name failed: $t") }
    }

    private fun log(msg: String) = XposedBridge.log("OmniPixel/motion: $msg")

    private fun before(fn: (XC_MethodHook.MethodHookParam) -> Unit) = object : XC_MethodHook() {
        override fun beforeHookedMethod(param: MethodHookParam) {
            try { fn(param) } catch (t: Throwable) { log("hook: $t") }
        }
    }

    private fun after(fn: (XC_MethodHook.MethodHookParam) -> Unit) = object : XC_MethodHook() {
        override fun afterHookedMethod(param: MethodHookParam) {
            try { fn(param) } catch (t: Throwable) { log("hook: $t") }
        }
    }
}
