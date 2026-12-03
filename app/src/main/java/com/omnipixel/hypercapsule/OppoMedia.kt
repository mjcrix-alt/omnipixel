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
import androidx.compose.material.icons.rounded.SettingsInputAntenna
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
import kotlin.math.max

/*
 * The OPPO-style island's expanded media card, laid out like the ColorOS 16 card (see
 * reference/coloros/notes/media-card-target.md): rounded art top-left (3D flip on track change),
 * title / artist beside it with the app icon top-right, a thin white progress bar with elapsed and
 * total times, then plain white previous / play-pause / next glyphs and the output glyph at the far
 * right. Calm and flat: no chips, no discs. The card's wash and blur are drawn by OppoIsland.
 * Elements reveal in order through Modifier.reveal(); nothing here decodes bitmaps per frame.
 */

/** How far the card is being dragged (px, ≤ 0): the art lags behind it a little (parallax). */
val LocalCardDrag = androidx.compose.runtime.staticCompositionLocalOf<() -> Float> { { 0f } }

/**
 * True while the island's own album art (OppoIsland's ArtMorph / AOD flight) stands in for this card's
 * art on its way between the pill and the card: the card's art is not drawn, so there is only ever one.
 */
val LocalArtHidden = androidx.compose.runtime.staticCompositionLocalOf<() -> Boolean> { { false } }

/** The card art's place inside an OPPO media card (ExpandedCard's padding): left, top. */
internal val ART_INSET_X = 18.dp
internal val ART_INSET_Y = 18.dp
/** The card art's corner, as a fraction of its size (FlipArt). */
internal const val ART_CORNER = 0.11f

private val White = Color.White
/** ColorOS secondary text: white at 55 %. */
internal val Secondary = Color.White.copy(alpha = 0.55f)

/** ColorOS card metrics (1080 px screen): art 216 px, gap 24 px, glyphs ≈ 56 px. */
internal val ART = 82.dp
internal val ART_GAP = 10.dp

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun OppoMediaCard(a: LiveActivity, m: MediaState, c: IslandController) {
    val scheme = LocalScheme.current
    // Composed ahead of time but invisible: keep every clock (marquee, progress) idle until shown.
    val reveal = LocalReveal.current
    val visible by remember { androidx.compose.runtime.derivedStateOf { reveal() > 0.01f } }
    val accent by animateColorAsState(m.palette?.let { Color(it.accent) } ?: scheme.primary, tween(420), label = "accent")

    Row(Modifier.fillMaxWidth()) {
        Box(Modifier.reveal(0)) { FlipArt((a.leading as? Glyph.Picture)?.bitmap, a.title, ART, accent) }
        Spacer(Modifier.width(ART_GAP))
        Column(Modifier.weight(1f).height(ART + 2.dp)) {
            TitleBlock(a.title, a.subtitle, m.appIcon, visible, Modifier.reveal(1))
            Spacer(Modifier.weight(1f))
            // Always there (a track change can briefly report no duration; the card mustn't jump).
            Box(Modifier.reveal(2)) { FlatSeek(m, c, visible) }
        }
    }
    GlyphRow(Modifier.reveal(3), trailing = {
        GlyphButton(outputIcon(m.output), 30.dp) { c.onInteraction(); c.runOutputSwitcher(a) }
    }) {
        GlyphButton(Icons.Rounded.SkipPrevious, 38.dp, enabled = m.previous != null) { c.onInteraction(); m.previous?.invoke() }
        PlayPause(m.playing) { c.onInteraction(); m.playPause() }
        GlyphButton(Icons.Rounded.SkipNext, 38.dp, enabled = m.next != null) { c.onInteraction(); m.next?.invoke() }
    }
}

/** Title (white, semibold) and secondary line (white 55 %), app icon top-right. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun TitleBlock(title: String, subtitle: String?, icon: Bitmap?, visible: Boolean, modifier: Modifier = Modifier,
                        big: Boolean = false, rolling: Boolean = false) {
    Row(modifier.fillMaxWidth().padding(top = 2.dp)) {
        Column(Modifier.weight(1f)) {
            val style = Expressive.text(if (big) 26.sp else 17.5.sp, FontWeight.SemiBold, White, tabular = big)
            if (rolling) RollingText(title, style)
            else CrossText(title, style,
                if (visible) Modifier.basicMarquee(iterations = Int.MAX_VALUE, initialDelayMillis = 1600, velocity = 40.dp) else Modifier)
            if (!subtitle.isNullOrBlank()) {
                Spacer(Modifier.height(2.dp))
                CrossText(subtitle, Expressive.text(15.sp, FontWeight.Normal, Secondary), Modifier)
            }
        }
        if (icon != null) {
            Spacer(Modifier.width(10.dp))
            val img = remember(icon) { icon.asImageBitmap() }
            Image(img, null, modifier = Modifier.size(24.dp).clip(RoundedCornerShape(6.dp)))
        }
    }
}

/**
 * The controls row, placed like ColorOS's: the glyphs start under the text column, evenly spaced
 * across it, with one more (output) at the far right.
 */
