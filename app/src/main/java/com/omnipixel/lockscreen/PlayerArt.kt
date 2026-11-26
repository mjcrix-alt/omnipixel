package com.omnipixel.lockscreen

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.Shader
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.View
import kotlin.math.max
import kotlin.math.min

/**
 * Pass 9: the full player's colours, all from the cover itself (never the wallpaper).
 * - [Colors]: dominant, vibrant and muted colours of the art (plus a second hue).
 * - the screen-on field: large soft blobs of those colours over a colour-to-dark vertical gradient,
 *   rendered once per cover into a small bitmap (drawn scaled up, it is a heavy blur by itself).
 * - the always-on glow: a soft round blob of the same colours at low brightness (no art pixels,
 *   no edges), drawn by [LockLayer] while dozing.
 * Work happens on one worker thread, cached per cover; a new cover cross-fades its field in.
 */
object PlayerArt {
    class Colors(val dominant: Int, val vibrant: Int, val muted: Int, val second: Int)
    private class Art(val colors: Colors, val field: Bitmap, val glow: Bitmap)

    private val main = Handler(Looper.getMainLooper())
    private val worker by lazy { java.util.concurrent.Executors.newSingleThreadExecutor { r -> Thread(r, "OmniPixel-playerArt").apply { isDaemon = true } } }
    private val cache = LinkedHashMap<String, Art>()
    private val pending = HashSet<String>()

    /** The field now shown, the one it replaces, and the cross-fade between them (0 = prev, 1 = cur). */
    @Volatile var field: Bitmap? = null; private set
    @Volatile var prevField: Bitmap? = null; private set
    @Volatile var glow: Bitmap? = null; private set
    @Volatile var prevGlow: Bitmap? = null; private set
    @Volatile var xfade = 1f; private set
    @Volatile var colors: Colors? = null; private set
    private var shownKey: String? = null
    private var xfadeAnim: android.animation.ValueAnimator? = null
    /** Redraw hooks (backdrop view, lock layer): called when the field or its cross-fade changes. */
    var onChange: () -> Unit = {}

    private fun keyOf(bmp: Bitmap) = "${System.identityHashCode(bmp)}:${bmp.generationId}:${bmp.width}x${bmp.height}"

    /** Works the cover's colours out ahead of time (the bar shows the music before the player opens). */
    fun prefetch(bmp: Bitmap?) { if (bmp != null) ensure(bmp, show = false) }

    /** The player shows this cover: its field (now, or cross-faded in once ready). Null art = a neutral field. */
    fun show(bmp: Bitmap?, animate: Boolean) {
        if (bmp == null) { if (field == null) neutral(); return }
        val k = keyOf(bmp)
        if (k == shownKey) return
        val a = synchronized(cache) { cache[k] }
        if (a != null) apply(k, a, animate) else { shownKey = k; ensure(bmp, show = true, animate = animate) }
    }

    private fun ensure(bmp: Bitmap, show: Boolean, animate: Boolean = true) {
        val k = keyOf(bmp)
        if (synchronized(cache) { cache.containsKey(k) }) return
        if (!pending.add(k)) return
        worker.execute {
            val art = runCatching { build(bmp) }.onFailure { com.omnipixel.xposed.Hooks.log("lock: playerArt failed: $it") }.getOrNull()
            main.post {
                pending.remove(k)
                if (art != null) {
                    synchronized(cache) { cache[k] = art; while (cache.size > 6) cache.remove(cache.keys.first()) }
                    if (shownKey == k || (show && shownKey == k)) apply(k, art, animate)
                }
            }
        }
        if (show && field == null) neutral()
    }

    private fun apply(k: String, a: Art, animate: Boolean) {
        shownKey = k
        colors = a.colors
        if (a.field === field) return
        xfadeAnim?.cancel()
        if (!animate || field == null) {
            prevField = null; prevGlow = null; field = a.field; glow = a.glow; xfade = 1f; onChange(); return
        }
        prevField = field; prevGlow = glow; field = a.field; glow = a.glow; xfade = 0f
        xfadeAnim = android.animation.ValueAnimator.ofFloat(0f, 1f).apply {
            duration = XFADE_MS
            interpolator = android.view.animation.PathInterpolator(0.4f, 0f, 0.2f, 1f)
            addUpdateListener { v -> LockScreen.guard("playerXfade") {
                xfade = v.animatedValue as Float
                if (v.animatedFraction >= 1f) { prevField = null; prevGlow = null; xfade = 1f }
                onChange()
            } }
            start()
        }
    }

