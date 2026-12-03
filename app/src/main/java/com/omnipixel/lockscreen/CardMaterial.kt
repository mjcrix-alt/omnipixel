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
    private val loc2 = IntArray(2)
    private var shader: BitmapShader? = null
    private var shaderBmp: android.graphics.Bitmap? = null
    private val idCache = HashMap<Int, String>()
    /** Where each card was on screen (packed x, y) and its clip line when it last drew. */
    private val drawnAt = java.util.WeakHashMap<View, Long>()
    private val loc3 = IntArray(2)
    private val inv = Matrix()
    private val pts = FloatArray(2)
    private fun pack(x: Int, y: Int, clip: Int) = (x.toLong() and 0xFFFFF) or ((y.toLong() and 0xFFFFF) shl 20) or ((clip.toLong() and 0xFFFFF) shl 40)
    /** The clip line (screen y) under the compact clock now, or -1. */
    private fun clipLine(): Int = LockScreen.layer()?.takeIf { it.isAttachedToWindow && it.height > 0 && it.clockCompactSettled() }?.let { l ->
        l.getLocationOnScreen(loc2); (loc2[1] + l.clockBottom()).toInt()
    } ?: -1

    /**
     * Per frame of the shade window (pre-draw): a card whose screen place or clip line changed since it drew is
     * drawn again. Stock moves rows by translation (a heads-up placed at the top, rows sliding down for a new one)
     * without redrawing their backgrounds, so the card kept the clip and the blur offset of where it last drew:
     * the qa4 clip alone didn't stop a heads-up's empty card covering a band of the clock for ~6 frames (7a qa2
     * w1/nh1 4.66 s), and a sliding card's blur slid with it instead of staying with the wallpaper.
     */
    fun recheck(nssl: android.view.ViewGroup?) {
        if (nssl == null || drawnAt.isEmpty()) return
        val clip = clipLine()
        for (i in 0 until nssl.childCount) {
            val row = nssl.getChildAt(i) as? android.view.ViewGroup ?: continue
            if (row.visibility != View.VISIBLE) continue
            for (j in 0 until row.childCount) {
                val bg = row.getChildAt(j)
                val was = drawnAt[bg] ?: continue
                // (A row under the new-notification spring moves by its animation matrix every frame.)
                if (row.animationMatrix != null) { bg.invalidate(); continue }
                bg.getLocationOnScreen(loc3)
                if (pack(loc3[0], loc3[1], clip) != was) bg.invalidate()
            }
        }
    }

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
        val line = clipLine()
        drawnAt[v] = pack(loc[0], loc[1], line)
        // Never over our clock: this material is opaque blurred wallpaper and the shade window sits above our
        // layer, so a card passing through the clock (a new row's appear, a heads-up placed at the top before it
        // joins the stack) erased a band of the digits and date for 3-9 frames. Clipped to below the clock block.
        // (Compact clock at rest only: while it morphs from / to the big clock the stack's place changes with it.)
        var clipTop = if (line >= 0) (line - loc[1]).toFloat() else null
        // The new-notification spring (NotifSpring) moves the row by its animation matrix, which screen locations
        // leave out: map the clip line through it (else the card was clipped up to ~70 px too low, over the weather).
        val row = v.parent as? View
        val am = row?.animationMatrix
        if (clipTop != null && row != null && am != null && am.invert(inv)) {
            row.getLocationOnScreen(loc3)
            pts[0] = 0f; pts[1] = (line - loc3[1]).toFloat(); inv.mapPoints(pts)
            clipTop = pts[1] - (loc[1] - loc3[1])
        }
        val clipped = clipTop != null && clipTop > rect.top
        // LOCK_DEBUG trace: cards drawn near / over the clock (the heads-up band).
        if (LockScreen.tracing() && (line < 0 || loc[1] + rect.top < line + 120)) com.omnipixel.xposed.Hooks.log(
            "lock: tr card ${Integer.toHexString(System.identityHashCode(v))} y=${loc[1]} r=${rect.top.toInt()}..${rect.bottom.toInt()} line=$line clip=${clipTop?.toInt()} am=${am != null} t=${android.os.SystemClock.uptimeMillis() % 100000}")
        if (clipped) { if (clipTop!! >= rect.bottom) return true; c.save(); c.clipRect(rect.left, clipTop, rect.right, rect.bottom) }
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
        if (clipped) c.restore()
        return true
    }
}
