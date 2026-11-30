package com.omnipixel.signatures

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BlurMaskFilter
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Gainmap
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.Typeface
import java.io.File
import java.text.SimpleDateFormat
import java.util.Locale
import kotlin.math.ln
import kotlin.math.min
import kotlin.math.pow

/**
 * Date stamp, independent of the signature. Burned into the SDR base in display orientation;
 * under the text the gainmap is set to "no boost", so it never glows on HDR screens.
 *  - MODERN: Xiaomi-style "20/07/2025 21:43" (locale date, 12/24 h, no am/pm) in Google Sans Flex,
 *    white, digit height 1.99 % of the short edge, right margin 4.46 %, baseline 4.95 % up.
 *  - DIGICAM: Sony Cyber-shot-style imprint "2025/07/20 21:43" (year first, 24 h) in orange
 *    segment digits with a slight glow, digit height 2.6 % of the short edge.
 */
object Stamp {
    enum class Mode(val id: String) { OFF("off"), DIGICAM("digicam"), MODERN("modern");
        companion object { fun of(s: String?) = entries.firstOrNull { it.id == s } ?: OFF } }

    internal class Spec(val mode: Mode, val text: String)

    /** Text for [mode] from EXIF "yyyy:MM:dd HH:mm:ss", formatted the way the phone is set up. */
    internal fun spec(ctx: Context, mode: Mode, exifDateTime: String?): Spec? {
        if (mode == Mode.OFF) return null
        val d = exifDateTime?.let { runCatching { SimpleDateFormat("yyyy:MM:dd HH:mm:ss", Locale.US).parse(it) }.getOrNull() } ?: return null
        val text = when (mode) {
            Mode.DIGICAM -> SimpleDateFormat("yyyy/MM/dd HH:mm", Locale.US).format(d)
            else -> {
                val date = android.text.format.DateFormat.getDateFormat(ctx).let { f ->
                    // Long years like Xiaomi (dd/MM/yyyy); the short locale format may use yy.
                    (f as? SimpleDateFormat)?.toPattern()?.let { p -> SimpleDateFormat(if (p.contains("yyyy")) p else p.replace("yy", "yyyy"), Locale.getDefault()).format(d) } ?: f.format(d)
                }
                val time = SimpleDateFormat(if (android.text.format.DateFormat.is24HourFormat(ctx)) "HH:mm" else "h:mm", Locale.getDefault()).format(d)
                "$date\u0000$time"
            }
        }
        return Spec(mode, text)
    }

    private val flex: Typeface by lazy {
        listOf("/product/fonts/GoogleSansFlex-Regular.ttf", "/system/fonts/GoogleSansFlex-Regular.ttf", "/product/fonts/GoogleSans-Regular.ttf")
            .firstNotNullOfOrNull { p -> runCatching { if (File(p).isFile) Typeface.Builder(p).setFontVariationSettings("'wght' 400").build() else null }.getOrNull() }
            ?: Typeface.create("sans-serif", Typeface.NORMAL)
    }

