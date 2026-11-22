package com.omnipixel.hypercapsule

import android.graphics.Bitmap
import android.os.SystemClock
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.basicMarquee
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Headphones
import androidx.compose.material.icons.rounded.MusicNote
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.SkipNext
import androidx.compose.material.icons.rounded.SkipPrevious
import androidx.compose.material.icons.rounded.SpeakerGroup
import androidx.compose.material.icons.rounded.Smartphone
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

/*
 * The OPPO-style island's expanded media card: big rounded art (3D flip on track change), title
 * with a marquee, artist, app icon and output chip; a thick wavy seek bar (the wave flattens on
 * pause; the thumb grows while dragging); prev / play-pause morph / next plus the session's custom
 * actions. The card colour comes from the art (see OppoIsland's card drawing). Elements reveal in
 * order through Modifier.reveal(). Nothing here decodes bitmaps or extracts colours per frame.
 */

/** How far the card is being dragged (px, ≤ 0): the art lags behind it a little (parallax). */
val LocalCardDrag = androidx.compose.runtime.staticCompositionLocalOf<() -> Float> { { 0f } }

private val White = Color.White
private val Muted = Color.White.copy(alpha = 0.68f)

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun OppoMediaCard(a: LiveActivity, m: MediaState, c: IslandController) {
    val scheme = LocalScheme.current
    // Composed ahead of time but invisible: keep every clock (marquee, seek wave) idle until shown.
    val reveal = LocalReveal.current
    val visible by remember { androidx.compose.runtime.derivedStateOf { reveal() > 0.01f } }
    val accent by animateColorAsState(m.palette?.let { Color(it.accent) } ?: scheme.primary, tween(420), label = "accent")
    val onAccent by animateColorAsState(m.palette?.let { Color(it.onAccent) } ?: scheme.onPrimary, tween(420), label = "onAccent")

    // Header: art, title / artist, app icon.
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.reveal(0)) { FlipArt((a.leading as? Glyph.Picture)?.bitmap, a.title, 88.dp, accent) }
        Spacer(Modifier.width(16.dp))
        Column(Modifier.weight(1f).reveal(1)) {
            CrossText(a.title, Expressive.text(19.sp, FontWeight.SemiBold, White),
                if (visible) Modifier.basicMarquee(iterations = Int.MAX_VALUE, initialDelayMillis = 1600, velocity = 40.dp) else Modifier)
            Spacer(Modifier.height(2.dp))
            CrossText(a.subtitle ?: "", Expressive.text(15.sp, FontWeight.Normal, Muted), Modifier)
            Spacer(Modifier.height(8.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                OutputChip(m.output, accent)
                // A small live waveform: the card keeps moving with the music.
                if (visible) {
                    Spacer(Modifier.width(10.dp))
                    val d = androidx.compose.ui.platform.LocalDensity.current
                    Waveform(m.playing, with(d) { 26.dp.toPx() })
                }
            }
        }
        Spacer(Modifier.width(10.dp))
        m.appIcon?.let { icon ->
            val img = remember(icon) { icon.asImageBitmap() }
            Image(img, null, modifier = Modifier.size(30.dp).clip(RoundedCornerShape(9.dp)).reveal(1).align(Alignment.Top))
        }
    }

    // Seek bar with times.
    // Always there (a track change can briefly report no duration; the card mustn't jump).
    Box(Modifier.reveal(2)) { WaveSeek(m, accent, c, visible) }

    // Controls: custom action, previous, play/pause, next, custom action.
    Row(
        Modifier.fillMaxWidth().reveal(3),
        horizontalArrangement = Arrangement.SpaceEvenly,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        val custom = m.custom
        CustomSlot(custom.getOrNull(0), c)
        PressIcon(Icons.Rounded.SkipPrevious, 54.dp, enabled = m.previous != null) { c.onInteraction(); m.previous?.invoke() }
        PlayPause(m.playing, accent, onAccent) { c.onInteraction(); m.playPause() }
        PressIcon(Icons.Rounded.SkipNext, 54.dp, enabled = m.next != null) { c.onInteraction(); m.next?.invoke() }
        CustomSlot(custom.getOrNull(1), c)
    }
}

@Composable
private fun CustomSlot(action: IslandAction?, c: IslandController) {
    if (action?.icon == null) { Spacer(Modifier.size(46.dp)); return }
    PressIcon(action.icon, 46.dp, tint = Muted) { c.runAction(action) }
}

