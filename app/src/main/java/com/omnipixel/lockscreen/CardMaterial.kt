package com.omnipixel.lockscreen

import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.view.View

/**
 * Lock-screen notification cards keep Google's stacked layout, rounding and grouping; only the
 * material changes: each card's background view (NotificationBackgroundView, also the overflow
 * pill's) draws a strong blur of the wallpaper behind it plus a subtle dark tint instead of the
 * lavender fill. Called from the onDraw hook; false = draw stock.
 */
internal object CardMaterial {
    private val fields = HashMap<String, java.lang.reflect.Field?>()
    private fun f(v: Any, name: String): java.lang.reflect.Field? = fields.getOrPut(v.javaClass.name + name) {
        var k: Class<*>? = v.javaClass
        while (k != null) { runCatching { return@getOrPut k!!.getDeclaredField(name).apply { isAccessible = true } }; k = k.superclass }
        null
    }
    private val blur = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val tint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(104, 28, 38, 58) }
    private val dark = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(16, 20, 28) }
    private val path = Path()
    private val rect = RectF()
    private val m = Matrix()
    private val loc = IntArray(2)
    private var shader: BitmapShader? = null
    private var shaderBmp: android.graphics.Bitmap? = null
    private val idCache = HashMap<Int, String>()

    fun draw(v: View, c: Canvas): Boolean {
        if (!NotifStyle.active || !LockScreen.cardMaterialOn()) return false
        // Falling asleep the rows fold away for ~0.7 s: a dark card (no blur on AOD), never stock's light fill.
        val dozing = LockScreen.dozing
        val bmp = WallBlur.strong ?: if (dozing) null else return false
        // Only the "normal" background paints; the dimmed twin stays empty (no double tint).
        val name = if (v.id == View.NO_ID) "" else idCache.getOrPut(v.id) { runCatching { v.resources.getResourceEntryName(v.id) }.getOrDefault("") }
        if (name != "backgroundNormal") return true
        val h = f(v, "mActualHeight")?.getInt(v) ?: v.height
        val top = f(v, "mClipTopAmount")?.getInt(v) ?: 0
        val bottom = h - (f(v, "mClipBottomAmount")?.getInt(v) ?: 0)
        if (bottom <= top) return true
        val aw = f(v, "mActualWidth")?.getInt(v)?.takeIf { it > 0 } ?: v.width
        val right = runCatching { v.javaClass.getMethod("isAlignedToRight").invoke(v) as Boolean }.getOrDefault(false)
        val left = if (right) (v.width - aw).toFloat() else 0f
        rect.set(left, top.toFloat(), left + aw, bottom.toFloat())
        val radii = f(v, "mCornerRadii")?.get(v) as? FloatArray ?: FloatArray(8) { 28f * v.resources.displayMetrics.density }
        path.rewind(); path.addRoundRect(rect, radii, Path.Direction.CW)
        if (dozing || bmp == null) { c.drawPath(path, dark); return true }
        if (shaderBmp !== bmp) { shaderBmp = bmp; shader = BitmapShader(bmp, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP) }
        v.getLocationOnScreen(loc)
        val sw = v.resources.displayMetrics.widthPixels.toFloat()
        val sh = v.resources.displayMetrics.heightPixels.toFloat().let { if (it < 2000f) it else it }
        val scr = v.rootView.height.takeIf { it > 0 }?.toFloat() ?: sh
        m.setScale(sw / bmp.width, scr / bmp.height); m.postTranslate(-loc[0].toFloat(), -loc[1].toFloat())
        shader!!.setLocalMatrix(m)
        blur.shader = shader
        // Waking: the stock wallpaper fades in from black over ~300 ms; the cards' blurred wallpaper
        // follows it, else translucent blocks showed before the wallpaper and the rows' content.
        val k = LockScreen.wakeK()
        blur.alpha = (255 * k).toInt(); tint.alpha = (104 * k).toInt()
        c.drawPath(path, blur)
        c.drawPath(path, tint)
        return true
    }
}
