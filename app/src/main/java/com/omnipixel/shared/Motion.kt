package com.omnipixel.shared

import android.view.animation.Interpolator
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * OmniPixel's shared motion: the springs tuned in the ColorOS motion mockups, used by every
 * animation hook so the whole suite feels the same.
 */
object Motion {
    /** "App animations" switch (read in the launcher process from OmniPixel's settings). */
    @Volatile var appMotion = true

    /**
     * Motion style, chosen in the app (App animations > Animation style) for A/B by feel (owner:
     * "faster, not smoother"):
     * - fast: ColorOS's measured timing (440 ms, critically damped);
     * - soft: the same shapes stretched (600 ms open, slower close);
     * - fluid: springier (560 ms open with a ~1-2 % settle, close lands with a little give).
     */
    class Style(
        val name: String, val openMs: Long, val openPosition: SpringCurve, val openSize: SpringCurve,
        val closePos: Float, val closeSize: Float, val closeDamping: Float,
    )
    private val FAST = Style("fast", 440L, SpringCurve(13f, 0.92f), SpringCurve(7.6f, 1.0f), 0.6f, 0.6f, 1f)
    private val SOFT = Style("soft", 560L, SpringCurve(12f, 0.95f), SpringCurve(7.0f, 1.0f), 0.5f, 0.5f, 1f)
    private val FLUID = Style("fluid", 440L, SpringCurve(10.5f, 0.8f), SpringCurve(8.2f, 0.78f), 0.6f, 0.6f, 1f)
    @Volatile var style: Style = FAST; private set
    /** Set from OmniPixel's settings (App animations > Animation style) in the launcher process. */
    fun setStyle(index: Int) { style = when (index) { 1 -> SOFT; 2 -> FLUID; else -> FAST } }
    fun refreshStyle(): Style = style

    /** App open: position settles quickly (~45 % of the launch)… */
    val openPosition: Interpolator get() = OppoMotion.open
    /**
     * …size more slowly, so a small app card reaches the middle first (fast/soft: critically damped,
     * no overshoot, as measured on ColorOS).
     */
    val openSize: Interpolator get() = OppoMotion.open
    private val popped = java.util.concurrent.ConcurrentHashMap<Style, Interpolator>()

    /**
     * ColorOS open_notes: the icon POPS first (~1.15x on the first frame, ~1.5x 16 ms in) and holds
     * that width while the tile grows taller, then the card grows. A spring starts from rest, so on
     * Pixel the icon sat still for ~40 ms (7a): the size progress is at least a quick pop to [POP]
     * (~1.5x the icon) over the first [POP_T] of the launch.
     */
    private class PoppedCurve(val base: Interpolator) : Interpolator {
        override fun getInterpolation(t: Float): Float {
            val k = (t / POP_T).coerceIn(0f, 1f)
            val pop = POP * (1f - (1f - k) * (1f - k) * (1f - k))
            return maxOf(base.getInterpolation(t), pop)
        }
    }
    private const val POP = 0.12f
    private const val POP_T = 0.035f

    /** App open: the whole launch (stock Pixel 500 ms; ColorOS ~360 ms from launch start). */
    val OPEN_MS get() = style.openMs

    /**
     * App open: the icon's own tile (background + glyph, stretched as the card) stays fully visible
     * until the card is ~30 % of the screen wide, then the app crossfades in over it by ~50 %
     * (ColorOS OPEN_WINDOW_START_CLIP 0.3 / OPEN_ICON_STOP_CLIP 0.5). Stock Pixel drops the icon
     * 25-75 ms in, so the app is visible almost at once. The window's alpha is 1 - this.
     */
    val openIconAlpha = Interpolator { t ->
        val s = openSize.getInterpolation(t)
        val k = ((s - ICON_FADE_FROM) / (ICON_FADE_TO - ICON_FADE_FROM)).coerceIn(0f, 1f)
        k * k * (3f - 2f * k)
    }
    /** Size progress (icon -> full) at which the crossfade starts / ends (card ~0.3 / ~0.5 screen wide). */
    // ColorOS (open_notes): app content 30 % at +48 ms, 100 % at +116 ms after launch start = size
    // progress ~0.23 -> ~0.62 on [openSize]. Earlier (0.16 -> 0.40, ~35 ms) read as the app popping in.
    private const val ICON_FADE_FROM = 0.24f
    private const val ICON_FADE_TO = 0.50f

