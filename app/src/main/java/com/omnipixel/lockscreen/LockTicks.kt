package com.omnipixel.lockscreen

import android.os.VibrationAttributes
import android.os.VibrationEffect
import android.os.VibratorManager
import android.provider.Settings

/**
 * Light ColorOS-style haptic ticks (pass 9 extras): the system's tick primitives, short and soft.
 * Off with the "Light haptic ticks" switch or the system's touch-feedback setting.
 */
object LockTicks {
    /** Goo swipe hand-off: the softest tick. */
    fun handoff() = play(VibrationEffect.Composition.PRIMITIVE_LOW_TICK, 0.7f)
    fun open() = play(VibrationEffect.Composition.PRIMITIVE_TICK, 0.55f)
    fun close() = play(VibrationEffect.Composition.PRIMITIVE_LOW_TICK, 0.6f)
    /** Plugging in: one tick. */
    fun charge() = play(VibrationEffect.Composition.PRIMITIVE_TICK, 0.7f)
    /** A new notification springs in on the lock screen: the softest tick. */
    fun arrive() = play(VibrationEffect.Composition.PRIMITIVE_LOW_TICK, 0.5f)

    val enabled get() = LockScreen.config.lockTicks

    private fun play(primitive: Int, scale: Float) = LockScreen.guard("tick") {
        if (!enabled) return@guard
        val ctx = LockScreen.context() ?: return@guard
        if (Settings.System.getInt(ctx.contentResolver, Settings.System.HAPTIC_FEEDBACK_ENABLED, 1) == 0) return@guard
        val v = ctx.getSystemService(VibratorManager::class.java)?.defaultVibrator ?: return@guard
        val effect = if (v.areAllPrimitivesSupported(primitive)) VibrationEffect.startComposition().addPrimitive(primitive, scale).compose()
            else VibrationEffect.createPredefined(VibrationEffect.EFFECT_TICK)
        v.vibrate(effect, VibrationAttributes.createForUsage(VibrationAttributes.USAGE_TOUCH))
    }
}
