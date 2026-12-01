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
                POSITION.forEach { setCurve(l, it, Motion.openPosition) }
                SIZE.forEach { setCurve(l, it, Motion.openSize) }
            }).size
            check(n > 0) { "launch listener constructor not found" }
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
            XposedBridge.hookAllMethods(springAnim, "start", before { p ->
                if (!Motion.appMotion || p.thisObject !in closeAnims) return@before
                val v = p.args.lastOrNull() as? android.graphics.PointF ?: return@before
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
                XposedHelpers.setFloatField(c, "stiffnessX", f("stiffnessX") * Motion.CLOSE_POSITION_STIFFNESS)
                XposedHelpers.setFloatField(c, "stiffnessY", f("stiffnessY") * Motion.CLOSE_POSITION_STIFFNESS)
                XposedHelpers.setFloatField(c, "rectStiffness", f("rectStiffness") * Motion.CLOSE_SIZE_STIFFNESS)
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
                val want = stock || Motion.appMotion
                if (XposedHelpers.getBooleanField(o, "mIsAppLaunchBlurEnabled") != want) {
                    XposedHelpers.setBooleanField(o, "mIsAppLaunchBlurEnabled", want)
                    log("app launch blur ${if (want) "on" else "stock"} (stock=$stock, max radius=${XposedHelpers.getIntField(o, "mMaxBlurRadius")} px)")
                }
            }).also { check(it.isNotEmpty()) { "isAppLaunchBlurEnabled not found" } }
        }
        log("installed")
    }

    private val stockBlur = java.util.WeakHashMap<Any, Boolean>()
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
