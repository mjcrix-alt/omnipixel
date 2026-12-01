package com.omnipixel.lockscreen

import android.app.WallpaperManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Point
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.drawable.BitmapDrawable
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import com.omnipixel.xposed.Hooks

/**
 * The lock-screen wallpaper as seen on screen, pre-blurred once per wallpaper (never per frame):
 * a light blur for the glass digits and a strong one for the sheet, buttons and bar. Both are
 * small bitmaps drawn scaled up with filtering, in screen coordinates.
 */
object WallBlur {
    /** ~21 px blur at full resolution (the mockup's 7 px at 1/3 scale), 1/4 size. */
    @Volatile var glass: Bitmap? = null; private set
    /** ~80 px blur at full resolution (the owner's "Strong"), 1/8 size. */
    @Volatile var strong: Bitmap? = null; private set
    @Volatile var info: String = "not loaded"; private set
    private var screenW = 1080
    private var screenH = 2410
    private val listeners = mutableListOf<() -> Unit>()
    private val main = Handler(Looper.getMainLooper())
    private val bg by lazy { HandlerThread("OmniPixelWallBlur").apply { start() }.let { Handler(it.looper) } }
    private var registered = false

    fun addListener(l: () -> Unit) { listeners += l }

    fun start(ctx: Context, w: Int, h: Int) {
        screenW = w; screenH = h; appCtx = ctx
        if (!registered) {
            registered = true
            runCatching {
                WallpaperManager.getInstance(ctx).addOnColorsChangedListener({ _, _ -> reload(ctx) }, main)
            }
        }
        if (glass == null) reload(ctx)
    }

    fun reload(ctx: Context) {
        bg.removeCallbacksAndMessages(null)
        bg.post {
            try { load(ctx) } catch (t: Throwable) {
                info = "failed: $t"; Hooks.log("lock: wallpaper blur failed: $t")
            }
        }
    }

    private fun load(ctx: Context) {
        val wm = WallpaperManager.getInstance(ctx)
        val which = if (wm.getWallpaperId(WallpaperManager.FLAG_LOCK) > 0) WallpaperManager.FLAG_LOCK else WallpaperManager.FLAG_SYSTEM
        val d = runCatching { wm.getDrawable(which) }.getOrNull() ?: wm.drawable
        val src = (d as? BitmapDrawable)?.bitmap
        if (src == null) { info = "no bitmap (live wallpaper?)"; post(null, null); return }
        val crop = cropFor(wm, which, src)
        val w = screenW; val h = screenH
        // Screen-sized view of the wallpaper at 1/4, then blurred copies.
        val q = Bitmap.createBitmap(w / 4, h / 4, Bitmap.Config.ARGB_8888)
        Canvas(q).drawBitmap(src, crop, RectF(0f, 0f, q.width.toFloat(), q.height.toFloat()), Paint(Paint.FILTER_BITMAP_FLAG))
        val g = q.copy(Bitmap.Config.ARGB_8888, true); stackBlur(g, 5)
        val e = Bitmap.createScaledBitmap(q, w / 8, h / 8, true).copy(Bitmap.Config.ARGB_8888, true); stackBlur(e, 10)
        info = "ok which=$which src=${src.width}x${src.height} crop=${crop.toShortString()}"
        Hooks.log("lock: wallpaper blur $info")
        post(g, e)
    }

    private fun post(g: Bitmap?, e: Bitmap?) = main.post {
        glass = g; strong = e
        listeners.forEach { runCatching { it() } }
    }

    /** ImageWallpaper's current x offset (0 = left, 1 = right): WM scrolls the wallpaper surface by it. */
    @Volatile var xOffset = 0.5f; private set
    private var appCtx: Context? = null

    /** From the ImageWallpaper engine hook (SystemUI draws the wallpaper too). */
    fun onOffset(x: Float) {
        if (x.isNaN() || kotlin.math.abs(x - xOffset) < 0.01f) return
        xOffset = x.coerceIn(0f, 1f)
        appCtx?.let { reload(it) }
    }

