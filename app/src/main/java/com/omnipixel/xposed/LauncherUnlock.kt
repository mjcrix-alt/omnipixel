package com.omnipixel.xposed

import android.animation.ValueAnimator
import android.app.Activity
import android.graphics.Rect
import android.graphics.RenderEffect
import android.graphics.Shader
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.view.animation.LinearInterpolator
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import java.lang.ref.WeakReference
import kotlin.math.hypot

/**
 * Pixel Launcher: the ColorOS unlock fly-in (pass 9 extras; NOTES.md "Unlock", launcher.md §8).
 * When SystemUI tells the launcher to play its unlock animation (ILauncherUnlockAnimationController
 * .playUnlockAnimation(unlocked, duration, startDelay), one-way binder), every home-screen item on the
 * visible page and in the dock flies in on its own: from ~2.1x around a focal point a little above the
 * centre (pushed outward), heavily blurred (14 px -> 0) and transparent, landing in ~460 ms ease-out,
 * the start delayed by its distance from the focal point (40-260 ms). The launcher's own (subtle)
 * unlock animation still runs on the whole page; ours only moves the items, and puts back exactly what
 * they had at the end (Pixel Launcher Enhanced layouts untouched).
 *
 * Names: the AIDL stub's class name and method names survive R8; its implementation is obfuscated
 * (i9.a in 17 / 907), so it is found at runtime from the stub's constructor. Views are found by class
 * name (com.android.launcher3.Workspace / CellLayout / Hotseat / ShortcutAndWidgetContainer) and by being
 * on screen, not through obfuscated getters. Every step is wrapped: on failure nothing changes.
 */
object LauncherUnlock {
    private const val STUB = "com.android.systemui.shared.system.smartspace.ILauncherUnlockAnimationController\$Stub"
    @Volatile var enabled = true
    private var launcher: WeakReference<Activity>? = null
    private val hooked = HashSet<String>()
    private val main = Handler(Looper.getMainLooper())
    private var anim: ValueAnimator? = null
    @Volatile var info = "none"
    private var diag = ""

    fun install(cl: ClassLoader) {
        runCatching {
            val launcherCls = XposedHelpers.findClass("com.android.launcher3.Launcher", cl)
            XposedHelpers.findAndHookMethod(Activity::class.java, "onResume", object : XC_MethodHook() {
                override fun afterHookedMethod(p: MethodHookParam) {
                    if (!launcherCls.isInstance(p.thisObject)) return
                    launcher = WeakReference(p.thisObject as Activity)
                    // Safety net (owner, 23:35: the whole page stuck at ~0.7x after an unlock): back on Home,
                    // make sure no unlock left anything transformed.
                    scheduleCheck("resume")
                }
            })
            XposedBridge.hookAllConstructors(XposedHelpers.findClass(STUB, cl), object : XC_MethodHook() {
                override fun afterHookedMethod(p: MethodHookParam) {
                    controller = WeakReference(p.thisObject)
                    val impl = p.thisObject.javaClass
                    if (!hooked.add(impl.name)) return
                    val n = XposedBridge.hookAllMethods(impl, "playUnlockAnimation", object : XC_MethodHook() {
                        override fun afterHookedMethod(q: MethodHookParam) {
                            runCatching {
                                val unlocked = q.args.getOrNull(0) as? Boolean ?: return
                                val delay = (q.args.getOrNull(2) as? Long) ?: 0L
                                info = "play unlocked=$unlocked dur=${q.args.getOrNull(1)} delay=$delay enabled=$enabled"
                                log(info)
                                lastPlayAt = android.os.SystemClock.uptimeMillis()
                                // (Already flying from SystemUI's hint: don't restart it.)
                                val hinted = lastPlayAt - hintFlyAt < 500L
                                if (unlocked && enabled && !hinted) main.post { runCatching { flyIn(delay) }.onFailure { log("flyIn: $it") } }
                                scheduleCheck("play")
                            }.onFailure { log("play hook: $it") }
                        }
                    }).size
                    // prepareForUnlock puts stock's own unlock animation (the whole workspace, small -> 1)
                    // at its start; playUnlockAnimation or setUnlockAmount(1) ends it. Watch both.
                    XposedBridge.hookAllMethods(impl, "prepareForUnlock", object : XC_MethodHook() {
                        override fun afterHookedMethod(q: MethodHookParam) { lastPrepareAt = android.os.SystemClock.uptimeMillis(); log("prepare"); scheduleCheck("prepare") }
                    })
                    XposedBridge.hookAllMethods(impl, "setUnlockAmount", object : XC_MethodHook() {
                        override fun afterHookedMethod(q: MethodHookParam) { log("setUnlockAmount ${q.args.getOrNull(0)} force=${q.args.getOrNull(1)}") }
                    })
                    log("unlock controller ${impl.name}: $n playUnlockAnimation hooks")
                }
            })
        }.onFailure { log("install: $it") }
    }

