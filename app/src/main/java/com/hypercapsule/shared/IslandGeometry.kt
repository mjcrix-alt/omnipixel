package com.hypercapsule.shared

import android.graphics.Rect
import android.graphics.RectF
import android.view.DisplayCutout

/**
 * Compact-island geometry in dp, shared by the island (in SystemUI) and the settings
 * preview so the preview matches what is drawn on screen.
 *
 * @property hole camera hole diameter
 * @property holeW width of the gap left for the camera (hole + side padding)
 * @property h pill height
 * @property top pill top edge (screen coordinates)
 * @property cx horizontal centre of the gap (screen coordinates, includes calibration)
 * @property holeCx / [holeCy] actual centre of the camera hole (no calibration)
 * @property leadW minimum width of each side of the pill (the glyph side and the trailing side)
 */
data class IslandGeometry(
    val hole: Float,
    val holeW: Float,
    val h: Float,
    val top: Float,
    val cx: Float,
    val holeCx: Float,
    val holeCy: Float,
    val cutoutBottom: Float,
    val leadW: Float,
) {
    /** Left edge of a compact pill [pillW] wide: it's always centred on the camera gap. */
    fun pillLeft(pillW: Float) = cx - pillW / 2

    companion object {
        // Compact pill proportions, as fractions of the pill height.
        /** Leading slot width (glyph + a little air before the camera gap). */
        const val LEAD_W = 0.95f
        /** Space between the pill's left end and the glyph. */
        const val LEAD_PAD = 0.2f
        /** Leading glyph size. */
        const val GLYPH = 0.62f
        /** Space after the trailing content. */
        const val TRAIL_PAD = 0.26f

        /**
         * The camera hole itself, in px. Pixels report a bounding rect from the top of the
         * screen down past the hole (e.g. 92x172 at y=0 on a Pixel 10 Pro, for an 83 px hole
         * centred at y=86), so use the cutout *path* when there is one.
         */
        fun holeRect(cutout: DisplayCutout?): Rect? {
            val b = cutout?.boundingRectTop?.takeIf { !it.isEmpty } ?: return null
            runCatching {
                val bounds = RectF()
                cutout.cutoutPath?.computeBounds(bounds, true)
                val r = Rect().also { bounds.roundOut(it) }
                if (!r.isEmpty && r.intersect(b) && !r.isEmpty) return r
            }
            // Fallback: a round hole sitting at the bottom of the bounding rect.
            val d = minOf(b.width(), b.height())
            return Rect(b.centerX() - d / 2, b.bottom - d, b.centerX() + d / 2, b.bottom)
        }

        /**
         * @param cut the camera hole (see [holeRect]), in px
         * @param statusBarPx status bar height in px (0 = unknown)
         */
        fun compute(cut: Rect, statusBarPx: Int, density: Float, cfg: Config): IslandGeometry {
            fun dp(px: Number) = px.toFloat() / density
            val hole = dp(minOf(cut.width(), cut.height()))
            val holeCy = dp(cut.exactCenterY())
            var h = hole + cfg.holePadVDp * 2
            if (statusBarPx > 0) h = h.coerceAtMost(dp(statusBarPx))
            return IslandGeometry(
                hole = hole,
                holeW = hole + cfg.holePadHDp * 2,
                h = h,
                top = (holeCy - h / 2 + cfg.offsetYDp).coerceAtLeast(0f),
                cx = dp(cut.exactCenterX()) + cfg.offsetXDp,
                holeCx = dp(cut.exactCenterX()),
                holeCy = holeCy,
                cutoutBottom = dp(cut.bottom),
                leadW = h * LEAD_W,
            )
        }
    }
}