    /** No cover (or not ready): a quiet dark blue-grey field, so the wallpaper never shows. */
    private fun neutral() {
        val c = Colors(Color.rgb(46, 58, 84), Color.rgb(84, 104, 150), Color.rgb(52, 60, 74), Color.rgb(70, 64, 110))
        field = renderField(c); glow = renderGlow(c); colors = c; prevField = null; prevGlow = null; xfade = 1f
        onChange()
    }

    fun drop() { xfadeAnim?.cancel(); shownKey = null }

    // ---------------------------------------------------------------- palette

    private fun build(art: Bitmap): Art {
        val c = palette(art)
        return Art(c, renderField(c), renderGlow(c))
    }

    /**
     * Colours of the cover: 36 hue bins (10°) weighted by saturation and value. Dominant = the most
     * covered colourful bin; vibrant = the most saturated-and-bright one; muted = the most covered
     * low-saturation colour; second = the next strong hue away from the dominant (for the blobs).
     * Grey art: tones of a cool blue so the field never turns to plain grey.
     */
    fun palette(art: Bitmap): Colors {
        val src = if (art.config == Bitmap.Config.HARDWARE) art.copy(Bitmap.Config.ARGB_8888, false) else art
        val n = 40
        val small = Bitmap.createScaledBitmap(src, n, n, true)
        val px = IntArray(n * n); small.getPixels(px, 0, n, 0, 0, n, n)
        val pop = FloatArray(36); val viv = FloatArray(36); val cnt = IntArray(36)
        val r = FloatArray(36); val g = FloatArray(36); val b = FloatArray(36)
        var mutedW = 0f; var mr = 0f; var mg = 0f; var mb = 0f
        val hsv = FloatArray(3)
        for (p in px) {
            Color.colorToHSV(p, hsv)
            if (hsv[2] < 0.08f) continue
            if (hsv[1] < 0.18f) {
                // Muted / neutral pixels: their average is the muted colour.
                val w = 0.3f + hsv[2]
                mutedW += w; mr += Color.red(p) * w; mg += Color.green(p) * w; mb += Color.blue(p) * w
                continue
            }
            val i = (hsv[0] / 10f).toInt().coerceIn(0, 35)
            val w = hsv[1] * (0.35f + hsv[2])
            pop[i] += w; viv[i] += hsv[1] * hsv[2]; cnt[i]++
            r[i] += Color.red(p) * w; g[i] += Color.green(p) * w; b[i] += Color.blue(p) * w
        }
        fun binColor(i: Int) = Color.rgb((r[i] / pop[i]).toInt().coerceIn(0, 255), (g[i] / pop[i]).toInt().coerceIn(0, 255), (b[i] / pop[i]).toInt().coerceIn(0, 255))
        // Neighbouring bins belong to one colour: smooth the populations a little.
        val sm = FloatArray(36) { i -> pop[i] + 0.5f * (pop[(i + 35) % 36] + pop[(i + 1) % 36]) }
        var dom = 0
        for (i in 1 until 36) if (sm[i] > sm[dom]) dom = i
        val total = pop.sum()
        // Vibrant: the most vivid colour on average (saturation x value) among hues covering at least ~3 %
        // of the colourful pixels: a bright accent wins over a big mid-tone gradient.
        var vib = -1
        val cTotal = cnt.sum().coerceAtLeast(1)
        for (i in 0 until 36) if (cnt[i] >= cTotal * 0.03f && (vib < 0 || viv[i] / cnt[i] > viv[vib] / cnt[vib])) vib = i
        if (vib < 0) vib = dom
        val colourful = total > n * n * 0.04f && pop[dom] > 0f
        val muted = if (mutedW > 0f) Color.rgb((mr / mutedW).toInt(), (mg / mutedW).toInt(), (mb / mutedW).toInt()) else null
        if (!colourful) {
            val base = muted ?: Color.rgb(70, 80, 100)
            val hb = FloatArray(3); Color.colorToHSV(base, hb)
            val hue = if (hb[1] > 0.06f) hb[0] else 218f
            return Colors(hsvc(hue, 0.32f, 0.42f), hsvc(hue + 12f, 0.46f, 0.62f), hsvc(hue, 0.16f, 0.34f), hsvc(hue + 40f, 0.34f, 0.46f))
        }
        // Second hue: the strongest bin at least 40° away from the dominant (else the vibrant shifted).
        var sec = -1
        for (i in 0 until 36) {
            val d = kotlin.math.abs(((i - dom + 54) % 36) - 18)
            val dv = kotlin.math.abs(((i - vib + 54) % 36) - 18)
            if (d >= 4 && dv >= 3 && pop[i] > 0f && (sec < 0 || sm[i] > sm[sec])) sec = i
        }
        val domC = binColor(dom)
        val vibC = if (pop[vib] > 0f) binColor(vib) else domC
        val secC = if (sec >= 0 && pop[sec] > total * 0.03f) binColor(sec) else shiftHue(vibC, 28f)
        val mutC = muted?.let { mixC(it, domC, 0.35f) } ?: desat(domC, 0.45f)
        return Colors(domC, vibC, mutC, secC)
    }