    @Volatile private var lastPlayAt = 0L
    @Volatile private var lastPrepareAt = 0L
    private var controller: WeakReference<Any>? = null
    private var lastSignalAt = 0L

    private val check = Runnable { runCatching { checkWorkspace() }.onFailure { log("check: $it") } }
    /** A check ~1.6 s after an unlock signal (re-armed by each signal). */
    private fun scheduleCheck(why: String) {
        lastSignalAt = android.os.SystemClock.uptimeMillis()
        main.removeCallbacks(check); main.postDelayed(check, 1600L)
    }

    /**
     * After an unlock: our items must be back at identity (they are restored at the end / on cancel;
     * snapped here too) and stock's own workspace unlock animation must have finished. If the workspace
     * is still scaled with nothing running (seen: a prepareForUnlock whose play / setUnlockAmount(1) never
     * came), end stock's animation the way stock itself does it, setUnlockAmount(1, forceIfAnimating);
     * only if that leaves it scaled, put the workspace back to 1 directly.
     */
    private fun checkWorkspace() {
        if (anim?.isRunning == true) { main.postDelayed(check, 400L); return }
        restoreAll()
        val act = launcher?.get() ?: return
        val root = act.window?.decorView ?: return
        // Stock's unlock animation (j8.e, built in prepareForUnlock) scales each page's
        // ShortcutAndWidgetContainer (and moves the smartspace) from a small start to 1; playUnlockAnimation
        // or setUnlockAmount(1) ends it. On this build SystemUI's fail-safe setUnlockAmount(1) after a
        // prepare-without-play finds "Playback controller is null" and the containers stay small (owner
        // 23:35, ~0.7x). Those containers are the stuck thing: check them, not the workspace.
        val conts = ArrayList<View>()
        fun walk(v: View, d: Int) {
            if (v.javaClass.name.endsWith("ShortcutAndWidgetContainer")) { conts += v; return }
            if (v is ViewGroup && d < 20) for (i in 0 until v.childCount) walk(v.getChildAt(i), d + 1)
        }
        walk(root, 0)
        val bad = conts.filter { kotlin.math.abs(it.scaleX - 1f) > 0.002f || kotlin.math.abs(it.scaleY - 1f) > 0.002f }
        val ws = runCatching { XposedHelpers.getObjectField(act, "mWorkspace") as? View }.getOrNull()
        log("check: ${conts.size} containers, ${bad.size} scaled ${bad.joinToString { "%.3f".format(it.scaleX) }} workspace=${ws?.scaleX}")
        if (bad.isEmpty() && (ws == null || kotlin.math.abs(ws.scaleX - 1f) <= 0.002f)) return
        val normal = runCatching {
            val st = XposedHelpers.getStaticObjectField(XposedHelpers.findClass("com.android.launcher3.LauncherState", act.classLoader), "NORMAL")
            XposedHelpers.callMethod(act, "isInState", st) as Boolean
        }.getOrDefault(false)
        if (!normal) return
        // First the way stock ends it; then, if still small, identity.
        controller?.get()?.let { c -> runCatching { XposedHelpers.callMethod(c, "setUnlockAmount", 1f, true) }.onFailure { log("setUnlockAmount: $it") } }
        main.postDelayed({
            runCatching {
                conts.forEach { v ->
                    if (kotlin.math.abs(v.scaleX - 1f) > 0.002f || kotlin.math.abs(v.scaleY - 1f) > 0.002f) {
                        log("check: container left at ${v.scaleX}: reset to 1"); v.scaleX = 1f; v.scaleY = 1f
                    }
                }
                ws?.let { if (kotlin.math.abs(it.scaleX - 1f) > 0.002f) { log("check: workspace left at ${it.scaleX}: reset"); it.scaleX = 1f; it.scaleY = 1f } }
            }
        }, 300L)
    }