    /**
     * App open: home blur. The flying icon tile lives in the launcher window, under the launch's blur
     * scrim, so blurring at once hid the tile (7a, 2026-12-01: ~70 ms of plain blur, then the app).
     * The tile grows over the sharp home, and the blur ramps in as the app has mostly covered it
     * (size 0.50 -> 0.80), like ColorOS's dock launches (blur from ~+105 ms).
     */
    val openBlur = Interpolator { t ->
        val k = ((openSize.getInterpolation(t) - 0.50f) / 0.30f).coerceIn(0f, 1f)
        k * k * (3f - 2f * k)
    }

    /**
     * App open: the home's own blur (launcher views, the flying icon stays sharp), [ms] after the
     * launch started: ColorOS starts blurring at once and is fully blurred ~40 ms in.
     */
    fun openHomeBlur(ms: Long): Float {
        val k = (ms / 110f).coerceIn(0f, 1f)
        return k * (2f - k)
    }
    /** Its radius on a 1080 px wide screen (ColorOS open_notes: a ~40-60 px look). */
    const val OPEN_HOME_BLUR_PX = 42f

    /**
     * Swipe-up drag: Pixel's progress (0 = full screen, 1 = the recents card, ~[DRAG_CARD_SCALE] wide, more = overdrag)
     * for [d] px of finger travel (2400 px tall screen), so the card's width follows ColorOS
     * (open_photos_slowclose): 1 - 0.55 (1 - e^(-d/500)).
     */
    fun dragShift(d: Float): Float {
        val scale = 1f - 0.55f * (1f - kotlin.math.exp(-d / 500f))
        // Measured on the 7a: the card is ~0.68 wide at progress 1 and ~0.45 at 2.17 (Pixel's overdrag).
        return if (scale >= DRAG_CARD_SCALE) (1f - scale) / (1f - DRAG_CARD_SCALE)
        else 1f + (DRAG_CARD_SCALE - scale) / (DRAG_CARD_SCALE - 0.45f) * 1.17f
    }
    private const val DRAG_CARD_SCALE = 0.68f

    /** Icon touch feedback (ColorOS): darken by this much while pressed, in / out durations. */
    const val PRESS_DARKEN = 0.35f
    const val PRESS_IN_MS = 40L
    const val PRESS_OUT_MS = 110L

    /** App open: home behind zooms IN slightly (ColorOS) instead of Pixel's zoom out. */
    const val OPEN_HOME_SCALE = 1.05f
    /**
     * Off: the icons zooming in while Pixel's wallpaper zooms out (depth) read as the wallpaper
     * snapping (owner, 7a, 2026-12-01). Stock home motion under the blur instead.
     */
    const val OPEN_HOME_ZOOM = true

    /** App close: height progress for size progress [p] (ColorOS crops the card squarer early). */
    fun closeHeight(p: Float): Float = 1f - Math.pow((1f - p).toDouble(), 1.6).toFloat()

    /**
     * App close: how far the app has turned into its icon tile at the home animation's progress [p]
     * (ColorOS notes_close: icon-tinted from ~0.45 of the screen wide, pure icon by ~0.3, then the
     * tile flies home; width runs linearly with p from the card to the ~0.15-wide icon).
     */
    fun closeIconIn(p: Float): Float {
        val k = ((p - 0.55f) / 0.25f).coerceIn(0f, 1f)
        return k * k * (3f - 2f * k)
    }

    /**
     * App close: the same for a card [w] of the screen's width (ColorOS notes_close: the app starts
     * turning into its icon tile at ~0.59 wide, pure tile by ~0.40). [start] is the card's width when
     * the close began: a slow drag lets go at ~0.5, so the fade then starts just below that.
     */
    fun closeIconInWidth(w: Float, start: Float = 1f): Float {
        val from = minOf(OppoMotion.CLOSE_FADE_FROM, start - 0.04f)
        val to = minOf(OppoMotion.CLOSE_FADE_TO, from - 0.12f).coerceAtLeast(0.24f)
        val k = ((from - w) / (from - to)).coerceIn(0f, 1f)
        return k * k * (3f - 2f * k)
    }

