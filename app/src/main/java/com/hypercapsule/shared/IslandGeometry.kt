package com.hypercapsule.shared

import android.graphics.Rect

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
 * @property leadW width of the leading slot (and minimum width of the trailing slot)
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
    /** Left edge of the compact pill. */
    val pillLeft get() = cx - holeW / 2 - leadW

    companion object {
        /**
         * @param cut the top display cutout bounding rect, in px
         * @param statusBarPx status bar height in px (0 = unknown)
         */
        fun compute(cut: Rect, statusBarPx: Int, density: Float, cfg: Config): IslandGeometry {
            fun dp(px: Number) = px.toFloat() / density
            // The camera hole is round, but on Pixels the cutout's bounding rect can run from the
            // top of the screen down to the hole, so its height overstates the hole. Use the
            // smaller side as the hole's diameter and centre on the hole itself.
            val hole = dp(minOf(cut.width(), cut.height()))
            val holeCy = dp(cut.bottom) - hole / 2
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
                leadW = h * 1.25f,
            )
        }
    }
}
