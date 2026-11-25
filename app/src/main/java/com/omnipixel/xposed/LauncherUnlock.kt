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

    fun install(cl: ClassLoader) {
        runCatching {
            val launcherCls = XposedHelpers.findClass("com.android.launcher3.Launcher", cl)
            XposedHelpers.findAndHookMethod(Activity::class.java, "onResume", object : XC_MethodHook() {
                override fun afterHookedMethod(p: MethodHookParam) {
                    if (launcherCls.isInstance(p.thisObject)) launcher = WeakReference(p.thisObject as Activity)
                }
            })
            XposedBridge.hookAllConstructors(XposedHelpers.findClass(STUB, cl), object : XC_MethodHook() {
                override fun afterHookedMethod(p: MethodHookParam) {
                    val impl = p.thisObject.javaClass
                    if (!hooked.add(impl.name)) return
                    val n = XposedBridge.hookAllMethods(impl, "playUnlockAnimation", object : XC_MethodHook() {
                        override fun afterHookedMethod(q: MethodHookParam) {
                            runCatching {
                                val unlocked = q.args.getOrNull(0) as? Boolean ?: return
                                val delay = (q.args.getOrNull(2) as? Long) ?: 0L
                                info = "play unlocked=$unlocked dur=${q.args.getOrNull(1)} delay=$delay enabled=$enabled"
                                log(info)
                                if (unlocked && enabled) main.post { runCatching { flyIn(delay) }.onFailure { log("flyIn: $it") } }
                            }.onFailure { log("play hook: $it") }
                        }
                    }).size
                    log("unlock controller ${impl.name}: $n playUnlockAnimation hooks")
                }
            })
        }.onFailure { log("install: $it") }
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
                if (onScreen(v)) (0 until (v as ViewGroup).childCount).map { v.getChildAt(it) }.filter { onScreen(it) }.forEach { out += it }
                return
            }
            if (v is ViewGroup && depth < 12) for (i in 0 until v.childCount) walk(v.getChildAt(i), depth + 1)
        }
        walk(root, 0)
        return out
    }

    private fun flyIn(startDelay: Long) {
        val act = launcher?.get() ?: run { log("flyIn: no launcher"); return }
        val root = act.window?.decorView ?: return
        val views = collect(root)
        if (views.isEmpty()) { log("flyIn: no items"); return }
        anim?.cancel()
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
            it.v.alpha = it.a * (if (p <= 0f) 0f else e.coerceIn(0f, 1f))
            val b = BLUR_PX * (1f - e)
            it.v.setRenderEffect(if (b > 0.5f) RenderEffect.createBlurEffect(b, b, Shader.TileMode.DECAL) else null)
        }
        fun restore(it: Item) { it.v.scaleX = it.sx; it.v.scaleY = it.sy; it.v.translationX = it.tx; it.v.translationY = it.ty; it.v.alpha = it.a; it.v.setRenderEffect(null) }
        items.forEach { apply(it, 0f) }
        val total = startDelay + 260L + DURATION_MS
        info = "flyIn ${items.size} items, delay $startDelay"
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
            })
            start()
        }
    }

    private const val SCALE = 2.1f
    private const val BLUR_PX = 14f * 2.6f
    private const val DURATION_MS = 460L
    private fun log(m: String) = XposedBridge.log("OmniPixel/launcher: unlock $m")
}
