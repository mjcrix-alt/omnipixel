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
            XposedHelpers.findAndHookConstructor(XposedHelpers.findClass(SPRING_ANIM, cl), cfgClass, before { p ->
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
        log("installed")
    }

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