@Composable
internal fun GlyphRow(modifier: Modifier, trailing: (@Composable () -> Unit)? = null, glyphs: @Composable () -> Unit) {
    androidx.compose.ui.layout.Layout(
        content = { glyphs(); trailing?.invoke() },
        modifier = modifier.fillMaxWidth().height(48.dp),
    ) { ms, cons ->
        val n = ms.size - (if (trailing != null) 1 else 0)
        val ps = ms.map { it.measure(androidx.compose.ui.unit.Constraints()) }
        val w = cons.maxWidth
        val start = (ART + ART_GAP).roundToPx() + 4.dp.roundToPx()
        val step = ((w - start) * 0.3f).toInt()
        layout(w, 48.dp.roundToPx()) {
            ps.forEachIndexed { i, p ->
                val cx = if (i < n) start + step * i else w - p.width / 2
                p.placeRelative(cx - p.width / 2, (48.dp.roundToPx() - p.height) / 2)
            }
        }
    }
}

internal fun outputIcon(output: String?): ImageVector = when {
    output == null -> Icons.Rounded.SettingsInputAntenna
    output == "Cast" -> Icons.Rounded.SpeakerGroup
    else -> Icons.Rounded.Headphones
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
    val hidden = LocalArtHidden.current
    Box(
        Modifier.size(size).graphicsLayer {
            // The island's travelling art is drawn in its place.
            if (hidden()) { alpha = 0f; return@graphicsLayer }
            rotationY = rot.value
            cameraDistance = 10f * density
            // Parallax: the art trails the card when it's pulled.
            translationY = -drag() * 0.3f
        }.clip(RoundedCornerShape(size * ART_CORNER)).background(accent.copy(alpha = 0.22f)),
        contentAlignment = Alignment.Center,
    ) {
        val cur = shown
        if (cur != null) Image(cur, null, contentScale = ContentScale.Crop, modifier = Modifier.size(size).graphicsLayer {
            alpha = fade.value; val s = 1.08f - 0.08f * fade.value; scaleX = s; scaleY = s
        })
        else Image(rememberVectorPainter(Icons.Rounded.MusicNote), null, colorFilter = ColorFilter.tint(accent), modifier = Modifier.size(size * 0.45f))
    }
}

/** Plain white glyph (no disc), shrinking and dimming a little while pressed. */
@Composable
internal fun GlyphButton(icon: ImageVector, size: Dp, enabled: Boolean = true, tint: Color = White, onClick: () -> Unit) {
    val haptics = LocalHaptics.current
    // (Latest onClick: the gesture loop outlives recompositions, e.g. a new media session's controls.)
    val click by androidx.compose.runtime.rememberUpdatedState(onClick)
    var pressed by remember { mutableStateOf(false) }
    val p by animateFloatAsState(if (pressed) 1f else 0f, if (pressed) tween(60) else spring(dampingRatio = 0.5f, stiffness = 600f), label = "press")
    Box(
        Modifier.size(48.dp).pointerInput(enabled) {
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
                if (up) { haptics(Haptic.Button); click() }
            }
        },
        contentAlignment = Alignment.Center,
    ) {
        Image(rememberVectorPainter(icon), null, colorFilter = ColorFilter.tint(if (enabled) tint else tint.copy(alpha = 0.35f)),
            modifier = Modifier.size(size).graphicsLayer { val s = 1f - 0.15f * p; scaleX = s; scaleY = s; alpha = 1f - 0.4f * p })
    }
}