    /** App close: how far home has un-blurred when the card is [r] x its icon's width (clears from ~2.2x to ~1.15x). */
    fun closeBlurOut(r: Float): Float {
        val k = ((2.2f - r) / 1.05f).coerceIn(0f, 1f)
        return k * k * (3f - 2f * k)
    }

    /**
     * App close: how far home may un-blur when the tile's centre is [d] (fraction of the screen
     * height) from its slot: none while it is still travelling (a dock icon is a long way down).
     */
    fun closeBlurNear(d: Float): Float {
        val k = ((0.14f - d) / 0.11f).coerceIn(0f, 1f)
        return k * k * (3f - 2f * k)
    }

    /**
     * App close springs (x stock): measured on the 7a with the home held still, fast/fluid land at
     * ~1.1x the icon ~130 ms after release and settle by ~180 ms (ColorOS notes_close: ~125 / ~195 ms),
     * position and size arriving together (a dock icon no longer crawls the last stretch).
     */
    val CLOSE_POSITION_STIFFNESS get() = style.closePos
    val CLOSE_SIZE_STIFFNESS get() = style.closeSize
    val CLOSE_DAMPING get() = style.closeDamping
    /** Share of the swipe-up fling velocity the closing card keeps (the rest would fling it past its icon). */
    const val CLOSE_FLING_KEEP_X = 0.85f
    const val CLOSE_FLING_KEEP_Y = 0.6f
}

/**
 * A damped spring squeezed into the 0..1 progress of a fixed-length animation: [omega] is the
 * natural frequency in "per animation" units and [zeta] the damping ratio. It may overshoot 1
 * a little (zeta < 1) and always ends exactly at 1.
 */
class SpringCurve(private val omega: Float, private val zeta: Float) : Interpolator {
    override fun getInterpolation(t: Float): Float {
        if (t <= 0f) return 0f
        if (t >= 1f) return 1f
        val w = omega.toDouble(); val z = zeta.toDouble(); val x = t.toDouble()
        val v = if (z < 1) {
            val wd = w * sqrt(1 - z * z)
            1 - exp(-z * w * x) * (cos(wd * x) + (z * w / wd) * sin(wd * x))
        } else 1 - exp(-w * x) * (1 + w * x)
        // Blend the last 10 % so it lands exactly on 1 without a jump.
        val end = ((x - 0.9) / 0.1).coerceIn(0.0, 1.0)
        return (v * (1 - end) + end).toFloat()
    }
}

/**
 * A monotone curve through measured (ms, progress) points, as an Interpolator over [totalMs]
 * (Fritsch-Carlson cubic, so it never overshoots between points).
 */
class TableCurve(points: List<Pair<Float, Float>>, totalMs: Float) : Interpolator {
    private val x = points.map { it.first / totalMs }.toFloatArray()
    private val y = points.map { it.second }.toFloatArray()
    private val m = FloatArray(x.size)
    init {
        val n = x.size
        val d = FloatArray(n - 1) { (y[it + 1] - y[it]) / (x[it + 1] - x[it]) }
        m[0] = d[0]; m[n - 1] = d[n - 2]
        for (i in 1 until n - 1) m[i] = if (d[i - 1] * d[i] <= 0f) 0f else (d[i - 1] + d[i]) / 2f
        for (i in 0 until n - 1) {
            if (d[i] == 0f) { m[i] = 0f; m[i + 1] = 0f; continue }
            val a = m[i] / d[i]; val b = m[i + 1] / d[i]
            val s = a * a + b * b
            if (s > 9f) { val t = 3f / kotlin.math.sqrt(s); m[i] = t * a * d[i]; m[i + 1] = t * b * d[i] }
        }
    }
    override fun getInterpolation(t: Float): Float {
        if (t <= x[0]) return y[0]
        if (t >= x[x.size - 1]) return y[y.size - 1]
        var i = 0
        while (t > x[i + 1]) i++
        val h = x[i + 1] - x[i]; val u = (t - x[i]) / h
        val h00 = 2 * u * u * u - 3 * u * u + 1; val h10 = u * u * u - 2 * u * u + u
        val h01 = -2 * u * u * u + 3 * u * u; val h11 = u * u * u - u * u
        return h00 * y[i] + h10 * h * m[i] + h01 * y[i + 1] + h11 * h * m[i + 1]
    }
}