    private var lastItems: List<Item> = emptyList()
    /** Every item we ever touched back to what it had (cancel / end / re-entry / safety check). */
    private fun restoreAll() { lastItems.forEach { runCatching { restoreItem(it) } } }
    private fun restoreItem(it: Item) { it.v.scaleX = it.sx; it.v.scaleY = it.sy; it.v.translationX = it.tx; it.v.translationY = it.ty; if (it.a > 0.01f) it.v.alpha = it.a; it.v.setRenderEffect(null) }
    @Volatile private var hintFlyAt = 0L

    /**
     * SystemUI's unlock hint (OmniPixel broadcast, sent when its lock screen starts leaving). A
     * wake-and-unlock (fingerprint / face from AOD or a dark screen) plays stock's light reveal and
     * never calls playUnlockAnimation, so without this the home screen just faded in. If no
     * playUnlockAnimation came just before, fly in now (playUnlockAnimation right after is then ignored).
     */
    fun onUnlockHint() {
        if (!enabled) return
        // SystemUI only sends it when the home screen is the unlock's destination: start at once, so every
        // item is in its starting state before stock's light reveal uncovers the home screen.
        main.post {
            runCatching {
                if (android.os.SystemClock.uptimeMillis() - lastPlayAt < 300L) return@runCatching
                hintFlyAt = android.os.SystemClock.uptimeMillis()
                log("hint")
                scheduleCheck("hint")
                // The launcher's window isn't shown yet when the hint arrives (items not on screen): start on
                // its first frame instead, before it draws, so nothing is seen in place first (max 1.5 s).
                val root = launcher?.get()?.window?.decorView ?: return@runCatching
                val vto = root.viewTreeObserver
                val until = android.os.SystemClock.uptimeMillis() + 1500L
                val l = object : android.view.ViewTreeObserver.OnPreDrawListener {
                    override fun onPreDraw(): Boolean {
                        runCatching {
                            if (android.os.SystemClock.uptimeMillis() > until || android.os.SystemClock.uptimeMillis() - lastPlayAt < 300L) { root.viewTreeObserver.removeOnPreDrawListener(this); return true }
                            if (collect(root).isNotEmpty()) { root.viewTreeObserver.removeOnPreDrawListener(this); flyIn(60L) }
                        }.onFailure { runCatching { root.viewTreeObserver.removeOnPreDrawListener(this) } }
                        return true
                    }
                }
                if (collect(root).isNotEmpty()) flyIn(60L) else vto.addOnPreDrawListener(l)
            }.onFailure { log("hint: $it") }
        }
    }

    private class Item(val v: View, val dx: Float, val dy: Float, val delay: Long,
                       val sx: Float, val sy: Float, val tx: Float, val ty: Float, val a: Float)

    /** Items of the visible workspace page(s) and the dock, with their distance-based delays. */
    private fun collect(root: View): List<View> {
        val out = ArrayList<View>()
        val screen = Rect(0, 0, root.width, root.height)
        val r = Rect()
        fun onScreen(v: View) = v.isShown && v.width > 0 && v.getGlobalVisibleRect(r) && Rect.intersects(r, screen)
        fun walk(v: View, depth: Int) {
            val name = v.javaClass.name
            if (name.endsWith("ShortcutAndWidgetContainer")) {
                val g = v as ViewGroup
                val vis = onScreen(v)
                val kids = (0 until g.childCount).map { g.getChildAt(it) }
                val ok = if (vis) kids.filter { onScreen(it) } else emptyList()
                diag += "${v.parent?.javaClass?.simpleName}:${if (vis) "on" else "off"}:${ok.size}/${kids.size}@$depth "
                out += ok
                return
            }
            if (v is ViewGroup && depth < 20) for (i in 0 until v.childCount) walk(v.getChildAt(i), depth + 1)
        }
        diag = ""
        walk(root, 0)
        log("collect: $diag")
        return out
    }

