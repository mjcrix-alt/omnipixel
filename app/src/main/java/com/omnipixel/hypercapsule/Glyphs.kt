package com.omnipixel.hypercapsule

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.graphicsLayer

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

/**
 * ColorOS timer hourglass, live: two rounded bulbs meeting at a narrow waist, no caps. The bulb
 * with the sand is solid, the empty one an outline; the sand runs from top to bottom over each
 * minute, and on the minute the glass flips over (spring) and starts again, with a slight wobble.
 */
@androidx.compose.runtime.Composable
fun HourglassGlyph(color: Color, size: androidx.compose.ui.unit.Dp) {
    var now by androidx.compose.runtime.remember { androidx.compose.runtime.mutableLongStateOf(System.currentTimeMillis()) }
    // Only ticks while shown (pre-built, invisible cards stay idle).
    val reveal = LocalReveal.current
    val visible by androidx.compose.runtime.remember { androidx.compose.runtime.derivedStateOf { reveal() > 0.01f } }
    androidx.compose.runtime.LaunchedEffect(visible) {
        while (visible) { now = System.currentTimeMillis(); kotlinx.coroutines.delay(500) }
    }
    val minute = now / 60_000
    val rot = androidx.compose.runtime.remember { androidx.compose.animation.core.Animatable(0f) }
    var flipping by androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf(false) }
    var lastMinute by androidx.compose.runtime.remember { androidx.compose.runtime.mutableLongStateOf(minute) }
    androidx.compose.runtime.LaunchedEffect(minute) {
        if (minute == lastMinute) return@LaunchedEffect
        lastMinute = minute
        flipping = true
        try {
            rot.snapTo(0f)
            rot.animateTo(180f, androidx.compose.animation.core.spring(dampingRatio = 0.62f, stiffness = 260f))
        } finally { rot.snapTo(0f); flipping = false }
    }
    // Sand in the top bulb: full at the start of the minute, gone at its end (bottom the reverse).
    val level = if (flipping) 1f else ((now % 60_000) / 60_000f)
    val wobble = kotlin.math.sin(now / 900.0).toFloat() * 4f
    androidx.compose.foundation.Canvas(
        androidx.compose.ui.Modifier.size(size).graphicsLayer { rotationZ = rot.value + if (flipping) 0f else wobble },
    ) {
        val w = this.size.width; val h = this.size.height
        val sw = w * 0.1f                      // outline ≈ 2.4 dp at 24 dp
        val l = w * 0.2f; val r = w * 0.8f      // outer edge
        val waist = w * 0.06f                   // half the waist (≈ 12 % of the width)
        val top = h * 0.12f; val bot = h * 0.88f; val mid = h / 2f
        val cr = w * 0.08f
        fun bulb(y0: Float, flip: Boolean): androidx.compose.ui.graphics.Path = androidx.compose.ui.graphics.Path().apply {
            val dir = if (flip) -1f else 1f
            // Outer edge (slightly wider), rounded corners, sides curving into the waist.
            moveTo(l + cr, y0)
            lineTo(r - cr, y0)
            quadraticTo(r, y0, r - cr * 0.2f, y0 + dir * cr)
            cubicTo(r - w * 0.05f, y0 + (mid - y0) * 0.45f, w / 2 + waist * 2f, mid - dir * h * 0.06f, w / 2 + waist, mid)
            lineTo(w / 2 - waist, mid)
            cubicTo(w / 2 - waist * 2f, mid - dir * h * 0.06f, l + w * 0.05f, y0 + (mid - y0) * 0.45f, l + cr * 0.2f, y0 + dir * cr)
            quadraticTo(l, y0, l + cr, y0)
            close()
        }
        val topBulb = bulb(top, false)
        val botBulb = bulb(bot, true)
        val stroke = androidx.compose.ui.graphics.drawscope.Stroke(sw, join = androidx.compose.ui.graphics.StrokeJoin.Round)
        drawPath(topBulb, color, style = stroke)
        drawPath(botBulb, color, style = stroke)
        // Sand: the top bulb's fill shrinks from the top down; the bottom's grows from its base.
        val topSand = 1f - level
        if (topSand > 0.01f) clipRect(top = top + (mid - top) * (1f - topSand), bottom = mid) { drawPath(topBulb, color) }
        if (level > 0.01f) clipRect(top = bot - (bot - mid) * level, bottom = bot + sw) { drawPath(botBulb, color) }
    }
}