    private fun hsvc(h: Float, s: Float, v: Float) = Color.HSVToColor(floatArrayOf(((h % 360f) + 360f) % 360f, s.coerceIn(0f, 1f), v.coerceIn(0f, 1f)))
    private fun shiftHue(c: Int, d: Float): Int { val h = FloatArray(3); Color.colorToHSV(c, h); return hsvc(h[0] + d, h[1], h[2]) }
    private fun desat(c: Int, k: Float): Int { val h = FloatArray(3); Color.colorToHSV(c, h); return hsvc(h[0], h[1] * k, h[2]) }
    private fun mixC(a: Int, b: Int, t: Float) = LockLayer.blend(a, b, t) or (0xFF shl 24)
    /** Same hue, saturation clamped, value set: keeps white text readable and the field rich. */
    private fun tone(c: Int, sMin: Float, sMax: Float, v: Float): Int { val h = FloatArray(3); Color.colorToHSV(c, h); return hsvc(h[0], h[1].coerceIn(sMin, sMax), v) }

    // ---------------------------------------------------------------- rendering

    /**
     * The screen-on field (1/8 of 1080 x 2410): top in the dominant colour, darkening to a deep
     * tone of it at the bottom (white controls stay readable), with big soft blobs of the vibrant,
     * second and dominant colours (the mockup's layout), then box-blurred.
     */
    private fun renderField(c: Colors): Bitmap {
        val w = 135; val h = 301
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val cv = Canvas(bmp)
        val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { isDither = true }
        val top = tone(c.dominant, 0.35f, 0.75f, 0.62f)
        val mid = tone(c.dominant, 0.40f, 0.80f, 0.42f)
        val bot = tone(c.muted, 0.20f, 0.60f, 0.15f)
        p.shader = LinearGradient(0f, 0f, 0f, h.toFloat(), intArrayOf(top, mid, bot), floatArrayOf(0f, 0.55f, 1f), Shader.TileMode.CLAMP)
        cv.drawRect(0f, 0f, w.toFloat(), h.toFloat(), p)
        fun blob(cx: Float, cy: Float, rx: Float, ry: Float, col: Int, a: Float) {
            val m = android.graphics.Matrix().apply { setScale(1f, ry / rx, cx * w, cy * h) }
            val rg = RadialGradient(cx * w, cy * h, rx * w, intArrayOf(Color.argb((a * 255).toInt(), Color.red(col), Color.green(col), Color.blue(col)), Color.argb((a * 0.45f * 255).toInt(), Color.red(col), Color.green(col), Color.blue(col)), Color.TRANSPARENT), floatArrayOf(0f, 0.5f, 1f), Shader.TileMode.CLAMP)
            rg.setLocalMatrix(m); p.shader = rg
            cv.drawRect(0f, 0f, w.toFloat(), h.toFloat(), p)
        }
        blob(0.55f, 0.40f, 0.90f, 0.60f, tone(c.dominant, 0.45f, 0.85f, 0.70f), 0.75f)
        blob(0.30f, 0.26f, 0.70f, 0.42f, tone(c.vibrant, 0.50f, 0.90f, 0.82f), 0.70f)
        blob(0.78f, 0.68f, 0.75f, 0.48f, tone(c.second, 0.45f, 0.85f, 0.62f), 0.65f)
        blob(0.15f, 0.86f, 0.60f, 0.30f, tone(c.muted, 0.25f, 0.65f, 0.34f), 0.55f)
        p.shader = null
        repeat(3) { boxBlur(bmp, 6) }
        return bmp
    }