/**
 * ColorOS app motion measured frame by frame from reference/coloros/recordings/launcher/
 * open_notes_flick.mp4 (2026-12-01).
 */
object OppoMotion {
    /**
     * Open: icon -> full-screen progress (card width), ms from the icon starting to grow: a pop to
     * ~1.8x the icon in ~10 ms, a slow phase while the app fades in, a fast expansion, then the last
     * few percent (margins and corners) closing slowly.
     */
    const val OPEN_MS = 440f
    val open = TableCurve(listOf(0f to 0f, 10f to 0.20f, 28f to 0.29f, 45f to 0.36f, 77f to 0.47f, 108f to 0.71f,
        140f to 0.85f, 169f to 0.92f, 238f to 0.955f, 330f to 0.985f, 440f to 1f), OPEN_MS)

    /** Close: card width (fraction of the screen) over ms from the first movement. */
    const val CLOSE_MS = 240f
    private val closeW = listOf(0f to 0.96f, 10f to 0.90f, 20f to 0.82f, 30f to 0.74f, 45f to 0.66f, 64f to 0.59f,
        86f to 0.50f, 108f to 0.45f, 135f to 0.39f, 165f to 0.31f, 190f to 0.24f, 215f to 0.205f, 240f to 0.19f)
    /** Normalised close progress (0 = full screen, 1 = icon) over the 240 ms. */
    val close = TableCurve(closeW.map { it.first to (0.96f - it.second) / (0.96f - 0.19f) }, CLOSE_MS)

    /** Where on the close curve (0..1 of its time) a card [w] of the screen wide sits. */
    fun closeStartFor(w: Float): Float {
        if (w >= 0.96f) return 0f
        val p = (0.96f - w) / (0.96f - 0.19f)
        var lo = 0f; var hi = 1f
        repeat(20) { val mid = (lo + hi) / 2; if (close.getInterpolation(mid) < p) lo = mid else hi = mid }
        return lo
    }

    /** Close crossfade: app fully visible at 0.70 wide, pure icon tile by 0.46 (ColorOS +59..+138 ms). */
    const val CLOSE_FADE_FROM = 0.70f
    const val CLOSE_FADE_TO = 0.46f

    /** Drag: the card lags the finger with this time constant (a quick flick lets go of a big card). */
    const val DRAG_LAG_MS = 50f
}

/**
 * The owner's chosen app motion (2026-12-01): Ice Universe's own system animation (X post, left
 * phone), measured frame by frame from a screen recording of it (reference/app-motion-2026-12-01).
 *
 * Open: no icon tile. The app's own window comes straight out of the icon as a thin, tall stadium
 * pill (the whole window squeezed into it), whose height shoots up first while the width stays about
 * icon-wide; the width catches up by ~100 ms and from there the card grows evenly to full screen with
 * a gentle settle (~330 ms). Home behind blurs and zooms in a little.
 */
object PillMotion {
    const val OPEN_MS = 380L

