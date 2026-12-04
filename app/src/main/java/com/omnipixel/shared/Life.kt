package com.omnipixel.shared

import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * r66 (Session 24): "life" on top of the pill's measured timings (owner on r65f: "still feels very rigid and not dynamic, the
 * icons still just move directly with no life to them"). r65f moves correctly but is critically damped and goes straight to
 * its target. These are the extras that read as alive at 1x, each scaled by the preset:
 * - curved paths: x leads y (AOSP RectFSpringAnim's x 450 / 0.965 vs y 400 / 0.95 idea), bending the open and the throw home;
 * - a give at the end of the open (the card grows a touch past full and settles back, an underdamped settle);
 * - the landing icon docks 1.0 -> ~1.06 -> ~0.98 -> 1.0 (ColorOS lands ~1.1x and eases; ItemsRippleAnimator for neighbours);
 * - the neighbours of the slot ripple outward a little as it lands (ColorOS ItemsRippleAnimator: 30 ms per level, <= 1.07);
 * - velocity stretch: the card / icon stretches along its direction of travel with speed (a few %), relaxing as it slows;
 * - the home's zoom springs back with a little give (dips just under 1 and returns);
 * - the icon press dips (~0.92) at the touch and springs back as the launch starts.
 * Presets, read live per animation from debug.omnipixel.motion (comma separated with the other A/B flags):
 * lively (default, also when the prop is clear) | soft | bouncy | r65f (all off: Session 23's behaviour).
 * Extra flags: tilt (rotate with sideways speed), nostretch, noripple, noland, noarc, nogive, nodip.
 * (Numbers and ideas only from ColorOS / ICE; the spring maths is the textbook damped oscillator.)
 */
object Life {
    class P(
        val name: String,
        /** open: the size spring's damping ratio (0 = off; 0.8 overshoots ~1.5 %) */
        val openGive: Float,
        /** path bend: x leads y by this much of c (1 - c) (0 = straight) */
        val arcOpen: Float, val arcClose: Float,
        /** max stretch along the direction of travel (fraction) and the speed (screen widths / s) giving ~63 % of it */
        val stretch: Float, val stretchV: Float,
        /** landing pulse peak (1.06 -> 0.06) and its decay (ms) */
        val land: Float, val landDecay: Float, val landPeriod: Float,
        /** neighbour ripple strength (1 = ~1.3 % of the screen width push, +3 % scale on the nearest) */
        val ripple: Float,
        /** home zoom give: how far under 1 the zoom share dips (share of HOME_ZOOM) */
        val zoomGive: Float,
        /** icon press scale (1 = none) */
        val dip: Float,
        /** tilt in degrees per (screen width / s) of sideways speed, capped at 4 deg (0 = off unless the "tilt" flag) */
        val tilt: Float,
        /**
         * r66y relaxed timing (owner on r66x lively: "the animations need to be more relaxed even when my finger is fast"):
         * [closeScale] / [openScale] stretch the close's and the open's clocks (rate 1 at the lift / first frame, easing to
         * 1 / scale over ~50 / 90 ms, so nothing brakes at the hand-off); [rateA] saturates the close clock's boost from the
         * finger (1 + A (1 - e^(-(r - 1) / A)), 0 = r65f's linear cap); [throwB] saturates a hard flick's throw speed at
         * (1 + B) x the curve's top speed; [flingVs] squashes the thrown centre's velocity with Vs tanh(v / Vs) (px/ms, 0 = off);
         * [flingT] lengthens the throw's carry and its centre spring (flingTp / flingTv).
         */
        val closeScale: Float = 1f, val openScale: Float = 1f, val rateA: Float = 0f, val throwB: Float = 0f,
        val flingVs: Float = 0f, val flingT: Float = 1f,
        /** ripple period / decay scale (1 = 300 / 130 ms) */
        val rippleT: Float = 1f,
        /**
         * r67: share of [stretch] on the drag card and the close (the open keeps it). The stretch follows the card's direction of
         * travel, and the close's turns (up, then over to the slot) moved it between width and height: +-10..20 px bumps in the
         * width's per-frame steps on a medium flick (s25/a2: bump 13 with it, 3.5 without). 0 for the smooth presets.
         */
        val closeStretch: Float = 1f,
        /**
         * r68 (Session 26): the flying tile stays bigger mid-flight, like ColorOS's (its card is ~1.5x ours at ~100-200 ms after it
         * leaves full screen, s26/sh/md_r67j_sheet.jpg): the drawn size (not the clock or the path) is scaled by 1 + [bigTile] x a hump
         * up over 240 ms of real time from the lift, back to 1 over the close's tau 175..262 (before the landing pulse); see [bigTileK]. 0 = r67.
         */
        val bigTile: Float = 0f,
        /**
         * r68: the back gesture's preview card (Pixel's LauncherBackAnimationController rect) moves only [backShare] of its way
         * towards Pixel's rect, through a [backSmooth] ms follower, so the finger slowing before the lift no longer reads as a dip
         * between the preview's shrink and the close's: the close then gathers speed from a nearly still card (ColorOS: the window
         * holds still during the back swipe, then shrinks). 1 / 0 = Pixel's preview as before.
         */
        val backShare: Float = 1f, val backSmooth: Float = 0f,
        /** r69: share of the big tile's growth that goes into its height (see [bigTileH]). */
        val bigTileHShare: Float = 0.35f,
        /**
         * r70 (Session 28, ColorOS open_notes_flick frame by frame, s28/cos/notes_close_sheet.jpg): ColorOS's app content turns into
         * the icon art (its colour, the glyph scaled with the tile) from ~+65 ms after the card leaves full screen and is a pure solid
         * icon tile by ~+125 ms (the card still ~0.5 of the screen wide, a tall rounded rect h/w ~1.6 -> 1.45 -> 1.3 as it flies), and
         * flies home as that tile. [iconXf] = ms after the lift the face starts (< 0: off, the face turns in near the slot as before),
         * over [iconXfDur] ms, never while the card is wider than ~0.75 of the screen. [tileAspect]: while the face is in, the tile's
         * h/w is at most this. [tileCorner]: while the face is in, the corners are the icon's own radius (x ~1.2 the slot), not a stadium.
         */
        val iconXf: Float = -1f, val iconXfDur: Float = 60f, val tileAspect: Float = 0f, val tileCorner: Boolean = false,
        /** r70: the open shows the icon tile first and the app fades in over it (ColorOS: pure icon to ~+36 ms after the launch, gone by half). */
        val openFace: Boolean = false,
        /**
         * r70: the big tile's growth time (ms of real time from the lift). ColorOS's tile is still ~0.5 of the screen wide ~50 ms after
         * the lift where ours (the clock boosted by the finger) is ~0.3 (traced s28/t2: 679 -> 326 px in 41 ms): coloros grows it over 110 ms.
         */
        val bigTileT: Float = 240f,
        /** r71 (Session 29): the icon tile is opaque, in the slot icon's on-screen colour, not the light glass (ColorOS's tile is opaque). */
        val opaqueTile: Boolean = false,
        /** r71 (Session 29): the flying tile's speed only ever falls from its fastest point to the landing (AppMotionHooks.monoHull). */
        val mono: Boolean = false,
        /**
         * r72 (Session 30, ColorOS recents_hold / recents_tap): a swipe up that pauses (recents) keeps the home blurred and the held card
         * keeps shrinking slowly while the finger rests; letting go into recents leaves the wallpaper blurred behind the cards
         * (AppMotionHooks recentsHold). Flags rhold / norhold.
         */
        val recentsHold: Boolean = false,
        /** r72: the opaque icon tile's colour from the slot icon's drawable (its dominant tile colour), not the wallpaper. icol / noicol. */
        val iconCol: Boolean = false,
        /**
         * r72 (Session 30, s30/md_size.jpg + wt30: ColorOS's card is still ~620 px wide 100 ms after it leaves full screen, r71's ~340): the
         * finger's travel goes through a one-pole smoother of this time constant (ms) before it shapes the drag card (r67: 16), so a fast
         * finger no longer snaps the card small before the lift ("more relaxed even when my finger is fast"); dsm<ms> overrides.
         */
        val dragSmooth: Float = 16f,
        /**
         * r73 (Session 31): the open's home blur stays light while the card grows and builds over ~150 ms (ColorOS: icons still readable
         * ~80 ms in), and the home's zoom starts gently with it (Motion.OPEN_BLUR_SOFT / OPEN_ZOOM_SOFT). sob / nosob, sobz / nosobz.
         */
        val softOpenBlur: Boolean = false,
        /** r73 (Session 31): the opaque tile of a themed glass grid icon takes the icon's on-screen colour (AppMotionHooks.sampleScreen). iscr / noiscr. */
        val screenCol: Boolean = false,
        /** r74 (Session 32): the close's home starts to clear earlier (Motion.BLUR_A_EARLY: ColorOS ~+150 ms after leaving full). ecl / noecl. */
        val earlyClear: Boolean = false,
        // (r72: lively / coloros also relax the open's clock to 1 / 1.55 (was 1.18): ColorOS's open (open_dock_messages) reaches near full
        //  ~200 ms after its onset with a long soft tail, r71's in ~130 ms; s30/od_osc.jpg. osc<pct> overrides.)
    )
    val OFF = P("r65f", 0f, 0f, 0f, 0f, 3f, 0f, 70f, 150f, 0f, 0f, 1f, 0f)
    /** r66x / r66y's first lively (Session 24, first owner look: "i see an improvement"), kept for comparison. */
    val LIVELY66 = P("lively66", 0.8f, 0.38f, 0.38f, 0.05f, 3f, 0.065f, 68f, 150f, 1f, 0.014f, 0.92f, 0.8f)
    val SOFT = P("soft", 0.88f, 0.22f, 0.22f, 0.025f, 3.5f, 0.035f, 60f, 150f, 0.55f, 0.006f, 0.95f, 0.5f,
        closeScale = 1.35f, openScale = 1.18f, rateA = 0.3f, throwB = 0.4f, flingVs = 2.6f, flingT = 1.4f, rippleT = 1.25f, closeStretch = 0f,
        bigTile = 0.3f, backShare = 0.25f, backSmooth = 60f)
    /**
     * Relaxed lively (default). r69 (Session 27, s27/j3 vs ColorOS open_notes_flick): ColorOS's flying tile was still ~1.5x ours and
     * reached the slot ~35 ms later (frame diff to the settled home < 8: ColorOS +356 ms after leaving full, r68g ~+320): the tile
     * grows 65 % in width (50 % of that in height) and the close clock relaxes to 1 / 1.55 (was 0.4 / 0.35 / 1.35): +350 ms.
     */
    val LIVELY = P("lively", 0.8f, 0.38f, 0.38f, 0.05f, 3f, 0.065f, 68f, 150f, 1f, 0.014f, 0.92f, 0.8f,
        closeScale = 1.55f, openScale = 1.55f, rateA = 0.3f, throwB = 0.4f, flingVs = 2.8f, flingT = 1.4f, rippleT = 1.25f, closeStretch = 0f,
        bigTile = 1f, backShare = 0.25f, backSmooth = 60f, bigTileHShare = 0.5f, mono = true, recentsHold = true, dragSmooth = 80f, bigTileT = 110f, softOpenBlur = true, earlyClear = true)
    /**
     * r70 (Session 28): lively's motion, plus ColorOS's early icon tile on the way home (see [P.iconXf]) and on the open ([P.openFace]).
     */
    val COLOROS = P("coloros", 0.8f, 0.38f, 0.38f, 0.05f, 3f, 0.065f, 68f, 150f, 1f, 0.014f, 0.92f, 0.8f,
        closeScale = 1.55f, openScale = 1.55f, rateA = 0.3f, throwB = 0.4f, flingVs = 2.8f, flingT = 1.4f, rippleT = 1.25f, closeStretch = 0f,
        bigTile = 1f, backShare = 0.25f, backSmooth = 60f, bigTileHShare = 0.5f,
        iconXf = 15f, iconXfDur = 50f, tileAspect = 1.5f, tileCorner = true, openFace = true, bigTileT = 110f, opaqueTile = true, mono = true, recentsHold = true, iconCol = true, dragSmooth = 80f, softOpenBlur = true, screenCol = true, earlyClear = true)
    /**
     * r74 (Session 32): lively with a later, softer icon cross-fade than coloros (a middle ground: lively's app capsule stays until ~+60 ms
     * after the lift, then turns into the opaque icon tile over ~110 ms; coloros turns at +15 over 50). The open is lively's. Name: livelymid.
     */
    val LIVELY_MID = P("livelymid", 0.8f, 0.38f, 0.38f, 0.05f, 3f, 0.065f, 68f, 150f, 1f, 0.014f, 0.92f, 0.8f,
        closeScale = 1.55f, openScale = 1.55f, rateA = 0.3f, throwB = 0.4f, flingVs = 2.8f, flingT = 1.4f, rippleT = 1.25f, closeStretch = 0f,
        bigTile = 1f, backShare = 0.25f, backSmooth = 60f, bigTileHShare = 0.5f,
        iconXf = 60f, iconXfDur = 110f, tileAspect = 1.7f, tileCorner = true, bigTileT = 110f, opaqueTile = true, mono = true, recentsHold = true, iconCol = true, dragSmooth = 80f, softOpenBlur = true, screenCol = true, earlyClear = true)
    /** r73's lively and coloros exactly (Session 31's last), kept for comparison. */
    val LIVELY73 = P("lively73", 0.8f, 0.38f, 0.38f, 0.05f, 3f, 0.065f, 68f, 150f, 1f, 0.014f, 0.92f, 0.8f,
        closeScale = 1.55f, openScale = 1.55f, rateA = 0.3f, throwB = 0.4f, flingVs = 2.8f, flingT = 1.4f, rippleT = 1.25f, closeStretch = 0f,
        bigTile = 1f, backShare = 0.25f, backSmooth = 60f, bigTileHShare = 0.5f, mono = true, recentsHold = true, dragSmooth = 80f, bigTileT = 110f, softOpenBlur = true)
    val COLOROS73 = P("coloros73", 0.8f, 0.38f, 0.38f, 0.05f, 3f, 0.065f, 68f, 150f, 1f, 0.014f, 0.92f, 0.8f,
        closeScale = 1.55f, openScale = 1.55f, rateA = 0.3f, throwB = 0.4f, flingVs = 2.8f, flingT = 1.4f, rippleT = 1.25f, closeStretch = 0f,
        bigTile = 1f, backShare = 0.25f, backSmooth = 60f, bigTileHShare = 0.5f,
        iconXf = 15f, iconXfDur = 50f, tileAspect = 1.5f, tileCorner = true, openFace = true, bigTileT = 110f, opaqueTile = true, mono = true, recentsHold = true, iconCol = true, dragSmooth = 80f, softOpenBlur = true, screenCol = true)
    // (r73, Session 31, s31/a2 wt30 at 0..140 ms after leaving full: r72 1022 878 748 649 576 511 461 427, ColorOS ~1050 950 850 750 672 625
    //  550 480; dsm80 + tb100 + tbt110 1030 917 807 729 680 630 585 541 / 1022 889 783 701 654 603 556 510, width dips 0-4, landing
    //  unchanged (+333..345 ms): lively and coloros fly the bigger card.)
    /** r72's lively and coloros exactly (Session 30's last), kept for comparison. */
    val LIVELY72 = P("lively72", 0.8f, 0.38f, 0.38f, 0.05f, 3f, 0.065f, 68f, 150f, 1f, 0.014f, 0.92f, 0.8f,
        closeScale = 1.55f, openScale = 1.55f, rateA = 0.3f, throwB = 0.4f, flingVs = 2.8f, flingT = 1.4f, rippleT = 1.25f, closeStretch = 0f,
        bigTile = 0.85f, backShare = 0.25f, backSmooth = 60f, bigTileHShare = 0.5f, mono = true, recentsHold = true, dragSmooth = 50f, bigTileT = 160f)
    val COLOROS72 = P("coloros72", 0.8f, 0.38f, 0.38f, 0.05f, 3f, 0.065f, 68f, 150f, 1f, 0.014f, 0.92f, 0.8f,
        closeScale = 1.55f, openScale = 1.55f, rateA = 0.3f, throwB = 0.4f, flingVs = 2.8f, flingT = 1.4f, rippleT = 1.25f, closeStretch = 0f,
        bigTile = 0.9f, backShare = 0.25f, backSmooth = 60f, bigTileHShare = 0.5f,
        iconXf = 15f, iconXfDur = 50f, tileAspect = 1.5f, tileCorner = true, openFace = true, bigTileT = 140f, opaqueTile = true, mono = true, recentsHold = true, iconCol = true, dragSmooth = 50f)
    /** r71's lively and coloros exactly (Session 29's last), kept for comparison. */
    val LIVELY71 = P("lively71", 0.8f, 0.38f, 0.38f, 0.05f, 3f, 0.065f, 68f, 150f, 1f, 0.014f, 0.92f, 0.8f,
        closeScale = 1.55f, openScale = 1.18f, rateA = 0.3f, throwB = 0.4f, flingVs = 2.8f, flingT = 1.4f, rippleT = 1.25f, closeStretch = 0f,
        bigTile = 0.65f, backShare = 0.25f, backSmooth = 60f, bigTileHShare = 0.5f, mono = true)
    val COLOROS71 = P("coloros71", 0.8f, 0.38f, 0.38f, 0.05f, 3f, 0.065f, 68f, 150f, 1f, 0.014f, 0.92f, 0.8f,
        closeScale = 1.55f, openScale = 1.18f, rateA = 0.3f, throwB = 0.4f, flingVs = 2.8f, flingT = 1.4f, rippleT = 1.25f, closeStretch = 0f,
        bigTile = 0.7f, backShare = 0.25f, backSmooth = 60f, bigTileHShare = 0.5f,
        iconXf = 15f, iconXfDur = 50f, tileAspect = 1.5f, tileCorner = true, openFace = true, bigTileT = 140f, opaqueTile = true, mono = true)
    /** r70's coloros exactly (glass tile, no face on an app's first open, no hand-off blend), kept for comparison. */
    val COLOROS70 = P("coloros70", 0.8f, 0.38f, 0.38f, 0.05f, 3f, 0.065f, 68f, 150f, 1f, 0.014f, 0.92f, 0.8f,
        closeScale = 1.55f, openScale = 1.18f, rateA = 0.3f, throwB = 0.4f, flingVs = 2.8f, flingT = 1.4f, rippleT = 1.25f, closeStretch = 0f,
        bigTile = 0.7f, backShare = 0.25f, backSmooth = 60f, bigTileHShare = 0.5f,
        iconXf = 15f, iconXfDur = 50f, tileAspect = 1.5f, tileCorner = true, openFace = true, bigTileT = 110f)
    /** r68g's lively exactly (Session 26's last), kept for comparison (also turns off r69's lift, open blur and dark dock changes). */
    val LIVELY68 = P("lively68", 0.8f, 0.38f, 0.38f, 0.05f, 3f, 0.065f, 68f, 150f, 1f, 0.014f, 0.92f, 0.8f,
        closeScale = 1.35f, openScale = 1.18f, rateA = 0.3f, throwB = 0.4f, flingVs = 2.8f, flingT = 1.4f, rippleT = 1.25f, closeStretch = 0f,
        bigTile = 0.4f, backShare = 0.25f, backSmooth = 60f)
    /** r67j's lively exactly (Session 25's last), kept for comparison. */
    val LIVELY67 = P("lively67", 0.8f, 0.38f, 0.38f, 0.05f, 3f, 0.065f, 68f, 150f, 1f, 0.014f, 0.92f, 0.8f,
        closeScale = 1.35f, openScale = 1.18f, rateA = 0.3f, throwB = 0.4f, flingVs = 2.8f, flingT = 1.4f, rippleT = 1.25f, closeStretch = 0f)
    val BOUNCY = P("bouncy", 0.7f, 0.55f, 0.55f, 0.08f, 2.5f, 0.11f, 95f, 165f, 1.7f, 0.025f, 0.88f, 1.2f,
        closeScale = 1.28f, openScale = 1.15f, rateA = 0.35f, throwB = 0.5f, flingVs = 3.2f, flingT = 1.3f, rippleT = 1.2f)

    @Volatile @JvmStatic var p: P = LIVELY
    @Volatile @JvmStatic var tiltOn = false
    @Volatile @JvmStatic var noStretch = false
    @Volatile @JvmStatic var noRipple = false
    @Volatile @JvmStatic var noLand = false
    @Volatile @JvmStatic var noArc = false
    @Volatile @JvmStatic var noGive = false
    @Volatile @JvmStatic var noDip = false
    /** r67 A/B: cstretch = the drag / close stretch back on for any preset. */
    @Volatile @JvmStatic var cStretch = false
    /** The drag card's and the close's stretch share (see [P.closeStretch]). */
    @JvmStatic fun closeStretchK(): Float = if (cStretch) 1f else p.closeStretch

    val on: Boolean get() = p !== OFF

    /** From the debug.omnipixel.motion flag set (live: AppMotionHooks.trace() re-reads it at most once a second). */
    @JvmStatic fun setFlags(s: Set<String>) {
        p = when {
            "r65f" in s || "nolife" in s -> OFF
            "soft" in s -> SOFT
            "bouncy" in s -> BOUNCY
            "lively66" in s -> LIVELY66
            "lively67" in s -> LIVELY67
            "lively68" in s -> LIVELY68
            "coloros70" in s -> COLOROS70
            "coloros71" in s -> COLOROS71
            "lively71" in s -> LIVELY71
            "lively72" in s -> LIVELY72
            "coloros72" in s -> COLOROS72
            "lively73" in s -> LIVELY73
            "coloros73" in s -> COLOROS73
            "livelymid" in s -> LIVELY_MID
            "coloros" in s -> COLOROS
            // (r71: lively70 = r70's lively: the same preset; AppMotionHooks turns the r71 hand-off blend off for it)
            "lively70" in s -> LIVELY71
            // (r70: lively69 = r69's lively, which is still the default: kept as a name for side-by-sides)
            "lively69" in s -> LIVELY71
            else -> LIVELY
        }
        tiltOn = "tilt" in s; noStretch = "nostretch" in s; noRipple = "noripple" in s; noLand = "noland" in s
        noArc = "noarc" in s; noGive = "nogive" in s; noDip = "nodip" in s; cStretch = "cstretch" in s
        fun pct(pre: String) = s.firstOrNull { it.startsWith(pre) }?.drop(pre.length)?.toFloatOrNull()
        bigTileO = s.firstOrNull { it.startsWith("tb") && !it.startsWith("tbh") && !it.startsWith("tbt") }?.drop(2)?.toFloatOrNull()?.let { it / 100f }?.coerceIn(0f, 1f)
        backShareO = pct("bkk")?.let { it / 100f }?.coerceIn(0f, 1f)
        backSmoothO = pct("bks")?.coerceIn(0f, 150f)
        bigTileHO = pct("tbh")?.let { it / 100f }?.coerceIn(0f, 1f)
        openScaleO = pct("osc")?.let { it / 100f }?.coerceIn(1f, 2.5f)
        closeScaleO = pct("csc")?.let { it / 100f }?.coerceIn(1f, 2.5f)
        iconXfO = s.firstOrNull { it.startsWith("ixf") && !it.startsWith("ixfd") }?.drop(3)?.toFloatOrNull()
        iconXfDurO = pct("ixfd")?.coerceIn(10f, 300f)
        tileAspectO = pct("tasp")?.let { it / 100f }
        tileCornerO = if ("tcorner" in s) true else if ("notcorner" in s) false else null
        appHoldO = pct("ahold")?.let { it / 100f }?.coerceIn(0f, 0.95f)
        bigTileTO = pct("tbt")?.coerceIn(30f, 400f)
        openFaceO = if ("oface" in s) true else if ("nooface" in s) false else null
        opaqueTileO = if ("otile" in s) true else if ("nootile" in s) false else null
        monoO = if ("mono" in s) true else if ("nomono" in s) false else null
        recentsHoldO = if ("rhold" in s) true else if ("norhold" in s) false else null
        iconColO = if ("icol" in s) true else if ("noicol" in s) false else null
        screenColO = if ("iscr" in s) true else if ("noiscr" in s) false else null
        softBlurO = if ("sob" in s) true else if ("nosob" in s) false else null
        softZoomO = if ("sobz" in s) true else if ("nosobz" in s) false else null
        softBlurKO = pct("sbk")?.let { it / 100f }?.coerceIn(0.2f, 3f)
        softBlurTO = pct("sbt")?.let { it / 100f }?.coerceIn(0.4f, 3f)
        earlyClearO = if ("ecl" in s) true else if ("noecl" in s) false else null
    }
    /** r70 A/B: ixf<ms> (early icon tile start after the lift; ixf-1 = off), ixfd<ms> (its length), tasp<pct> (tile h/w cap, 0 = none),
     *  tcorner / notcorner (icon corners on the tile), oface / nooface (icon tile on the open). Any preset. */
    @Volatile @JvmStatic var iconXfO: Float? = null
    @Volatile @JvmStatic var iconXfDurO: Float? = null
    @Volatile @JvmStatic var tileAspectO: Float? = null
    @Volatile @JvmStatic var tileCornerO: Boolean? = null
    @Volatile @JvmStatic var openFaceO: Boolean? = null
    /** r70 A/B: tbt<ms> = the big tile's growth time. */
    @Volatile @JvmStatic var bigTileTO: Float? = null
    @JvmStatic fun tileAspect(): Float = if (!on) 0f else tileAspectO ?: p.tileAspect
    @JvmStatic fun tileCorner(): Boolean = on && (tileCornerO ?: p.tileCorner)
    @JvmStatic fun openFace(): Boolean = on && (openFaceO ?: p.openFace)
    /** r71 A/B: otile / nootile (opaque icon tile). */
    @Volatile @JvmStatic var opaqueTileO: Boolean? = null
    @JvmStatic fun opaqueTile(): Boolean = on && (opaqueTileO ?: p.opaqueTile)
    /** r71 A/B: mono / nomono (monotone flight). */
    @Volatile @JvmStatic var monoO: Boolean? = null
    @JvmStatic fun mono(): Boolean = on && (monoO ?: p.mono)
    /** r72 A/B: rhold / norhold (recents hold), icol / noicol (tile colour from the icon drawable). */
    @Volatile @JvmStatic var recentsHoldO: Boolean? = null
    @JvmStatic fun recentsHold(): Boolean = on && (recentsHoldO ?: p.recentsHold)
    @Volatile @JvmStatic var iconColO: Boolean? = null
    @JvmStatic fun iconCol(): Boolean = on && (iconColO ?: p.iconCol)
    /** r73 A/B: sob / nosob (soft open blur), sobz / nosobz (its gentle home zoom; follows sob), sbk<pct> / sbt<pct> (its scale / time). */
    @Volatile @JvmStatic var softBlurO: Boolean? = null
    @Volatile @JvmStatic var softZoomO: Boolean? = null
    @Volatile @JvmStatic var softBlurKO: Float? = null
    @Volatile @JvmStatic var softBlurTO: Float? = null
    @Volatile @JvmStatic var screenColO: Boolean? = null
    @JvmStatic fun screenCol(): Boolean = on && opaqueTile() && (screenColO ?: p.screenCol)
    /** r74 A/B: ecl / noecl (the close's home clears earlier). */
    @Volatile @JvmStatic var earlyClearO: Boolean? = null
    @JvmStatic fun earlyClear(): Boolean = on && (earlyClearO ?: p.earlyClear)
    @JvmStatic fun softOpenBlur(): Boolean = on && (softBlurO ?: p.softOpenBlur)
    @JvmStatic fun softOpenZoom(): Boolean = on && (softZoomO ?: softOpenBlur())
    @JvmStatic fun softBlurK(): Float = softBlurKO ?: 1f
    @JvmStatic fun softBlurT(): Float = softBlurTO ?: 1f
    /**
     * r70: the app under its face stays opaque until the face is this far in (0.35 before). With the early tile (coloros) the
     * cross-fade happens over a big tile on the blurred home and at 0.35 its middle frames read see-through (s28/d1 md: the app
     * half gone under a 0.79-alpha glass face). appHold<pct> overrides.
     */
    @JvmStatic fun appHold(): Float = appHoldO ?: if (on && (iconXfO ?: p.iconXf) >= 0f) 0.6f else 0.35f
    @Volatile @JvmStatic var appHoldO: Float? = null
    /**
     * r70: the early icon tile's share (0..1) [el] ms after the lift for a card [wFrac] of the screen wide (0 = off / not yet).
     */
    @JvmStatic fun earlyIconK(el: Float, wFrac: Float): Float {
        if (!on) return 0f
        val t0 = iconXfO ?: p.iconXf
        if (t0 < 0f) return 0f
        val d = iconXfDurO ?: p.iconXfDur
        return sm((el - t0) / d) * sm((0.78f - wFrac) / 0.2f)
    }
    /** r69 A/B: csc<pct> = the close clock's relaxed scale (lively 135). */
    @Volatile @JvmStatic var closeScaleO: Float? = null
    /**
     * r68b: share of the big tile's growth that goes into its height (ColorOS's tile is wider, not taller: h/w ~1.4 mid-flight
     * where ours was a ~1.9 capsule, s26/sh/a1_md_mid.jpg). tbh<pct>.
     */
    @Volatile @JvmStatic var bigTileHO: Float? = null
    @JvmStatic fun bigTileH(k: Float): Float = 1f + (k - 1f) * (bigTileHO ?: p.bigTileHShare)
    /** r68 A/B overrides: tb<pct> (big tile), bkk<pct> (back preview share), bks<ms> (its follower). */
    @Volatile @JvmStatic var bigTileO: Float? = null
    @Volatile @JvmStatic var backShareO: Float? = null
    @Volatile @JvmStatic var backSmoothO: Float? = null
    @JvmStatic fun backShare(): Float = if (!on) 1f else backShareO ?: p.backShare
    @JvmStatic fun backSmooth(): Float = if (!on) 0f else backSmoothO ?: p.backSmooth
    /**
     * r68: the flying tile's size factor at close curve time [tau], [el] ms after the lift, for a lift at [r0] x the curve's speed
     * (see [P.bigTile]). The growth runs on real time (over 240 ms), not on the close's clock: on the clock a hard flick's throw (2-3
     * curve ms a ms) squeezed it into ~3 frames and braked the card from -70 to -30 px a frame (s26/a3 r68c dg). It is given back over
     * the clock's 175..262 (into the landing). Lifts slower than the curve get little of it (a slow release barely shrinks at first: any
     * growth showed, s26/a2 bsl "+6 +2"); 1 from the lift (no step).
     */
    @JvmStatic fun bigTileK(tau: Float, el: Float, r0: Float): Float {
        val b = if (!on) 0f else bigTileO ?: p.bigTile
        if (b <= 0f) return 1f
        return 1f + b * sm((r0 - 0.3f) / 0.7f) * sm(el / (bigTileTO ?: p.bigTileT)) * (1f - sm((tau - 175f) / 87f))
    }

    /** Relaxed clock: [el] real ms -> curve ms, rate 1 at 0 easing to 1 / [scale] with time constant [t]. */
    @JvmStatic fun warp(el: Float, scale: Float, t: Float): Float {
        if (scale <= 1.0001f || el <= 0f) return el
        val k = 1f / scale
        return el * k + (1f - k) * t * (1f - exp(-el / t))
    }
    /** Inverse of [warp] for large times (the real time a curve end [c] ms is reached). */
    @JvmStatic fun unwarp(c: Float, scale: Float, t: Float): Float = if (scale <= 1.0001f) c else scale * (c - (1f - 1f / scale) * t)
    const val CLOSE_WARP_T = 100f
    const val OPEN_WARP_T = 90f
    @JvmStatic fun closeEl(el: Float): Float = if (on) warp(el, closeScaleO ?: p.closeScale, CLOSE_WARP_T) else el
    @JvmStatic fun openEl(el: Float): Float = if (on) warp(el, openScaleO ?: p.openScale, OPEN_WARP_T) else el
    /** The open's real end (ms) for the curve's end [c]. */
    @JvmStatic fun openEnd(c: Float): Float = if (on) unwarp(c, openScaleO ?: p.openScale, OPEN_WARP_T) else c
    /** r72 A/B: osc<pct> = the open clock's relaxed scale (lively 118). */
    @Volatile @JvmStatic var openScaleO: Float? = null
    /** The close clock's boost from the finger, saturated (1 = none). */
    @JvmStatic fun rate(r: Float): Float { val a = p.rateA; return if (!on || a <= 0f || r <= 1f) r else 1f + a * (1f - exp(-(r - 1f) / a)) }
    /** A hard flick's throw speed [v] against the curve's top speed [sp], saturated. */
    @JvmStatic fun throwV(v: Float, sp: Float): Float { val b = p.throwB; if (!on || b <= 0f || sp <= 0f || v <= sp) return v
        return sp * (1f + b * (1f - exp(-(v / sp - 1f) / b))) }
    /** The thrown centre's velocity, squashed (writes [v] in place: x, y px/ms). */
    @JvmStatic fun flingV(v: FloatArray) { val vs = p.flingVs; if (!on || vs <= 0f) return
        val m = sqrt(v[0] * v[0] + v[1] * v[1]); if (m < 1e-4f) return
        val k = (vs * kotlin.math.tanh((m / vs).toDouble()).toFloat()) / m; v[0] *= k; v[1] *= k }
    @JvmStatic fun flingT(): Float = if (on) p.flingT else 1f

    private fun sm(x: Float): Float { val k = x.coerceIn(0f, 1f); return k * k * (3f - 2f * k) }

    /** Bent progress for x (leads) and y (lags) from one progress [c] (monotone for bend <= 1, same ends). */
    @JvmStatic fun arcX(c: Float, open: Boolean): Float { val b = if (noArc) 0f else if (open) p.arcOpen else p.arcClose; return c + b * c * (1f - c) }
    @JvmStatic fun arcY(c: Float, open: Boolean): Float { val b = if (noArc) 0f else if (open) p.arcOpen else p.arcClose; return c - b * c * (1f - c) }

    /**
     * The open's give: the size runs on an underdamped spring (damping ratio [P.openGive], same natural period as the
     * open's critically damped one: tau 52 ms, launched at 0.4) instead of the critically damped one. Returns the
     * difference (underdamped - critical) in size progress, to add to the measured curve: faster off the mark, then a
     * small overshoot past full (~1.5 % at 0.8) and a settle back, gone by ~+400 ms.
     */
    @JvmStatic fun openGive(el: Float): Float {
        val z = p.openGive
        if (noGive || z <= 0f || z >= 1f) return 0f
        val tau = 52f; val v0 = 0.4f; val t = el.coerceAtLeast(0f)
        val crit = (1f + (1f - v0) * t / tau) * exp(-t / tau)
        val w = 1f / tau; val wd = w * sqrt(1f - z * z)
        val under = exp(-z * w * t) * (kotlin.math.cos(wd * t) + ((z * w - v0 / tau) / wd) * sin(wd * t))
        // (1 - p: the remaining distance; p_under - p_crit = crit - under)
        return (crit - under) * (1f - sm((el - 360f) / 60f))
    }

    /** Landing pulse factor (1 = none) at [tau] of the close: 1.0 -> 1 + land -> ~1 - land / 3 -> 1. */
    const val LAND_T0 = 262f
    @JvmStatic fun landPulse(tau: Float): Float {
        if (noLand || p.land <= 0f) return 1f
        val t = tau - LAND_T0
        if (t <= 0f) return 1f
        val per = p.landPeriod; val d = p.landDecay
        val peak = sin(PI.toFloat() / 2f) * exp(-per / 4f / d)
        return 1f + p.land / peak * sin(2f * PI.toFloat() * t / per) * exp(-t / d)
    }

    /** Neighbour ripple envelope (0..~1 peak, small negative lobe) at [t] ms after the landing reached them. */
    @JvmStatic fun rippleAt(t: Float): Float {
        if (t <= 0f) return 0f
        val per = 300f * p.rippleT; val d = 130f * p.rippleT
        val peak = sin(PI.toFloat() / 2f) * exp(-per / 4f / d)
        return sin(2f * PI.toFloat() * t / per) * exp(-t / d) / peak
    }

    /** The home zoom's give (share of HOME_ZOOM to add, <= 0) at close [tau]: dips under the rest zoom and comes back. */
    @JvmStatic fun zoomGive(tau: Float): Float {
        if (noGive || p.zoomGive <= 0f) return 0f
        val t = tau - 175f
        if (t <= 0f || t >= 185f) return 0f
        return -p.zoomGive * sin(PI.toFloat() * t / 185f).let { it * it }
    }

    /** r67 A/B: the stretch amount eased on its own (off with the r66lift flag, see AppMotionHooks). */
    @Volatile @JvmStatic var smoothS = true
    const val S_TAU = 45f
    /** Velocity stretch: keeps a smoothed velocity per moving thing and returns the axis factors and a tilt. */
    class Stretch {
        var lx = Float.NaN; var ly = 0f; var lt = 0L; var vx = 0f; var vy = 0f
        /** r67: the stretch itself, eased (tau [S_TAU] ms), so a change of speed (the lift's throw) reshapes the card over ~5 frames. */
        var sm = 0f; var smT = 0L
        val out = FloatArray(3) // fx, fy, degrees
        fun reset() { lx = Float.NaN; vx = 0f; vy = 0f; sm = 0f; smT = 0L }
        /** [cx], [cy] screen px at [now] ms, screen width [sw]. Writes out[] and returns it. */
        fun step(cx: Float, cy: Float, now: Long, sw: Float, maxK: Float = 1f): FloatArray {
            if (!lx.isNaN() && now - lt > 120L) reset()  // (a stale state: start over)
            if (!lx.isNaN() && now > lt) {
                val dt = (now - lt).toFloat().coerceIn(4f, 50f)
                val ix = (cx - lx) / dt; val iy = (cy - ly) / dt
                // (r66z8: a ~35 ms time constant: the stretch eases in and out instead of following each frame's speed;
                // at ~20 ms it changed the card's width by up to ~7 px a frame at the lift, s24/r7 lmd "-80 -105")
                val a = 1f - exp(-dt / 35f)
                vx += (ix - vx) * a; vy += (iy - vy) * a
            }
            if (lx.isNaN() || now > lt) { lx = cx; ly = cy; lt = now }
            val pp = p
            val v = sqrt(vx * vx + vy * vy)
            if (noStretch || pp.stretch <= 0f || v < 1e-3f) { out[0] = 1f; out[1] = 1f } else {
                val vs = v * 1000f / sw
                var s = pp.stretch * maxK * (1f - exp(-vs / pp.stretchV))
                if (smoothS) { if (smT == 0L || now - smT > 120L) sm = s else if (now > smT) sm += (s - sm) * (1f - exp(-(now - smT) / S_TAU)); if (now > smT || smT == 0L) smT = now; s = sm }
                val ux2 = vx * vx / (v * v); val uy2 = 1f - ux2
                // along: (1 + s), across: 1 / sqrt(1 + s) (roughly area-keeping)
                val along = 1f + s; val across = 1f / sqrt(along)
                out[0] = along * ux2 + across * uy2
                out[1] = along * uy2 + across * ux2
            }
            out[2] = if ((tiltOn) && pp.tilt > 0f) (vx * 1000f / sw * pp.tilt).coerceIn(-4f, 4f) else 0f
            return out
        }
    }
}
