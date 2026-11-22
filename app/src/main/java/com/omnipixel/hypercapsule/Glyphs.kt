package com.omnipixel.hypercapsule

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.unit.dp

/** OmniPixel's own glyphs. */
object Glyphs {
    /**
     * ColorOS-style timer hourglass: flat caps top and bottom, two glass bulbs meeting at the
     * waist, sand heaped in the bottom bulb and a little left in the top one.
     */
    val Hourglass: ImageVector by lazy {
        ImageVector.Builder("Hourglass", 24.dp, 24.dp, 24f, 24f).apply {
            // Caps.
            path(fill = SolidColor(Color.Black)) {
                moveTo(5.5f, 2f); lineTo(18.5f, 2f); arcTo(1f, 1f, 0f, false, true, 18.5f, 4f)
                lineTo(5.5f, 4f); arcTo(1f, 1f, 0f, false, true, 5.5f, 2f); close()
                moveTo(5.5f, 20f); lineTo(18.5f, 20f); arcTo(1f, 1f, 0f, false, true, 18.5f, 22f)
                lineTo(5.5f, 22f); arcTo(1f, 1f, 0f, false, true, 5.5f, 20f); close()
            }
            // Glass outline.
            path(stroke = SolidColor(Color.Black), strokeLineWidth = 1.6f, strokeLineJoin = StrokeJoin.Round) {
                moveTo(7f, 4f); curveTo(7f, 8.5f, 10.5f, 10.5f, 11.2f, 12f); curveTo(10.5f, 13.5f, 7f, 15.5f, 7f, 20f)
                moveTo(17f, 4f); curveTo(17f, 8.5f, 13.5f, 10.5f, 12.8f, 12f); curveTo(13.5f, 13.5f, 17f, 15.5f, 17f, 20f)
            }
            // Sand: a little in the top bulb, a heap in the bottom one.
            path(fill = SolidColor(Color.Black)) {
                moveTo(9.3f, 7.6f); lineTo(14.7f, 7.6f); curveTo(13.8f, 9.2f, 12.6f, 10.2f, 12f, 11f); curveTo(11.4f, 10.2f, 10.2f, 9.2f, 9.3f, 7.6f); close()
                moveTo(8f, 19.4f); curveTo(8.3f, 16.8f, 10.6f, 15.6f, 12f, 15.2f); curveTo(13.4f, 15.6f, 15.7f, 16.8f, 16f, 19.4f); close()
            }
        }.build()
    }
}