    // Re-measured at full resolution from the pill's first frame (left phone, its icon 0.137 x 0.063 of
    // the screen): the pill is already ~1.45x the icon wide and 2.4x its height in that first frame, centred
    // on the icon; its centre heads for the screen's centre from the start (both axes together).
    // w .197 @0, .214 @16, .23 @32, .30 @48, .42 @78, .51 @96, .58 @113, .65 @130, .75 @179, .82 @212,
    // .90 @247, .97 @263, 1 @279; h .153, .245, .34, .42, .52, .60, .65, .70, .77, .84, .89, .96, 1;
    // centre progress .14, .27, .47, .57, .62, .71, .72, .76, .85, .90, .97, 1.
    private val T = floatArrayOf(0f, 16f, 32f, 48f, 63f, 78f, 96f, 113f, 135f, 179f, 212f, 247f, 263f, 279f)
    private val WS = floatArrayOf(0.197f, 0.214f, 0.23f, 0.30f, 0.36f, 0.42f, 0.51f, 0.58f, 0.66f, 0.75f, 0.82f, 0.90f, 0.97f, 1f)
    private val HS = floatArrayOf(0.153f, 0.245f, 0.34f, 0.42f, 0.47f, 0.52f, 0.60f, 0.65f, 0.70f, 0.77f, 0.84f, 0.89f, 0.96f, 1f)
    private val CS = floatArrayOf(0.14f, 0.27f, 0.47f, 0.57f, 0.60f, 0.63f, 0.70f, 0.73f, 0.77f, 0.85f, 0.90f, 0.97f, 0.99f, 1f)
    const val OPEN_SPAN_MS = 279f
    /** Measured on the 7a: the pill shows ~11 ms behind its clock after its first frame. */
    const val OPEN_LEAD_MS = 11f
    /** Open: pill width / height as fractions of the screen and its centre's progress icon -> screen centre. */
    val openW = TableCurve(T.indices.map { T[it] to WS[it] }, OPEN_SPAN_MS)
    val openH = TableCurve(T.indices.map { T[it] to HS[it] }, OPEN_SPAN_MS)
    val openC = TableCurve(T.indices.map { T[it] to CS[it] }, OPEN_SPAN_MS)
    /** After reaching full size the card keeps its round corners and lets them go softly (left phone ~+250..+360 ms). */
    const val CORNER_HOLD_MS = 265f
    const val CORNER_FADE_MS = 110f

    /** On-screen corner radius while the card is wider than a pill, as a fraction of the screen width. */
    const val CARD_RADIUS = 0.085f

    /** The icon itself fades out over the first ms of the open (the window shows from the start). */
    const val ICON_FADE_MS = 70f

    /** Home behind: zoom in a little as it blurs. */
    const val HOME_ZOOM = 1.05f

    /**
     * Close (after release, left phone): fast ease-out, 0.50 -> 0.26 wide in ~37 ms, 0.20 by ~71 ms,
     * icon by ~103 ms, landed ~120 ms. Size/position progress for [ms] after release.
     */
    // Left phone, after release (card 0.50 -> icon 0.13 wide): .40 @20, .33 @40, .25 @60, hovers ~.2
    // until @120, drops into the icon @140.
    const val CLOSE_MS = 215f
    private const val CLOSE_TABLE_MS = 150f
    /** Landing: the icon arrives ~[LAND_SCALE] x its slot and settles into it by [CLOSE_MS]. */
    fun landWidth(ms: Float, iconW: Float): Float {
        if (ms < 100f) return 0f
        val k = ((ms - 145f) / (CLOSE_MS - 145f)).coerceIn(0f, 1f)
        return iconW * (1f + (LAND_SCALE - 1f) * (1f - k * k * (3f - 2f * k)))
    }
    private val closeCurve = TableCurve(listOf(0f to 0f, 20f to 0.27f, 40f to 0.46f, 60f to 0.66f, 80f to 0.74f,
        100f to 0.82f, 120f to 0.90f, 140f to 0.985f, 150f to 1f), CLOSE_TABLE_MS)
    fun closeProgress(ms: Float): Float = closeCurve.getInterpolation((ms / CLOSE_TABLE_MS).coerceIn(0f, 1f))

    /**
     * Drag (finger down) and close: the card narrows faster than it shortens once it is under ~0.6 of
     * the screen wide, so it becomes a tall pill (left phone: 0.82x0.80 -> 0.65x0.60 -> 0.38x0.55).
     * Width factor for a card [f] of the screen wide.
     */
    fun narrow(@Suppress("UNUSED_PARAMETER") f: Float): Float = 1f