/**
 * Text that cross-fades (old blurs up and out, new rises in) when the string changes, like
 * ColorOS's title change during the art flip.
 */
@Composable
private fun CrossText(text: String, style: androidx.compose.ui.text.TextStyle, modifier: Modifier) {
    var shown by remember { mutableStateOf(text) }
    var old by remember { mutableStateOf<String?>(null) }
    val p = remember { Animatable(1f) }
    LaunchedEffect(text) {
        if (text == shown) return@LaunchedEffect
        old = shown; shown = text
        p.snapTo(0f); p.animateTo(1f, tween(260, easing = FastOutSlowInEasing))
        old = null
    }
    Box {
        old?.let {
            BasicText(it, style = style, maxLines = 1, overflow = TextOverflow.Clip, softWrap = false, modifier = Modifier.graphicsLayer {
                alpha = 1f - p.value; translationY = -p.value * 6.dp.toPx()
            })
        }
        BasicText(shown, style = style, maxLines = 1, overflow = TextOverflow.Clip, softWrap = false, modifier = modifier.graphicsLayer {
            if (old == null) return@graphicsLayer
            alpha = p.value; translationY = (1f - p.value) * 6.dp.toPx()
        })
    }
}

/** "Speaker" / headset chip. */
@Composable
private fun OutputChip(output: String?, accent: Color) {
    val icon = when {
        output == null -> Icons.Rounded.Smartphone
        output == "Cast" -> Icons.Rounded.SpeakerGroup
        else -> Icons.Rounded.Headphones
    }
    Row(
        Modifier.clip(RoundedCornerShape(50)).background(Color.White.copy(alpha = 0.12f)).padding(horizontal = 10.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Image(rememberVectorPainter(icon), null, colorFilter = ColorFilter.tint(accent), modifier = Modifier.size(14.dp))
        Spacer(Modifier.width(6.dp))
        BasicText(output ?: "This phone", style = Expressive.text(12.sp, FontWeight.Medium, White), maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

/**
 * Rounded-square art. A new track flips it around its vertical axis (≈240 ms, swapping the picture
 * edge-on, with a little rotational overshoot); art that only arrives later cross-fades in.
 */
@Composable
private fun FlipArt(bmp: Bitmap?, title: String, size: Dp, accent: Color) {
    val img: ImageBitmap? = remember(bmp) { bmp?.asImageBitmap() }
    var shown by remember { mutableStateOf(img) }
    var shownTitle by remember { mutableStateOf(title) }
    val rot = remember { Animatable(0f) }
    val fade = remember { Animatable(1f) }
    LaunchedEffect(title, img) {
        when {
            title != shownTitle -> {
                shownTitle = title
                rot.snapTo(0f)
                rot.animateTo(90f, tween(110, easing = LinearEasing))
                shown = img
                rot.snapTo(-90f)
                rot.animateTo(0f, spring(dampingRatio = 0.55f, stiffness = 520f))
            }
            img != shown -> {
                shown = img
                fade.snapTo(0f); fade.animateTo(1f, tween(260))
            }
        }
    }
    val drag = LocalCardDrag.current
    Box(
        Modifier.size(size).graphicsLayer {
            rotationY = rot.value
            cameraDistance = 10f * density
            // Parallax: the art trails the card when it's pulled.
            translationY = -drag() * 0.3f
        }.clip(RoundedCornerShape(size * 0.24f)).background(accent.copy(alpha = 0.22f)),
        contentAlignment = Alignment.Center,
    ) {
        val cur = shown
        if (cur != null) Image(cur, null, contentScale = ContentScale.Crop, modifier = Modifier.size(size).graphicsLayer {
            alpha = fade.value; val s = 1.08f - 0.08f * fade.value; scaleX = s; scaleY = s
        })
        else Image(rememberVectorPainter(Icons.Rounded.MusicNote), null, colorFilter = ColorFilter.tint(accent), modifier = Modifier.size(size * 0.45f))
    }
}

/** Icon button that shrinks with a soft disc behind it while pressed. */
@Composable
private fun PressIcon(icon: ImageVector, size: Dp, enabled: Boolean = true, tint: Color = White, onClick: () -> Unit) {
    val haptics = LocalHaptics.current
    var pressed by remember { mutableStateOf(false) }
    val p by animateFloatAsState(if (pressed) 1f else 0f, if (pressed) tween(60) else spring(dampingRatio = 0.5f, stiffness = 600f), label = "press")
    Box(
        Modifier.size(size).pointerInput(enabled) {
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
                if (up) { haptics(Haptic.Button); onClick() }
            }
        },
        contentAlignment = Alignment.Center,
    ) {
        Canvas(Modifier.size(size)) { drawCircle(Color.Black.copy(alpha = 0.18f * p), radius = this.size.minDimension / 2 * (0.7f + 0.3f * p)) }
        Image(rememberVectorPainter(icon), null, colorFilter = ColorFilter.tint(if (enabled) tint else tint.copy(alpha = 0.35f)),
            modifier = Modifier.size(size * 0.56f).graphicsLayer { val s = 1f - 0.15f * p; scaleX = s; scaleY = s; alpha = 1f - 0.35f * p })
    }
}

/** Big accent play/pause: squircle while playing, circle while paused, glyphs cross-fade with a turn. */
@Composable
private fun PlayPause(playing: Boolean, accent: Color, onAccent: Color, onClick: () -> Unit) {
    val haptics = LocalHaptics.current
    var pressed by remember { mutableStateOf(false) }
    val p by animateFloatAsState(if (pressed) 1f else 0f, if (pressed) tween(60) else spring(dampingRatio = 0.5f, stiffness = 600f), label = "pp")
    val morph by animateFloatAsState(if (playing) 1f else 0f, spring(dampingRatio = 0.7f, stiffness = 500f), label = "morph")
    val size = 68.dp
    Box(
        Modifier.size(size).graphicsLayer { val s = 1f - 0.08f * p; scaleX = s; scaleY = s }
            .clip(RoundedCornerShape(lerpDp(size / 2, size * 0.3f, morph))).background(accent)
            .pointerInput(Unit) {
                awaitEachGesture {
                    val down = awaitFirstDown(); down.consume(); pressed = true
                    var up = false
                    while (true) {
                        val e = awaitPointerEvent()
                        val ch = e.changes.firstOrNull { it.id == down.id } ?: break
                        if (!ch.pressed) { ch.consume(); up = true; break }
                    }
                    pressed = false
                    if (up) { haptics(Haptic.Button); onClick() }
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        Image(rememberVectorPainter(Icons.Rounded.Pause), null, colorFilter = ColorFilter.tint(onAccent), modifier = Modifier.size(34.dp).graphicsLayer {
            alpha = morph; rotationZ = (1f - morph) * -90f; val s = 0.6f + 0.4f * morph; scaleX = s; scaleY = s
        })
        Image(rememberVectorPainter(Icons.Rounded.PlayArrow), null, colorFilter = ColorFilter.tint(onAccent), modifier = Modifier.size(36.dp).graphicsLayer {
            alpha = 1f - morph; rotationZ = morph * 90f; val s = 1f - 0.4f * morph; scaleX = s; scaleY = s
        })
    }
}

private fun lerpDp(a: Dp, b: Dp, t: Float) = a + (b - a) * t

/**
 * Thick rounded seek bar like the Pixel's: the played part is a wave that travels while playing
 * and flattens out on pause; a vertical thumb grows while dragging; the position follows the
 * finger and is sent on release. Elapsed / remaining under it. Drawn from one frame clock (only
 * while playing or animating), so playback doesn't recompose the card.
 */
@Composable
private fun WaveSeek(m: MediaState, accent: Color, c: IslandController, visible: Boolean) {
    var dragFrac by remember { mutableStateOf<Float?>(null) }
    var phase by remember { mutableFloatStateOf(0f) }
    var nowMs by remember { mutableLongStateOf(SystemClock.elapsedRealtime()) }
    val amp = remember { Animatable(if (m.playing) 1f else 0f) }
    val thumb by animateFloatAsState(if (dragFrac != null) 1f else 0f, spring(dampingRatio = 0.6f, stiffness = 600f), label = "thumb")
    val scope = rememberCoroutineScope()
    // A track change sends the bar back to 0 smoothly instead of jumping.
    val back = remember { Animatable(0f) }
    var lastDuration by remember { mutableLongStateOf(m.durationMs) }
    LaunchedEffect(m.durationMs) {
        if (m.durationMs != lastDuration) {
            lastDuration = m.durationMs
            back.snapTo(1f); back.animateTo(0f, tween(300, easing = FastOutSlowInEasing))
        }
    }
    LaunchedEffect(m.playing) { amp.animateTo(if (m.playing) 1f else 0f, tween(if (m.playing) 360 else 260)) }
    // Phase and time tick only while playing (and while the wave is settling flat).
    LaunchedEffect(m.playing, m.updatedAtElapsed, visible) {
        if (!visible) return@LaunchedEffect
        var last = 0L
        while (m.playing || amp.value > 0.001f) {
            val n = withFrameNanos { it }
            if (last != 0L) phase += (n - last) / 1e9f * (if (m.playing) 1f else amp.value)
            last = n
            nowMs = SystemClock.elapsedRealtime()
            delay(9)
        }
    }
    fun position(): Long {
        if (m.durationMs <= 0) return 0
        val pos = if (m.playing) m.positionMs + ((nowMs - m.updatedAtElapsed) * m.speed).toLong() else m.positionMs
        return pos.coerceIn(0, m.durationMs)
    }
    // The bar reads the clock at draw time; the labels only recompose when the second changes.
    val shownSec by remember(m) { androidx.compose.runtime.derivedStateOf {
        ((dragFrac?.let { it * m.durationMs }?.toLong() ?: position()) / 1000)
    } }
    val shownMs = shownSec * 1000
    Column {
        Canvas(
            Modifier.fillMaxWidth().height(30.dp).pointerInput(m.seekTo != null && m.durationMs > 0) {
                if (m.seekTo == null || m.durationMs <= 0) return@pointerInput
                awaitEachGesture {
                    val down = awaitFirstDown()
                    down.consume()
                    c.onInteraction()
                    dragFrac = (down.position.x / size.width).coerceIn(0f, 1f)
                    while (true) {
                        val e = awaitPointerEvent()
                        val ch = e.changes.firstOrNull { it.id == down.id } ?: break
                        ch.consume()
                        if (!ch.pressed) break
                        dragFrac = (ch.position.x / size.width).coerceIn(0f, 1f)
                    }
                    dragFrac?.let { f -> m.seekTo.invoke((f * m.durationMs).toLong()) }
                    scope.launch { delay(350); dragFrac = null }
                }
            },
        ) {
            val stroke = 5.dp.toPx()
            val y = size.height / 2
            val frac = dragFrac ?: if (m.durationMs > 0) position() / m.durationMs.toFloat() else 0f
            val f = (frac * (1f - back.value)).coerceIn(0f, 1f)
            val x = size.width * f
            // Track.
            drawLine(Color.White.copy(alpha = 0.22f), Offset(x, y), Offset(size.width, y), strokeWidth = stroke, cap = StrokeCap.Round)
            // Played part: a travelling wave (flat when paused or dragging).
            val a = 3.dp.toPx() * amp.value * (1f - thumb)
            if (a > 0.2f && x > stroke) {
                val path = wavePath
                path.reset()
                val wl = 22.dp.toPx()
                val ph = phase * 2f * PI.toFloat() * 0.9f
                var px = 0f
                path.moveTo(0f, y + a * sin(-ph))
                while (px < x) {
                    px = (px + 3f).coerceAtMost(x)
                    path.lineTo(px, y + a * sin(px / wl * 2f * PI.toFloat() - ph))
                }
                drawPath(path, accent, style = Stroke(width = stroke, cap = StrokeCap.Round))
            } else {
                drawLine(accent, Offset(0f, y), Offset(x, y), strokeWidth = stroke, cap = StrokeCap.Round)
            }
            // Thumb: a vertical pill that grows while dragging.
            val tw = (4.dp + 2.dp * thumb).toPx()
            val th = (16.dp + 8.dp * thumb).toPx()
            drawRoundRect(accent, Offset(x - tw / 2, y - th / 2), Size(tw, th), CornerRadius(tw / 2))
        }
        Row(Modifier.fillMaxWidth()) {
            BasicText(formatDuration(shownMs), style = Expressive.text(12.sp, color = Muted, tabular = true))
            Spacer(Modifier.weight(1f))
            BasicText("-" + formatDuration((m.durationMs - shownMs).coerceAtLeast(0)), style = Expressive.text(12.sp, color = Muted, tabular = true))
        }
    }
}

private val wavePath = Path()

@Suppress("unused")
private fun keep() = abs(0f)
