package com.hypercapsule.app

import android.graphics.Rect
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.hypercapsule.shared.Config
import com.hypercapsule.shared.IslandGeometry
import kotlin.math.max

/**
 * Zoomed mock-up of the top of the screen showing where the compact island sits around the
 * camera, using the same geometry code as the island itself. Updates live while adjusting.
 */
@Composable
fun IslandPreview(cfg: Config, cutout: Rect?, statusBarPx: Int, modifier: Modifier = Modifier) {
    val density = LocalDensity.current.density
    if (cutout == null || cutout.isEmpty) {
        Text(
            "No camera cutout reported for this display, so there's nothing to preview.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = modifier.padding(16.dp),
        )
        return
    }
    val g = IslandGeometry.compute(cutout, statusBarPx, density, cfg)
    val scheme = MaterialTheme.colorScheme
    val measurer = rememberTextMeasurer()
    val sample = "1:23"
    fun style(scale: Float) = TextStyle(color = Color.White, fontSize = (g.h * 0.42f * scale).sp, fontWeight = FontWeight.Medium)

    // Pill layout in screen dp (mirrors CompactRow in IslandUi).
    val textW = measurer.measure(sample, style(1f)).size.width / density
    // Both sides of the camera are as wide as the wider one (mirrors CompactRow).
    val side = max(g.leadW, 2f + textW + g.h * IslandGeometry.TRAIL_PAD)
    val pillW = side * 2 + g.holeW
    val pillLeft = g.pillLeft(pillW)
    val statusBarDp = if (statusBarPx > 0) statusBarPx / density else g.cutoutBottom + 8f

    Column(modifier) {
        BoxWithConstraints(
            Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)),
        ) {
            val viewW = maxWidth.value
            val zoom = (viewW / (pillW + 56f)).coerceIn(1f, 3f)
            val visibleW = viewW / zoom
            val x0 = pillLeft + pillW / 2 - visibleW / 2
            val contentH = max(statusBarDp, g.top + g.h) + 10f

            Canvas(Modifier.fillMaxWidth().height((contentH * zoom).dp)) {
                val s = zoom * density // px per screen-dp
                fun x(v: Float) = (v - x0) * s
                fun y(v: Float) = v * s

                drawRect(scheme.surfaceContainerHighest)
                // Bottom edge of the status bar.
                drawLine(
                    scheme.outline, Offset(0f, y(statusBarDp)), Offset(size.width, y(statusBarDp)),
                    strokeWidth = 1.dp.toPx(), pathEffect = PathEffect.dashPathEffect(floatArrayOf(8f, 8f)),
                )

                // The pill.
                drawRoundRect(
                    Color.Black, topLeft = Offset(x(pillLeft), y(g.top)), size = Size(pillW * s, g.h * s),
                    cornerRadius = CornerRadius(g.h / 2 * s),
                )
                // Leading glyph placeholder.
                val glyph = g.h * IslandGeometry.GLYPH
                drawCircle(
                    scheme.primary, radius = glyph / 2 * s,
                    center = Offset(x(pillLeft + g.h * IslandGeometry.LEAD_PAD + glyph / 2), y(g.top + g.h / 2)),
                )
                // Trailing sample text, right-aligned like the island.
                val text = measurer.measure(sample, style(zoom))
                val right = pillLeft + pillW - g.h * IslandGeometry.TRAIL_PAD
                drawText(
                    text,
                    topLeft = Offset(x(right) - text.size.width, y(g.top + g.h / 2) - text.size.height / 2f),
                )

                // The real camera hole (outlined so it shows on the black pill).
                val camC = Offset(x(g.holeCx), y(g.holeCy))
                drawCircle(Color(0xFF111111), radius = g.hole / 2 * s, center = camC)
                drawCircle(Color(0xFF8E918F), radius = g.hole / 2 * s, center = camC, style = Stroke(1.dp.toPx()))
            }
        }
        Text(
            "Preview of the compact island around your camera (dashed line = bottom of the status bar). " +
                "Use the Live activity button to check it on the real status bar.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(top = 8.dp),
        )
    }
}