    /**
     * Drag (left phone, slow close at 5.0 s): the card gets SQUATTER as it shrinks (the app's content
     * squished vertically): 0.67 w x 0.53 h of the screen, 0.40 x 0.35. Height factor for a card [f] wide.
     */
    fun squat(f: Float): Float = 1f - 0.9f * f.coerceIn(0f, 1f) * (1f - f.coerceIn(0f, 1f))
    /**
     * Re-measured on the reference's flick (0.27-0.37 s, 2 % grid): while the finger is down the card keeps
     * the screen's shape (height / width 2.12-2.24 from 0.96 down to 0.49 wide); it only gets squatter
     * after release (the close curve's 2.15 -> 1.8).
     */
    fun dragAspect(screenW: Float, screenH: Float): Float = screenH / screenW

    /** Close: the card's height for width [w]: its release aspect [a0] until ~1.5x the icon, then the icon's. */
    fun closeHeightFrom(w: Float, a0: Float, iconW: Float, iconH: Float): Float {
        val k = ((w / iconW - 1f) / 0.5f).coerceIn(0f, 1f)
        val aIcon = iconH / iconW
        return w * (aIcon + (a0 - aIcon) * k)
    }

    /**
     * Icon squish (left phone): the home's icons are shoved away from the pill, strongest next to it
     * (the neighbour moves ~0.1 of the screen width), fading with distance (in pill half-sizes), and
     * squashed a little; they spring back as the pill covers or leaves them.
     */
    // Measured (left phone, the pill's right neighbour during the open): +0.02 of the screen at the pill's
    // first frame, +0.045 @16, +0.062 @32, ~+0.07 from ~78 ms on.
    const val PUSH = 0.075f
    const val PUSH_FALLOFF = 0.40f
    const val PUSH_SQUASH = 0.14f
    fun pushAt(gap: Float): Float = kotlin.math.exp(-gap.coerceAtLeast(0f) / PUSH_FALLOFF)

    /**
     * Close after release, one path for every release size (left phone, its tile 0.137 of the screen): the
     * slow close (5.18 s) and the flick (0.40 s) follow the same width-over-time curve once their sizes
     * match, so a close starts at the point [closeTau0] where the curve has the card's width.
     * Width (screen) .90 @0, .85 @18, .81 @34, .68 @51, .60 @68, .49 @84, .40 @101, .30 @118, .25 @135,
     * .215 @151, .205 @170 (the solid icon, a 1.7 tall stadium), then in tiles 1.5 -> 1.53 @+18 -> 1.46 @+53
     * -> 1.38 @+69 -> 1.33 @+99 -> 1.25 @+133 -> 1 @+165; height / width 2.15 -> ~1.8-1.9 -> 1.7 at the icon,
     * 1.4 @+35, 1.12 @+69, 1 by ~+125. Home stays blurred until ~+40 and is clear by ~+150.
     */
    private val WT = floatArrayOf(0f, 18f, 34f, 51f, 68f, 84f, 101f, 118f, 135f, 151f, 170f, 188f, 205f, 223f, 239f, 269f, 303f, 335f)
    private val WR = floatArrayOf(0.90f, 0.85f, 0.81f, 0.68f, 0.60f, 0.49f, 0.40f, 0.30f, 0.25f, 0.215f, 0.205f, 0.21f, 0.21f, 0.20f, 0.197f, 0.187f, 0.175f, 0.137f)
    private val wRef = TableCurve(WT.indices.map { WT[it] to WR[it] }, CLOSE_END_TAU)
    private val aRef = TableCurve(listOf(0f to 2.15f, 18f to 2.09f, 34f to 2.02f, 51f to 1.98f, 68f to 1.88f, 84f to 1.82f, 101f to 1.85f,
        118f to 1.88f, 135f to 1.8f, 151f to 1.72f, 170f to 1.7f, 188f to 1.58f, 205f to 1.4f, 223f to 1.25f, 239f to 1.12f, 269f to 1.04f, 295f to 1f, 335f to 1f), CLOSE_END_TAU)
    /** Centre progress (release point -> slot) along the same clock. */
    private val cRef = TableCurve(listOf(0f to 0f, 51f to 0.05f, 84f to 0.15f, 118f to 0.25f, 151f to 0.4f, 170f to 0.47f, 188f to 0.58f,
        205f to 0.68f, 239f to 0.76f, 269f to 0.83f, 303f to 0.93f, 335f to 1f), CLOSE_END_TAU)
    const val CLOSE_END_TAU = 335f
    const val CLOSE_ICON_TAU = 170f
    private fun tf(t: Float) = (t / CLOSE_END_TAU).coerceIn(0f, 1f)
    /** On-screen width (px) at [tau]: screen fractions mapped onto this screen while big, icon tiles when small. */
    fun closeWidth(tau: Float, screenW: Float, tile: Float): Float {
        val w = wRef.getInterpolation(tf(tau))
        val k = ((w - 0.25f) / 0.2f).coerceIn(0f, 1f).let { it * it * (3f - 2f * it) }
        val big = (0.042f + 0.958f * w) * screenW
        val small = tile * w / 0.137f
        return small + (big - small) * k
    }
    fun closeAspect(tau: Float): Float = aRef.getInterpolation(tf(tau))
    fun closeCentre(tau: Float): Float = cRef.getInterpolation(tf(tau))
    /** Where on the curve a card [w] px wide is. */
    fun closeTau0(w: Float, screenW: Float, tile: Float): Float {
        var t = 0f
        while (t < CLOSE_ICON_TAU - 30f && closeWidth(t, screenW, tile) > w) t += 1f
        return t
    }
    /** The app's content turns into its solid icon over 140..170. */
    fun closeIconK(tau: Float): Float { val k = ((tau - 140f) / 30f).coerceIn(0f, 1f); return k * k * (3f - 2f * k) }
    /** Home blur: full until ~210, clear by ~320. */
    fun closeBlurK(tau: Float): Float { val k = ((tau - 210f) / 110f).coerceIn(0f, 1f); return 1f - k * k * (3f - 2f * k) }
    /** The landing icon's tile: a light tint over the blurred home (this launcher's "clear" icons are glass). */
    const val ICON_TINT = 0.22f

