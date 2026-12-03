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
        set(v) { field = v; if (v != null) lastBar.set(v) }
    /** Bar show progress (LockScreen.barShow); the capsule keeps its last rect while it fades out. */
    var barShow = 0f
    private val lastBar = RectF()
    private val shownBar = RectF()
    var barOnAod = false
    var brackets = false
    var torchOn = false
    var chargeFill: Float = -1f
    var chargeFast = false
    /** Card stack (0..1): strong blur over the wallpaper, the bar capsule gives way to the cards. */
    var stackT = 0f
    /** Full player (0..1, linear in time): the clock / date take its form (the colour field is PlayerBackdrop's). */
    var playerT = 0f
    /** The player closes from fully open: its clock phase decelerates into place (LockPlayer.cleanClose). */
    var playerClosing = false

    /** 0 = lock screen, 1 = AOD. */
    private var dozeT = 0f
    private var dozeFrom = 0f
    private var dozeTo = 0f
    private var dozeStart = 0L
    private var dozeEndAt = 0L
    /** 0 = big, 1 = compact: a damped spring (retargets keep their velocity, no jumps). */
    private val compactSpring = Spring(COMPACT_RESPONSE, COMPACT_DAMPING)
    private val compactT get() = compactSpring.x
    private var compactTo = 0f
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
            // Brighten and lift: frosted glass stays light over dark wallpaper (xMorph look).
            postConcat(ColorMatrix(floatArrayOf(
                1.18f, 0f, 0f, 0f, 52f,
                0f, 1.18f, 0f, 0f, 56f,
                0f, 0f, 1.18f, 0f, 62f,
                0f, 0f, 0f, 1f, 0f)))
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
        com.omnipixel.xposed.Hooks.log("lock: tr form -> ${if (compact) "compact" else "big"} t=${android.os.SystemClock.uptimeMillis() % 100000}")
        if (!animate) compactSpring.snap(to) else compactSpring.to(to)
        invalidate()
    }

    val compactTarget get() = compactTo == 1f
    /** Heading to / at the AOD look. */
    val dozeTarget get() = dozeTo == 1f
    /** The sleep / wake fade has finished. */
    val dozeSettled get() = dozeStart == 0L || SystemClock.uptimeMillis() - dozeStart > (if (dozeTo == 1f) SLEEP_MS else WAKE_MS) + 40L

    fun setFade(visible: Boolean, animate: Boolean) {
        fadeTo = if (visible) 1f else 0f
        if (!animate) fade = fadeTo
        invalidate()
    }

    /** Rows of the lock-screen stack, union (screen px), or null when there are none. */
    fun setSheet(r: RectF?, shelf: RectF?) {
        // Called from every pre-draw: invalidate only on a change. An unconditional invalidate()
        // there scheduled the next traversal itself, i.e. a redraw loop at the display rate
        // (seen on AOD: ~30 full redraws a second for minutes).
        var changed = false
        if (r != null) {
            if (sheetVisTo == 0f && sheetVis < 0.01f) { sheet.set(r); sheetVel = 0f; sheetVelB = 0f; changed = true }
            if (sheetVisTo != 1f || sheetTarget != r) changed = true
            sheetTarget.set(r); sheetVisTo = 1f
        } else if (sheetVisTo != 0f) { sheetVisTo = 0f; changed = true }
        if (shelf != null) { if (pillVis != 1f || pill != shelf) changed = true; pill.set(shelf); pillVis = 1f }
        else if (pillVis != 0f) { pillVis = 0f; changed = true }
        if (changed) invalidate()
    }

    /** Gaps between attached notification cards: [left, top, right, bottom, alpha] each (screen px). */
    private val gaps = ArrayList<FloatArray>()
    fun setGaps(g: List<FloatArray>) {
        // Pre-draw input: invalidate only on a change (never unconditionally, see setSheet).
        var same = g.size == gaps.size
        if (same) for (i in g.indices) if (!g[i].contentEquals(gaps[i])) { same = false; break }
        if (same) return
        gaps.clear(); g.forEach { gaps += it.copyOf() }
        invalidate()
    }

    /** The separators between attached cards: card blur, darker tint (see LockScreen.frame). */
    private fun drawGaps(c: Canvas) {
        if (gaps.isEmpty() || dozeT > 0.997f) return
        val sh = strongShader ?: run { ensureShaders(); strongShader } ?: return
        // The joint's corners (stock rounds attached cards a little there): left as notches.
        val jr = 12f * s
        for (g in gaps) {
            val a = g[4] * (1f - dozeT) * (1f - max(stackT, playerScrim())) * LockScreen.wakeK()
            if (a <= 0.003f) continue
            blurPaint.shader = sh; blurPaint.alpha = a(a)
            c.drawRect(g[0] + jr, g[1], g[2] - jr, g[3], blurPaint)
            tintPaint.shader = null; tintPaint.color = GAP_TINT; tintPaint.alpha = a(a * Color.alpha(GAP_TINT) / 255f)
            c.drawRect(g[0] + jr, g[1], g[2] - jr, g[3], tintPaint)
        }
    }

    /** Called on every frame of the shade window while we're visible; returns true if a redraw is needed. */
    fun checkTime(): Boolean {
        val c = Calendar.getInstance()
        val h24 = DateFormat.is24HourFormat(context)
        var h = c.get(Calendar.HOUR_OF_DAY)
        if (!h24) { h %= 12; if (h == 0) h = 12 }
        val m = c.get(Calendar.MINUTE)
        // 12 h (the system setting): "5:32", no leading zero; 24 h keeps it ("05:32").
        val nd = intArrayOf(if (!h24 && h < 10) BLANK else h / 10, h % 10, m / 10, m % 10)
        if (nd.contentEquals(cur)) return false
        val now = SystemClock.uptimeMillis()
        val first = cur[1] < 0
        // On AOD the digits just change: the dozing display only shows SystemUI's AOD tick frame, and
        // the 600 ms pen trace there cost ~25 full redraws (20-35 ms each) every minute for nothing.
        val aod = dozeTo == 1f && dozeStart == 0L
        for (i in 0..3) if (!first && !aod && nd[i] != cur[i] && cur[i] != BLANK) { tickOld[i] = cur[i]; tickStart[i] = now }
        cur = nd
        invalidate()
        return true
    }

    // ---------------------------------------------------------------- animation

    private fun step(now: Long): Boolean {
        var anim = false
        if (dozeStart != 0L) {
            // Wake: fill first, fast (xMorph: glass in ~150 ms, done by ~330). Sleep: drains alongside
            // the stock fade to AOD (its transition runs 500 ms), no pop at the start.
            val sleep = dozeTo > dozeFrom
            val u = ((now - dozeStart) / (if (sleep) SLEEP_MS else WAKE_MS).toFloat()).coerceIn(0f, 1f)
            dozeT = dozeFrom + (dozeTo - dozeFrom) * (if (sleep) SLEEP_EASE else EASE).getInterpolation(u)
            if (u >= 1f) { dozeT = dozeTo; dozeStart = 0L; dozeEndAt = now } else anim = true
        }
        val dt = if (lastFrame == 0L) 16f else (now - lastFrame).coerceIn(1, 50).toFloat()
        lastFrame = now
        if (compactSpring.step(dt)) anim = true
        // LOCK_DEBUG trace: every drawn frame whose clock isn't fully compact (test evidence: zero on sleep / wake).
        if (compactT < 0.999f && LockScreen.tracing()) com.omnipixel.xposed.Hooks.log("lock: tr bigframe compactT=${"%.3f".format(compactT)} doze=${"%.2f".format(dozeT)} t=${now % 100000}")
        val fillTo = if (chargeFill >= 0f) 1f else 0f
        if (chargeFill >= 0f) fillShown = chargeFill
        if (fillA != fillTo) { fillA = if (fillTo > fillA) min(1f, fillA + dt / 300f) else max(0f, fillA - dt / 200f); anim = true }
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
        if (d == BLANK) return 0f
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
            val k = 0.108f * sc; val base = (282f + COMPACT_DY) * sc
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
        val pe = playerE()
        if (pe > 0f) {
            layoutPlayer(placeA)
            for (i in 0..3) {
                places[i].x = lerp(places[i].x, placeA[i].x, pe)
                places[i].y = lerp(places[i].y, placeA[i].y, pe)
                places[i].k = lerp(places[i].k, placeA[i].k, pe)
            }
        }
    }

    // ---------------------------------------------------------------- full player form

    private var pColonX = 0f

    /** Player: one centred line under the date (pass 9: ~140 px tall, as the mockup); AOD minutes use the thin advances. */
    private fun layoutPlayer(out: Array<Place>) {
        val sc = s
        val k = PLAYER_K * sc
        val gap = 33f * sc * (PLAYER_K / 0.108f)
        fun adv(i: Int) = lerp(advOf(i, cur[i], false), advOf(i, cur[i], true), dozeT)
        val w = (adv(0) + adv(1) + adv(2) + adv(3)) * k + gap
        var x = (width - w) / 2
        for (i in 0..1) { out[i].x = x; out[i].y = PLAYER_BASE * sc; out[i].k = k; x += adv(i) * k }
        pColonX = x + 3f * sc * (PLAYER_K / 0.108f)
        x += gap
        for (i in 2..3) { out[i].x = x; out[i].y = PLAYER_BASE * sc; out[i].k = k; x += adv(i) * k }
    }

    /** Clock / tint progress of the player (the date line goes first: 0–0.36, then 0.36–0.8). */
    private fun playerE(): Float {
        val p = ((playerT - 0.36f) / 0.44f).coerceIn(0f, 1f)
        return if (playerClosing) 1f - SpringCurve.settle(1f - p) else EASE.getInterpolation(p)
    }
    private fun playerScrim(): Float = ((playerT - 0.36f) / 0.44f).coerceIn(0f, 1f)

    /** The player's date line ("Wed 25 Nov ☁ 8°", centred at y ~282-327) above the clock; comes in last. */
    private fun drawPlayerDate(c: Canvas, date: String, temp: String?, cond: String?, white: Int) {
        val pa = ((playerT - 0.6f) / 0.4f).coerceIn(0f, 1f)
        if (pa <= 0.01f) return
        val sc = s
        val size = 45f * sc
        textPaint.typeface = sans500; textPaint.textSize = size
        val icon = if (temp != null) weatherIcon else null
        val isz = 39f * sc; val pad = 12f * sc
        val sep = if (temp != null && icon == null) " · " else ""
        val total = textPaint.measureText(date + sep) + (if (icon != null) isz + 2 * pad else 0f) + (temp?.let { textPaint.measureText(it) } ?: 0f) + alarmW(size)
        var x = (width - total) / 2
        val yTop = PLAYER_DATE_TOP * sc + (1f - pa) * 12f * sc
        val base = yTop + size * 0.82f
        val al = pa * 0.9f * Color.alpha(white) / 255f
        textPaint.color = white; textPaint.alpha = a(al)
        c.drawText(date + sep, x, base, textPaint); x += textPaint.measureText(date + sep)
        if (icon != null) {
            x += pad
            drawWIcon(c, icon, x.toInt(), (yTop + size / 2 - isz / 2).toInt(), (x + isz).toInt(), (yTop + size / 2 + isz / 2).toInt(), a(al)); x += isz + pad
        }
        if (temp != null) { c.drawText(temp, x, base, textPaint); x += textPaint.measureText(temp) }
        drawAlarm(c, x, base, size, a(al))
    }

    // ---------------------------------------------------------------- plug-in glow (pass 9 extras)

    private var chargeGlowShader: Shader? = null
    private var chargeGlowFor = 0
    /** Plug-in: a green glow rises from the bottom edge and fades (LockScreen.chargePulse). */
    private fun drawChargeGlow(c: Canvas) {
        val p = LockScreen.chargePulse.floatValue
        if (p <= 0f || dozeT > 0.003f) return
        val rise = 1f - (1f - (p / 0.35f).coerceIn(0f, 1f)).let { it * it * it }
        val a = (p / 0.12f).coerceIn(0f, 1f) * (1f - ((p - 0.55f) / 0.45f).coerceIn(0f, 1f))
        if (a <= 0.003f) return
        val h = 760f * s
        val col = if (chargeFast) Color.rgb(64, 160, 255) else Color.rgb(70, 214, 110)
        if (chargeGlowShader == null || chargeGlowFor != col) {
            chargeGlowFor = col
            chargeGlowShader = LinearGradient(0f, 0f, 0f, 1f, intArrayOf(Color.argb(150, Color.red(col), Color.green(col), Color.blue(col)), Color.argb(60, Color.red(col), Color.green(col), Color.blue(col)), 0),
                floatArrayOf(0f, 0.35f, 1f), Shader.TileMode.CLAMP)
        }
        val top = height - h * rise
        tintPaint.shader = chargeGlowShader
        chargeGlowShader!!.setLocalMatrix(Matrix().apply { setScale(1f, -(height - top)); postTranslate(0f, height.toFloat()) })
        tintPaint.alpha = a(a)
        c.drawRect(0f, top, width.toFloat(), height.toFloat(), tintPaint)
        tintPaint.shader = null
    }

    // ---------------------------------------------------------------- next alarm, weather icon (pass 9 extras)

    /** "7:30" of the next alarm (within a day), or null. Set by LockScreen. */
    var alarmText: String? = null
        set(v) { if (field != v) { field = v; invalidate() } }
    /** The animated weather icon view (null = draw the icon here, static). */
    var weatherAnim: WeatherAnim? = null
    private val alarmPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND }

    /** Width of " · ⏰ 7:30" at [size] (0 without an alarm); uses textPaint's current typeface. */
    private fun alarmW(size: Float): Float {
        val t = alarmText ?: return 0f
        val old = textPaint.textSize; textPaint.textSize = size
        val w = textPaint.measureText(" · ") + size * 0.82f + textPaint.measureText(t)
        textPaint.textSize = old
        return w
    }

    /** " · ", a small drawn alarm clock and the time, from x on baseline [base], in textPaint's colour. */
    private fun drawAlarm(c: Canvas, x0: Float, base: Float, size: Float, alpha: Int) {
        val t = alarmText ?: return
        val old = textPaint.textSize; textPaint.textSize = size
        val col = textPaint.color
        textPaint.alpha = alpha
        var x = x0
        c.drawText(" · ", x, base, textPaint); x += textPaint.measureText(" · ")
        // The glyph: a ring with two hands and two bells, sized like a capital letter.
        val r = size * 0.27f; val cx = x + size * 0.34f; val cy = base - size * 0.36f
        alarmPaint.color = col; alarmPaint.alpha = alpha; alarmPaint.strokeWidth = size * 0.075f
        c.drawCircle(cx, cy, r, alarmPaint)
        c.drawLine(cx, cy, cx, cy - r * 0.55f, alarmPaint)
        c.drawLine(cx, cy, cx + r * 0.42f, cy + r * 0.2f, alarmPaint)
        c.drawArc(cx - r * 1.45f, cy - r * 1.45f, cx - r * 0.35f, cy - r * 0.35f, 180f, 90f, false, alarmPaint)
        c.drawArc(cx + r * 0.35f, cy - r * 1.45f, cx + r * 1.45f, cy - r * 0.35f, 270f, 90f, false, alarmPaint)
        c.drawLine(cx - r * 0.7f, cy + r * 0.72f, cx - r * 0.95f, cy + r * 1.05f, alarmPaint)
        c.drawLine(cx + r * 0.7f, cy + r * 0.72f, cx + r * 0.95f, cy + r * 1.05f, alarmPaint)
        x += size * 0.82f
        c.drawText(t, x, base, textPaint)
        textPaint.textSize = old
    }

    /** The weather icon at these bounds: through the animator on the awake lock screen, else static here. */
    private fun drawWIcon(c: Canvas, ic: Drawable, l: Int, t: Int, r: Int, b: Int, alpha: Int) {
        val anim = weatherAnim
        if (anim != null && dozeT < 0.003f && anim.wants()) { anim.slot(ic, l + (burnX * dozeT).toInt(), t, r, b, alpha); return }
        ic.setBounds(l, t, r, b); ic.alpha = alpha; ic.draw(c)
    }

    // ---------------------------------------------------------------- player glass / AOD glow (pass 9)

    private var fieldShader: BitmapShader? = null
    private var fieldBmp: Bitmap? = null
    private var prevFieldShader: BitmapShader? = null
    private var prevFieldBmp: Bitmap? = null
    private fun shaderFor(b: Bitmap?, prev: Boolean): BitmapShader? {
        if (b == null) return null
        if (!prev && b === fieldBmp) return fieldShader
        if (prev && b === prevFieldBmp) return prevFieldShader
        val sh = BitmapShader(b, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
        sh.setLocalMatrix(Matrix().apply { setScale(width / b.width.toFloat(), height / b.height.toFloat()) })
        if (prev) { prevFieldBmp = b; prevFieldShader = sh } else { fieldBmp = b; fieldShader = sh }
        return sh
    }

    /** Glass hours over the player's colour field: the field (not the wallpaper) through the digit. */
    private fun drawFieldGlass(c: Canvas, path: Path, ga: Float) {
        val fk = LockPlayer.fieldAlpha() * (1f - LockPlayer.fieldDark())
        if (fk <= 0.003f) return
        val prev = PlayerArt.prevField; val xf = PlayerArt.xfade
        if (prev != null && xf < 1f) shaderFor(prev, true)?.let { glassPaint.shader = it; glassPaint.alpha = a(ga * fk); c.drawPath(path, glassPaint) }
        shaderFor(PlayerArt.field, false)?.let { glassPaint.shader = it; glassPaint.alpha = a(ga * fk * (if (prev != null) xf else 1f)); c.drawPath(path, glassPaint) }
    }

    /** Always-on player: a soft low-brightness glow of the cover's colours where the cover was. */
    private fun drawPlayerGlow(c: Canvas) {
        val ga = LockPlayer.glowAlpha()
        if (ga <= 0.003f) return
        val sc = s
        val size = LockPlayer.GLOW_D * sc * lerp(0.6f, 1f, ga)
        PlayerArt.drawGlow(c, width / 2f, LockPlayer.GLOW_CY * sc, size, a(ga * GLOW_ALPHA) / 255f)
    }

    private var bandMask: Shader? = null
    private var bandTop = -1f
    private var sbH = -1f
    private fun statusBarH(): Float {
        if (sbH < 0f) sbH = runCatching {
            val id = resources.getIdentifier("status_bar_height", "dimen", "android")
            if (id != 0) resources.getDimensionPixelSize(id).toFloat() else 0f
        }.getOrDefault(0f).takeIf { it > 0f } ?: (118f * s)
        return sbH
    }

    /** Stack / player backdrop: the strong wallpaper blur, darkened (and the album colour for the player). */
    private fun drawScrim(c: Canvas, t: Float) {
        ensureShaders()
        val sh = strongShader
        val k = t.coerceIn(0f, 1f)
        // The keyguard's status bar is drawn under us (same window): keep it readable — the
        // scrim starts under it and fades in over a short band.
        val top = statusBarH(); val band = 90f * s
        val w = width.toFloat(); val h = height.toFloat()
        if (bandMask == null || bandTop != top) {
            bandTop = top
            bandMask = LinearGradient(0f, top, 0f, top + band, 0, Color.BLACK, Shader.TileMode.CLAMP)
        }
        if (sh != null) {
            blurPaint.shader = sh; blurPaint.alpha = a(k); c.drawRect(0f, top + band, w, h, blurPaint)
            blurPaint.shader = android.graphics.ComposeShader(sh, bandMask!!, android.graphics.PorterDuff.Mode.DST_IN)
            c.drawRect(0f, top, w, top + band, blurPaint)
            blurPaint.shader = sh
        }
        fun wash(color: Int, alpha: Float) {
            tintPaint.shader = null; tintPaint.color = color; tintPaint.alpha = a(alpha)
            c.drawRect(0f, top + band, w, h, tintPaint)
            tintPaint.shader = LinearGradient(0f, top, 0f, top + band, color and 0x00FFFFFF, color or (0xFF shl 24), Shader.TileMode.CLAMP)
            c.drawRect(0f, top, w, top + band, tintPaint)
            tintPaint.shader = null
        }
        wash(Color.rgb(8, 12, 20), k * 110f / 255f)
    }

    /**
     * The small gaps between stacked notification cards: the same strong blur (no tint) behind
     * the whole stack, so a gap shows soft blur instead of a sharp sliver of wallpaper.
     */
    private fun drawGapFill(c: Canvas) {
        val vis = sheetVis * (1f - dozeT) * (1f - max(stackT, playerScrim()))
        if (vis <= 0.003f || sheetVisTo == 0f && sheetVis < 0.5f) return
        val sh = strongShader ?: run { ensureShaders(); strongShader } ?: return
        blurPaint.shader = sh; blurPaint.alpha = a(vis)
        // Inset and with the cards' own corner, so nothing shows outside the stack's outline; a
        // darker tint than the cards, so a gap reads as a soft dark hairline, never a light seam.
        val r = sheetTarget
        val rad = 72f * s
        c.drawRoundRect(r.left + 3f, r.top + 3f, r.right - 3f, r.bottom - 3f, rad, rad, blurPaint)
        tintPaint.shader = null; tintPaint.color = Color.argb(160, 8, 12, 20); tintPaint.alpha = a(vis * 160f / 255f)
        c.drawRoundRect(r.left + 3f, r.top + 3f, r.right - 3f, r.bottom - 3f, rad, rad, tintPaint)
    }

    // ---------------------------------------------------------------- goo hand-off (bar swipe)

    private val gooLobes = Goo.Lobes()
    private val gooMat = Matrix()
    private var drawnFill = -1f
    /** Charge fill visibility (cross-fades with the bar content when the item changes). */
    private var fillA = 0f
    private var fillShown = -1f

    /** The goo (see [Goo]) for bar rect [r]: strong blur + the capsule tint through its mask. */
    private fun drawGoo(c: Canvas, r: RectF, m: Float, dir: Int, alpha: Float): Boolean {
        val sh = strongShader ?: return false
        Goo.lobes(r, m, dir, gooLobes)
        val bmp = Goo.mask(gooLobes, r.height()) ?: return true
        val ms = BitmapShader(bmp, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
        gooMat.setTranslate(Goo.maskX, Goo.maskY); ms.setLocalMatrix(gooMat)
        val x0 = Goo.maskX; val y0 = Goo.maskY; val x1 = x0 + bmp.width; val y1 = y0 + bmp.height
        blurPaint.shader = android.graphics.ComposeShader(sh, ms, android.graphics.PorterDuff.Mode.DST_IN)
        blurPaint.alpha = a(alpha)
        c.drawRect(x0, y0, x1, y1, blurPaint)
        blurPaint.shader = sh
        tintPaint.shader = ms
        tintPaint.colorFilter = android.graphics.PorterDuffColorFilter(Color.argb(117, 20, 34, 54), android.graphics.PorterDuff.Mode.SRC_IN)
        tintPaint.alpha = a(alpha)
        c.drawRect(x0, y0, x1, y1, tintPaint)
        tintPaint.shader = null; tintPaint.colorFilter = null
        return true
    }

    // ---------------------------------------------------------------- draw

    override fun onDraw(canvas: Canvas) {
        try {
            val now = SystemClock.uptimeMillis()
            val animating = step(now)
            // Never on top of apps: only while the keyguard or AOD is up.
            if (!LockScreen.keyguard && !LockScreen.dozing && !LockScreen.leaving) { lastFrame = 0L; return }
            draws++; if (LockScreen.dozing) dozeDraws++
            weatherAnim?.beginFrame()
            if (fade > 0.001f) {
                // (The player's background is PlayerBackdrop's colour field, under the Compose lock screen.)
                if (stackT > 0.003f) drawScrim(canvas, stackT)
                // Only the separators between attached cards (no sheet-wide fill behind the stack).
                if ((parent as? View)?.translationZ ?: 0f <= 0f) drawGaps(canvas)
                if (showSheet) drawSheet(canvas)
                drawChargeGlow(canvas)
                if (showButtons || barRect != null) drawBottom(canvas)
                if (showClock && digits != null && cur[1] >= 0) {
                    canvas.save()
                    canvas.translate(burnX * dozeT, clockBurnY() * dozeT)
                    drawPlayerGlow(canvas)
                    drawClock(canvas, now)
                    drawDateLine(canvas)
                    canvas.restore()
                }
            }
            weatherAnim?.endFrame()
            if (animating) postInvalidateOnAnimation() else lastFrame = 0L
            // Clock visibility on this frame (LOCK_DEBUG trace / PING): why it would not show.
            val cs = when {
                !showClock -> "off"
                digits == null -> "noDigits"
                cur[1] < 0 -> "noTime"
                else -> "a=" + "%.1f".format(fade * LockScreen.leaveMain.floatValue)
            }
            if (cs != clockState) { val was = clockState; clockState = cs; if (LockScreen.tracing() || cs.startsWith("no") || was.startsWith("no")) com.omnipixel.xposed.Hooks.log("lock: tr clock $cs doze=${"%.2f".format(dozeT)} t=${now % 100000}") }
        } catch (t: Throwable) {
            LockScreen.fail("draw", t)
        }
    }

    /** Stock's y burn-in amplitude (±px, burn_in_prevention_offset_y), set with [burnY]. */
    var burnRangeY = 0f
    private var cutBottom = -1f
    /** Bottom of the top display cutout (camera hole) in px, 0 if none. */
    private fun cutoutBottom(): Float {
        if (cutBottom < 0f) {
            val c = runCatching { rootWindowInsets?.displayCutout ?: context.display?.cutout }.getOrNull()
            // The hole itself (Pixels report a bounding rect from the screen's top edge down past it).
            if (c != null) cutBottom = com.omnipixel.shared.IslandGeometry.holeRect(c)?.bottom?.toFloat() ?: 0f
        }
        return cutBottom.coerceAtLeast(0f)
    }

    /**
     * The clock block's y burn-in. The big (no-notification) form's date line sits 198 px down; stock's
     * zigzag reaches −131 px, which put the line through the camera hole (owner, pass 10). For the big
     * form the same zigzag is squeezed into a band whose top keeps the line clear of the cutout (it still
     * moves over its whole range, just less far up). Compact / player forms keep the plain offset.
     */
    fun clockBurnY(): Float {
        val r = burnRangeY
        if (r <= 0f) return burnY
        val big = (1f - compactT.coerceIn(0f, 1f)) * (1f - (playerT / 0.36f).coerceIn(0f, 1f))
        if (big <= 0f) return burnY
        val cut = cutoutBottom()
        if (cut <= 0f) return burnY
        // Highest the date line may go: its text box top (yTop, 198 px) stays 14 px below the cutout.
        val lo = maxOf(-r, cut + 14f * s - 198f * s).coerceAtMost(r)
        val mapped = lo + (burnY.coerceIn(-r, r) + r) / (2f * r) * (r - lo)
        return burnY + (mapped - burnY) * big
    }

    /** Bottom of the clock block (date line included) in px, for placing the card stack under it. */
    fun clockBottom(): Float = lerp(930f * s, (310f + COMPACT_DY) * s, compactT.coerceIn(0f, 1f))
    /** The clock sits in its compact form (not big, not morphing): the card stack lies just under [clockBottom]. */
    fun clockCompactSettled(): Boolean = compactTo == 1f && compactT >= 0.999f

    @Volatile var clockState = "none"
    /** Debug (PING): our draws in total and while dozing (the AOD budget is ~1 a minute). */
    var draws = 0L; private set
    var dozeDraws = 0L; private set

    private fun ensureShaders() {
        val g = WallBlur.glass
        if (g !== glassBmp) { glassBmp = g; glassShader = g?.let { BitmapShader(it, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP) } }
        val e = WallBlur.strong
        if (e !== strongBmp) { strongBmp = e; strongShader = e?.let { BitmapShader(it, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP) } }
        glassShader?.setLocalMatrix(mat.apply { setScale(width / (glassBmp!!.width.toFloat()), height / (glassBmp!!.height.toFloat())) })
        strongShader?.setLocalMatrix(Matrix().apply { setScale(width / (strongBmp!!.width.toFloat()), height / (strongBmp!!.height.toFloat())) })
    }

    /** Leaving (unlock) factor: the discs' own while they draw ([discPass]), the main one otherwise. */
    private var discPass = false
    private fun a(f: Float) = (f * fade * (if (discPass) LockScreen.leaveDisc.floatValue else LockScreen.leaveMain.floatValue) * 255f).toInt().coerceIn(0, 255)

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
        val pe = playerE()
        val colA = max(compactT.coerceIn(0f, 1f), pe)
        if (colA > 0.01f) {
            val ck = lerp(1f, PLAYER_K / 0.108f, pe)
            textPaint.typeface = sans700; textPaint.textSize = 75f * s * ck
            textPaint.color = Color.argb(a(0.85f * colA), 236, 244, 252)
            canvas.drawText(":", lerp(colonX, pColonX, pe), lerp((267f + COMPACT_DY) * s, PLAYER_BASE * s - 15f * s * ck, pe), textPaint)
        }
    }

    /**
     * One digit with its outline visible from [from] to [to] (fractions of its length; 0..1 =
     * whole). Hours: glass fill (lock) + rim; minutes: bold outline (lock) cross-faded with the
     * thin weight (AOD).
     */
    private fun drawDigit(c: Canvas, dg: Digits, i: Int, d: Int, p: Place, from: Float, to: Float, glassA: Float, lockA: Float) {
        if (d < 0) return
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
                drawFieldGlass(c, tmp, ga)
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

    private var dateCache = ""
    private var dateCacheMin = -1L
    private var dateCacheLocale: Locale? = null
    /** "Mon 23 Nov", formatted once a minute (the ICU pattern lookup was a large part of each frame). */
    private fun dateText(): String {
        val now = System.currentTimeMillis()
        val loc = Locale.getDefault()
        if (now / 60_000 != dateCacheMin || loc != dateCacheLocale) {
            val pattern = DateFormat.getBestDateTimePattern(loc, "EEEdMMM")
            dateCache = DateFormat.format(pattern, now).toString().replace(",", "")
            dateCacheMin = now / 60_000; dateCacheLocale = loc
        }
        return dateCache
    }

    private fun drawDateLine(c: Canvas) {
        val sc = s
        val date = dateText()
        val temp = weatherTemp
        val cond = weatherCond
        val aod = dozeT
        val white = blend(Color.WHITE, Color.argb(204, 235, 242, 250), aod)
        val pDate = 1f - (playerT / 0.36f).coerceIn(0f, 1f)
        val big = (1f - compactT.coerceIn(0f, 1f)) * pDate
        if (big > 0.01f) {
            // "☁ Mon 23 Nov · 8°  Rain", centred above the big clock.
            val size = 45f * sc
            textPaint.textSize = size; textPaint.typeface = sans500
            val main = if (temp != null) "$date · $temp" else date
            val icon = if (temp != null) weatherIcon else null
            val iconW = if (icon != null) 51f * sc + 18f * sc else 0f
            val condW = if (cond != null && temp != null) textPaint.measureText(" $cond") else 0f
            val alW = alarmW(size)
            val total = iconW + textPaint.measureText(main) + condW + alW
            var x = (width - total) / 2
            val yTop = 198f * sc - (1f - big) * 30f * sc
            val base = yTop + size * 0.82f
            if (icon != null) {
                val isz = (51f * sc).toInt()
                drawWIcon(c, icon, x.toInt(), (yTop + size / 2 - isz / 2f).toInt(), x.toInt() + isz, (yTop + size / 2 + isz / 2f).toInt(), a(big * Color.alpha(white) / 255f)); x += iconW
            }
            textPaint.color = white; textPaint.alpha = a(big * Color.alpha(white) / 255f)
            c.drawText(main, x, base, textPaint); x += textPaint.measureText(main)
            if (condW > 0f) {
                textPaint.alpha = a(big * 0.72f * Color.alpha(white) / 255f)
                c.drawText(" $cond", x, base, textPaint); x += condW
            }
            if (alW > 0f) drawAlarm(c, x, base, size, a(big * 0.72f * Color.alpha(white) / 255f))
        }
        drawPlayerDate(c, date, temp, cond, white)
        val cmp = compactT.coerceIn(0f, 1f) * pDate
        if (cmp > 0.01f) {
            // Compact: date (line 1) and weather (line 2) beside the one-line clock.
            layoutInto(placeA, aod > 0.5f, true)
            val x0 = max(522f * sc, clockRight + 42f * sc)
            val dy = (1f - cmp) * 24f * sc
            textPaint.typeface = sans500; textPaint.textSize = 45f * sc
            textPaint.color = white; textPaint.alpha = a(cmp * Color.alpha(white) / 255f)
            c.drawText(date, x0, (192f + COMPACT_DY) * sc + 45f * sc * 0.95f + dy, textPaint)
            if (temp != null) {
                textPaint.typeface = sans; textPaint.textSize = 39f * sc
                var x = x0
                val y = (192f + COMPACT_DY) * sc + 45f * sc * 1.3f + 39f * sc * 0.95f + dy
                weatherIcon?.let { ic ->
                    val isz = (42f * sc).toInt()
                    drawWIcon(c, ic, x.toInt(), (y - 39f * sc * 0.75f - isz / 2f + 39f * sc * 0.4f).toInt(), x.toInt() + isz, (y - 39f * sc * 0.75f + isz / 2f + 39f * sc * 0.4f).toInt(), a(cmp * 0.75f)); x += isz + 14f * sc
                }
                textPaint.alpha = a(cmp * 0.75f * Color.alpha(white) / 255f)
                val wt = listOfNotNull(temp, cond).joinToString(" ")
                c.drawText(wt, x, y, textPaint); x += textPaint.measureText(wt)
                // Next alarm after the weather; dropped if it would run off the screen.
                if (alarmText != null && x + alarmW(39f * sc) < width - 24f * sc) drawAlarm(c, x, y, 39f * sc, a(cmp * 0.75f * Color.alpha(white) / 255f))
            } else if (alarmText != null) {
                textPaint.typeface = sans; textPaint.textSize = 39f * sc
                val y = (192f + COMPACT_DY) * sc + 45f * sc * 1.3f + 39f * sc * 0.95f + dy
                drawAlarm(c, x0 - textPaint.measureText(" · "), y, 39f * sc, a(cmp * 0.75f * Color.alpha(white) / 255f))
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
    private var discFieldBmp: android.graphics.Bitmap? = null
    private var discFieldShader: BitmapShader? = null
    private val discMat = Matrix()
    private val discPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)

    /**
     * Full-screen player open: the torch / camera discs take the cover's colours (owner, pass 10). The
     * same source as the player's background: its blurred colour field, seen through the disc where it
     * sits, plus a darkened tint of the cover's dominant colour so the white glyph stays legible. Comes
     * and goes with the field (opening / closing / pull), gone on AOD with the field's darkening.
     */
    private fun drawPlayerDisc(c: Canvas, r: RectF, discA: Float, radius: Float = r.width() / 2) {
        if (!LockScreen.config.lockPlayerButtons) return
        val k = LockPlayer.fieldAlpha() * (1f - LockPlayer.fieldDark()) * discA
        if (k <= 0.003f) return
        val f = PlayerArt.field ?: return
        if (f !== discFieldBmp) { discFieldBmp = f; discFieldShader = BitmapShader(f, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP) }
        val sh = discFieldShader ?: return
        // The field is drawn full screen by PlayerBackdrop; sample it at the disc's place, a little
        // brighter so the disc reads as a lens over it rather than a hole.
        discMat.setScale(width / f.width.toFloat(), height / f.height.toFloat())
        sh.setLocalMatrix(discMat)
        discPaint.shader = sh; discPaint.colorFilter = DISC_LIFT
        discPaint.alpha = a(k)
        val rad = radius
        c.drawRoundRect(r, rad, rad, discPaint)
        discPaint.shader = null; discPaint.colorFilter = null
        val dom = PlayerArt.colors?.dominant ?: Color.rgb(30, 30, 40)
        val hsv = FloatArray(3); Color.colorToHSV(dom, hsv)
        hsv[1] = (hsv[1] * 0.9f).coerceAtMost(0.75f); hsv[2] = hsv[2].coerceIn(0.18f, 0.32f)
        tintPaint.color = Color.HSVToColor(hsv); tintPaint.alpha = a(0.5f * k)
        c.drawRoundRect(r, rad, rad, tintPaint)
        // A faint rim keeps the disc's edge on bright covers.
        rimPaint.strokeWidth = 1.5f * s; rimPaint.color = Color.WHITE; rimPaint.alpha = a(0.14f * k)
        c.drawRoundRect(r.left + 0.75f * s, r.top + 0.75f * s, r.right - 0.75f * s, r.bottom - 0.75f * s, rad, rad, rimPaint)
    }
    private val barMorph = RectF()

    /** The charging fill (gradient + fast-charge shimmer) inside [clip]. */
    private fun drawFill(c: Canvas, r: RectF, clip: Path, frac: Float, alpha: Float) {
        if (alpha <= 0.003f) return
        c.save(); c.clipPath(clip)
        val fw = r.width() * frac.coerceIn(0f, 1f)
        val (c1, c2) = if (chargeFast) 0xFF2F6BFF.toInt() to 0xFF4CC3FF.toInt() else 0xFF2FA35A.toInt() to 0xFF4FD17A.toInt()
        tintPaint.shader = LinearGradient(r.left, 0f, r.left + max(1f, fw), 0f, c1, c2, Shader.TileMode.CLAMP)
        tintPaint.alpha = a(0.42f * alpha)
        c.drawRect(r.left, r.top, r.left + fw, r.bottom, tintPaint)
        tintPaint.shader = null
        if (chargeFast) {
            // Slow shimmer travelling along the fill (2.4 s).
            val ph = (SystemClock.uptimeMillis() % 2400L) / 2400f
            val cx = r.left + fw * (1.2f - 2.4f * ph + 0.6f)
            val sw = r.width() * 0.35f
            tintPaint.shader = LinearGradient(cx - sw, 0f, cx + sw, 0f, intArrayOf(0, Color.argb(89, 255, 255, 255), 0), null, Shader.TileMode.CLAMP)
            tintPaint.alpha = a(alpha)
            c.drawRect(r.left, r.top, r.left + fw, r.bottom, tintPaint)
            tintPaint.shader = null
            postInvalidateOnAnimation()
        }
        c.restore()
    }

    private fun drawBottom(c: Canvas) {
        ensureShaders()
        val lock = 1f - dozeT
        val sc = s
        if (showButtons && (lock > 0.003f || !LockScreen.dozing)) {
            val d = 126f * sc; val top = 2200f * sc
            discPass = true
            // Waking, the discs come at once: stock's (Compose) buttons underneath appear within ~2
            // frames, and a disc still fading in let their lavender show through. Sleeping: they fade.
            // Not dozing and not in a running sleep morph: whole (also on a screen that AOD-paused off,
            // so they are there on the first frame of the wake).
            val discA = if (dozeTo == 0f || (!LockScreen.dozing && dozeStart == 0L && SystemClock.uptimeMillis() - dozeEndAt > 1000L)) 1f else lock
            for (left in floatArrayOf(42f * sc, width - 42f * sc - d)) {
                btnRect.set(left, top, left + d, top + d)
                // Press / hold: follow the stock button's own feedback (it scales; ours covers it).
                val bk = LockScreen.btnScale[if (left < width / 2) 0 else 1].floatValue
                if (bk != 1f) btnRect.inset(d * (1f - bk) / 2f, d * (1f - bk) / 2f)
                // Goo lean / shove, capsule kicks, stock's tap shake (LockScreen.discDx). Stock's own button
                // no longer draws (its composable is alpha 0), so ours can move freely.
                btnRect.offset(LockScreen.discDx(if (left < width / 2) 0 else 1), 0f)
                val on = torchOn && left < width / 2
                drawBlurShape(c, btnRect, btnRect.width() / 2, Color.argb(107, 20, 34, 54), discA)
                drawPlayerDisc(c, btnRect, discA)
                if (on) { tintPaint.color = Color.WHITE; tintPaint.alpha = a(0.92f * discA); c.drawOval(btnRect, tintPaint) }
            }
            discPass = false
        }
        if (barShow <= 0.001f || lastBar.isEmpty) return
        val k = LockScreen.barShowScale(barShow)
        val r = shownBar.apply {
            set(lastBar)
            inset(lastBar.width() * (1f - k) / 2f, lastBar.height() * (1f - k) / 2f)
        }
        // Sideways drag: the capsule follows the finger (rubber band); the brackets stay put.
        val drag = LockScreen.barOffset.floatValue
        r.offset(drag, 0f)
        val showA = LockScreen.barShowAlpha(barShow)
        // Stack opening: the capsule blurs, lifts and swells a little as the cards leave it (ColorOS).
        val lift = LockScreen.stackLift(stackT)
        if (lift > 0f) { r.offset(0f, -STACK_LIFT * sc * lift); val g = r.width() * 0.03f * lift; r.inset(-g, -g * r.height() / r.width()) }
        val barA = lock * (1f - lift) * showA
        // Brackets under the capsule: the goo's lobes may swell over them (ColorOS).
        if (brackets && barA > 0.003f) {
            r.offset(-drag, 0f)
            rimPaint.strokeWidth = 4f * sc; rimPaint.color = Color.WHITE; rimPaint.alpha = a(0.42f * barA)
            // Thin "( )" centred in the 30 px gaps between the bar and the buttons.
            val h = 84f * sc; val cy = r.centerY(); val w = 14f * sc
            val lx = r.left - 17f * sc; val rx = r.right + 17f * sc
            c.drawArc(RectF(lx - w, cy - h / 2, lx + w, cy + h / 2), 125f, 110f, false, rimPaint)
            c.drawArc(RectF(rx - w, cy - h / 2, rx + w, cy + h / 2), -55f, 110f, false, rimPaint)
            r.offset(drag, 0f)
        }
        // The bar's burn-in never pushes it past the screen's bottom (16 px margin).
        val maxDown = height - 16f * sc - lastBar.bottom
        if (height > 0 && LockScreen.barBurnMax.floatValue != maxDown) LockScreen.barBurnMax.floatValue = maxDown
        val barBurnY = LockScreen.barBurnY(burnY)
        val gm = LockScreen.gooM.floatValue
        val gooing = barA > 0.003f && gm > 0.0005f && dozeT < 0.003f && drawGoo(c, r, gm, LockScreen.gooDir.intValue, barA)
        if (!gooing && barA > 0.003f) {
            // One shape between the lock capsule (blurred material) and the AOD outline (30 px wider
            // each side, burn-in offset): the rect, offset, fill and rim all follow dozeT together.
            val o = barMorph.apply { set(r); inset(-30f * sc * dozeT, 0f); offset(burnX * dozeT, barBurnY * dozeT) }
            drawBlurShape(c, o, o.height() / 2, Color.argb(117, 20, 34, 54), barA)
            // Full player open: the capsule takes the cover's colour field like the discs (it showed the
            // hidden wallpaper's blue; owner, pass 10).
            if (dozeT < 0.003f) drawPlayerDisc(c, o, barA, o.height() / 2)
        }
        drawnFill = chargeFill
        if (dozeT > 0.003f && showA > 0.003f) {
            // AOD: dim outline capsule (no blur), a thin fill line for charging.
            val o = barMorph.apply { set(r); inset(-30f * sc * dozeT, 0f); offset(burnX * dozeT, barBurnY * dozeT) }
            rimPaint.strokeWidth = 3.6f * sc; rimPaint.color = Color.rgb(235, 242, 250); rimPaint.alpha = a(0.35f * dozeT * showA)
            c.drawRoundRect(o, o.height() / 2, o.height() / 2, rimPaint)
            if (chargeFill >= 0f) {
                c.save(); tmp.rewind(); tmp.addRoundRect(o, o.height() / 2, o.height() / 2, Path.Direction.CW); c.clipPath(tmp)
                tintPaint.color = if (chargeFast) 0xFF4CC3FF.toInt() else 0xFF4FD17A.toInt(); tintPaint.alpha = a(0.8f * dozeT * showA)
                c.drawRect(o.left, o.bottom - 6f * sc, o.left + o.width() * chargeFill, o.bottom, tintPaint)
                c.restore()
            }
        }
        r.offset(-drag, 0f)
    }

    companion object {
        const val WAKE_MS = 330L
        const val SLEEP_MS = 440L
        private val SLEEP_EASE = PathInterpolator(0.4f, 0f, 0.2f, 1f)
        /** Big <-> compact spring: ~0.55 s period, a little under critical (about 2 % overshoot). */
        const val COMPACT_RESPONSE = 0.55f
        const val COMPACT_DAMPING = 0.78f
        const val TICK_MS = 600L
        /** Card separators: darker than the cards' own tint (argb(104, 28, 38, 58)), like stock's dark gap. */
        val GAP_TINT = Color.argb(160, 8, 12, 20)
        /** px (at 1080) the capsule rises while the stack lifts out of it. */
        const val STACK_LIFT = 40f
        /**
         * The compact clock sits where the stock small clock is (its bottom ~90 px above the first
         * notification, which Flexiglass places at ~540 px whatever the clock's holder measures).
         * At 282 it left a ~250 px hole between the clock and the stack.
         */
        const val COMPACT_DY = 158f
        /** Player discs: the field a touch brighter (x1.12 + 10). */
        private val DISC_LIFT = android.graphics.ColorMatrixColorFilter(android.graphics.ColorMatrix(floatArrayOf(
            1.12f, 0f, 0f, 0f, 10f, 0f, 1.12f, 0f, 0f, 10f, 0f, 0f, 1.12f, 0f, 10f, 0f, 0f, 0f, 1f, 0f)))
        /** No digit (the 12 h hour's leading place). */
        const val BLANK = -9
        /** Player clock: px per font unit (at 1080) and its baseline. */
        const val PLAYER_K = 0.157f
        const val PLAYER_BASE = 483f
        /** Player date line top (px at 1080). */
        const val PLAYER_DATE_TOP = 282f
        /** Draw alpha of the AOD glow bitmap (its blobs peak at PlayerArt.GLOW_PEAK): peak ~25-30 % on black. */
        const val GLOW_ALPHA = 0.85f
        private val EASE = PathInterpolator(0.2f, 0f, 0f, 1f)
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

/**
 * Spring step responses as 0..1 curves (zero starting velocity: no first-frame leap, unlike a
 * steep bezier). [open]: slightly under-damped (about 3 % overshoot), lands at p = 1. [settle]:
 * critically damped (no overshoot) for closing into a small target such as the bar.
 */
object SpringCurve {
    private fun under(p: Float, zeta: Float, wt: Float): Float {
        val w = wt * p
        val wd = kotlin.math.sqrt(1f - zeta * zeta)
        val x = 1f - kotlin.math.exp(-zeta * w) * (kotlin.math.cos(wd * w) + zeta / wd * kotlin.math.sin(wd * w))
        return x
    }
    private val openEnd = under(1f, 0.72f, 9.5f)
    fun open(p: Float): Float {
        val q = p.coerceIn(0f, 1f)
        return under(q, 0.72f, 9.5f) + (1f - openEnd) * q
    }
    private val riseEnd = under(1f, 0.7f, 7f)
    /** Softer open (ColorOS stack rise: decelerates over the whole ~300 ms, ~4 % overshoot). */
    fun rise(p: Float): Float {
        val q = p.coerceIn(0f, 1f)
        return under(q, 0.7f, 7f) + (1f - riseEnd) * q
    }
    private fun crit(p: Float, wt: Float): Float { val w = wt * p; return 1f - kotlin.math.exp(-w) * (1f + w) }
    private val settleEnd = crit(1f, 7f)
    fun settle(p: Float): Float {
        val q = p.coerceIn(0f, 1f)
        return crit(q, 7f) + (1f - settleEnd) * q
    }
    /** Phase curve: open on [open]; a clean close settles into 0 (time runs 1 -> 0). */
    fun phase(p: Float, closing: Boolean): Float = if (closing) 1f - settle(1f - p) else open(p)
}

/**
 * A damped spring toward [target] (response = undamped period in s, damping = ratio). Stepped
 * with the frame's dt in small fixed sub-steps, so it is frame-rate independent; retargeting
 * keeps position and velocity (no jump, no velocity snap).
 */
class Spring(private val response: Float, private val damping: Float) {
    var x = 0f; private set
    private var v = 0f
    private var target = 0f
    private var running = false
    fun snap(to: Float) { x = to; v = 0f; target = to; running = false }
    fun to(t: Float) { target = t; running = true }
    /** Advances [dtMs]; true while still moving. */
    fun step(dtMs: Float): Boolean {
        if (!running) return false
        val w = (2.0 * Math.PI / response).toFloat(); val k = w * w; val c = 2f * damping * w
        var rem = dtMs / 1000f
        while (rem > 0f) {
            val h = kotlin.math.min(rem, 0.004f)
            v += (-k * (x - target) - c * v) * h
            x += v * h
            rem -= h
        }
        if (kotlin.math.abs(x - target) < 0.0015f && kotlin.math.abs(v) < 0.02f) { x = target; v = 0f; running = false }
        return running
    }
}