    /**
     * Draws the stamp into [base] (stored pixels) for EXIF [orientation], and neutralises [gain]
     * under it. Returns the gainmap to use (a modified copy) or [gain] if unchanged.
     */
    internal fun draw(base: Bitmap, orientation: Int, spec: Spec, gain: Gainmap?): Gainmap? {
        val W = base.width.toFloat(); val H = base.height.toFloat()
        val rot = orientation in intArrayOf(5, 6, 7, 8)
        val dw = if (rot) H else W; val dh = if (rot) W else H
        val toStored = Matrix().apply {
            when (orientation) {
                3 -> { postRotate(180f); postTranslate(W, H) }
                6 -> { postRotate(-90f); postTranslate(0f, H) }
                8 -> { postRotate(90f); postTranslate(W, 0f) }
            }
        }
        val s = min(dw, dh)
        Canvas(base).let { c -> c.concat(toStored); render(c, spec, dw, dh, s, null) }
        if (gain == null) return null
        // Neutral gain (ratio 1, log2 = 0) under the text.
        val g = gain
        val src = g.gainmapContents
        val contents = src.copy(src.config ?: Bitmap.Config.ARGB_8888, true) ?: return gain
        val e = FloatArray(3) { i ->
            val lo = log2(g.ratioMin[i]); val hi = log2(g.ratioMax[i])
            val t = if (hi - lo < 1e-5f) 0f else ((0f - lo) / (hi - lo)).coerceIn(0f, 1f)
            t.pow(g.gamma[i])
        }
        val gc = Canvas(contents)
        gc.scale(contents.width / W, contents.height / H)
        gc.concat(toStored)
        val v = { x: Float -> (x * 255f + 0.5f).toInt().coerceIn(0, 255) }
        val neutral = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            xfermode = PorterDuffXfermode(PorterDuff.Mode.SRC)
            color = if (contents.config == Bitmap.Config.ALPHA_8) Color.argb(v(e[0]), 0, 0, 0) else Color.argb(255, v(e[0]), v(e[1]), v(e[2]))
            style = Paint.Style.FILL_AND_STROKE
            strokeWidth = 2.5f * W / contents.width     // ~2.5 gainmap pixels around every stroke
        }
        render(gc, spec, dw, dh, s, neutral)
        return Gainmap(contents).apply {
            setRatioMin(g.ratioMin[0], g.ratioMin[1], g.ratioMin[2]); setRatioMax(g.ratioMax[0], g.ratioMax[1], g.ratioMax[2])
            setGamma(g.gamma[0], g.gamma[1], g.gamma[2])
            setEpsilonSdr(g.epsilonSdr[0], g.epsilonSdr[1], g.epsilonSdr[2]); setEpsilonHdr(g.epsilonHdr[0], g.epsilonHdr[1], g.epsilonHdr[2])
            minDisplayRatioForHdrTransition = g.minDisplayRatioForHdrTransition; displayRatioForFullHdr = g.displayRatioForFullHdr
        }
    }

    private fun log2(x: Float) = (ln(x.toDouble()) / ln(2.0)).toFloat()

    /** Draws in display coordinates (dw x dh). [override] = single paint for the gainmap mask. */
    private fun render(c: Canvas, spec: Spec, dw: Float, dh: Float, s: Float, override: Paint?) {
        when (spec.mode) {
            Mode.MODERN -> modern(c, spec.text, dw, dh, s, override)
            Mode.DIGICAM -> digicam(c, spec.text, dw, dh, s, override)
            Mode.OFF -> {}
        }
    }

    private fun modern(c: Canvas, text: String, dw: Float, dh: Float, s: Float, override: Paint?) {
        val p = Paint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply { typeface = flex; color = Color.WHITE; letterSpacing = 0.04f; textSize = 100f }
        // Digit height = 1.99 % of the short edge.
        val b = android.graphics.Rect(); p.getTextBounds("0123456789", 0, 10, b)
        p.textSize = 100f * (0.0199f * s) / b.height()
        val (date, time) = text.split('\u0000').let { it[0] to it.getOrElse(1) { "" } }
        val gap = 0.0199f * s * 0.62f
        val wTime = p.measureText(time); val wDate = p.measureText(date)
        val right = dw - 0.0446f * s
        val baseline = dh - 0.0495f * s
        val xTime = right - wTime; val xDate = xTime - gap - wDate
        if (override != null) {
            override.typeface = p.typeface; override.textSize = p.textSize; override.letterSpacing = p.letterSpacing
            c.drawText(date, xDate, baseline, override); c.drawText(time, xTime, baseline, override); return
        }
        p.setShadowLayer(0.006f * s, 0f, 0.0015f * s, 0x40000000)
        c.drawText(date, xDate, baseline, p); c.drawText(time, xTime, baseline, p)
    }

    // 7-segment digits: a b c d e f g
    private val SEG = mapOf('0' to "abcdef", '1' to "bc", '2' to "abdeg", '3' to "abcdg", '4' to "bcfg", '5' to "acdfg",
        '6' to "acdefg", '7' to "abc", '8' to "abcdefg", '9' to "abcdfg")

    private fun digicam(c: Canvas, text: String, dw: Float, dh: Float, s: Float, override: Paint?) {
        val h = 0.026f * s; val w = h * 0.54f; val t = h * 0.13f; val pitch = w + h * 0.30f; val space = h * 0.55f
        val slant = 0.10f
        // layout right-aligned
        var total = 0f
        for (ch in text) total += when (ch) { ' ' -> space; ':' -> h * 0.42f; '/' -> h * 0.62f; else -> pitch }
        total -= h * 0.30f
        val right = dw - 0.0446f * s; val bottom = dh - 0.0495f * s
        var x = right - total
        val path = Path()
        for (ch in text) {
            when (ch) {
                ' ' -> { x += space; continue }
                ':' -> {
                    path.addRect(x, bottom - h * 0.70f, x + t * 1.1f, bottom - h * 0.70f + t * 1.1f, Path.Direction.CW)
                    path.addRect(x, bottom - h * 0.30f - t * 1.1f, x + t * 1.1f, bottom - h * 0.30f, Path.Direction.CW)
                    x += h * 0.42f; continue
                }
                '/' -> {
                    // a thin diagonal segment
                    val sl = Path(); sl.moveTo(x, bottom - t * 0.2f); sl.lineTo(x + t * 1.1f, bottom - t * 0.2f)
                    sl.lineTo(x + h * 0.40f + t * 1.1f, bottom - h + t * 0.2f); sl.lineTo(x + h * 0.40f, bottom - h + t * 0.2f); sl.close()
                    path.addPath(sl); x += h * 0.62f; continue
                }
            }
            val segs = SEG[ch] ?: ""
            val top = bottom - h; val mid = bottom - h / 2
            fun hseg(y: Float) = path.addRect(x + t * 0.6f, y - t / 2, x + w - t * 0.6f, y + t / 2, Path.Direction.CW)
            fun vseg(xx: Float, y0: Float, y1: Float) = path.addRect(xx - t / 2, y0 + t * 0.6f, xx + t / 2, y1 - t * 0.6f, Path.Direction.CW)
            if ('a' in segs) hseg(top + t / 2); if ('g' in segs) hseg(mid); if ('d' in segs) hseg(bottom - t / 2)
            if ('f' in segs) vseg(x + t / 2, top, mid); if ('b' in segs) vseg(x + w - t / 2, top, mid)
            if ('e' in segs) vseg(x + t / 2, mid, bottom); if ('c' in segs) vseg(x + w - t / 2, mid, bottom)
            x += pitch
        }
        // slight italic like LCD imprint fonts
        path.transform(Matrix().apply { setSkew(-slant, 0f, right, bottom) })
        if (override != null) {
            override.strokeWidth = override.strokeWidth + h * 0.12f
            c.drawPath(path, override); return
        }
        val orange = 0xFFFFA047.toInt()
        val glow = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = orange; alpha = 0x70; maskFilter = BlurMaskFilter(h * 0.18f, BlurMaskFilter.Blur.NORMAL) }
        c.drawPath(path, glow)
        val core = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = orange; maskFilter = BlurMaskFilter(h * 0.025f, BlurMaskFilter.Blur.NORMAL) }
        c.drawPath(path, core)
        val hot = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFFFD2A0.toInt(); alpha = 0x60 }
        c.drawPath(path, hot)
    }
}