    /** Close landing: the icon lands this big and settles to its slot over [LAND_MS]. */
    const val LAND_SCALE = 1.32f
    const val LAND_MS = 140L

    /** Frosted rim of the pill: width on screen and blur radius (px). */
    const val RIM_PX = 22f
    /** Its milky white (reference: a light band ~0.02 of the screen wide), per ring of two. */
    const val RIM_WHITE = 0.16f
    const val RIM_BLUR_PX = 22f

    /** Home behind: blur radius on a 1080 px screen (views), wallpaper blur, saturation boost. */
    const val HOME_BLUR_PX = 100f
    const val WALL_BLUR_PX = 95f
    const val HOME_SATURATION = 1.45f

    /** Close: the card keeps the screen's tall shape until ~1.5x the icon wide, then squashes onto the icon. */
    fun closeHeight(w: Float, screenW: Float, screenH: Float, iconW: Float, iconH: Float): Float {
        val k = ((w / iconW - 1f) / 0.5f).coerceIn(0f, 1f)
        val tall = w * screenH / screenW
        return iconH + (tall - iconH) * k
    }

    /** Close: the app shows until the card is ~1.45x its icon, then turns into the icon by ~1.08x. */
    fun closeIconIn(w: Float, iconW: Float): Float {
        val k = ((1.7f * iconW - w) / (0.4f * iconW)).coerceIn(0f, 1f)
        return k * k * (3f - 2f * k)
    }

    /** Close: on-screen corner radius for a card [w] x [h] px: a stadium when small, a rounded card when big. */
    fun closeRadius(w: Float, h: Float, screenW: Float): Float {
        // Big: a rounded card; under ~0.45 of the screen wide: a full stadium.
        val k = ((0.55f - w / screenW) / 0.15f).coerceIn(0f, 1f)
        return minOf(minOf(w, h) / 2f, 0.11f * screenW + (minOf(w, h) / 2f - 0.11f * screenW).coerceAtLeast(0f) * k)
    }

    /** Close: home stays blurred until the icon has landed (~100 ms), then clears over ~120 ms. */
    fun closeBlurHeld(ms: Float): Float {
        val k = ((ms - 100f) / 60f).coerceIn(0f, 1f)
        return 1f - k * k * (3f - 2f * k)
    }
}
