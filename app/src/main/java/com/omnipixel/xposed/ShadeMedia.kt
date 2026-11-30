package com.omnipixel.xposed

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.drawable.Drawable
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers

/**
 * The Pixel's own media player (shade, Quick Settings, lock screen, hub: all one Compose card,
 * com.android.systemui.media.remedia, on Android 17) in the ColorOS media card's colours and calm:
 * - the card is a dark, desaturated wash of the album colour (MediaColorScheme.background) with
 *   white controls, instead of the full-bleed art; the art moves into the icon slot;
 * - no extra action buttons, no device-suggestion chip, a flat (not squiggly) progress bar.
 *
 * Done on the data / view-model objects only (the composables are R8-optimised and not safe to
 * touch), each hook wrapped: on any failure that part of the stock player stays as it is.
 * Applies to media data built after the setting changes (the next track / state change).
 */
object ShadeMedia {
    /** Off until the config says "OPPO" (default Pixel = fully stock): with it off no hook changes anything. */
    @Volatile var enabled = false
    /** Which SeekBarTrack argument is the squiggle flag (-1 = don't touch). */
    private const val SQUIGGLY_ARG = 1

    private const val DATA = "com.android.systemui.media.remedia.data.model.MediaDataModel"
    private const val CARD_VM = "com.android.systemui.media.remedia.ui.viewmodel.MediaViewModel\$toCardViewModel\$1"
    private const val CARD_ACTIONS_FIELD = "\$cardAdditionalActions"
    private const val NAV_SHOWING = "com.android.systemui.media.remedia.ui.viewmodel.MediaNavigationViewModel\$Showing"
    private const val ICON_TYPE = "com.android.systemui.media.remedia.shared.model.AppIconType"

    private val washes = object : LinkedHashMap<Drawable, Int>(8, 0.75f, true) {
        override fun removeEldestEntry(e: MutableMap.MutableEntry<Drawable, Int>) = size > 8
    }

    fun install(cl: ClassLoader, status: (String, String) -> Unit) {
        fun part(name: String, fn: () -> Unit) = status(name, runCatching { fn(); "ok" }.getOrElse { Hooks.log("shadeMedia $name: $it"); "failed: $it" })

        part("shadeMediaColours") {
            val n = XposedBridge.hookAllConstructors(XposedHelpers.findClass(DATA, cl), after { p -> restyle(p.thisObject, cl) }).size
            check(n > 0) { "no MediaDataModel constructors" }
        }
        part("shadeMediaActions") {
            val vm = XposedHelpers.findClass(CARD_VM, cl)
            if (vm.declaredMethods.any { it.name == "getAdditionalActions" }) {
                XposedHelpers.findAndHookMethod(vm, "getAdditionalActions", after { p -> if (enabled) p.result = java.util.ArrayList<Any>() })
            } else {
                // A17 QPR3 Beta 4: R8 inlined the getter (and toCardViewModel itself); the composable
                // reads the captured field. Clear it on every card MediaViewModel hands out.
                val field = vm.getDeclaredField(CARD_ACTIONS_FIELD).apply { isAccessible = true }
                XposedHelpers.findAndHookMethod("com.android.systemui.media.remedia.ui.viewmodel.MediaViewModel", cl, "getCards",
                    after { p ->
                        if (!enabled) return@after
                        (p.result as? List<*>)?.forEach { card ->
                            if (card != null && vm.isInstance(card) && (field.get(card) as? List<*>)?.isNotEmpty() == true) {
                                field.set(card, java.util.ArrayList<Any>())
                            }
                        }
                    })
            }
            XposedHelpers.findAndHookMethod(vm, "getDeviceSuggestionChip", after { p -> if (enabled) p.result = null })
        }
        part("shadeMediaBar") {
            // MediaNavigationViewModel.Showing has no constructor left in the dex (R8), so the
            // flag is switched where it's drawn: SeekBarTrack(state, Z, colors, Z, ...).
            val mk = XposedHelpers.findClass("com.android.systemui.media.remedia.ui.compose.MediaKt", cl)
            val n = XposedBridge.hookAllMethods(mk, "SeekBarTrack-XTfNENU", object : XC_MethodHook() {
                override fun beforeHookedMethod(p: MethodHookParam) {
                    try {
                        if (enabled && SQUIGGLY_ARG >= 0 && p.args[SQUIGGLY_ARG] == true) p.args[SQUIGGLY_ARG] = false
                    } catch (t: Throwable) { Hooks.log("shadeMedia bar: $t") }
                }
            }).size
            check(n > 0) { "SeekBarTrack not found" }
        }
    }

    private fun restyle(model: Any, cl: ClassLoader) {
        if (!enabled) return
        val art = XposedHelpers.getObjectField(model, "background") ?: return
        val drawable = runCatching { XposedHelpers.getObjectField(art, "drawable") as? Drawable }.getOrNull() ?: return
        val wash = synchronized(washes) { washes.getOrPut(drawable) { washOf(drawable) } }
        XposedHelpers.getObjectField(model, "colorScheme")?.let { s ->
            XposedHelpers.setLongField(s, "background", composeColor(wash))
            XposedHelpers.setLongField(s, "primary", composeColor(Color.WHITE))
            XposedHelpers.setLongField(s, "onPrimary", composeColor(wash))
        }
        // ColorOS: the art is a rounded thumbnail, the card itself the plain wash.
        XposedHelpers.getObjectField(model, "appIconModel")?.let { icon ->
            XposedHelpers.setObjectField(icon, "appIcon", art)
            runCatching {
                val normal = XposedHelpers.getStaticObjectField(XposedHelpers.findClass(ICON_TYPE, cl), "NORMAL")
                XposedHelpers.setObjectField(icon, "type", normal)
            }
        }
        XposedHelpers.setObjectField(model, "background", null)
    }

    /** Compose Color for an sRGB ARGB int (its packed ULong value). */
    private fun composeColor(argb: Int): Long = (argb.toLong() and 0xFFFFFFFFL) shl 32

    /** Dark, desaturated wash of the art's colour (ColorOS ≈ #5E3C41 for pink art). */
    private fun washOf(d: Drawable): Int {
        val b = Bitmap.createBitmap(24, 24, Bitmap.Config.ARGB_8888)
        val old = d.copyBounds()
        d.setBounds(0, 0, 24, 24); d.draw(Canvas(b)); d.bounds = old
        // Saturation-weighted average hue, so a colourful part wins over grey / black areas.
        var x = 0.0; var y = 0.0; var w = 0.0
        val hsv = FloatArray(3)
        for (i in 0 until 24) for (j in 0 until 24) {
            Color.colorToHSV(b.getPixel(i, j), hsv)
            val k = (hsv[1] * hsv[2]).toDouble()
            val a = Math.toRadians(hsv[0].toDouble())
            x += kotlin.math.cos(a) * k; y += kotlin.math.sin(a) * k; w += k
        }
        b.recycle()
        val sat = (w / 576).toFloat()
        val h = ((Math.toDegrees(kotlin.math.atan2(y, x)) + 360) % 360).toFloat()
        val s = if (sat < 0.05f) 0.04f else (sat * 0.8f).coerceIn(0.22f, 0.42f)
        return Color.HSVToColor(floatArrayOf(h, s, 0.38f))
    }

    private fun after(fn: (XC_MethodHook.MethodHookParam) -> Unit) = object : XC_MethodHook() {
        override fun afterHookedMethod(param: MethodHookParam) {
            try { fn(param) } catch (t: Throwable) { Hooks.log("shadeMedia: $t") }
        }
    }
}
