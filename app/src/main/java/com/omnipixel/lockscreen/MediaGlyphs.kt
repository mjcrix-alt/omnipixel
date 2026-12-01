package com.omnipixel.lockscreen

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.size
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Fill
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.unit.Dp
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Animated media controls for the lock screen (pill + full player), owner request 2026-12-01:
 * - play / pause: the two pause bars morph into the play triangle and back (it flips on the tap,
 *   then follows the session; if the app never reacts it returns to the real state after 1.5 s);
 * - previous / next: the glyph slides out in its direction while a fresh one slides in behind it;
 * - every button squeezes a little while pressed and springs back.
 */
internal object MediaGlyphs {
    /** Press squeeze: down quickly, back with a soft bounce. */
    @Composable
    fun pressScale(pressed: Boolean): Float {
        val p by animateFloatAsState(if (pressed) 1f else 0f,
            if (pressed) tween(70) else spring(dampingRatio = 0.45f, stiffness = 700f), label = "press")
        return 1f - 0.14f * p
    }

    /**
     * Optimistic playing state: flips on [tapped] at once, follows [playing] from the session, and
     * falls back to [playing] if the session hasn't confirmed within 1.5 s.
     */
    class PlayState(initial: Boolean) {
        var shown by mutableStateOf(initial)
        var taps by mutableIntStateOf(0)
        fun tap() { shown = !shown; taps++ }
    }

    @Composable
    fun rememberPlayState(playing: Boolean): PlayState {
        val st = remember { PlayState(playing) }
        val latest by rememberUpdatedState(playing)
        LaunchedEffect(playing) { st.shown = playing }
        LaunchedEffect(st.taps) { if (st.taps > 0) { delay(1500); st.shown = latest } }
        return st
    }

    /** Play (0) <-> pause (1), drawn as two quads that morph, with rounded corners. */
    @Composable
    fun PlayPauseMorph(pause: Boolean, size: Dp, tint: Color, modifier: Modifier = Modifier) {
        val k by animateFloatAsState(if (pause) 1f else 0f, spring(dampingRatio = 0.78f, stiffness = 300f), label = "morph")
        Canvas(modifier.size(size)) {
            val w = this.size.width; val h = this.size.height
            val t = k.coerceIn(-0.1f, 1.1f)
            fun lerp(a: Float, b: Float) = a + (b - a) * t
            // Play: triangle split at x = 0.56 into a left quad and a right sliver; pause: two bars.
            val left = floatArrayOf(
                lerp(0.30f, 0.26f), lerp(0.17f, 0.19f),
                lerp(0.56f, 0.43f), lerp(0.335f, 0.19f),
                lerp(0.56f, 0.43f), lerp(0.665f, 0.81f),
                lerp(0.30f, 0.26f), lerp(0.83f, 0.81f),
            )
            val right = floatArrayOf(
                lerp(0.56f, 0.57f), lerp(0.335f, 0.19f),
                lerp(0.83f, 0.74f), lerp(0.50f, 0.19f),
                lerp(0.83f, 0.74f), lerp(0.50f, 0.81f),
                lerp(0.56f, 0.57f), lerp(0.665f, 0.81f),
            )
            val stroke = Stroke(width = w * 0.075f, join = StrokeJoin.Round)
            for (q in arrayOf(left, right)) {
                val path = Path().apply {
                    moveTo(q[0] * w, q[1] * h); lineTo(q[2] * w, q[3] * h); lineTo(q[4] * w, q[5] * h); lineTo(q[6] * w, q[7] * h); close()
                }
                drawPath(path, tint, style = Fill)
                drawPath(path, tint, style = stroke)
            }
        }
    }

    /** Skip kick: 0 -> 1 on each tap (the glyph slides out, a fresh one slides in). */
    class Kick { val a = Animatable(1f) }

    @Composable
    fun rememberKick() = remember { Kick() }

    @Composable
    fun kickLauncher(kick: Kick): () -> Unit {
        val scope = rememberCoroutineScope()
        return { scope.launch { kick.a.snapTo(0f); kick.a.animateTo(1f, tween(360, easing = FastOutSlowInEasing)) } }
    }

    /** A skip glyph (previous / next) at [size], sliding with [kick] in [dir] (+1 next, -1 previous). */
    @Composable
    fun SkipSlide(icon: ImageVector, dir: Float, kick: Kick, size: Dp, tint: Color, modifier: Modifier = Modifier) {
        val painter = rememberVectorPainter(icon)
        val k = kick.a.value
        Box(modifier.size(size).clipToBounds(), contentAlignment = Alignment.Center) {
            if (k < 1f) {
                // Outgoing: slides off in its direction and fades.
                Image(painter, null, colorFilter = ColorFilter.tint(tint), modifier = Modifier.size(size).graphicsLayer {
                    translationX = dir * k * this.size.width * 0.7f; alpha = (1f - k * 1.6f).coerceIn(0f, 1f)
                    val s = 1f - 0.2f * k; scaleX = s; scaleY = s
                })
            }
            // Incoming (or resting): from the other side, growing back to full size.
            Image(painter, null, colorFilter = ColorFilter.tint(tint), modifier = Modifier.size(size).graphicsLayer {
                translationX = -dir * (1f - k) * this.size.width * 0.5f; alpha = ((k - 0.25f) / 0.75f).coerceIn(0f, 1f)
                val s = 0.8f + 0.2f * k; scaleX = s; scaleY = s
            })
        }
    }

    /**
     * Touch target that reports pressed / tapped (same handling as OppoMedia.GlyphButton: the down is
     * consumed so the player's pull-to-close and the bar's swipe don't start from a button).
     */
    @Composable
    fun PressBox(touch: Dp, enabled: Boolean, onTap: () -> Unit, modifier: Modifier = Modifier, content: @Composable (Boolean) -> Unit) {
        var pressed by remember { mutableStateOf(false) }
        val tap by rememberUpdatedState(onTap)
        Box(
            modifier.size(touch).pointerInput(enabled) {
                if (!enabled) return@pointerInput
                awaitEachGesture {
                    val down = awaitFirstDown()
                    down.consume()
                    pressed = true
                    var up = false
                    while (true) {
                        val e = awaitPointerEvent()
                        val ch = e.changes.firstOrNull { it.id == down.id } ?: break
                        if (!ch.pressed) { ch.consume(); up = true; break }
                        if (ch.position.x !in 0f..this.size.width.toFloat() || ch.position.y !in 0f..this.size.height.toFloat()) break
                    }
                    pressed = false
                    if (up) tap()
                }
            },
            contentAlignment = Alignment.Center,
        ) { content(pressed) }
    }
}