    private fun flyIn(startDelay: Long) {
        val act = launcher?.get() ?: run { log("flyIn: no launcher"); return }
        val root = act.window?.decorView ?: return
        val views = collect(root)
        if (views.isEmpty()) { log("flyIn: no items"); return }
        // A second trigger: the running one is cancelled and every item snapped back before the new capture
        // (else a mid-flight scale would be captured as the item's own and kept).
        anim?.cancel(); restoreAll()
        val w = root.width.toFloat(); val h = root.height.toFloat()
        // Focal point a little above the centre (ColorOS).
        val fx = w / 2f; val fy = h * 0.44f
        val loc = IntArray(2)
        val maxD = hypot(w / 2f, h * 0.56f)
        val items = views.map { v ->
            v.getLocationOnScreen(loc)
            val cx = loc[0] + v.width / 2f - v.translationX; val cy = loc[1] + v.height / 2f - v.translationY
            val d = hypot(cx - fx, cy - fy)
            Item(v, (cx - fx) * (SCALE - 1f), (cy - fy) * (SCALE - 1f), 40L + (220f * (d / maxD).coerceIn(0f, 1f)).toLong(),
                v.scaleX, v.scaleY, v.translationX, v.translationY, v.alpha)
        }
        fun apply(it: Item, p: Float) {
            val e = 1f - (1f - p) * (1f - p) * (1f - p)
            val s = SCALE + (1f - SCALE) * e
            it.v.scaleX = it.sx * s; it.v.scaleY = it.sy * s
            it.v.translationX = it.tx + it.dx * (1f - e); it.v.translationY = it.ty + it.dy * (1f - e)
            // Mockup timing: opacity in over the first ~220 ms, blur gone by ~400 ms, scale over 460 ms.
            val pa = (p / 0.48f).coerceIn(0f, 1f)
            // Items the launcher is fading in itself (its workspace reveal starts them at alpha 0) keep
            // stock's alpha; we only move / blur them (else they stayed at 0).
            if (it.a > 0.01f) it.v.alpha = it.a * (if (p <= 0f) 0f else 1f - (1f - pa) * (1f - pa))
            val pb = (p / 0.87f).coerceIn(0f, 1f)
            val b = BLUR_PX * (1f - pb) * (1f - pb)
            it.v.setRenderEffect(if (b > 0.5f) RenderEffect.createBlurEffect(b, b, Shader.TileMode.DECAL) else null)
        }
        fun restore(it: Item) = restoreItem(it)
        lastItems = items
        items.forEach { apply(it, 0f) }
        val total = startDelay + 260L + DURATION_MS
        val wsS = runCatching { (XposedHelpers.getObjectField(act, "mWorkspace") as? View)?.scaleX }.getOrNull()
        info = "flyIn ${items.size} items, delay $startDelay, workspace scale $wsS"
        log(info)
        anim = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = total
            interpolator = LinearInterpolator()
            addUpdateListener { a ->
                runCatching {
                    val t = a.animatedFraction * total
                    items.forEach { apply(it, ((t - startDelay - it.delay) / DURATION_MS).coerceIn(0f, 1f)) }
                    if (a.animatedFraction >= 1f) items.forEach(::restore)
                }.onFailure { items.forEach { i -> runCatching { restore(i) } } }
            }
            addListener(object : android.animation.AnimatorListenerAdapter() {
                override fun onAnimationCancel(animation: android.animation.Animator) { items.forEach { runCatching { restore(it) } } }
                override fun onAnimationEnd(animation: android.animation.Animator) { items.forEach { runCatching { restore(it) } } }
            })
            start()
        }
    }

    const val ACTION_HINT = "com.omnipixel.UNLOCK_FLYIN"
    private const val SCALE = 2.1f
    private const val BLUR_PX = 14f * 2.6f
    private const val DURATION_MS = 460L
    private fun log(m: String) = XposedBridge.log("OmniPixel/launcher: unlock $m")
}