    /**
     * Which part of the bitmap the lock screen shows: the bitmap fills the screen's height and
     * the wallpaper surface is scrolled by [xOffset] (verified against a screenshot).
     */
    private fun cropFor(wm: WallpaperManager, which: Int, src: Bitmap): Rect {
        // The wallpaper's own per-display crop first (the picker's zoom/position: on the 7a the
        // lock screen shows a zoomed part of a wide image, and the full-height guess below put
        // the sunset from the top of the image behind the notifications).
        perDisplayCrop(wm, which, src)?.let { return it }
        val aspect0 = screenW / screenH.toFloat()
        if (src.width / src.height.toFloat() > aspect0) {
            val cw = (src.height * aspect0).toInt()
            val l = ((src.width - cw) * xOffset).toInt()
            return Rect(l, 0, l + cw, src.height)
        }
        val aspect = screenW / screenH.toFloat()
        return if (src.width / src.height.toFloat() > aspect) {
            val cw = (src.height * aspect).toInt(); val l = (src.width - cw) / 2
            Rect(l, 0, l + cw, src.height)
        } else {
            val ch = (src.width / aspect).toInt(); val t = (src.height - ch) / 2
            Rect(0, t, src.width, t + ch)
        }
    }

    private fun perDisplayCrop(wm: WallpaperManager, which: Int, src: Bitmap): Rect? {
        runCatching {
            val m = WallpaperManager::class.java.getMethod("getBitmapCrops", List::class.java, Int::class.javaPrimitiveType, Boolean::class.javaPrimitiveType)
            @Suppress("UNCHECKED_CAST")
            val r = (m.invoke(wm, listOf(Point(screenW, screenH)), which, false) as? List<Rect>)?.firstOrNull()
            Hooks.log("lock: wallpaper crops for ${screenW}x$screenH: $r (src ${src.width}x${src.height}) x=$xOffset")
            // A crop wider than the screen (the picker's region for a scrolling wallpaper): the
            // wallpaper surface is that region at the screen's height, scrolled by xOffset (A17 lock
            // screen: x offset 0, i.e. its left part).
            val ar = screenW / screenH.toFloat()
            if (r != null && !r.isEmpty && r.right <= src.width && r.bottom <= src.height && r.width() / r.height().toFloat() > ar + 0.03f) {
                val cw = (r.height() * ar).toInt()
                val l = r.left + ((r.width() - cw) * xOffset).toInt()
                return Rect(l, r.top, l + cw, r.bottom)
            }
            // Only a crop with the screen's shape is a real per-display crop (else: centre-crop below).
            if (r != null && !r.isEmpty && kotlin.math.abs(r.width() / r.height().toFloat() - screenW / screenH.toFloat()) < 0.03f) {
                // Crops are in the original image's coordinates; the drawable may be scaled.
                val o = runCatching {
                    (m.invoke(wm, listOf(Point(screenW, screenH)), which, true) as? List<Rect>)?.firstOrNull()
                }.getOrNull()
                return if (o != null && o.width() > 0 && (o.right > src.width || o.bottom > src.height)) {
                    val sx = src.width / o.width().toFloat()
                    Rect((r.left * sx).toInt(), (r.top * sx).toInt(), (r.right * sx).toInt(), (r.bottom * sx).toInt())
                } else r
            }
        }.onFailure { Hooks.log("lock: wallpaper crop: $it") }
        return null
    }