    /**
     * The always-on glow (128 px, drawn ~690 px wide): blobs of the vibrant, second and dominant
     * colours inside a circle that fades to nothing well before its edge. Peak brightness is kept
     * low (about 28 % on black): it reads as colour, not as a light.
     */
    private fun renderGlow(c: Colors): Bitmap {
        val n = 128
        val bmp = Bitmap.createBitmap(n, n, Bitmap.Config.ARGB_8888)
        val cv = Canvas(bmp)
        val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { isDither = true }
        fun disc(cx: Float, cy: Float, rr: Float, col: Int, a: Float) {
            val k = tone(col, 0.45f, 0.95f, 1f)
            p.shader = RadialGradient(cx * n, cy * n, rr * n, intArrayOf(Color.argb((a * 255).toInt(), Color.red(k), Color.green(k), Color.blue(k)), Color.TRANSPARENT), null, Shader.TileMode.CLAMP)
            cv.drawCircle(cx * n, cy * n, rr * n, p)
        }
        disc(0.5f, 0.5f, 0.50f, c.dominant, GLOW_PEAK * 0.9f)
        disc(0.38f, 0.36f, 0.42f, c.vibrant, GLOW_PEAK)
        disc(0.66f, 0.64f, 0.44f, c.second, GLOW_PEAK)
        p.shader = null
        repeat(3) { boxBlur(bmp, 5) }
        // A soft circular falloff: nothing reaches the bitmap's edge (no square, no rim).
        val px = IntArray(n * n); bmp.getPixels(px, 0, n, 0, 0, n, n)
        for (y in 0 until n) for (x in 0 until n) {
            val dx = (x + 0.5f) / n - 0.5f; val dy = (y + 0.5f) / n - 0.5f
            val d = kotlin.math.sqrt(dx * dx + dy * dy) / 0.5f
            val f = (1f - ((d - 0.35f) / 0.65f).coerceIn(0f, 1f)).let { it * it * (3f - 2f * it) }
            val v = px[y * n + x]
            px[y * n + x] = (((v ushr 24) * f).toInt() shl 24) or (v and 0xFFFFFF)
        }
        bmp.setPixels(px, 0, n, 0, 0, n, n)
        return bmp
    }

    /** In-place box blur (radius px) of a small bitmap, both directions. */
    private fun boxBlur(b: Bitmap, r: Int) {
        val w = b.width; val h = b.height
        val src = IntArray(w * h); b.getPixels(src, 0, w, 0, 0, w, h)
        val tmp = IntArray(w * h)
        fun pass(from: IntArray, to: IntArray, horizontal: Boolean) {
            val len = if (horizontal) w else h; val lines = if (horizontal) h else w
            for (l in 0 until lines) {
                var a = 0; var rr = 0; var g = 0; var bb = 0
                fun at(i: Int): Int { val k = i.coerceIn(0, len - 1); return if (horizontal) from[l * w + k] else from[k * w + l] }
                for (k in -r..r) { val c = at(k); a += c ushr 24; rr += (c shr 16) and 0xff; g += (c shr 8) and 0xff; bb += c and 0xff }
                val cnt = 2 * r + 1
                for (i in 0 until len) {
                    val o = ((a / cnt) shl 24) or ((rr / cnt) shl 16) or ((g / cnt) shl 8) or (bb / cnt)
                    if (horizontal) to[l * w + i] = o else to[i * w + l] = o
                    val c0 = at(i - r); val c1 = at(i + r + 1)
                    a += (c1 ushr 24) - (c0 ushr 24); rr += ((c1 shr 16) and 0xff) - ((c0 shr 16) and 0xff)
                    g += ((c1 shr 8) and 0xff) - ((c0 shr 8) and 0xff); bb += (c1 and 0xff) - (c0 and 0xff)
                }
            }
        }
        pass(src, tmp, true); pass(tmp, src, false)
        b.setPixels(src, 0, w, 0, 0, w, h)
    }

