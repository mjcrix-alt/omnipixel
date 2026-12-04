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
        // r73 (Session 31, Life.softOpenBlur): Pixel's own launch blur waits until the app has covered most of the home (size 0.70 ->
        // 0.95): with it on from 0.50 the home was heavily blurred ~50 ms after the pill showed (ColorOS: still light there).
        val soft = Life.softOpenBlur()
        val k = ((openSize.getInterpolation(t) - (if (soft) 0.70f else 0.50f)) / (if (soft) 0.25f else 0.30f)).coerceIn(0f, 1f)
        k * k * (3f - 2f * k)
    }

    /**
     * App open: the home's own blur (launcher views, the flying icon stays sharp), [ms] after the
     * launch started: ColorOS starts blurring at once and is fully blurred ~40 ms in.
     */
    fun openHomeBlur(ms: Long): Float {
        if (r19Look) {
            // Smoothstep over 80 ms: the ease-out started at full speed (the blur popped on).
            val k = (ms / 80f).coerceIn(0f, 1f)
            return k * k * (3f - 2f * k)
        }
        if (oldOpenBlur) return OPEN_BLUR.getInterpolation((ms / OPEN_BLUR_MS).coerceIn(0f, 1f))
        if (Life.softOpenBlur()) return (Life.softBlurK() * OPEN_BLUR_SOFT.getInterpolation((ms / (OPEN_BLUR_SOFT_MS * Life.softBlurT())).coerceIn(0f, 1f))).coerceIn(0f, 1f)
        if (r43Open) return OPEN_BLUR2.getInterpolation((ms / OPEN_BLUR2_MS).coerceIn(0f, 1f))
        return OPEN_BLUR3.getInterpolation((ms / OPEN_BLUR2_MS).coerceIn(0f, 1f))
    }
    /**
     * r45 (Session 11, blursig with low-rms ROIs, s11/v0/po1 vs ICE 7.63-7.76 s): ICE's home is at sigma ~13 one frame before
     * its pill AND at the pill's first frame, then 16 @+16, 22 @+32, 30 @+48 ms; ours (OPEN_BLUR2) was 12 / 22.5 / 29 over the
     * two frames before our pill and the pill's first frame (our pill came 2 frames after the blur's start): the home was already
     * washed out when the pill appeared. A quick first step to ~13 then a gentle rise, so it doesn't matter whether the pill
     * comes 1 or 2 frames after the launch's first progress-0 frame. A/B: debug.omnipixel.motion=r43open.
     */
    @Volatile @JvmStatic var r43Open = false
    /**
     * r73 (Session 31, blur31.py, ColorOS open_notes_flick from its tile's first frame: home sigma 4 @0, 8 @16, 12 @36, 16 @48, 20 @63,
     * 30 @85 ms, no dim; open_dock_messages ~1-2 for 24 ms, 12 @37; r72 16 @12, 24 @22, 44 @44, 60+ @55): ColorOS's home stays lightly
     * blurred (icons readable) while its card grows and the blur builds steadily over ~150 ms. Times are from the pill's first frame
     * (shown ~a frame later). Life.softOpenBlur (sob / nosob); sbk<pct> scales it, sbt<pct> stretches its time.
     */
    private const val OPEN_BLUR_SOFT_MS = 220f
    private val OPEN_BLUR_SOFT = TableCurve(listOf(0f to 0f, 8f to 0.05f, 24f to 0.09f, 40f to 0.13f, 56f to 0.18f, 76f to 0.26f,
        100f to 0.38f, 130f to 0.58f, 165f to 0.82f, 220f to 1f), OPEN_BLUR_SOFT_MS)
    private const val OPEN_ZOOM_SOFT_MS = 300f
    private val OPEN_ZOOM_SOFT = TableCurve(listOf(0f to 0f, 30f to 0.03f, 100f to 0.15f, 150f to 0.36f, 200f to 0.7f, 250f to 0.93f, 300f to 1f), OPEN_ZOOM_SOFT_MS)
    private val OPEN_BLUR3 = TableCurve(listOf(0f to 0f, 8f to 0.19f, 26f to 0.23f, 42f to 0.29f, 58f to 0.36f, 74f to 0.45f, 100f to 0.56f,
        135f to 0.78f, 180f to 1f), OPEN_BLUR2_MS)
    /**
     * r39 (s10e/sbs_o_early.jpg, homezoom.py relative to each pill's first frame): the reference's home is at sigma 24 ~16 ms
     * after its pill shows, 42 @+88, 66 @+121; ours (r37, OPEN_BLUR) only at +53 / +120: ~33 ms behind (its table times run
     * from the launch's first progress-0 frame, and the blur shows ~2 frames after it is set). Zoom likewise. Shifted ~30 ms
     * earlier (ICE 1.02 @+16, 1.06 @+48, 1.10 @+104, 1.14 @+121). A/B: debug.omnipixel.motion=oldopenblur.
     * r41: traced (s10f/to1.log) the blur only starts ~11 ms before the pill (one progress-0 frame) and r39b's radius was still
     * 42 px at pill+33 (SF radius ~ 2 sigma: sigma ~21; ICE ~36 by then): steeper again (radius 48 @ pill+16, 84 @ +88, ~130
     * @ +121). Zoom back on OPEN_ZOOM (r39b's earlier zoom ran ahead of ICE's).
     */
    @Volatile @JvmStatic var oldOpenBlur = false
    private const val OPEN_BLUR2_MS = 180f
    private val OPEN_BLUR2 = TableCurve(listOf(0f to 0f, 12f to 0.18f, 28f to 0.34f, 60f to 0.48f, 100f to 0.64f, 135f to 0.88f, 180f to 1f), OPEN_BLUR2_MS)

    /**
     * r20 (Ice Universe's left phone, tools/homezoom.py on the open at 7.65 s): blur sigma (share of its full ~95 px) .12 @+34 ms,
     * .25 @+66, .43 @+120, .68 @+160, then on to full; r19's ramp was full by +88 ms and its full radius much lighter.
     */
    private const val OPEN_BLUR_MS = 270f
    private val OPEN_BLUR = TableCurve(listOf(0f to 0f, 34f to 0.12f, 66f to 0.25f, 120f to 0.43f, 160f to 0.68f, 210f to 0.88f, 270f to 1f), OPEN_BLUR_MS)
    /**
     * r20: the home behind an app is pushed back by zooming it IN about the centre (reference: 1.04 @+30 ms, 1.10 @+100, 1.14
     * @+150, ~1.3 by the end of the open; ~1.3 while a card is dragged; after a flick's release back out 1.30 -> 1.22 @+63 ->
     * 1.12 @+99 -> 1.06 @+130 -> 1.00 by ~+185). Pixel shrinks it a little instead (we had held it still). Share of [HOME_ZOOM].
     */
    const val HOME_ZOOM = 0.30f
    private const val OPEN_ZOOM_MS = 300f
    private val OPEN_ZOOM = TableCurve(listOf(0f to 0f, 30f to 0.13f, 100f to 0.33f, 150f to 0.47f, 200f to 0.75f, 250f to 0.93f, 300f to 1f), OPEN_ZOOM_MS)
    fun openHomeZoom(ms: Long): Float = if (Life.softOpenZoom()) OPEN_ZOOM_SOFT.getInterpolation((ms / (OPEN_ZOOM_SOFT_MS * Life.softBlurT())).coerceIn(0f, 1f))
        else OPEN_ZOOM.getInterpolation((ms / OPEN_ZOOM_MS).coerceIn(0f, 1f))
    private const val CLOSE_ZOOM_MS = 190f
    private val CLOSE_ZOOM = TableCurve(listOf(0f to 1f, 30f to 1f, 47f to 0.8f, 63f to 0.73f, 81f to 0.53f, 99f to 0.4f, 113f to 0.27f,
        130f to 0.2f, 148f to 0.07f, 170f to 0.015f, 190f to 0f), CLOSE_ZOOM_MS)
    /**
     * r22: the close's home blur and zoom keyed to the close curve's tau (the icon turns at ~170, lands ~350), not to ms after
     * release: r20/r21 cleared both ~40-60 ms before the icon turned (blur readable, zoom gone at tau ~200), the reference keeps
     * the home blurred and zoomed until its tile appears and clears it over the tile's landing (redicon.py 0.469 -> 0.648 s,
     * homezoom.py on the reference flick: zoom 1.18 @tau ~60, 1.10 @170, 1.06 @200, 1.02 @240-285, 1.00 @~300; blur heavy
     * until ~165, about half at ~190, faint by ~285, clear ~300-315). Shares of the full blur / of HOME_ZOOM.
     */
    private const val TAU_FADE_MS = 350f
    private val BLUR_TAU_R22 = TableCurve(listOf(0f to 1f, 160f to 1f, 175f to 0.75f, 190f to 0.52f, 210f to 0.34f, 235f to 0.22f,
        260f to 0.14f, 280f to 0.075f, 300f to 0.025f, 315f to 0f, 350f to 0f), TAU_FADE_MS)
    /**
     * r29: the last ~20 px went in ~35 ms (10.5 px @280, 3.5 @300, 0 @315): the 7a's dock went from soft to crisp in two frames
     * (docksharp 1.7 -> 4.7), a visible snap into focus at the end of every close; the reference's sharpness rises evenly to
     * the end. Perceived clarity ~exp(-r / 7 px) now rises ~evenly over 250..345.
     */
    private val BLUR_TAU = TableCurve(listOf(0f to 1f, 160f to 1f, 175f to 0.75f, 190f to 0.52f, 210f to 0.34f, 235f to 0.22f,
        260f to 0.13f, 280f to 0.08f, 300f to 0.045f, 320f to 0.02f, 340f to 0.006f, 350f to 0f), TAU_FADE_MS)
    /** A/B (debug.omnipixel.motion=oldblurtail): r22-r28's blur tail. */
    @Volatile @JvmStatic var oldBlurTail = false
    fun closeBlurTau(tau: Float): Float = if (!r43Close && !oldBlurTail) BLUR_TAU2.getInterpolation((tau / TAU2_MS).coerceIn(0f, 1f))
        else (if (oldBlurTail) BLUR_TAU_R22 else BLUR_TAU).getInterpolation((tau / TAU_FADE_MS).coerceIn(0f, 1f))
    private val ZOOM_TAU = TableCurve(listOf(0f to 0.67f, 60f to 0.64f, 100f to 0.55f, 135f to 0.45f, 170f to 0.33f, 200f to 0.2f,
        220f to 0.13f, 250f to 0.07f, 280f to 0.03f, 310f to 0f, 350f to 0f), TAU_FADE_MS)
    fun closeZoomTau(tau: Float): Float = if (!r43Close) ZOOM_TAU2.getInterpolation((tau / TAU2_MS).coerceIn(0f, 1f))
        else ZOOM_TAU.getInterpolation((tau / TAU_FADE_MS).coerceIn(0f, 1f))
    /**
     * r44 (Session 11): measured against Ice Universe with a flick whose card widths match the reference's (gest.py iflick),
     * aligned on the tile turn (ICE 0.483 s = our tau 176, traced s11/v0/tp1): blursig sigma 60+ until tau ~193, 49 @211,
     * 40 @228, 33 @246, 27 @262, 20 @276, 16 @294, 12 @310, 9.6 @328, 5 @341, ~1 @351 (sigma ~ 70 x share here). Ours (r43)
     * left full blur at tau ~160 and was at .34 by 210 (ICE ~.7): the home read clear ~40 ms early with a long faint tail.
     * Zoom (homezoom.py, ICE err ~10): 1.16 @144, 1.12 @162, 1.08 @176, 1.06 @193, 1.02 @211, 1.00 @~246; ours lagged ~40 ms
     * (still 1.06 at ~254); targets set ~18 ms earlier for the view zoom's frame of latency. A/B: debug.omnipixel.motion=r43close.
     */
    @Volatile @JvmStatic var r43Close = false
    private const val TAU2_MS = 370f
    private val BLUR_TAU2 = TableCurve(listOf(0f to 1f, 178f to 1f, 193f to 0.87f, 211f to 0.70f, 228f to 0.57f, 246f to 0.47f,
        262f to 0.38f, 276f to 0.29f, 294f to 0.22f, 310f to 0.165f, 328f to 0.12f, 341f to 0.07f, 352f to 0.03f, 362f to 0.008f, 370f to 0f), TAU2_MS)
    /**
     * r51 (Session 13): measured as PERCEIVED clarity (tools/detail.py: fine-detail / edge energy of the icon grid and clock at
     * phone viewing scale, as a share of the clear home), aligned on the tile turn. ICE rises evenly from the turn: .02 @+17,
     * .07 @+35, .15 @+52, .24 @+70, .38 @+86, .48 @+100, .66 @+118, .82 @+134, 1 @+152 (icon shapes a little ahead:
     * .07/.15/.27/.38/.53/.64/.78/.89/1). Ours (r50, a Gaussian radius fade) stayed at ~0 until +144 and snapped .24 -> .47 -> .94
     * in the last two frames (+177..+199): any radius over ~10 px hides the icons' detail, and SurfaceFlinger cross-fades the
     * last 10 px. blursig (a Gaussian fit) had called the two curves equal. ICE reads like a cross-fade: detail at every scale
     * comes back together. Now the blur layer draws a blur REGION whose alpha is [closeBlurA] (1 - ICE's clarity) over a
     * radius that eases from full to ~0.2 of it ([fadeRadius]). A/B: debug.omnipixel.motion=r50blur.
     */
    @Volatile @JvmStatic var r50Blur = false
    // (r51c: 24 ms earlier than the tile-relative ICE times: r51 read ~20 ms behind ICE (s13/r51/tf1), r51b (16 ms) ~8-10 ms behind, our tile shows
    // from tau ~165 and the cross-fade's first steps are hidden under the big radius.)
    private val BLUR_A3 = TableCurve(listOf(0f to 1f, 155f to 1f, 169f to 0.98f, 187f to 0.93f, 204f to 0.85f, 222f to 0.76f,
        238f to 0.62f, 252f to 0.52f, 270f to 0.34f, 286f to 0.18f, 296f to 0.08f, 304f to 0.02f, 310f to 0f, 370f to 0f), TAU2_MS)
    /** Blur opacity (1 = the full wash, 0 = the sharp home) of the close's home at [tau]. */
    fun closeBlurA(tau: Float): Float = (if (Life.earlyClear()) BLUR_A_EARLY else BLUR_A3).getInterpolation((tau / TAU2_MS).coerceIn(0f, 1f))
    /**
     * r74 (Session 32, ColorOS open_notes_flick frame by frame, s32/m/close_clear_md.jpg): ColorOS's home starts to clear ~+150-165 ms
     * after the card leaves full screen and is sharp by ~+300; r73 (BLUR_A3) stayed fully washed to ~+200 and cleared over ~+200..265.
     * The same end (tau 310), the cross-fade starting at the cFade threshold (tau 150) and running evenly. Life.P.earlyClear; ecl / noecl.
     */
    private val BLUR_A_EARLY = TableCurve(listOf(0f to 1f, 150f to 1f, 162f to 0.96f, 176f to 0.88f, 192f to 0.77f, 208f to 0.65f,
        224f to 0.53f, 240f to 0.42f, 256f to 0.31f, 272f to 0.2f, 288f to 0.1f, 300f to 0.04f, 310f to 0f, 370f to 0f), TAU2_MS)
    private val FADE_R = TableCurve(listOf(0f to 0.2f, 0.18f to 0.22f, 0.34f to 0.24f, 0.52f to 0.26f, 0.62f to 0.31f, 0.76f to 0.37f,
        0.85f to 0.43f, 0.93f to 0.57f, 0.98f to 0.71f, 1f to 1f), 1f)
    /** The radius (share of the full) drawn under a blur opacity [a] (ICE: icon shapes come back a little ahead of the detail). */
    fun fadeRadius(a: Float): Float = FADE_R.getInterpolation(a.coerceIn(0f, 1f))
    private val ZOOM_TAU2 = TableCurve(listOf(0f to 0.67f, 60f to 0.64f, 100f to 0.6f, 126f to 0.53f, 144f to 0.42f, 158f to 0.31f,
        175f to 0.2f, 193f to 0.1f, 210f to 0.045f, 228f to 0.015f, 245f to 0f, 370f to 0f), TAU2_MS)
    /**
     * r22: zoom share while a card is dragged, for a card [f] of the screen wide (reference flick 0.268-0.333 s: 1.36 at full
     * screen, 1.30 @.93, 1.22 @.88, 1.20 @.85, 1.18 @.80): full just off full screen, settling to ~.65 of it under ~.85.
     */
    fun dragZoom(f: Float): Float {
        val inK = ((1f - f) / 0.06f).coerceIn(0f, 1f).let { it * it * (3f - 2f * it) }
        val settle = ((f - 0.82f) / 0.12f).coerceIn(0f, 1f).let { it * it * (3f - 2f * it) }
        return inK * (0.65f + 0.35f * settle)
    }

    /** Share of the home's zoom left [elMs] after a close's release. */
    fun closeHomeZoom(elMs: Float): Float = CLOSE_ZOOM.getInterpolation((elMs / CLOSE_ZOOM_MS).coerceIn(0f, 1f))
    /** A/B (debug.omnipixel.motion=r19look): r19's blur strength / curves, no home zoom, the pale glass landing face. */
    @Volatile @JvmStatic var r19Look = false
    /** Its radius on a 1080 px wide screen (ColorOS open_notes: a ~40-60 px look). */
    const val OPEN_HOME_BLUR_PX = 42f
    /**
     * The home blur layer's full radius (open, drag, close; 1080 px screen). r15: 42 cleared ~20-40 ms ahead of the
     * reference in absolute blur (blursig: ours sigma 14 / 9.5 / 6 at +167 / +190 / +212 ms after release, reference
     * 22 / 16 / 13) although the share-of-full curve matched; the reference's full blur is heavier (sigma >= 60).
     */
    // r20: 140 (sigma ~95 on 1080 px: the reference's home is a featureless colour wash while an app is up; 64 gave sigma ~42).
    val HOME_BLUR_LAYER_PX get() = if (r19Look) 64f else 140f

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
    /** r29: the drag card follows the finger's shift critically damped with this time constant (ramp lag = 2x). */
    // (s8c, uinput flicks, width from leaving full size to .26: 30 ms .98 .92 .84 .76 .68 .59 .49 .39 .32 .27 per 17 ms, 45 ms
    // .98 .94 .87 .79 .70 .60 .51 .42 .35 .30; reference .97 .93 .88 .78 .72 .60 .52 .42 .33 .27: between the two.)
    const val DRAG_FOLLOW_MS = 40f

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
    /** Smooth minimum / maximum (quadratic blend over [k]): no kink where the two cross. */
    fun softMin(a: Float, b: Float, k: Float): Float {
        val h = (0.5f + 0.5f * (b - a) / k).coerceIn(0f, 1f)
        return b + (a - b) * h - k * h * (1f - h)
    }
    fun softMax(a: Float, b: Float, k: Float): Float = -softMin(-a, -b, k)

    /**
     * r62 (Session 20): how the app's window fills the pill. Ice Universe never squeezes the app: its content keeps its aspect
     * and is LARGER than the pill, which is a window onto it (s20/ice/ice_grid.jpg: the open's first pill shows a patch of the
     * photo grid at ~0.5 scale through a 0.19 x 0.16 hole; the photo columns measure ~0.67-0.75 scale while the pill is 0.43-0.64
     * wide; the close, s20/ice/ice_close_z.jpg, crops its feed the same way, text cut at the pill's edges). Ours squeezed the whole
     * window into the pill (non-uniform scale): a miniature of the app, which read as "turns into a pill too early" / rigid.
     * Now: uniform scale s = cover + [contentA] (1 - cover) (cover = max(w/W, h/H)), cropped to the pill; the crop sits in the
     * content where the pill sits on the screen (a pill at the icon shows the content under the icon, centred at mid-screen),
     * so every frame is a function of the pill's rect alone (continuous across open / gap / drag / close hand-offs) and full
     * screen is the identity. A/B: debug.omnipixel.motion=squeeze (old), ca<pct> = [contentA] x 100 (default 25).
     */
    @Volatile @JvmStatic var squeeze = false
    @Volatile @JvmStatic var contentA = 0.25f
    fun setContentFlags(s: Set<String>) {
        squeeze = "squeeze" in s
        contentA = s.firstOrNull { it.startsWith("ca") }?.drop(2)?.toFloatOrNull()?.let { it / 100f }?.coerceIn(0f, 0.9f) ?: 0.25f
        r64Open = "r64open" in s; r64Size = "r64size" in s; r64Land = "r64land" in s
        openLead = s.firstOrNull { it.startsWith("lead") }?.drop(4)?.toFloatOrNull()?.let { it / 100f }?.coerceIn(0f, 0.8f) ?: OPEN_LEAD_DEFAULT
        openSqueeze = "opensq" in s
    }
    /** Layer transform for a pill [w] x [h] centred at ([cx], [cy]) (screen px) of a window [W] x [H]; [r] divides a screen radius. */
    class WinXf(val m: android.graphics.Matrix, val crop: android.graphics.Rect, val sx: Float, val sy: Float, val r: Float)
    fun winXf(w: Float, h: Float, cx: Float, cy: Float, W: Float, H: Float, a: Float = contentA, sq: Boolean = squeeze): WinXf {
        val m = android.graphics.Matrix()
        if (sq || W <= 1f || H <= 1f) {
            val sx = w / W; val sy = h / H
            m.setScale(sx, sy); m.postTranslate(cx - w / 2f, cy - h / 2f)
            return WinXf(m, android.graphics.Rect(0, 0, W.toInt(), H.toInt()), sx, sy, sx)
        }
        val cover = maxOf(w / W, h / H).coerceAtMost(1f)
        val s = (cover + a * (1f - cover)).coerceAtLeast(0.001f)
        val cw = (w / s).coerceAtMost(W); val ch = (h / s).coerceAtMost(H)
        val fx = if (W - w > 1f) ((cx - w / 2f) / (W - w)).coerceIn(0f, 1f) else 0.5f
        val fy = if (H - h > 1f) ((cy - h / 2f) / (H - h)).coerceIn(0f, 1f) else 0.5f
        val cl = Math.round((W - cw) * fx); val ct = Math.round((H - ch) * fy)
        m.setScale(s, s); m.postTranslate(cx - w / 2f - cl * s, cy - h / 2f - ct * s)
        val crop = android.graphics.Rect(cl, ct, (cl + Math.round(cw)).coerceAtMost(W.toInt()), (ct + Math.round(ch)).coerceAtMost(H.toInt()))
        return WinXf(m, crop, s, s, s)
    }

    const val OPEN_MS = 380L

    // Re-measured at full resolution from the pill's first frame (left phone, its icon 0.137 x 0.063 of
    // the screen): the pill is already ~1.45x the icon wide and 2.4x its height in that first frame, centred
    // on the icon; its centre heads for the screen's centre from the start (both axes together).
    // w .197 @0, .214 @16, .23 @32, .30 @48, .42 @78, .51 @96, .58 @113, .65 @130, .75 @179, .82 @212,
    // .90 @247, .97 @263, 1 @279; h .153, .245, .34, .42, .52, .60, .65, .70, .77, .84, .89, .96, 1;
    // centre progress .14, .27, .47, .57, .62, .71, .72, .76, .85, .90, .97, 1.
    // Fitted with a smoothing spline (third-difference penalty) through those points, ending at 1 with zero
    // velocity and acceleration at 340 ms: the raw table kinked at every knot and copied the
    // measurement noise (velocity bumps, then a hard stop at 279 ms), which read as rigid.
    // Sampled every 4 ms (scratchpad fl/gen.py).
    private val OW = floatArrayOf(0.1970f, 0.1986f, 0.2014f, 0.2055f, 0.2108f, 0.2174f, 0.2253f, 0.2344f, 0.2446f, 0.2560f, 0.2685f, 0.2820f, 0.2964f, 0.3117f, 0.3277f, 0.3444f, 0.3616f, 0.3793f, 0.3974f, 0.4156f, 0.4341f, 0.4525f, 0.4709f, 0.4890f, 0.5070f, 0.5245f, 0.5416f, 0.5582f, 0.5742f, 0.5896f, 0.6043f, 0.6183f, 0.6316f, 0.6442f, 0.6561f, 0.6674f, 0.6780f, 0.6880f, 0.6975f, 0.7065f, 0.7151f, 0.7235f, 0.7316f, 0.7396f, 0.7475f, 0.7554f, 0.7634f, 0.7715f, 0.7798f, 0.7883f, 0.7971f, 0.8062f, 0.8156f, 0.8253f, 0.8352f, 0.8455f, 0.8559f, 0.8666f, 0.8773f, 0.8881f, 0.8989f, 0.9095f, 0.9199f, 0.9300f, 0.9396f, 0.9487f, 0.9572f, 0.9649f, 0.9718f, 0.9780f, 0.9832f, 0.9877f, 0.9913f, 0.9942f, 0.9964f, 0.9980f, 0.9991f, 0.9998f, 1.0000f, 1.0000f, 1.0000f, 1.0000f, 1.0000f, 1.0000f, 1.0000f, 1.0000f)
    private val OH = floatArrayOf(0.1530f, 0.1780f, 0.2024f, 0.2261f, 0.2493f, 0.2717f, 0.2936f, 0.3148f, 0.3353f, 0.3553f, 0.3746f, 0.3934f, 0.4115f, 0.4292f, 0.4463f, 0.4629f, 0.4792f, 0.4950f, 0.5104f, 0.5254f, 0.5401f, 0.5544f, 0.5683f, 0.5818f, 0.5949f, 0.6075f, 0.6197f, 0.6314f, 0.6426f, 0.6533f, 0.6635f, 0.6732f, 0.6824f, 0.6912f, 0.6995f, 0.7075f, 0.7151f, 0.7224f, 0.7294f, 0.7363f, 0.7430f, 0.7495f, 0.7561f, 0.7626f, 0.7692f, 0.7758f, 0.7826f, 0.7896f, 0.7967f, 0.8040f, 0.8116f, 0.8193f, 0.8273f, 0.8355f, 0.8440f, 0.8526f, 0.8615f, 0.8705f, 0.8797f, 0.8891f, 0.8984f, 0.9078f, 0.9172f, 0.9264f, 0.9353f, 0.9439f, 0.9521f, 0.9597f, 0.9667f, 0.9730f, 0.9786f, 0.9835f, 0.9876f, 0.9910f, 0.9937f, 0.9958f, 0.9973f, 0.9985f, 0.9992f, 0.9997f, 0.9999f, 1.0000f, 1.0000f, 1.0000f, 1.0000f, 1.0000f)
    private val OC = floatArrayOf(0.1400f, 0.1853f, 0.2284f, 0.2695f, 0.3085f, 0.3453f, 0.3800f, 0.4125f, 0.4429f, 0.4710f, 0.4970f, 0.5208f, 0.5426f, 0.5624f, 0.5804f, 0.5968f, 0.6116f, 0.6251f, 0.6375f, 0.6489f, 0.6595f, 0.6694f, 0.6787f, 0.6875f, 0.6960f, 0.7041f, 0.7119f, 0.7196f, 0.7271f, 0.7344f, 0.7416f, 0.7488f, 0.7559f, 0.7630f, 0.7700f, 0.7771f, 0.7841f, 0.7912f, 0.7982f, 0.8053f, 0.8124f, 0.8196f, 0.8267f, 0.8340f, 0.8412f, 0.8485f, 0.8558f, 0.8632f, 0.8706f, 0.8780f, 0.8855f, 0.8930f, 0.9005f, 0.9080f, 0.9155f, 0.9229f, 0.9301f, 0.9372f, 0.9441f, 0.9508f, 0.9571f, 0.9631f, 0.9687f, 0.9739f, 0.9786f, 0.9829f, 0.9866f, 0.9899f, 0.9927f, 0.9950f, 0.9968f, 0.9983f, 0.9994f, 1.0000f, 1.0000f, 1.0000f, 1.0000f, 1.0000f, 1.0000f, 1.0000f, 1.0000f, 1.0000f, 1.0000f, 1.0000f, 1.0000f, 1.0000f)
    const val OPEN_SPAN_MS = 340f
    /** Measured on the 7a: the pill shows ~11 ms behind its clock after its first frame. */
    const val OPEN_LEAD_MS = 11f
    /** Open: pill width / height (screen fractions) and centre progress (icon -> screen centre) [ms] after its first frame. */
    fun openW(ms: Float) = if (r50Open) dense(OW, openWarp(ms)) else OW0 + (1f - OW0) * (openSpring(tailWarp(ms), tauW(), v0W()) + overshoot(ms))
    fun openH(ms: Float) = if (r50Open) dense(OH, openWarp(ms)) else OH0 + (1f - OH0) * (openSpring(tailWarp(ms), OPEN_TAU_H, OPEN_V0_H) + overshoot(ms))
    fun openC(ms: Float) = if (r50Open) dense(OC, openWarp(ms))
        else if (r64Open || openLead <= 0f) OC0 + (1f - OC0) * openSpring(tailWarp(ms), tauW(), v0W())
        else OC0 + (1f - OC0) * openSpring(tailWarp(ms), tauW() * (1f - openLead), maxOf(openLead, v0W()))
    /**
     * r65e (owner: "just doesnt feel natural or fluid"; ColorOS open, reference/coloros/notes/launcher.md 1a: the icon pops and
     * travels at once, ~75 % of its size by +140 ms, then a long critically damped tail). r54's width spring started from rest
     * (tau 65): .17 @48, .64 @140, a slow first ~50 ms. Now tau 52 launched at 0.4 x its natural speed: .36 @48, ~.80 @140; the
     * same soft tail. A/B: debug.omnipixel.motion=r64size.
     */
    @Volatile @JvmStatic var r64Size = false
    private fun tauW() = if (r64Size) OPEN_TAU_W else 52f
    private fun v0W() = if (r64Size) 0f else 0.4f
    /**
     * r65 (Session 23, owner on r54-r64: "its like the icon expands to fill the whole screen instead of flying out and then
     * filling the screen"). With width and centre on one spring the rect grew about a fixed point near the icon (a homothety):
     * it expanded in place. Before r54 the centre raced ahead and then crawled while the card grew (two stages). Now the centre
     * has its own critically damped spring, [openLead] faster than the size's (tau 65 (1 - lead) ms) and launched at lead x its
     * natural speed, so the pill moves fast off the icon as a small card and its centre's speed falls away smoothly while the
     * size keeps growing: one arc, velocity-continuous, no stop-and-grow (AOSP does the same with per-axis springs, the
     * position stiffer than the scale). Ends at OPEN_SPAN_MS / the soft tail like the size.
     * A/B: debug.omnipixel.motion=r64open (r54-style shared spring), lead<pct> (default 40; lead0 = r64open).
     */
    @Volatile @JvmStatic var r64Open = false
    const val OPEN_LEAD_DEFAULT = 0.40f
    @Volatile @JvmStatic var openLead = OPEN_LEAD_DEFAULT
    /** r65 experiment: the open shows the whole window squeezed into the pill (as before r62), crop elsewhere. A/B: opensq. */
    @Volatile @JvmStatic var openSqueeze = false
    /**
     * r57 (Session 16) feel experiments for the "rigid" open, A/B via debug.omnipixel.motion:
     * - DEFAULT since r57 (A/B r56tail = the old 340 ms arrival), ICE's long arrival: Ice Universe's app content, measured relative to its final frame (s16/cfit.py on 7.93-8.12 s,
     *   from its first pill frame 7.682), is .94 wide @+264, .954 @+296, .964 @+313, .972 @+329, .98 @+346, .99 @+400, 1.0 @+432:
     *   the last ~6% takes ~170 ms. Ours (r56, s15/v2/pnew_o1): .948 @+245, .972 @+268, .99 @+289, 1.0 @+323: ~80 ms, i.e. it
     *   arrives and stops. With soft the open's clock runs at half speed from ~+200 ms (eased in over 170..230, back to full over
     *   330..400): .94 @+264, .955 @+296, .964 @+313, .972 @+329, .997 @+400, ends at ~+423. ICE's card corner (s16/ice_corner.jpg)
     *   reaches the screen corner at ~+310-320 the same slow way.
     * - os<permille> (experiment, not ICE: its content approaches 1.0 from below): the size runs 1.18x faster and gets one
     *   smooth bump of about that many thousandths past full size (os10 ~ 1%), peaking ~+300 ms, settled by +400 (no wobble).
     */
    @Volatile @JvmStatic var overshootK = 0f
    @Volatile @JvmStatic var softTail = true
    /** The open's last moment (ms after its first frame): OPEN_SPAN_MS, or later with [softTail] / an overshoot. */
    val openEndMs: Float get() = if (r50Open) OPEN_SPAN_MS else if (overshootK > 0f) 400f else if (softTail) 422.5f else OPEN_SPAN_MS
    /** Integral of a smoothstep ramp from 0 to [x] (x in ramp lengths), continued linearly past the ramp. */
    private fun rampInt(x: Float): Float = if (x <= 0f) 0f else if (x < 1f) x * x * x - x * x * x * x / 2f else 0.5f + (x - 1f)
    private fun tailWarp(ms: Float): Float {
        if (overshootK > 0f) return ms * 1.18f
        if (!softTail) return ms
        return ms - 0.5f * 60f * rampInt((ms - 170f) / 60f) + 0.5f * 70f * rampInt((ms - 330f) / 70f)
    }
    /** A smooth bump (zero at +200 ms and at the end, peak half way: ~+300 ms) on top of the faster base: past full size. */
    private fun overshoot(ms: Float): Float {
        if (overshootK <= 0f) return 0f
        val end = openEndMs
        val x = ((ms - 200f) / (end - 200f)).coerceIn(0f, 1f)
        return overshootK * 16f * x * x * (1f - x) * (1f - x)
    }
    /**
     * r54 (Session 13, owner: "it expands in two stages... moves out of the icon and then changes path to fill the display; not
     * smooth and not dynamic"). Traced (s13/open/o_ph1): the centre (OC) had done ~60% of its way by +67 ms while the width had
     * done ~26%, then crawled ~6 px/frame while the card grew: the pill left the icon first, then grew in place. And the width's
     * speed fell to ~26 px/frame at +156 and rose again to ~35 at +222 (OW's second hump plus openWarp's speed-up), then stopped
     * within 3 frames: a second push and a hard stop.
     * Now critically damped springs: width and centre on ONE progress (so the path is a straight line from the icon to the
     * screen centre, no bend), height on its own a little ahead (Ice Universe's pill is tall early), both ending at
     * OPEN_SPAN_MS with zero speed. Width progress .03 @16, .18 @48, .45 @96, .62 @130, .79 @179, .92 @247 (Ice Universe,
     * s13/open/ice_open_grid.jpg: .02/.13/.39/.56/.69/.88); height .11/.32/.57/.71/.83/.94 (ICE .11/.31/.53/.65/.73/.87).
     * A/B: debug.omnipixel.motion=r50open.
     */
    @Volatile @JvmStatic var r50Open = false
    private const val OW0 = 0.197f
    private const val OH0 = 0.153f
    private const val OC0 = 0.04f
    private const val OPEN_TAU_W = 65f
    private const val OPEN_TAU_H = 75f
    /** The height's launch speed, as a share of 1/tau (0 = from rest). */
    private const val OPEN_V0_H = 0.5f
    private fun springRaw(t: Float, tau: Float, v0: Float): Float = 1f - (1f + (1f - v0) * t / tau) * kotlin.math.exp(-t / tau)
    private fun springVel(t: Float, tau: Float, v0: Float): Float =
        kotlin.math.exp(-t / tau) / tau * (1f + (1f - v0) * t / tau - (1f - v0))
    /** 0..1 over [OPEN_SPAN_MS]: velocity-continuous, single speed peak, exactly 1 with zero speed at the end. */
    fun openSpring(ms: Float, tau: Float, v0: Float): Float {
        val T = OPEN_SPAN_MS
        val u = (ms / T).coerceIn(0f, 1f)
        val rest = 1f - springRaw(T, tau, v0); val vT = springVel(T, tau, v0) * T
        // close the small remaining gap (smoothstep) and cancel the end speed (u^2 (u - 1) has slope 1 at u = 1)
        return (springRaw(u * T, tau, v0) + rest * u * u * (3f - 2f * u) - vT * u * u * (u - 1f)).coerceIn(0f, 1f)
    }
    /** The open's size progress (width) at [ms]: the corners let go over its last stretch (r54). */
    fun openProgress(ms: Float): Float = if (r50Open) ((dense(OW, openWarp(ms)) - 0.197f) / 0.803f).coerceIn(0f, 1f) else openSpring(tailWarp(ms), tauW(), v0W())
    /**
     * r22 side-by-side (s6c/sbs_oa/ob.jpg, aligned on the pill's first frame): the reference is ~.93 wide by ~+200 and full,
     * square, by ~+255; ours crept from ~.85 @+204 to full ~+290 with round corners until ~+395 (it read as hovering near full
     * size). r23: the tables' clock speeds up to 1.18x, eased in over 120..180 ms (a step in speed showed as a second push).
     * s6d/sbs_ob.jpg (1.25x, stepped): .77 @+153 like the reference, full ~20-30 ms before it. A/B: debug.omnipixel.motion=oldtail.
     */
    @Volatile @JvmStatic var oldTail = false
    private fun openWarp(ms: Float): Float {
        if (oldTail || ms <= 120f) return ms
        val x = ((ms - 120f) / 60f).coerceAtMost(1f)
        // speed-up eased in: the integral of a smoothstep (x^3 - x^4/2) over the 60 ms ramp, then the full 0.18
        // r47 (s11/v46/sbs_o1.jpg vs ICE, aligned on the pill's first frame): ours reached full ~15 ms before ICE and squared its
        // corners ~35 ms before it (ICE: .97 @+214, corners round until ~+240, square ~+255): 1.10x, corners held 20 ms longer.
        // A/B: r43open.
        val k = if (Motion.r43Open) 0.18f else 0.10f
        return ms + k * 60f * (x * x * x - x * x * x * x / 2f) + k * (ms - 180f).coerceAtLeast(0f)
    }
    /** Linear lookup in a table sampled every 4 ms. */
    fun dense(v: FloatArray, ms: Float): Float {
        val x = (ms / 4f).coerceIn(0f, (v.size - 1).toFloat())
        val i = x.toInt().coerceAtMost(v.size - 2)
        return v[i] + (v[i + 1] - v[i]) * (x - i)
    }
    /** After reaching full size the card keeps its round corners and lets them go softly (left phone ~+250..+360 ms). */
    val CORNER_HOLD_MS get() = if (oldTail) 285f else if (Motion.r43Open) 235f else 255f
    val CORNER_FADE_MS get() = if (oldTail) 110f else if (Motion.r43Open) 70f else 80f

    /** On-screen corner radius while the card is wider than a pill, as a fraction of the screen width. */
    const val CARD_RADIUS = 0.085f

    /**
     * r56 (Session 15, owner: the open "turns into a pill too early"). Measured on Ice Universe's open at full resolution
     * (s15/ice_pz*.jpg, from the pill's first frame; fractions of the screen width): corner radius .074 (w .194, radius / short
     * side .38: a rounded tall icon), .10 @+17 (.47), .115 @+33 (.50: the only full-stadium moment), then the corners square up
     * as it bursts wide: .065 @+50 (w .32, .20), .057 @+66 (w .44, .13), ~.055 from ~+100 to the end. Ours (CARD_RADIUS .085
     * under a stadium cap) never reached the stadium early and stayed a rounded capsule much longer (.27 @+50, .21 @+66, .15
     * @+100): it read as a pill through most of the open. Radius = min(q(el) w, rc(el)): q = the radius / width ratio (.38 ->
     * .50 over the first 30 ms), rc = ICE's time course. A/B: debug.omnipixel.motion=r55shape.
     */
    @Volatile @JvmStatic var r55Shape = false
    private val OPEN_RC = floatArrayOf(0f, 0.20f, 33f, 0.125f, 50f, 0.066f, 66f, 0.057f, 100f, 0.055f)
    /** Open corner radius (screen width fractions) for a pill [w] wide (fraction) at [el] ms after its first frame. */
    fun openCorner(w: Float, el: Float): Float {
        val q = 0.38f + 0.12f * smooth((el / 30f).coerceIn(0f, 1f))
        var rc = OPEN_RC[OPEN_RC.size - 1]
        var i = 0
        while (i + 3 < OPEN_RC.size) {
            if (el <= OPEN_RC[i + 2]) { val f = ((el - OPEN_RC[i]) / (OPEN_RC[i + 2] - OPEN_RC[i])).coerceIn(0f, 1f); rc = OPEN_RC[i + 1] + (OPEN_RC[i + 3] - OPEN_RC[i + 1]) * smooth(f); break }
            i += 2
        }
        return softMin(q * w, rc, 0.008f)
    }
    private fun smooth(x: Float) = x * x * (3f - 2f * x)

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
    // Smoothing-spline fits of those points (end at the slot with zero velocity at 350): every frame's
    // step now changes smoothly, with a soft settle instead of a hard stop. Width in screen fractions.
    private val CW = floatArrayOf(0.9000f, 0.8919f, 0.8824f, 0.8715f, 0.8591f, 0.8454f, 0.8302f, 0.8138f, 0.7960f, 0.7770f, 0.7568f, 0.7355f, 0.7134f, 0.6904f, 0.6667f, 0.6424f, 0.6177f, 0.5928f, 0.5676f, 0.5424f, 0.5174f, 0.4926f, 0.4682f, 0.4444f, 0.4212f, 0.3989f, 0.3774f, 0.3570f, 0.3377f, 0.3196f, 0.3029f, 0.2875f, 0.2735f, 0.2609f, 0.2497f, 0.2399f, 0.2314f, 0.2242f, 0.2183f, 0.2134f, 0.2097f, 0.2068f, 0.2048f, 0.2034f, 0.2026f, 0.2023f, 0.2023f, 0.2023f, 0.2023f, 0.2023f, 0.2023f, 0.2023f, 0.2023f, 0.2023f, 0.2023f, 0.2023f, 0.2023f, 0.2023f, 0.2019f, 0.2006f, 0.1991f, 0.1973f, 0.1953f, 0.1931f, 0.1907f, 0.1881f, 0.1854f, 0.1826f, 0.1796f, 0.1766f, 0.1736f, 0.1706f, 0.1675f, 0.1645f, 0.1616f, 0.1587f, 0.1560f, 0.1534f, 0.1509f, 0.1487f, 0.1466f, 0.1447f, 0.1431f, 0.1416f, 0.1404f, 0.1394f, 0.1385f, 0.1379f, 0.1375f, 0.1372f, 0.1371f, 0.1370f, 0.1370f)
    /**
     * r51 (Session 13): the tile hovers big while the home clears, then drops into its slot. ICE's tile (redicon.py, its slot
     * 0.137 wide) is 1.43x the zoomed slot at the turn, 1.40 @+52, 1.37 @+100, 1.29 @+134, 1.23 @+152, still 1.2 @+165 over a clear
     * home; ours (CW) shrank from +52 and was 1.09x @+134, 1.0 by ~+165, i.e. at slot size while the home was still blurred. Now
     * (our Phone/Play Store slot) 1.35x until tau ~250, 1.29 @300, 1.23 @320, 1.13 @340, 1.03 @360, in the slot at ~370.
     * r54: no dead stop in the hover (the width's speed fell to zero at tau ~176 and picked up again ~70 ms later, a second
     * push): it keeps shrinking slowly, 1.35x @200, 1.33 @240, 1.30 @270, 1.25 @300, 1.17 @325, 1.12 @345, settling into the slot
     * over 345..384 (its speed eases out instead of stopping dead).
     * A/B: debug.omnipixel.motion=r50land.
     */
    @Volatile @JvmStatic var r50Land = false
    /**
     * r65f (owner: "doesnt feel natural or fluid"; traced s23/tl/e_med: the tile slowed to ~1 px a frame at tau ~165, hovered ~60 ms,
     * then shrank again at up to 9 px a frame into the slot: a stop and a second push). ColorOS lands ~1.1x and eases to 1.0 in
     * ~40 ms; now from tau 152 the width runs on as one critically damped approach (T 28) from CW2's own speed there: 1.24x @+40,
     * 1.08x @+80, 1.02x @+120, no pause, no second push. A/B: debug.omnipixel.motion=r64land.
     */
    @Volatile @JvmStatic var r64Land = false
    private val CW3: FloatArray by lazy {
        val a = CW2.copyOf(); val i0 = 38; val g0 = CW2[i0] - 0.137f; val v0 = (CW2[i0] - CW2[i0 - 1]) / 4f; val T = 28f
        for (i in i0 + 1 until a.size) { val t = (i - i0) * 4f; a[i] = 0.137f + (g0 + (v0 + g0 / T) * t) * kotlin.math.exp(-t / T) }
        a
    }
    private val CW2 = floatArrayOf(0.9000f, 0.8919f, 0.8824f, 0.8715f, 0.8591f, 0.8454f, 0.8302f, 0.8138f, 0.7960f, 0.7770f, 0.7568f, 0.7355f, 0.7134f, 0.6904f, 0.6667f, 0.6424f, 0.6177f, 0.5928f, 0.5676f, 0.5424f, 0.5174f, 0.4926f, 0.4682f, 0.4444f, 0.4212f, 0.3989f, 0.3774f, 0.3570f, 0.3377f, 0.3196f, 0.3029f, 0.2875f, 0.2735f, 0.2609f, 0.2497f, 0.2399f, 0.2314f, 0.2242f, 0.2183f, 0.2134f, 0.2097f, 0.2068f, 0.2061f, 0.2055f, 0.2051f, 0.2048f, 0.2045f, 0.2043f, 0.2041f, 0.2038f, 0.2035f, 0.2031f, 0.2028f, 0.2024f, 0.2020f, 0.2017f, 0.2013f, 0.2009f, 0.2004f, 0.2000f, 0.1995f, 0.1990f, 0.1984f, 0.1978f, 0.1971f, 0.1964f, 0.1957f, 0.1949f, 0.1941f, 0.1931f, 0.1921f, 0.1911f, 0.1899f, 0.1887f, 0.1874f, 0.1860f, 0.1845f, 0.1829f, 0.1811f, 0.1792f, 0.1772f, 0.1750f, 0.1728f, 0.1702f, 0.1674f, 0.1646f, 0.1617f, 0.1588f, 0.1559f, 0.1529f, 0.1500f, 0.1471f, 0.1444f, 0.1420f, 0.1401f, 0.1384f, 0.1370f)
    private val CA = floatArrayOf(2.1500f, 2.1370f, 2.1235f, 2.1094f, 2.0949f, 2.0798f, 2.0642f, 2.0482f, 2.0319f, 2.0154f, 1.9986f, 1.9819f, 1.9653f, 1.9490f, 1.9332f, 1.9182f, 1.9043f, 1.8916f, 1.8804f, 1.8709f, 1.8631f, 1.8569f, 1.8523f, 1.8490f, 1.8467f, 1.8451f, 1.8438f, 1.8424f, 1.8405f, 1.8377f, 1.8340f, 1.8290f, 1.8227f, 1.8151f, 1.8063f, 1.7961f, 1.7848f, 1.7722f, 1.7584f, 1.7432f, 1.7265f, 1.7082f, 1.6880f, 1.6657f, 1.6414f, 1.6149f, 1.5862f, 1.5556f, 1.5232f, 1.4894f, 1.4544f, 1.4187f, 1.3828f, 1.3470f, 1.3118f, 1.2776f, 1.2449f, 1.2139f, 1.1849f, 1.1581f, 1.1338f, 1.1119f, 1.0925f, 1.0755f, 1.0608f, 1.0483f, 1.0377f, 1.0288f, 1.0215f, 1.0156f, 1.0108f, 1.0071f, 1.0043f, 1.0022f, 1.0007f, 1.0000f, 1.0000f, 1.0000f, 1.0000f, 1.0000f, 1.0000f, 1.0000f, 1.0000f, 1.0000f, 1.0000f, 1.0000f, 1.0000f, 1.0000f)
    private val CC = floatArrayOf(0.0000f, 0.0000f, 0.0000f, 0.0007f, 0.0027f, 0.0055f, 0.0091f, 0.0135f, 0.0188f, 0.0248f, 0.0316f, 0.0391f, 0.0473f, 0.0562f, 0.0657f, 0.0757f, 0.0862f, 0.0970f, 0.1082f, 0.1197f, 0.1314f, 0.1433f, 0.1554f, 0.1677f, 0.1802f, 0.1929f, 0.2058f, 0.2191f, 0.2328f, 0.2469f, 0.2614f, 0.2764f, 0.2920f, 0.3081f, 0.3247f, 0.3419f, 0.3597f, 0.3780f, 0.3968f, 0.4161f, 0.4359f, 0.4562f, 0.4768f, 0.4977f, 0.5188f, 0.5399f, 0.5609f, 0.5815f, 0.6015f, 0.6208f, 0.6392f, 0.6566f, 0.6728f, 0.6878f, 0.7017f, 0.7145f, 0.7264f, 0.7373f, 0.7476f, 0.7573f, 0.7667f, 0.7759f, 0.7850f, 0.7942f, 0.8036f, 0.8134f, 0.8236f, 0.8342f, 0.8452f, 0.8568f, 0.8687f, 0.8808f, 0.8932f, 0.9056f, 0.9180f, 0.9300f, 0.9416f, 0.9525f, 0.9626f, 0.9717f, 0.9796f, 0.9862f, 0.9915f, 0.9953f, 0.9979f, 0.9994f, 0.9999f, 1.0000f)
    const val CLOSE_END_TAU = 370f
    /** r55: closeWidth runs on above the table's start for tau < 0 (A/B r54close turns it off). */
    @Volatile @JvmStatic var extendFull = true
    const val CLOSE_ICON_TAU = 170f
    /** On-screen width (px) at [tau]: screen fractions mapped onto this screen while big, icon tiles when small. */
    fun closeWidth(tau: Float, screenW: Float, tile: Float): Float {
        // One straight map from the reference's screen (its tile 0.137 -> ours, full -> full): blending two maps
        // (screen fractions while big, tile multiples when small) bent the speed (slow, fast, slow) mid-close.
        val t = if (r50Land) CW else if (r64Land) CW2 else CW3
        // r55: above the table's 0.90 start (a card let go nearly full size: a hard flick picked up a frame before the lift), the
        // first slope carries on linearly (negative tau) instead of the close jumping to 0.90 in its first frame (s14 n_hard -87 px).
        val w = if (tau < 0f && extendFull) t[0] + (t[1] - t[0]) / 4f * tau else dense(t, tau)
        return tile + (screenW - tile) * (w - 0.137f) / 0.863f
    }
    // r17: the reference flick keeps ~the screen's shape (h/w 2.0-2.1, gz frames 0.399-0.469) right up to the icon turn, then
    // squashes into the icon within ~30 ms; CA (from the slow close) went 2.15 -> 1.85 by ~85 ms. Same tail from 176 on.
    private val CA2 = floatArrayOf(2.1500f, 2.1423f, 2.1348f, 2.1276f, 2.1207f, 2.1142f, 2.1082f, 2.1026f, 2.0975f, 2.0926f, 2.0879f, 2.0834f, 2.0791f, 2.0750f, 2.0712f, 2.0676f, 2.0644f, 2.0614f, 2.0587f, 2.0563f, 2.0542f, 2.0523f, 2.0504f, 2.0487f, 2.0469f, 2.0451f, 2.0432f, 2.0411f, 2.0389f, 2.0369f, 2.0351f, 2.0331f, 2.0308f, 2.0280f, 2.0245f, 2.0200f, 2.0109f, 1.9944f, 1.9720f, 1.9449f, 1.9098f, 1.8463f, 1.7680f, 1.6934f, 1.6414f, 1.6149f, 1.5862f, 1.5556f, 1.5232f, 1.4894f, 1.4544f, 1.4187f, 1.3828f, 1.3470f, 1.3118f, 1.2776f, 1.2449f, 1.2139f, 1.1849f, 1.1581f, 1.1338f, 1.1119f, 1.0925f, 1.0755f, 1.0608f, 1.0483f, 1.0377f, 1.0288f, 1.0215f, 1.0156f, 1.0108f, 1.0071f, 1.0043f, 1.0022f, 1.0007f, 1.0000f, 1.0000f, 1.0000f, 1.0000f, 1.0000f, 1.0000f, 1.0000f, 1.0000f, 1.0000f, 1.0000f, 1.0000f, 1.0000f, 1.0000f)
    // r44 (s11/ref_pill.jpg, full-res ICE frames 0.417-0.469): h/w 2.14 / 2.12 / 2.26 / 2.04 at tau ~110 / 126 / 144 / 162
    // (ours 2.04 / 2.03 / 2.01 / 1.91): the reference's pill stays a touch taller until just before the turn.
    fun closeAspect(tau: Float): Float = dense(CA2, tau) + (if (Motion.r43Close) 0f
        else 0.1f * ((tau - 30f) / 60f).coerceIn(0f, 1f).let { it * it * (3f - 2f * it) } * (1f - ((tau - 148f) / 24f).coerceIn(0f, 1f).let { it * it * (3f - 2f * it) }))
    /** r16 and before (A/B: debug.omnipixel.motion=oldshape). */
    fun closeAspectOld(tau: Float): Float = dense(CA, tau)
    fun closeCentre(tau: Float): Float = dense(CC, tau)
    /** Where on the curve a card [w] px wide is. */
    fun closeTau0(w: Float, screenW: Float, tile: Float): Float {
        if (extendFull) { val w0 = closeWidth(0f, screenW, tile); val w1 = closeWidth(-1f, screenW, tile)
            if (w > w0 && w1 > w0) return (-(w - w0) / (w1 - w0)).coerceAtLeast(-60f) }
        var t = 0f
        while (t < CLOSE_ICON_TAU - 30f && closeWidth(t, screenW, tile) > w) t += 1f
        return t
    }
    /** The app's content turns into its solid icon over 140..170. */
    fun closeIconK(tau: Float): Float { val k = ((tau - 140f) / 30f).coerceIn(0f, 1f); return k * k * (3f - 2f * k) }
    /**
     * Home blur after release, as a share of the full radius, starting from the drag's [k0]. Reference (left phone):
     * blurred from ~30 ms after release, then its sharpness rises evenly until clear ~210-240 ms after release (flick
     * and slow close). Perceived sharpness goes with ~exp(-radius / 7 px) (measured on the 7a: 11 px still looks fully
     * blurred), so the radius follows -7 ln(c) with c easing 0 -> 1; a linear radius cleared all at once at the end.
     */
    fun closeBlurFade(elMs: Float, k0: Float): Float {
        // r12: measured as a blur radius instead (tools/blursig.py: the Gaussian sigma that turns the clear home into
        // each frame, reference flick 0.37 s, sky strip): fully blurred until ~100 ms after release, then the radius
        // falls smoothly (share of full) .74 @115, .60 @132, .49 @150, .36 @167, .30 @185, .24 @201, .20 @215, .16 @233,
        // .11 @250, .06 @268, 0 by ~290. r9-r11's linear-clarity fade had our home visibly sharp ~45 ms after release
        // (icons readable while the pill was still mid-flight), the reference's only after the icon lands.
        // A drag that let go before the home was fully blurred (a short or slow swipe) blurs the rest of the way first.
        val up = if (k0 >= 1f) 1f else { val k = (elMs / 70f).coerceIn(0f, 1f); k0 + (1f - k0) * k * k * (3f - 2f * k) }
        val out = if (Motion.r19Look) BLUR_OUT else BLUR_OUT2
        return minOf(up, out.getInterpolation((elMs / BLUR_OUT_MS).coerceIn(0f, 1f)))
    }
    // r20: the same reference sigmas over a full of ~95 (r12's table was normalised to blursig's 60 ceiling): full until ~+70 ms,
    // then .45 @115 ... .11 @215, clear by ~290.
    private val BLUR_OUT2 = TableCurve(listOf(0f to 1f, 70f to 1f, 100f to 0.6f, 115f to 0.45f, 132f to 0.36f, 150f to 0.28f,
        167f to 0.21f, 185f to 0.16f, 201f to 0.13f, 215f to 0.11f, 233f to 0.08f, 250f to 0.055f, 268f to 0.03f, 288f to 0.008f, 300f to 0f), BLUR_OUT_MS)
    private const val BLUR_OUT_MS = 300f
    private val BLUR_OUT = TableCurve(listOf(0f to 1f, 92f to 1f, 115f to 0.74f, 132f to 0.60f, 150f to 0.49f, 167f to 0.37f,
        185f to 0.30f, 201f to 0.24f, 215f to 0.20f, 233f to 0.15f, 250f to 0.10f, 268f to 0.05f, 288f to 0.01f, 300f to 0f), BLUR_OUT_MS)
    /** r9-r11's close blur fade (A/B: debug.omnipixel.motion=oldblur). */
    fun closeBlurFadeOld(elMs: Float, k0: Float): Float {
        // Clarity rises linearly over 25..275 ms (reference, sharpness normalised from its blurred minimum: 0.18, 0.47,
        // 0.69, 0.91, 1.0 at 50, 100, 150, 200, 250 ms; the smoothstep over 30..210 cleared ~35% too fast, r8;
        // 40..280 started ~15 ms late, r9).
        val x = ((elMs - 25f) / 250f).coerceIn(0f, 1f)
        val c = 0.0025f + 0.9975f * x
        return minOf(k0, (-7f * kotlin.math.ln(c) / 42f).coerceIn(0f, 1f))
    }
    /** Home blur: full until ~210, clear by ~320. */
    fun closeBlurK(tau: Float): Float { val k = ((tau - 210f) / 110f).coerceIn(0f, 1f); return 1f - k * k * (3f - 2f * k) }
    /** The landing icon's tile: a light tint over the blurred home (this launcher's "clear" icons are glass). */
    const val ICON_TINT = 0.22f

    /** Close landing: the icon lands this big and settles to its slot over [LAND_MS]. */
    const val LAND_SCALE = 1.32f
    const val LAND_MS = 140L

    /** Frosted rim of the pill: width on screen and blur radius (px). */
    const val RIM_PX = 22f
    /** Its milky white (reference: a light band ~0.02 of the screen wide), per ring of two. r28: 0.16 -> 0.26: on dark content
     *  (Phone in dark mode, s7a/r28_dk1) the band was only +15-20 luma over the home, the reference's ~+65 (s6d/rim_ref1 row 550). */
    const val RIM_WHITE = 0.26f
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
        // Big: a rounded card; under ~0.45 of the screen wide: a full stadium (smooth blends, no hard min/max).
        val k = ((0.55f - w / screenW) / 0.15f).coerceIn(0f, 1f).let { it * it * (3f - 2f * it) }
        val half = softMin(w, h, 0.02f * screenW) / 2f
        return softMin(half, 0.11f * screenW + softMax(half - 0.11f * screenW, 0f, 0.01f * screenW) * k, 0.02f * screenW)
    }

    /** Close: home stays blurred until the icon has landed (~100 ms), then clears over ~120 ms. */
    fun closeBlurHeld(ms: Float): Float {
        val k = ((ms - 100f) / 60f).coerceIn(0f, 1f)
        return 1f - k * k * (3f - 2f * k)
    }
}