    /** Stack blur (Mario Klingemann), in place. Small bitmaps only. */
    fun stackBlur(bmp: Bitmap, radius: Int) {
        if (radius < 1) return
        val w = bmp.width; val h = bmp.height
        val pix = IntArray(w * h)
        bmp.getPixels(pix, 0, w, 0, 0, w, h)
        val wm = w - 1; val hm = h - 1; val wh = w * h; val div = radius + radius + 1
        val r = IntArray(wh); val g = IntArray(wh); val b = IntArray(wh)
        val vmin = IntArray(maxOf(w, h))
        var divsum = (div + 1) shr 1; divsum *= divsum
        val dv = IntArray(256 * divsum) { it / divsum }
        var yi = 0; var yw = 0
        val stack = Array(div) { IntArray(3) }
        val r1 = radius + 1
        for (y in 0 until h) {
            var rinsum = 0; var ginsum = 0; var binsum = 0; var routsum = 0; var goutsum = 0; var boutsum = 0
            var rsum = 0; var gsum = 0; var bsum = 0
            for (i in -radius..radius) {
                val p = pix[yi + minOf(wm, maxOf(i, 0))]
                val sir = stack[i + radius]
                sir[0] = (p and 0xff0000) shr 16; sir[1] = (p and 0x00ff00) shr 8; sir[2] = p and 0x0000ff
                val rbs = r1 - kotlin.math.abs(i)
                rsum += sir[0] * rbs; gsum += sir[1] * rbs; bsum += sir[2] * rbs
                if (i > 0) { rinsum += sir[0]; ginsum += sir[1]; binsum += sir[2] } else { routsum += sir[0]; goutsum += sir[1]; boutsum += sir[2] }
            }
            var stackpointer = radius
            for (x in 0 until w) {
                r[yi] = dv[rsum]; g[yi] = dv[gsum]; b[yi] = dv[bsum]
                rsum -= routsum; gsum -= goutsum; bsum -= boutsum
                val stackstart = stackpointer - radius + div
                var sir = stack[stackstart % div]
                routsum -= sir[0]; goutsum -= sir[1]; boutsum -= sir[2]
                if (y == 0) vmin[x] = minOf(x + radius + 1, wm)
                val p = pix[yw + vmin[x]]
                sir[0] = (p and 0xff0000) shr 16; sir[1] = (p and 0x00ff00) shr 8; sir[2] = p and 0x0000ff
                rinsum += sir[0]; ginsum += sir[1]; binsum += sir[2]
                rsum += rinsum; gsum += ginsum; bsum += binsum
                stackpointer = (stackpointer + 1) % div
                sir = stack[stackpointer % div]
                routsum += sir[0]; goutsum += sir[1]; boutsum += sir[2]
                rinsum -= sir[0]; ginsum -= sir[1]; binsum -= sir[2]
                yi++
            }
            yw += w
        }
        for (x in 0 until w) {
            var rinsum = 0; var ginsum = 0; var binsum = 0; var routsum = 0; var goutsum = 0; var boutsum = 0
            var rsum = 0; var gsum = 0; var bsum = 0
            var yp = -radius * w
            for (i in -radius..radius) {
                yi = maxOf(0, yp) + x
                val sir = stack[i + radius]
                sir[0] = r[yi]; sir[1] = g[yi]; sir[2] = b[yi]
                val rbs = r1 - kotlin.math.abs(i)
                rsum += r[yi] * rbs; gsum += g[yi] * rbs; bsum += b[yi] * rbs
                if (i > 0) { rinsum += sir[0]; ginsum += sir[1]; binsum += sir[2] } else { routsum += sir[0]; goutsum += sir[1]; boutsum += sir[2] }
                if (i < hm) yp += w
            }
            yi = x
            var stackpointer = radius
            for (y in 0 until h) {
                pix[yi] = (0xff000000.toInt()) or (dv[rsum] shl 16) or (dv[gsum] shl 8) or dv[bsum]
                rsum -= routsum; gsum -= goutsum; bsum -= boutsum
                val stackstart = stackpointer - radius + div
                var sir = stack[stackstart % div]
                routsum -= sir[0]; goutsum -= sir[1]; boutsum -= sir[2]
                if (x == 0) vmin[y] = minOf(y + r1, hm) * w
                val p = x + vmin[y]
                sir[0] = r[p]; sir[1] = g[p]; sir[2] = b[p]
                rinsum += sir[0]; ginsum += sir[1]; binsum += sir[2]
                rsum += rinsum; gsum += ginsum; bsum += binsum
                stackpointer = (stackpointer + 1) % div
                sir = stack[stackpointer]
                routsum += sir[0]; goutsum += sir[1]; boutsum += sir[2]
                rinsum -= sir[0]; ginsum -= sir[1]; binsum -= sir[2]
                yi += w
            }
        }
        bmp.setPixels(pix, 0, w, 0, 0, w, h)
    }
}
