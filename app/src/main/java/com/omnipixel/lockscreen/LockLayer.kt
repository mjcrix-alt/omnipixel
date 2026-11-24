package com.omnipixel.lockscreen

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.os.SystemClock
import android.text.format.DateFormat
import android.view.View
import android.view.animation.PathInterpolator
import java.util.Calendar
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Everything of ours that the lock screen draws below the notifications and the bar content:
 * the clock (glass hours, outline minutes, AOD outlines, wake/sleep, minute tick, big/compact),
 * the date / weather line, the notification sheet and overflow pill, and the blurred discs of
 * the torch / camera buttons and the bar. Pure Canvas; blur comes from [WallBlur] (cached).
 * Coordinates: the view covers the screen at (0,0), so view == screen pixels.
 */
@SuppressLint("ViewConstructor")
class LockLayer(ctx: Context) : View(ctx) {
    var digits: Digits? = null
        set(v) { field = v; invalidate() }

    // ---------------------------------------------------------------- state (set by LockScreen)
    /** What to draw at all. */
    var showClock = true
    var showSheet = true
    var showButtons = true
    var barRect: RectF? = null
    var barOnAod = false
    var brackets = false
    var torchOn = false
    var chargeFill: Float = -1f
    var chargeFast = false

    /** 0 = lock screen, 1 = AOD. */
    private var dozeT = 0f
    private var dozeFrom = 0f
    private var dozeTo = 0f
    private var dozeStart = 0L
    /** 0 = big, 1 = compact. */
    private var compactT = 0f
    private var compactFrom = 0f
    private var compactTo = 0f
    private var compactStart = 0L
    /** Overall alpha (bouncer, shade, occluded). */
    private var fade = 1f
    private var fadeTo = 1f
    private var lastFrame = 0L
    var burnX = 0f
    var burnY = 0f

    // Sheet (spring toward the stack's rows) and shelf pill.
    private val sheetTarget = RectF()
    private val sheet = RectF()
    private var sheetVis = 0f
    private var sheetVisTo = 0f
    private var sheetVel = 0f
    private var sheetVelB = 0f
    private val pill = RectF()
    private var pillVis = 0f

    // Time.
    private var cur = IntArray(4) { -1 }
    private val tickOld = IntArray(4) { -1 }
    private val tickStart = LongArray(4)
    var weatherTemp: String? = null
    var weatherCond: String? = null
    var weatherIcon: Drawable? = null
        set(v) { field = v?.mutate()?.also { it.setTint(Color.WHITE) }; invalidate() }