    // ---------------------------------------------------------------- drawing

    private val fieldPaint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.DITHER_FLAG)
    private val dst = android.graphics.RectF()

    /** The field over the whole screen at [alpha] (cross-fading between covers). */
    fun drawField(c: Canvas, w: Int, h: Int, alpha: Float) {
        val cur = field ?: return
        dst.set(0f, 0f, w.toFloat(), h.toFloat())
        val prev = prevField
        val a = (alpha * 255).toInt().coerceIn(0, 255)
        if (prev != null && xfade < 1f) {
            val sc = if (a < 255) c.saveLayerAlpha(dst, a) else -1
            fieldPaint.alpha = 255; c.drawBitmap(prev, null, dst, fieldPaint)
            fieldPaint.alpha = (xfade * 255).toInt().coerceIn(0, 255); c.drawBitmap(cur, null, dst, fieldPaint)
            if (sc >= 0) c.restoreToCount(sc)
        } else {
            fieldPaint.alpha = a; c.drawBitmap(cur, null, dst, fieldPaint)
        }
    }

    /** The always-on glow centred on (cx, cy), [size] px across, at [alpha]. */
    fun drawGlow(c: Canvas, cx: Float, cy: Float, size: Float, alpha: Float) {
        val cur = glow ?: return
        dst.set(cx - size / 2, cy - size / 2, cx + size / 2, cy + size / 2)
        val prev = prevGlow
        if (prev != null && xfade < 1f) {
            fieldPaint.alpha = (alpha * (1f - xfade) * 255).toInt().coerceIn(0, 255); c.drawBitmap(prev, null, dst, fieldPaint)
            fieldPaint.alpha = (alpha * xfade * 255).toInt().coerceIn(0, 255); c.drawBitmap(cur, null, dst, fieldPaint)
        } else { fieldPaint.alpha = (alpha * 255).toInt().coerceIn(0, 255); c.drawBitmap(cur, null, dst, fieldPaint) }
    }

    fun debug() = "field=${field?.let { "${it.width}x${it.height}" }} xf=${"%.2f".format(xfade)} cache=${cache.size} colors=${colors?.let { "%06X/%06X/%06X/%06X".format(it.dominant and 0xFFFFFF, it.vibrant and 0xFFFFFF, it.muted and 0xFFFFFF, it.second and 0xFFFFFF) }}"

    const val XFADE_MS = 600L
    /** Peak alpha of the glow's colour blobs (on black). */
    const val GLOW_PEAK = 0.34f
}

/**
 * Pass 9: the player's colour field, under the Compose lock screen (so the keyguard status bar
 * still draws over it) and above the wallpaper, which it hides completely once the player is open.
 * Draws nothing (and costs nothing) unless the player shows.
 */
@SuppressLint("ViewConstructor")
class PlayerBackdrop(ctx: Context) : View(ctx) {
    init { setWillNotDraw(false); isClickable = false; isFocusable = false; importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO }
    var shownAlpha = 0f; private set
    private val black = android.graphics.Paint().apply { color = android.graphics.Color.BLACK }
    /** Something to draw: the player shows and the field isn't fully dark (AOD: the stock black is enough). */
    fun wants() = LockPlayer.fieldAlpha() > 0.002f && LockPlayer.fieldDark() < 0.998f && LockScreen.leaveMain.floatValue > 0.002f
    override fun onDraw(canvas: Canvas) {
        try {
            if (!LockScreen.keyguard && !LockScreen.dozing && !LockScreen.leaving) return
            val k = LockPlayer.fieldAlpha() * LockScreen.leaveMain.floatValue
            shownAlpha = k
            if (k <= 0.002f) return
            PlayerArt.drawField(canvas, width, height, k)
            val dark = LockPlayer.fieldDark()
            if (dark > 0.002f) { black.alpha = (k * dark * 255).toInt().coerceIn(0, 255); canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), black) }
        } catch (t: Throwable) { LockScreen.fail("backdrop", t) }
    }
    /** Shown only while it has something to draw (no draw pass at all otherwise). */
    fun sync() {
        val want = if (wants()) VISIBLE else INVISIBLE
        if (visibility != want) visibility = want
        if (want == VISIBLE) invalidate()
    }
}