/** Plain white play / pause: the glyphs cross-fade with a quarter turn. */
@Composable
internal fun PlayPause(playing: Boolean, onClick: () -> Unit) {
    val haptics = LocalHaptics.current
    // The gesture loop below lives as long as the button (pointerInput(Unit)): it must call the latest
    // onClick. It kept the first composition's, whose MediaState said "playing", so after a pause every
    // tap paused again and music could never be resumed from the card.
    val click by androidx.compose.runtime.rememberUpdatedState(onClick)
    var pressed by remember { mutableStateOf(false) }
    val p by animateFloatAsState(if (pressed) 1f else 0f, if (pressed) tween(60) else spring(dampingRatio = 0.5f, stiffness = 600f), label = "pp")
    val morph by animateFloatAsState(if (playing) 1f else 0f, spring(dampingRatio = 0.7f, stiffness = 500f), label = "morph")
    Box(
        Modifier.size(48.dp).graphicsLayer { val s = 1f - 0.12f * p; scaleX = s; scaleY = s; alpha = 1f - 0.4f * p }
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
                    if (up) { haptics(Haptic.Button); click() }
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        Image(rememberVectorPainter(Icons.Rounded.Pause), null, colorFilter = ColorFilter.tint(White), modifier = Modifier.size(40.dp).graphicsLayer {
            alpha = morph; rotationZ = (1f - morph) * -90f; val s = 0.6f + 0.4f * morph; scaleX = s; scaleY = s
        })
        Image(rememberVectorPainter(Icons.Rounded.PlayArrow), null, colorFilter = ColorFilter.tint(White), modifier = Modifier.size(42.dp).graphicsLayer {
            alpha = 1f - morph; rotationZ = morph * 90f; val s = 1f - 0.4f * morph; scaleX = s; scaleY = s
        })
    }
}

/**
 * Thin, fully rounded progress bar (white on white 20 %), elapsed under its start and total under
 * its end. No thumb at rest; while dragging the bar thickens and a thumb grows, the position follows
 * the finger and is sent on release. The bar reads the clock at draw time (10 Hz while playing), so
 * playback doesn't recompose the card; the labels change once a second.
 */
@Composable
internal fun FlatSeek(m: MediaState, c: IslandController, visible: Boolean) {
    var dragFrac by remember { mutableStateOf<Float?>(null) }
    var nowMs by remember { mutableLongStateOf(SystemClock.elapsedRealtime()) }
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
    LaunchedEffect(m.playing, m.updatedAtElapsed, visible) {
        nowMs = SystemClock.elapsedRealtime()
        if (!visible) return@LaunchedEffect
        while (m.playing) { delay(100); nowMs = SystemClock.elapsedRealtime() }
    }
    fun position(): Long {
        if (m.durationMs <= 0) return 0
        val pos = if (m.playing) m.positionMs + ((nowMs - m.updatedAtElapsed) * m.speed).toLong() else m.positionMs
        return pos.coerceIn(0, m.durationMs)
    }
    val shownSec by remember(m) { androidx.compose.runtime.derivedStateOf {
        ((dragFrac?.let { it * m.durationMs }?.toLong() ?: position()) / 1000)
    } }
    val shownMs = shownSec * 1000
    // (The drag loop outlives recompositions: seek with the current track's duration / controls.)
    val mNow by androidx.compose.runtime.rememberUpdatedState(m)
    Column {
        Canvas(
            Modifier.fillMaxWidth().height(20.dp).pointerInput(m.seekTo != null && m.durationMs > 0) {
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
                    dragFrac?.let { f -> mNow.seekTo?.invoke((f * mNow.durationMs).toLong()) }
                    scope.launch { delay(350); dragFrac = null }
                }
            },
        ) {
            val h = (4.dp + 3.dp * thumb).toPx()
            val y = size.height / 2
            val frac = dragFrac ?: if (m.durationMs > 0) position() / m.durationMs.toFloat() else 0f
            val x = size.width * (frac * (1f - back.value)).coerceIn(0f, 1f)
            val cr = CornerRadius(h / 2)
            drawRoundRect(White.copy(alpha = 0.2f), Offset(0f, y - h / 2), Size(size.width, h), cr)
            if (x > 0.5f) drawRoundRect(White, Offset(0f, y - h / 2), Size(max(x, h), h), cr)
            if (thumb > 0.01f) drawCircle(White, 8.dp.toPx() * thumb, Offset(x, y))
        }
        Row(Modifier.fillMaxWidth()) {
            BasicText(formatDuration(shownMs), style = Expressive.text(11.sp, FontWeight.Normal, color = Secondary, tabular = true))
            Spacer(Modifier.weight(1f))
            BasicText(formatDuration(m.durationMs.coerceAtLeast(0)), style = Expressive.text(11.sp, FontWeight.Normal, color = Secondary, tabular = true))
        }
    }
}