    // ---------------------------------------------------------------- paints
    private val s get() = width / 1080f
    private val glassPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply {
        colorFilter = ColorMatrixColorFilter(ColorMatrix().apply {
            setSaturation(1.08f)
            postConcat(ColorMatrix().apply { setScale(1.32f, 1.32f, 1.32f, 1f) })
        })
    }
    private val sheenPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeJoin = Paint.Join.ROUND; strokeCap = Paint.Cap.ROUND }
    private val blurPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val tintPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val sans: Typeface = runCatching { Typeface.create("google-sans-text", Typeface.NORMAL) }.getOrDefault(Typeface.DEFAULT)
    private val sans500: Typeface = Typeface.create(sans, 500, false)
    private val sans700: Typeface = Typeface.create(sans, 700, false)
    private val tmp = Path()
    private val tmp2 = Path()
    private val mat = Matrix()
    private var glassShader: BitmapShader? = null
    private var glassBmp: Bitmap? = null
    private var strongShader: BitmapShader? = null
    private var strongBmp: Bitmap? = null

    // ---------------------------------------------------------------- inputs

    fun setDozing(dozing: Boolean, animate: Boolean) {
        val to = if (dozing) 1f else 0f
        if (to == dozeTo && (dozeT == to || dozeStart != 0L)) return
        dozeTo = to
        if (!animate) { dozeT = to; dozeStart = 0L } else { dozeFrom = dozeT; dozeStart = SystemClock.uptimeMillis() }
        invalidate()
    }

    fun setCompact(compact: Boolean, animate: Boolean) {
        val to = if (compact) 1f else 0f
        if (to == compactTo) return
        compactTo = to
        if (!animate) { compactT = to; compactStart = 0L } else { compactFrom = compactT; compactStart = SystemClock.uptimeMillis() }
        invalidate()
    }

    val compactTarget get() = compactTo == 1f

    fun setFade(visible: Boolean, animate: Boolean) {
        fadeTo = if (visible) 1f else 0f
        if (!animate) fade = fadeTo
        invalidate()
    }

    /** Rows of the lock-screen stack, union (screen px), or null when there are none. */
    fun setSheet(r: RectF?, shelf: RectF?) {
        if (r != null) {
            if (sheetVisTo == 0f && sheetVis < 0.01f) { sheet.set(r); sheetVel = 0f; sheetVelB = 0f }
            sheetTarget.set(r); sheetVisTo = 1f
        } else sheetVisTo = 0f
        if (shelf != null) { pill.set(shelf); pillVis = 1f } else pillVis = 0f
        invalidate()
    }

    /** Called on every frame of the shade window while we're visible; returns true if a redraw is needed. */
    fun checkTime(): Boolean {
        val c = Calendar.getInstance()
        val h24 = DateFormat.is24HourFormat(context)
        var h = c.get(Calendar.HOUR_OF_DAY)
        if (!h24) { h %= 12; if (h == 0) h = 12 }
        val m = c.get(Calendar.MINUTE)
        val nd = intArrayOf(h / 10, h % 10, m / 10, m % 10)
        if (nd.contentEquals(cur)) return false
        val now = SystemClock.uptimeMillis()
        val first = cur[0] < 0
        for (i in 0..3) if (!first && nd[i] != cur[i]) { tickOld[i] = cur[i]; tickStart[i] = now }
        cur = nd
        invalidate()
        return true
    }

    // ---------------------------------------------------------------- animation

    private fun step(now: Long): Boolean {
        var anim = false
        if (dozeStart != 0L) {
            val u = ((now - dozeStart) / WAKE_MS.toFloat()).coerceIn(0f, 1f)
            dozeT = dozeFrom + (dozeTo - dozeFrom) * EASE.getInterpolation(u)
            if (u >= 1f) { dozeT = dozeTo; dozeStart = 0L } else anim = true
        }
        if (compactStart != 0L) {
            val u = ((now - compactStart) / COMPACT_MS.toFloat()).coerceIn(0f, 1f)
            compactT = compactFrom + (compactTo - compactFrom) * SPRING.getInterpolation(u)
            if (u >= 1f) { compactT = compactTo; compactStart = 0L } else anim = true
        }
        val dt = if (lastFrame == 0L) 16f else (now - lastFrame).coerceIn(1, 50).toFloat()
        lastFrame = now
        if (fade != fadeTo) {
            fade = if (fadeTo > fade) min(fadeTo, fade + dt / 180f) else max(fadeTo, fade - dt / 120f)
            anim = true
        }
        // Sheet: critically damped spring on top / bottom, fade in / out.
        if (sheetVis != sheetVisTo) {
            sheetVis = if (sheetVisTo > sheetVis) min(1f, sheetVis + dt / 220f) else max(0f, sheetVis - dt / 160f)
            anim = true
        }
        if (sheetVisTo > 0f) {
            val k = 0.0009f * dt; val d = 0.06f * dt
            fun spring(cur: Float, tgt: Float, vel: Float): Pair<Float, Float> {
                val v = (vel + (tgt - cur) * k) / (1f + d)
                return (cur + v * dt) to v
            }
            val (t, vt) = spring(sheet.top, sheetTarget.top, sheetVel); sheet.top = t; sheetVel = vt
            val (b, vb) = spring(sheet.bottom, sheetTarget.bottom, sheetVelB); sheet.bottom = b; sheetVelB = vb
            sheet.left = sheetTarget.left; sheet.right = sheetTarget.right
            if (abs(sheet.top - sheetTarget.top) > 0.5f || abs(sheet.bottom - sheetTarget.bottom) > 0.5f) anim = true
            else { sheet.top = sheetTarget.top; sheet.bottom = sheetTarget.bottom; sheetVel = 0f; sheetVelB = 0f }
        }
        for (i in 0..3) if (tickOld[i] >= 0) {
            if (now - tickStart[i] >= TICK_MS) tickOld[i] = -1 else anim = true
        }
        return anim
    }

    // ---------------------------------------------------------------- layout

    /** One digit's placement: left x, baseline y, px per font unit. */
    private class Place { var x = 0f; var y = 0f; var k = 0f }
    private val places = Array(4) { Place() }
    private val placeA = Array(4) { Place() }
    private val placeB = Array(4) { Place() }
    private var colonX = 0f
    private var clockRight = 0f

    private fun advOf(i: Int, d: Int, aod: Boolean): Float {
        val dg = digits ?: return 0f
        return if (i > 1 && aod) dg.thin(d).adv else dg.bold(d).adv
    }

    private fun layoutInto(out: Array<Place>, aod: Boolean, compact: Boolean) {
        val sc = s
        if (!compact) {
            val kh = (if (aod) 0.291f else 0.375f) * sc; val bh = (if (aod) 534f else 558f) * sc
            val km = (if (aod) 0.351f else 0.375f) * sc; val bm = (if (aod) 894f else 888f) * sc
            val wh = (advOf(0, cur[0], aod) + advOf(1, cur[1], aod)) * kh
            var x = (width - wh) / 2
            for (i in 0..1) { out[i].x = x; out[i].y = bh; out[i].k = kh; x += advOf(i, cur[i], aod) * kh }
            val wm = (advOf(2, cur[2], aod) + advOf(3, cur[3], aod)) * km
            x = (width - wm) / 2
            for (i in 2..3) { out[i].x = x; out[i].y = bm; out[i].k = km; x += advOf(i, cur[i], aod) * km }
        } else {
            val k = 0.108f * sc; val base = 282f * sc
            var x = 72f * sc
            for (i in 0..1) { out[i].x = x; out[i].y = base; out[i].k = k; x += advOf(i, cur[i], aod) * k }
            colonX = x + 3f * sc
            x += 33f * sc
            for (i in 2..3) { out[i].x = x; out[i].y = base; out[i].k = k; x += advOf(i, cur[i], aod) * k }
            clockRight = x
        }
    }

    private fun layoutAll() {
        // Lock (dozeT 0) / AOD (1), each big (0) / compact (1); blended.
        val aodW = dozeT
        layoutInto(placeA, false, false); layoutInto(placeB, true, false)
        val big = Array(4) { i -> Triple(lerp(placeA[i].x, placeB[i].x, aodW), lerp(placeA[i].y, placeB[i].y, aodW), lerp(placeA[i].k, placeB[i].k, aodW)) }
        layoutInto(placeA, false, true); layoutInto(placeB, true, true)
        for (i in 0..3) {
            val cx = lerp(placeA[i].x, placeB[i].x, aodW); val cy = lerp(placeA[i].y, placeB[i].y, aodW); val ck = lerp(placeA[i].k, placeB[i].k, aodW)
            places[i].x = lerp(big[i].first, cx, compactT)
            places[i].y = lerp(big[i].second, cy, compactT)
            places[i].k = lerp(big[i].third, ck, compactT)
        }
    }

    // ---------------------------------------------------------------- draw

    override fun onDraw(canvas: Canvas) {
        try {
            val now = SystemClock.uptimeMillis()
            val animating = step(now)
            // Never on top of apps: only while the keyguard or AOD is up.
            if (!LockScreen.keyguard && !LockScreen.dozing) { lastFrame = 0L; return }
            if (fade > 0.001f) {
                if (showSheet) drawSheet(canvas)
                if (showButtons || barRect != null) drawBottom(canvas)
                if (showClock && digits != null && cur[0] >= 0) {
                    canvas.save()
                    canvas.translate(burnX * dozeT, burnY * dozeT)
                    drawClock(canvas, now)
                    drawDateLine(canvas)
                    canvas.restore()
                }
            }
            if (animating) postInvalidateOnAnimation() else lastFrame = 0L
        } catch (t: Throwable) {
            LockScreen.fail("draw", t)
        }
    }

    private fun ensureShaders() {
        val g = WallBlur.glass
        if (g !== glassBmp) { glassBmp = g; glassShader = g?.let { BitmapShader(it, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP) } }
        val e = WallBlur.strong
        if (e !== strongBmp) { strongBmp = e; strongShader = e?.let { BitmapShader(it, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP) } }
        glassShader?.setLocalMatrix(mat.apply { setScale(width / (glassBmp!!.width.toFloat()), height / (glassBmp!!.height.toFloat())) })
        strongShader?.setLocalMatrix(Matrix().apply { setScale(width / (strongBmp!!.width.toFloat()), height / (strongBmp!!.height.toFloat())) })
    }

    private fun a(f: Float) = (f * fade * 255f).toInt().coerceIn(0, 255)

    private fun drawClock(canvas: Canvas, now: Long) {
        val dg = digits ?: return
        ensureShaders()
        layoutAll()
        val lockA = 1f - dozeT
        for (i in 0..3) {
            val p = places[i]
            val old = tickOld[i]
            if (old >= 0) {
                val u = ((now - tickStart[i]) / TICK_MS.toFloat()).coerceIn(0f, 1f)
                val ea = easeInOut((u / 0.6f).coerceIn(0f, 1f))
                val eb = easeInOut(((u - 0.4f) / 0.6f).coerceIn(0f, 1f))
                // Old digit (at the new layout: the mockup re-lays out at once) un-drawn from the start.
                drawDigit(canvas, dg, i, old, p, ea, 1f, glassA = max(0f, 1f - ea * 2.2f), lockA)
                drawDigit(canvas, dg, i, cur[i], p, 0f, eb, glassA = ((eb - 0.6f) / 0.4f).coerceIn(0f, 1f), lockA)
            } else drawDigit(canvas, dg, i, cur[i], p, 0f, 1f, 1f, lockA)
        }
        if (compactT > 0.01f) {
            textPaint.typeface = sans700; textPaint.textSize = 75f * s
            textPaint.color = Color.argb(a(0.85f * compactT.coerceIn(0f, 1f)), 236, 244, 252)
            canvas.drawText(":", lerp(0f, colonX, 1f), 267f * s, textPaint)
        }
    }

    /**
     * One digit with its outline visible from [from] to [to] (fractions of its length; 0..1 =
     * whole). Hours: glass fill (lock) + rim; minutes: bold outline (lock) cross-faded with the
     * thin weight (AOD).
     */
    private fun drawDigit(c: Canvas, dg: Digits, i: Int, d: Int, p: Place, from: Float, to: Float, glassA: Float, lockA: Float) {
        val g = dg.bold(d)
        mat.reset(); mat.setScale(p.k, p.k); mat.postTranslate(p.x, p.y)
        val sc = s
        val hours = i < 2
        if (hours) {
            // Glass: the blurred wallpaper inside the digit, brightened, with a soft sheen.
            val ga = glassA * lockA
            if (ga > 0.003f) {
                g.path.transform(mat, tmp)
                glassShader?.let { sh ->
                    glassPaint.shader = sh; glassPaint.alpha = a(ga)
                    c.drawPath(tmp, glassPaint)
                }
                val l = p.x; val t = p.y - 800f * p.k; val w = 1000f * p.k
                sheenPaint.shader = LinearGradient(l + w * 0.33f, t, l + w * 0.67f, t + w,
                    intArrayOf(Color.argb(97, 220, 236, 252), Color.argb(31, 170, 205, 238), Color.argb(66, 220, 236, 252)),
                    floatArrayOf(0f, 0.55f, 1f), Shader.TileMode.CLAMP)
                sheenPaint.alpha = a(ga)
                c.drawPath(tmp, sheenPaint)
            }
            g.segment(from, to, tmp2); tmp2.transform(mat)
            rimPaint.strokeWidth = 4.5f * sc
            rimPaint.color = blend(Color.argb(209, 236, 244, 252), Color.argb(230, 214, 230, 248), 1f - lockA)
            rimPaint.alpha = a(Color.alpha(rimPaint.color) / 255f)
            c.drawPath(tmp2, rimPaint)
        } else {
            if (lockA > 0.003f) {
                g.segment(from, to, tmp2); tmp2.transform(mat)
                rimPaint.strokeWidth = 5.1f * sc
                rimPaint.color = Color.rgb(236, 244, 252); rimPaint.alpha = a(0.9f * lockA)
                c.drawPath(tmp2, rimPaint)
            }
            if (lockA < 0.997f) {
                val t = dg.thin(d)
                t.segment(from, to, tmp2); tmp2.transform(mat)
                rimPaint.strokeWidth = 3.9f * sc
                rimPaint.color = Color.rgb(214, 230, 248); rimPaint.alpha = a(0.9f * (1f - lockA))
                c.drawPath(tmp2, rimPaint)
            }
        }
    }

    // ---------------------------------------------------------------- date / weather

    private fun dateText(): String {
        val pattern = DateFormat.getBestDateTimePattern(Locale.getDefault(), "EEEdMMM")
        return DateFormat.format(pattern, System.currentTimeMillis()).toString().replace(",", "")
    }

    private fun drawDateLine(c: Canvas) {
        val sc = s
        val date = dateText()
        val temp = weatherTemp
        val cond = weatherCond
        val aod = dozeT
        val white = blend(Color.WHITE, Color.argb(204, 235, 242, 250), aod)
        val big = 1f - compactT.coerceIn(0f, 1f)
        if (big > 0.01f) {
            // "☁ Mon 23 Nov · 8°  Rain", centred above the big clock.
            val size = 45f * sc
            textPaint.textSize = size; textPaint.typeface = sans500
            val main = if (temp != null) "$date · $temp" else date
            val icon = if (temp != null) weatherIcon else null
            val iconW = if (icon != null) 51f * sc + 18f * sc else 0f
            val condW = if (cond != null && temp != null) textPaint.measureText(" $cond") else 0f
            val total = iconW + textPaint.measureText(main) + condW
            var x = (width - total) / 2
            val yTop = 198f * sc - (1f - big) * 30f * sc
            val base = yTop + size * 0.82f
            if (icon != null) {
                val isz = (51f * sc).toInt()
                icon.setBounds(x.toInt(), (yTop + size / 2 - isz / 2f).toInt(), x.toInt() + isz, (yTop + size / 2 + isz / 2f).toInt())
                icon.alpha = a(big * Color.alpha(white) / 255f); icon.draw(c); x += iconW
            }
            textPaint.color = white; textPaint.alpha = a(big * Color.alpha(white) / 255f)
            c.drawText(main, x, base, textPaint); x += textPaint.measureText(main)
            if (condW > 0f) {
                textPaint.alpha = a(big * 0.72f * Color.alpha(white) / 255f)
                c.drawText(" $cond", x, base, textPaint)
            }
        }
        val cmp = compactT.coerceIn(0f, 1f)
        if (cmp > 0.01f) {
            // Compact: date (line 1) and weather (line 2) beside the one-line clock.
            layoutInto(placeA, aod > 0.5f, true)
            val x0 = max(522f * sc, clockRight + 42f * sc)
            val dy = (1f - cmp) * 24f * sc
            textPaint.typeface = sans500; textPaint.textSize = 45f * sc
            textPaint.color = white; textPaint.alpha = a(cmp * Color.alpha(white) / 255f)
            c.drawText(date, x0, 192f * sc + 45f * sc * 0.95f + dy, textPaint)
            if (temp != null) {
                textPaint.typeface = sans; textPaint.textSize = 39f * sc
                var x = x0
                val y = 192f * sc + 45f * sc * 1.3f + 39f * sc * 0.95f + dy
                weatherIcon?.let { ic ->
                    val isz = (42f * sc).toInt()
                    ic.setBounds(x.toInt(), (y - 39f * sc * 0.75f - isz / 2f + 39f * sc * 0.4f).toInt(), x.toInt() + isz, (y - 39f * sc * 0.75f + isz / 2f + 39f * sc * 0.4f).toInt())
                    ic.alpha = a(cmp * 0.75f); ic.draw(c); x += isz + 14f * sc
                }
                textPaint.alpha = a(cmp * 0.75f * Color.alpha(white) / 255f)
                c.drawText(listOfNotNull(temp, cond).joinToString(" "), x, y, textPaint)
            }
        }
    }

    // ---------------------------------------------------------------- sheet, buttons, bar

    private fun drawBlurShape(c: Canvas, r: RectF, radius: Float, tint: Int, alpha: Float) {
        val sh = strongShader
        if (sh != null) {
            blurPaint.shader = sh; blurPaint.alpha = a(alpha)
            c.drawRoundRect(r, radius, radius, blurPaint)
        }
        tintPaint.color = tint; tintPaint.alpha = a(alpha * Color.alpha(tint) / 255f)
        c.drawRoundRect(r, radius, radius, tintPaint)
    }

    private fun drawSheet(c: Canvas) {
        val vis = sheetVis * (1f - dozeT)
        if (vis <= 0.003f) return
        ensureShaders()
        drawBlurShape(c, sheet, 72f * s, Color.argb(97, 36, 50, 74), vis)
        if (pillVis > 0f) drawBlurShape(c, pill, pill.height() / 2, Color.argb(97, 36, 50, 74), vis)
    }

    private val btnRect = RectF()

    private fun drawBottom(c: Canvas) {
        ensureShaders()
        val lock = 1f - dozeT
        val sc = s
        if (showButtons && lock > 0.003f) {
            val d = 126f * sc; val top = 2200f * sc
            for (left in floatArrayOf(42f * sc, width - 42f * sc - d)) {
                btnRect.set(left, top, left + d, top + d)
                val on = torchOn && left < width / 2
                drawBlurShape(c, btnRect, d / 2, Color.argb(107, 20, 34, 54), lock)
                if (on) { tintPaint.color = Color.WHITE; tintPaint.alpha = a(0.92f * lock); c.drawOval(btnRect, tintPaint) }
            }
        }
        val r = barRect ?: return
        if (lock > 0.003f) {
            drawBlurShape(c, r, r.height() / 2, Color.argb(117, 20, 34, 54), lock)
            if (chargeFill >= 0f) {
                c.save(); tmp.rewind(); tmp.addRoundRect(r, r.height() / 2, r.height() / 2, Path.Direction.CW); c.clipPath(tmp)
                val fw = r.width() * chargeFill.coerceIn(0f, 1f)
                val (c1, c2) = if (chargeFast) 0xFF2F6BFF.toInt() to 0xFF4CC3FF.toInt() else 0xFF2FA35A.toInt() to 0xFF4FD17A.toInt()
                tintPaint.shader = LinearGradient(r.left, 0f, r.left + max(1f, fw), 0f, c1, c2, Shader.TileMode.CLAMP)
                tintPaint.alpha = a(0.42f * lock)
                c.drawRect(r.left, r.top, r.left + fw, r.bottom, tintPaint)
                tintPaint.shader = null
                if (chargeFast) {
                    // Slow shimmer travelling along the fill (2.4 s).
                    val ph = (SystemClock.uptimeMillis() % 2400L) / 2400f
                    val cx = r.left + fw * (1.2f - 2.4f * ph + 0.6f)
                    val sw = r.width() * 0.35f
                    tintPaint.shader = LinearGradient(cx - sw, 0f, cx + sw, 0f, intArrayOf(0, Color.argb(89, 255, 255, 255), 0), null, Shader.TileMode.CLAMP)
                    tintPaint.alpha = a(lock)
                    c.drawRect(r.left, r.top, r.left + fw, r.bottom, tintPaint)
                    tintPaint.shader = null
                    postInvalidateOnAnimation()
                }
                c.restore()
            }
        }
        if (dozeT > 0.003f && barOnAod) {
            // AOD: dim outline capsule (no blur), a thin fill line for charging.
            val o = RectF(r.left - 30f * sc, r.top, r.right + 30f * sc, r.bottom)
            o.offset(burnX * dozeT, burnY * dozeT)
            rimPaint.strokeWidth = 3.6f * sc; rimPaint.color = Color.rgb(235, 242, 250); rimPaint.alpha = a(0.35f * dozeT)
            c.drawRoundRect(o, o.height() / 2, o.height() / 2, rimPaint)
            if (chargeFill >= 0f) {
                c.save(); tmp.rewind(); tmp.addRoundRect(o, o.height() / 2, o.height() / 2, Path.Direction.CW); c.clipPath(tmp)
                tintPaint.color = if (chargeFast) 0xFF4CC3FF.toInt() else 0xFF4FD17A.toInt(); tintPaint.alpha = a(0.8f * dozeT)
                c.drawRect(o.left, o.bottom - 6f * sc, o.left + o.width() * chargeFill, o.bottom, tintPaint)
                c.restore()
            }
        }
        if (brackets && lock > 0.003f) {
            rimPaint.strokeWidth = 5f * sc; rimPaint.color = Color.WHITE; rimPaint.alpha = a(0.55f * lock)
            // Thin "( )" centred in the 30 px gaps between the bar and the buttons.
            rimPaint.strokeWidth = 4f * sc
            val h = 80f * sc; val cy = r.centerY(); val w = 14f * sc
            val lx = r.left - 15f * sc + 6f * sc; val rx = r.right + 15f * sc - 6f * sc
            c.drawArc(RectF(lx - w, cy - h / 2, lx + w, cy + h / 2), 125f, 110f, false, rimPaint)
            c.drawArc(RectF(rx - w, cy - h / 2, rx + w, cy + h / 2), -55f, 110f, false, rimPaint)
        }
    }

    companion object {
        const val WAKE_MS = 300L
        const val COMPACT_MS = 620L
        const val TICK_MS = 600L
        private val EASE = PathInterpolator(0.2f, 0f, 0f, 1f)
        /** The mockup's cubic-bezier(.2, 1.18, .35, 1): a spring with a small overshoot. */
        private val SPRING = PathInterpolator(0.2f, 1.18f, 0.35f, 1f)
        fun lerp(a: Float, b: Float, t: Float) = a + (b - a) * t
        fun easeInOut(u: Float) = if (u < 0.5f) 2 * u * u else 1 - (-2 * u + 2) * (-2 * u + 2) / 2
        fun blend(c1: Int, c2: Int, t: Float): Int {
            val f = t.coerceIn(0f, 1f)
            return Color.argb(
                (Color.alpha(c1) + (Color.alpha(c2) - Color.alpha(c1)) * f).toInt(),
                (Color.red(c1) + (Color.red(c2) - Color.red(c1)) * f).toInt(),
                (Color.green(c1) + (Color.green(c2) - Color.green(c1)) * f).toInt(),
                (Color.blue(c1) + (Color.blue(c2) - Color.blue(c1)) * f).toInt(),
            )
        }
    }
}
