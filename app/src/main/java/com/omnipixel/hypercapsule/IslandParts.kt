package com.omnipixel.hypercapsule

import android.os.SystemClock
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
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
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Flag
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Remove
import androidx.compose.material.icons.rounded.SkipNext
import androidx.compose.material.icons.rounded.SkipPrevious
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.runtime.State
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.rounded.Smartphone
import androidx.compose.material.icons.rounded.PowerSettingsNew
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.omnipixel.shared.ActivityKind
import kotlinx.coroutines.delay
import kotlin.math.abs
import androidx.compose.material.icons.rounded.FlashlightOn
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.animation.core.snap
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import kotlin.math.roundToInt

// ------------------------------------------------------------------ glyphs

@Composable
fun GlyphView(g: Glyph, size: Dp) {
    when (g) {
        is Glyph.Vector -> if (g.icon === Glyphs.Hourglass) HourglassGlyph(g.tone.color(), size) else Image(
            painter = rememberVectorPainter(g.icon),
            contentDescription = null,
            colorFilter = ColorFilter.tint(g.tone.color()),
            modifier = Modifier.size(size),
        )
        is Glyph.Picture -> Image(
            bitmap = remember(g.bitmap) { g.bitmap.asImageBitmap() },
            contentDescription = null,
            contentScale = ContentScale.Crop,
            modifier = Modifier.size(size).clip(if (g.circle) CircleShape else RoundedCornerShape(size * 0.3f)),
        )
        is Glyph.Mono -> Image(
            bitmap = remember(g.bitmap) { g.bitmap.asImageBitmap() },
            contentDescription = null,
            colorFilter = ColorFilter.tint(g.argb?.let { Color(it) } ?: Tone.Primary.color()),
            modifier = Modifier.size(size * 0.86f),
        )
        is Glyph.Glow -> Image(
            painter = rememberVectorPainter(g.icon),
            contentDescription = null,
            colorFilter = ColorFilter.tint(g.tone.color()),
            modifier = Modifier.size(size),
        )
    }
}

@Composable
fun TrailingView(t: Trailing, h: Dp) {
    val fontSize = (h.value * 0.42f).sp
    when (t) {
        Trailing.None -> Spacer(Modifier.size(1.dp))
        is Trailing.Text -> BasicText(
            t.text,
            style = Expressive.text(fontSize, color = t.tone.color()),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            // Both sides of the camera grow together, so keep long text from doubling the pill.
            modifier = Modifier.widthIn(max = h * 3),
        )
        is Trailing.Chrono -> BasicText(
            chronoText(t.base, t.countDown),
            style = Expressive.text(fontSize, color = t.tone.color(), tabular = true),
            maxLines = 1,
        )
        is Trailing.Progress -> ProgressRing(t.fraction, h * 0.56f)
        is Trailing.Equalizer -> Equalizer(t.playing, h * 0.5f)
        is Trailing.Icon -> Row(verticalAlignment = Alignment.CenterVertically) {
            Image(
                painter = rememberVectorPainter(t.icon),
                contentDescription = null,
                colorFilter = ColorFilter.tint(t.tone.color()),
                modifier = Modifier.size(h * 0.52f),
            )
            t.text?.let {
                Spacer(Modifier.width(3.dp))
                BasicText(it, style = Expressive.text(fontSize, color = Tone.OnSurface.color(), tabular = true), maxLines = 1)
            }
        }
        is Trailing.Level, is Trailing.Charging -> BasicText(
            "${if (t is Trailing.Level) t.percent else (t as Trailing.Charging).percent}%",
            style = Expressive.text(fontSize, weight = androidx.compose.ui.text.font.FontWeight.SemiBold,
                color = Expressive.Positive, tabular = true),
            maxLines = 1,
        )
    }
}

/** Ticks once a second, aligned to the second boundary. */
@Composable
fun chronoText(base: Long, countDown: Boolean): String {
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(base, countDown) {
        while (true) {
            now = System.currentTimeMillis()
            delay(1000 - (now % 1000) + 5)
        }
    }
    // A countdown stops at 0:00 (it used to count back up past zero).
    val ms = if (countDown) (base - now + 999).coerceAtLeast(0L) else now - base
    return formatDuration(abs(ms))
}

fun formatDuration(ms: Long): String {
    val total = ms / 1000
    val h = total / 3600
    val m = (total % 3600) / 60
    val s = total % 60
    return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%d:%02d".format(m, s)
}

@Composable
fun ProgressRing(fraction: Float, size: Dp, stroke: Dp = 3.dp) {
    val track = LocalScheme.current.surfaceContainerHighest
    val color = Tone.Primary.color()
    val indeterminate = fraction < 0f
    val spin = if (indeterminate) {
        val t = rememberInfiniteTransition(label = "spin")
        t.animateFloat(0f, 360f, infiniteRepeatable(tween(1100, easing = LinearEasing)), label = "a").value
    } else 0f
    val animated by animateFloatAsState(fraction.coerceIn(0f, 1f), Expressive.spatialSlow(), label = "p")
    Canvas(Modifier.size(size)) {
        val sw = stroke.toPx()
        val d = this.size.minDimension - sw
        val tl = Offset(sw / 2, sw / 2)
        drawArc(track, 0f, 360f, false, tl, Size(d, d), style = Stroke(sw))
        if (indeterminate) drawArc(color, spin - 90f, 90f, false, tl, Size(d, d), style = Stroke(sw, cap = StrokeCap.Round))
        else drawArc(color, -90f, 360f * animated, false, tl, Size(d, d), style = Stroke(sw, cap = StrokeCap.Round))
    }
}

/** Three bouncing bars while playing, resting low when paused. */
private val EQ_PERIODS = listOf(520, 380, 610)
private val EQ_IDLE: List<State<Float>> = List(3) { androidx.compose.runtime.mutableFloatStateOf(0.25f) }

@Composable
fun Equalizer(playing: Boolean, height: Dp) {
    val color = Tone.Primary.color()
    val rest by animateFloatAsState(if (playing) 1f else 0f, Expressive.effectsSlow(), label = "rest")
    // Only run the bars' clock while they're visibly moving: an idle infinite transition
    // would redraw the whole island window every frame while media is paused.
    val bars: List<State<Float>> = if (playing || rest > 0.001f) {
        val t = rememberInfiniteTransition(label = "eq")
        EQ_PERIODS.map { period ->
            t.animateFloat(0.25f, 1f, infiniteRepeatable(tween(period), RepeatMode.Reverse), label = "b$period")
        }
    } else EQ_IDLE
    Canvas(Modifier.size(width = height * 0.9f, height = height)) {
        val w = size.width / 5
        bars.forEachIndexed { i, a ->
            val frac = 0.22f + (a.value - 0.22f) * rest
            val bh = size.height * frac
            drawRoundRect(
                color,
                topLeft = Offset(i * 2 * w, (size.height - bh) / 2),
                size = Size(w, bh),
                cornerRadius = CornerRadius(w / 2, w / 2),
            )
        }
    }
}

// ------------------------------------------------------------------ expanded card

/**
 * Reveal progress of the card being drawn (0..1), for staggering its elements in. Classic cards
 * don't provide one, so everything shows at once there.
 */
val LocalReveal = androidx.compose.runtime.staticCompositionLocalOf<() -> Float> { { 1f } }

/** The card's identity accent (OPPO cards), for its glyph ring and primary button. */
val LocalCardAccent = androidx.compose.runtime.compositionLocalOf<Color?> { null }

/**
 * Element [index] of a card comes in after the ones before it: fades in, rises a few dp and
 * scales up slightly. Read in the layer block, so it doesn't recompose.
 */
@Composable
fun Modifier.reveal(index: Int): Modifier {
    val reveal = LocalReveal.current
    return this.graphicsLayer {
        val p = ((reveal() - index * 0.13f) / 0.5f).coerceIn(0f, 1f)
        if (p >= 1f) return@graphicsLayer
        val e = 1f - (1f - p) * (1f - p) * (1f - p)
        alpha = e
        translationY = (1f - e) * 10.dp.toPx()
        scaleX = 0.96f + 0.04f * e
        scaleY = scaleX
    }
}

@Composable
fun ExpandedCard(a: LiveActivity, c: IslandController, width: Dp, topPad: Dp, oppo: Boolean = false) {
    Column(
        if (oppo && a.kind == ActivityKind.MEDIA) Modifier.width(width).padding(start = ART_INSET_X, end = 18.dp, top = ART_INSET_Y, bottom = 12.dp)
        else if (oppo) Modifier.width(width).padding(start = 20.dp, end = 18.dp, top = 16.dp, bottom = 16.dp)
        else Modifier.width(width).padding(start = 20.dp, end = 20.dp, top = topPad, bottom = 18.dp),
        verticalArrangement = Arrangement.spacedBy(if (oppo) 10.dp else 14.dp),
    ) {
        if (a.kind == ActivityKind.MEDIA && a.media != null) {
            if (oppo) OppoMediaCard(a, a.media, c) else MediaCard(a, a.media, c)
        } else if (oppo) {
            OppoActivityCard(a, c)
        } else {
            Box(Modifier.reveal(0)) { Header(a) }
            a.progress?.let { Box(Modifier.reveal(1)) { LinearBar(it) } }
            a.strength?.let { Box(Modifier.reveal(2)) { StrengthRow(it, c) } }
            if (a.actions.isNotEmpty()) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth().reveal(3)) {
                    a.actions.take(3).forEach { act ->
                        ActionButton(act, Modifier.weight(1f)) { c.runAction(act) }
                    }
                }
            }
        }
    }
}

/**
 * Soft blurred-looking gradient in the wallpaper (Monet) colours, rising from the bottom of the
 * expanded card and fading into solid black before the top, so the area around the camera
 * stays black and the hole stays hidden. Made of overlapping radial glows (no RenderEffect).
 * Drawn on the island's own (animating) outline, so it always fills it, even mid-bounce.
 */
@Composable
fun Modifier.monetGlow(blackUntil: Dp, alpha: () -> Float): Modifier {
    val s = LocalScheme.current
    return drawWithCache {
        val w = size.width
        val h = size.height
        val black = blackUntil.toPx()
        fun glow(color: Color, cx: Float, cy: Float, r: Float, alpha: Float) = Brush.radialGradient(
            0f to color.copy(alpha = alpha),
            0.55f to color.copy(alpha = alpha * 0.45f),
            1f to Color.Transparent,
            center = Offset(cx, cy),
            radius = r,
        )
        val glows = listOf(
            glow(s.primaryContainer, w * 0.18f, h * 1.02f, w * 0.75f, 0.95f),
            glow(s.tertiaryContainer, w * 0.85f, h * 0.95f, w * 0.7f, 0.85f),
            glow(s.secondaryContainer, w * 0.5f, h * 0.7f, w * 0.6f, 0.6f),
        )
        // Solid black down to just below the camera, then fading out about halfway down.
        val fadeEnd = (black + (h - black) * 0.55f).coerceAtLeast(black + 1f)
        val mask = Brush.verticalGradient(
            0f to Color.Black,
            (black / h).coerceIn(0f, 1f) to Color.Black,
            (fadeEnd / h).coerceIn(0f, 1f) to Color.Transparent,
            1f to Color.Transparent,
        )
        onDrawBehind {
            val a = alpha().coerceIn(0f, 1f)
            if (a <= 0f) return@onDrawBehind
            glows.forEach { drawRect(it, alpha = a) }
            drawRect(mask, alpha = a)
        }
    }
}

@Composable
private fun Header(a: LiveActivity) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(
            Modifier.size(48.dp).clip(CircleShape).background(LocalScheme.current.surfaceContainerHigh),
            contentAlignment = Alignment.Center,
        ) {
            GlyphView(a.leading, if (a.leading is Glyph.Picture) 48.dp else 28.dp)
        }
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) {
            BasicText(a.title, style = Expressive.text(17.sp, color = Tone.OnSurface.color()), maxLines = 1,
                overflow = TextOverflow.Ellipsis)
            a.subtitle?.takeIf { it.isNotBlank() }?.let {
                BasicText(it, style = Expressive.text(14.sp, FontWeightNormal, Tone.Muted.color()), maxLines = 2,
                    overflow = TextOverflow.Ellipsis)
            }
        }
        when (val t = a.trailing) {
            is Trailing.Chrono -> BasicText(
                chronoText(t.base, t.countDown),
                style = Expressive.text(30.sp, color = t.tone.color(), tabular = true),
            )
            is Trailing.Level -> BasicText("${t.percent}%", style = Expressive.text(30.sp, color = Expressive.Positive, tabular = true))
            is Trailing.Charging -> BasicText("${t.percent}%", style = Expressive.text(30.sp, color = Expressive.Positive, tabular = true))
            is Trailing.Icon -> t.text?.let {
                BasicText(it, style = Expressive.text(30.sp, color = t.tone.color(), tabular = true))
            }
            is Trailing.Text -> if (a.kind == ActivityKind.LIVE_UPDATE) {
                BasicText(t.text, style = Expressive.text(20.sp, color = Tone.Primary.color()), maxLines = 1)
            }
            else -> Unit
        }
    }
}

private val FontWeightNormal = androidx.compose.ui.text.font.FontWeight.Normal

@Composable
private fun LinearBar(fraction: Float) {
    val track = LocalScheme.current.surfaceContainerHighest
    val color = Tone.Primary.color()
    val animated by animateFloatAsState(fraction.coerceIn(0f, 1f), Expressive.spatialSlow(), label = "bar")
    val indeterminate = fraction < 0f
    val shimmer = if (indeterminate) {
        rememberInfiniteTransition(label = "ind").animateFloat(-0.3f, 1f, infiniteRepeatable(tween(1200, easing = LinearEasing)), label = "s").value
    } else 0f
    Canvas(Modifier.fillMaxWidth().height(8.dp)) {
        val r = CornerRadius(size.height / 2, size.height / 2)
        drawRoundRect(track, cornerRadius = r)
        if (indeterminate) {
            drawRoundRect(color, topLeft = Offset(size.width * shimmer.coerceAtLeast(0f), 0f),
                size = Size(size.width * 0.3f, size.height), cornerRadius = r)
        } else {
            drawRoundRect(color, size = Size(size.width * animated, size.height), cornerRadius = r)
        }
    }
}

/** Filled button whose corners tighten while pressed — the M3 Expressive shape morph. */
@Composable
private fun ActionButton(action: IslandAction, modifier: Modifier, onClick: () -> Unit) {
    val haptics = LocalHaptics.current
    val src = remember { MutableInteractionSource() }
    val pressed by src.collectIsPressedAsState()
    val corner by animateDpAsState(if (pressed) 14.dp else 26.dp, Expressive.spatialFast(), label = "btn")
    val (bg, fg) = action.tone.buttonColors()
    Row(
        modifier
            .height(52.dp)
            .clip(RoundedCornerShape(corner))
            .background(bg)
            .clickable(interactionSource = src, indication = null) { haptics(Haptic.Button); onClick() }
            .padding(horizontal = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center,
    ) {
        action.icon?.let {
            Image(rememberVectorPainter(it), null, colorFilter = ColorFilter.tint(fg), modifier = Modifier.size(20.dp))
            Spacer(Modifier.width(8.dp))
        }
        BasicText(action.label, style = Expressive.text(15.sp, color = fg), maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun IconButtonX(icon: ImageVector, size: Dp, tone: Tone, filled: Boolean, square: Boolean = false, onClick: () -> Unit) {
    val haptics = LocalHaptics.current
    val src = remember { MutableInteractionSource() }
    val pressed by src.collectIsPressedAsState()
    // Play/pause morphs between circle (paused) and rounded square (playing), like the M3 Expressive media controls.
    val corner by animateDpAsState(
        when { pressed -> size * 0.22f; square -> size * 0.3f; else -> size / 2 },
        Expressive.spatialFast(), label = "ib",
    )
    val (bg, fg) = if (filled) tone.buttonColors() else Color.Transparent to tone.color()
    Box(
        Modifier.size(size).clip(RoundedCornerShape(corner)).background(bg)
            .clickable(interactionSource = src, indication = null) { haptics(Haptic.Button); onClick() },
        contentAlignment = Alignment.Center,
    ) {
        Image(rememberVectorPainter(icon), null, colorFilter = ColorFilter.tint(fg), modifier = Modifier.size(size * 0.5f))
    }
}

@Composable
private fun StrengthRow(s: Triple<Int, Int, (Int) -> Unit>, c: IslandController, fillColor: Color? = null,
                        trackColor: Color? = null, iconColor: Color? = null, height: Dp = 52.dp) {
    val (level, max, set) = s
    val haptics = LocalHaptics.current
    val sliderTick = LocalSliderHaptic.current
    val scheme = LocalScheme.current
    val steps = (max - 1).coerceAtLeast(1)

    // While dragging, the slider follows the finger; otherwise it shows the torch's level.
    var dragFrac by remember { mutableStateOf<Float?>(null) }
    var lastLevel by remember { mutableIntStateOf(level) }
    var atEdge by remember { mutableStateOf(false) }
    val target = dragFrac ?: ((level - 1f) / steps)
    val shown by animateFloatAsState(
        target,
        if (dragFrac != null) snap() else Expressive.spatial(),
        label = "torch",
    )

    fun moveTo(fraction: Float) {
        val f = fraction.coerceIn(0f, 1f)
        dragFrac = f
        val lv = (f * steps).roundToInt() + 1
        if (lv != lastLevel) {
            lastLevel = lv
            set(lv)
            sliderTick(f)
        }
        val edge = f <= 0f || f >= 1f
        if (edge && !atEdge) haptics(Haptic.Edge)
        atEdge = edge
        c.onInteraction()
    }

    // Big M3 Expressive-style slider: drag or tap anywhere on the track.
    Box(
        Modifier
            .fillMaxWidth()
            .height(height)
            .clip(RoundedCornerShape(height / 2))
            .background(trackColor ?: scheme.surfaceContainerHighest)
            .pointerInput(steps) {
                detectTapGestures(
                    onPress = { o -> lastLevel = level; atEdge = false },
                    onTap = { o -> moveTo(o.x / size.width); dragFrac = null },
                )
            }
            .pointerInput(steps) {
                detectHorizontalDragGestures(
                    onDragStart = { o -> lastLevel = level; atEdge = false; moveTo(o.x / size.width) },
                    onDragEnd = { dragFrac = null },
                    onDragCancel = { dragFrac = null },
                ) { change, _ ->
                    change.consume()
                    moveTo(change.position.x / size.width)
                }
            },
    ) {
        val fill = fillColor ?: scheme.tertiary
        Canvas(Modifier.matchParentSize()) {
            // Fill never shrinks below a circle, so the icon always sits on it.
            val w = size.height + (size.width - size.height) * shown
            drawRoundRect(fill, size = Size(w, size.height), cornerRadius = CornerRadius(size.height / 2))
        }
        Image(
            rememberVectorPainter(Icons.Rounded.FlashlightOn), null,
            colorFilter = ColorFilter.tint(iconColor ?: scheme.onTertiary),
            modifier = Modifier.align(Alignment.CenterStart).padding(start = 14.dp).size(24.dp),
        )
    }
}

// ------------------------------------------------------------------ media

@Composable
private fun MediaCard(a: LiveActivity, m: MediaState, c: IslandController) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        val art = a.leading
        Box(Modifier.size(64.dp).clip(RoundedCornerShape(18.dp)).background(LocalScheme.current.surfaceContainerHigh),
            contentAlignment = Alignment.Center) {
            GlyphView(art, if (art is Glyph.Picture) 64.dp else 32.dp)
        }
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) {
            BasicText(a.title, style = Expressive.text(17.sp, color = Tone.OnSurface.color()), maxLines = 1,
                overflow = TextOverflow.Ellipsis)
            a.subtitle?.let {
                BasicText(it, style = Expressive.text(14.sp, FontWeightNormal, Tone.Muted.color()), maxLines = 1,
                    overflow = TextOverflow.Ellipsis)
            }
        }
        Equalizer(m.playing, 22.dp)
    }

    if (m.durationMs > 0) {
        var now by remember { mutableLongStateOf(SystemClock.elapsedRealtime()) }
        LaunchedEffect(m.playing, m.updatedAtElapsed) {
            while (m.playing) { now = SystemClock.elapsedRealtime(); delay(250) }
        }
        val pos = if (m.playing) m.positionMs + ((now - m.updatedAtElapsed) * m.speed).toLong() else m.positionMs
        val clamped = pos.coerceIn(0, m.durationMs)
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            LinearBar(clamped / m.durationMs.toFloat())
            Row {
                BasicText(formatDuration(clamped), style = Expressive.text(12.sp, color = Tone.Muted.color(), tabular = true))
                Spacer(Modifier.weight(1f))
                BasicText(formatDuration(m.durationMs), style = Expressive.text(12.sp, color = Tone.Muted.color(), tabular = true))
            }
        }
    }

    Row(
        Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceEvenly,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IconButtonX(Icons.Rounded.SkipPrevious, 52.dp, Tone.OnSurface, filled = false) {
            c.onInteraction(); m.previous?.invoke()
        }
        IconButtonX(if (m.playing) Icons.Rounded.Pause else Icons.Rounded.PlayArrow, 64.dp, Tone.Primary,
            filled = true, square = m.playing) {
            c.onInteraction(); m.playPause()
        }
        IconButtonX(Icons.Rounded.SkipNext, 52.dp, Tone.OnSurface, filled = false) {
            c.onInteraction(); m.next?.invoke()
        }
    }
}

// ------------------------------------------------------------------ OPPO activity card

/**
 * OPPO-style card for everything but media, like ColorOS 16's compact island cards
 * (reference/coloros/notes/island-cards-target.md): one row — the activity's glyph in its accent
 * colour, a big bold value (rolling digits) with a small label under it, and round buttons on the
 * right (primary filled in the accent, red for stop / end; secondary grey). Screen recording uses
 * the two-row layout (status + time, then the buttons). Progress and torch strength add a row.
 * The smoky material behind is drawn by OppoIsland. Elements reveal in order.
 */
@Composable
fun OppoActivityCard(a: LiveActivity, c: IslandController) {
    val fallback = when (val g = a.leading) {
        is Glyph.Vector -> g.tone.color()
        is Glyph.Glow -> g.tone.color()
        is Glyph.Mono -> g.argb?.let { Color(it) } ?: Tone.Primary.color()
        else -> Tone.Primary.color()
    }
    val accent = LocalCardAccent.current ?: fallback
    val t = a.trailing
    val value = when (t) {
        is Trailing.Chrono -> chronoText(t.base, t.countDown)
        is Trailing.Level -> "${t.percent}%"
        is Trailing.Text -> t.text.takeIf { it.length <= 8 }
        else -> null
    }
    val acts = a.actions.take(if (a.kind == ActivityKind.SCREEN_RECORD) 4 else 2)
    if (a.kind == ActivityKind.FLASHLIGHT) { TorchCard(a, c, accent); return }
    a.hotspot?.let { HotspotCard(a, it, c, accent); return }
    if (a.kind == ActivityKind.SCREEN_RECORD) {
        // Row 1: ● Recording…            01:26
        Row(Modifier.fillMaxWidth().reveal(1).padding(top = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(10.dp).clip(CircleShape).background(accent))
            Spacer(Modifier.width(10.dp))
            BasicText(a.title, style = Expressive.text(17.sp, androidx.compose.ui.text.font.FontWeight.Medium, Color.White),
                maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
            value?.let { RollingText(it, Expressive.text(17.sp, androidx.compose.ui.text.font.FontWeight.Medium, Color.White, tabular = true)) }
        }
        // Row 2: the buttons, primary (stop) at the far right.
        Row(Modifier.fillMaxWidth().reveal(2), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End)) {
            acts.reversed().forEachIndexed { i, act -> CircleAction(act, accent, primary = i == acts.size - 1) { c.runAction(act) } }
        }
        return
    }
    Row(Modifier.fillMaxWidth().heightIn(min = 52.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.reveal(0).size(40.dp), contentAlignment = Alignment.Center) { LeadIcon(a.leading, accent) }
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f).reveal(1)) {
            if (value == null && a.title.length <= 8 && a.kind == ActivityKind.LIVE_UPDATE) {
                BasicText(a.title, style = Expressive.text(30.sp, androidx.compose.ui.text.font.FontWeight.Bold, Color.White), maxLines = 1)
                a.subtitle?.let { BasicText(it, style = Expressive.text(15.sp, FontWeightNormal, Secondary), maxLines = 1, overflow = TextOverflow.Ellipsis) }
            } else if (value != null) {
                RollingText(value, Expressive.text(30.sp, androidx.compose.ui.text.font.FontWeight.Bold, Color.White, tabular = true))
                BasicText(a.title, style = Expressive.text(15.sp, FontWeightNormal, Secondary), maxLines = 1, overflow = TextOverflow.Ellipsis)
            } else {
                BasicText(a.title, style = Expressive.text(19.sp, androidx.compose.ui.text.font.FontWeight.SemiBold, Color.White),
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                a.subtitle?.takeIf { it.isNotBlank() }?.let {
                    BasicText(it, style = Expressive.text(15.sp, FontWeightNormal, Secondary), maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }
        if (acts.isNotEmpty()) Row(Modifier.reveal(2), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            acts.forEachIndexed { i, act -> CircleAction(act, accent, primary = i == 0) { c.runAction(act) } }
        }
    }
    when {
        a.strength != null -> Box(Modifier.reveal(3)) { StrengthRow(a.strength, c) }
        a.progress != null -> Box(Modifier.reveal(3).padding(bottom = 4.dp)) { ThinBar(a.progress) }
    }
}

/**
 * Torch: a glowing amber bulb (the glow grows with the strength), "On / Flashlight", the round
 * power button; then a thick amber strength slider with a tick per level (hidden when the torch
 * has no strength control).
 */
@Composable
private fun TorchCard(a: LiveActivity, c: IslandController, accent: Color) {
    val st = a.strength
    val frac = st?.let { (it.first - 1f) / (it.second - 1).coerceAtLeast(1) } ?: 1f
    val glow by animateFloatAsState(frac, Expressive.spatial(), label = "bulb")
    Row(Modifier.fillMaxWidth().heightIn(min = 52.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.reveal(0).size(44.dp), contentAlignment = Alignment.Center) {
            Canvas(Modifier.size(44.dp)) {
                val r = size.minDimension / 2 * (0.55f + 0.45f * glow)
                drawCircle(Brush.radialGradient(0f to accent.copy(alpha = 0.75f), 0.55f to accent.copy(alpha = 0.3f), 1f to Color.Transparent,
                    center = center, radius = r), r)
            }
            Image(rememberVectorPainter(Icons.Rounded.FlashlightOn), null, colorFilter = ColorFilter.tint(Color(0xFFFFF1D6)), modifier = Modifier.size(26.dp))
        }
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f).reveal(1)) {
            BasicText("On", style = Expressive.text(30.sp, androidx.compose.ui.text.font.FontWeight.Bold, Color.White))
            BasicText(a.title, style = Expressive.text(15.sp, FontWeightNormal, Secondary), maxLines = 1)
        }
        a.actions.firstOrNull()?.let { act -> Box(Modifier.reveal(2)) { CircleAction(act.copy(icon = Icons.Rounded.PowerSettingsNew), accent, primary = true) { c.runAction(act) } } }
    }
    if (st != null) Box(Modifier.reveal(3)) {
        StrengthRow(st, c, fillColor = accent, trackColor = Color.White.copy(alpha = 0.14f), iconColor = Color(0xFF3A2606), height = 44.dp)
    }
}

/**
 * Hotspot: teal icon, network name, "N devices", round off button; then the connected devices
 * (name or MAC, Disconnect = put on the hotspot's blocked list, "Blocked · Undo" to take it off),
 * scrolling past four. When the device list isn't available, just the count.
 */
@Composable
private fun HotspotCard(a: LiveActivity, h: HotspotInfo, c: IslandController, accent: Color) {
    val devs = h.devices
    val connected = devs?.count { !it.blocked }
    Row(Modifier.fillMaxWidth().heightIn(min = 52.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.reveal(0).size(40.dp), contentAlignment = Alignment.Center) { LeadIcon(a.leading, accent) }
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f).reveal(1)) {
            BasicText(h.ssid ?: a.title, style = Expressive.text(19.sp, androidx.compose.ui.text.font.FontWeight.SemiBold, Color.White),
                maxLines = 1, overflow = TextOverflow.Ellipsis)
            BasicText(when (connected) { null -> a.subtitle ?: "On"; 0 -> "No devices"; 1 -> "1 device"; else -> "$connected devices" },
                style = Expressive.text(15.sp, FontWeightNormal, Secondary), maxLines = 1)
        }
        a.actions.firstOrNull()?.let { act -> Box(Modifier.reveal(2)) { CircleAction(act.copy(icon = Icons.Rounded.PowerSettingsNew), accent, primary = true) { c.runAction(act) } } }
    }
    if (!devs.isNullOrEmpty()) {
        Column(
            Modifier.fillMaxWidth().reveal(3).heightIn(max = (4 * 50).dp)
                .verticalScroll(androidx.compose.foundation.rememberScrollState()),
        ) {
            devs.forEach { d -> DeviceRow(d, accent) { b -> c.onInteraction(); h.setBlocked(d.mac, b) } }
        }
    }
}

@Composable
private fun DeviceRow(d: HotspotDevice, accent: Color, setBlocked: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().height(50.dp), verticalAlignment = Alignment.CenterVertically) {
        Image(rememberVectorPainter(Icons.Rounded.Smartphone), null, colorFilter = ColorFilter.tint(Color.White.copy(alpha = if (d.blocked) 0.35f else 0.8f)),
            modifier = Modifier.padding(start = 8.dp).size(22.dp))
        Spacer(Modifier.width(18.dp))
        Column(Modifier.weight(1f)) {
            BasicText(d.name, style = Expressive.text(15.sp, androidx.compose.ui.text.font.FontWeight.Medium, Color.White.copy(alpha = if (d.blocked) 0.5f else 1f)),
                maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (d.name != d.mac) BasicText(d.mac, style = Expressive.text(12.sp, FontWeightNormal, Secondary), maxLines = 1)
        }
        if (d.blocked) TextGlyph("Blocked · Undo", accent) { setBlocked(false) }
        else TextGlyph("Disconnect") { setBlocked(true) }
    }
}

/** The card's glyph, plain, in the accent colour (ColorOS: blue hourglass / stopwatch). */
@Composable
private fun LeadIcon(g: Glyph, accent: Color) {
    when (g) {
        is Glyph.Vector -> if (g.icon === Glyphs.Hourglass) HourglassGlyph(accent, 34.dp)
            else Image(rememberVectorPainter(g.icon), null, colorFilter = ColorFilter.tint(accent), modifier = Modifier.size(34.dp))
        is Glyph.Glow -> Image(rememberVectorPainter(g.icon), null, colorFilter = ColorFilter.tint(accent), modifier = Modifier.size(34.dp))
        is Glyph.Mono -> Image(remember(g.bitmap) { g.bitmap.asImageBitmap() }, null, colorFilter = ColorFilter.tint(accent), modifier = Modifier.size(30.dp))
        is Glyph.Picture -> GlyphView(g, 40.dp)
    }
}

/** Is this action a stop / end (ColorOS: red)? */
private fun isStop(label: String): Boolean {
    val l = label.lowercase()
    return "stop" in l || "end" in l || "hang" in l || "decline" in l || "exit" in l
}

/** ColorOS round button (≈ 95 px): primary filled in the accent (red for stop), secondary grey. */
@Composable
private fun CircleAction(act: IslandAction, accent: Color, primary: Boolean, onClick: () -> Unit) {
    val haptics = LocalHaptics.current
    val src = remember { MutableInteractionSource() }
    val pressed by src.collectIsPressedAsState()
    val p by animateFloatAsState(if (pressed) 1f else 0f, if (pressed) tween(60) else androidx.compose.animation.core.spring(dampingRatio = 0.5f, stiffness = 600f), label = "ca")
    val icon = act.icon ?: actionIcon(act.label)
    val bg = when {
        isStop(act.label) -> Color(0xFFF2473A)
        primary -> accent
        else -> Color(0xFF5A5A5A)
    }
    val fg = if (bg.luminance() > 0.6f) Color(0xFF111111) else Color.White
    Box(
        Modifier.size(38.dp).graphicsLayer { val s = 1f - 0.1f * p; scaleX = s; scaleY = s }
            .clip(CircleShape).background(bg)
            .clickable(interactionSource = src, indication = null) { haptics(Haptic.Button); onClick() },
        contentAlignment = Alignment.Center,
    ) {
        Box(Modifier.matchParentSize().background(Color.Black.copy(alpha = 0.18f * p)))
        if (icon != null) Image(rememberVectorPainter(icon), null, colorFilter = ColorFilter.tint(fg), modifier = Modifier.size(22.dp))
        else BasicText(act.label.take(5), style = Expressive.text(11.sp, color = fg), maxLines = 1)
    }
}

/** An action without an icon: its label in plain white, like a glyph. */
@Composable
private fun TextGlyph(label: String, color: Color = Color.White, onClick: () -> Unit) {
    val haptics = LocalHaptics.current
    val src = remember { MutableInteractionSource() }
    val pressed by src.collectIsPressedAsState()
    Box(
        Modifier.height(48.dp).widthIn(min = 48.dp).clickable(interactionSource = src, indication = null) { haptics(Haptic.Button); onClick() }
            .graphicsLayer { alpha = if (pressed) 0.6f else 1f },
        contentAlignment = Alignment.Center,
    ) { BasicText(label.take(16), style = Expressive.text(15.sp, androidx.compose.ui.text.font.FontWeight.SemiBold, color), maxLines = 1) }
}

/** ColorOS thin bar: fully rounded, white on white 20 %; indeterminate slides a segment. */
@Composable
internal fun ThinBar(fraction: Float) {
    val animated by animateFloatAsState(fraction.coerceIn(0f, 1f), Expressive.spatialSlow(), label = "bar")
    val indeterminate = fraction < 0f
    val shimmer = if (indeterminate) {
        rememberInfiniteTransition(label = "ind").animateFloat(-0.3f, 1f, infiniteRepeatable(tween(1200, easing = LinearEasing)), label = "s").value
    } else 0f
    Canvas(Modifier.fillMaxWidth().height(4.dp)) {
        val r = CornerRadius(size.height / 2, size.height / 2)
        drawRoundRect(Color.White.copy(alpha = 0.2f), cornerRadius = r)
        if (indeterminate) drawRoundRect(Color.White, topLeft = Offset(size.width * shimmer.coerceAtLeast(0f), 0f),
            size = Size(size.width * 0.3f, size.height), cornerRadius = r)
        else if (animated > 0f) drawRoundRect(Color.White, size = Size(maxOf(size.width * animated, size.height), size.height), cornerRadius = r)
    }
}

/** Icon for a notification action without one, from its label. */
private fun actionIcon(label: String): ImageVector? {
    val l = label.lowercase()
    return when {
        "pause" in l -> Icons.Rounded.Pause
        "resume" in l || "start" in l || "play" in l -> Icons.Rounded.PlayArrow
        "lap" in l -> Icons.Rounded.Flag
        "reset" in l || "stop" in l || "cancel" in l || "delete" in l || "dismiss" in l -> Icons.Rounded.Close
        "add" in l || "+" in l -> Icons.Rounded.Add
        else -> null
    }
}

/** Round button (OPPO: Ø ≈ 126 px), shrinking with a darker disc while pressed. */
@Composable
private fun RoundAction(act: IslandAction, bg: Color, primary: Boolean, onClick: () -> Unit) {
    val haptics = LocalHaptics.current
    val src = remember { MutableInteractionSource() }
    val pressed by src.collectIsPressedAsState()
    val p by animateFloatAsState(if (pressed) 1f else 0f, if (pressed) tween(60) else androidx.compose.animation.core.spring(dampingRatio = 0.5f, stiffness = 600f), label = "ra")
    val icon = act.icon ?: actionIcon(act.label)
    // Dark glyph on a bright accent, white otherwise (contrast-safe).
    val fg = if (primary && bg.luminance() > 0.5f) Color(0xFF111111) else Color.White
    Box(
        Modifier.size(52.dp).graphicsLayer { val s = 1f - 0.1f * p; scaleX = s; scaleY = s }
            .clip(CircleShape).background(bg)
            .clickable(interactionSource = src, indication = null) { haptics(Haptic.Button); onClick() },
        contentAlignment = Alignment.Center,
    ) {
        Box(Modifier.matchParentSize().background(Color.Black.copy(alpha = 0.18f * p)))
        if (icon != null) Image(rememberVectorPainter(icon), null, colorFilter = ColorFilter.tint(fg), modifier = Modifier.size(24.dp))
        else BasicText(act.label.take(6), style = Expressive.text(12.sp, color = fg), maxLines = 1)
    }
}

/** The card's glyph, gently alive while the card shows. */
@Composable
private fun AliveGlyph(a: LiveActivity, accent: Color, visible: Boolean) {
    var t by remember { mutableFloatStateOf(0f) }
    LaunchedEffect(visible) {
        if (!visible) return@LaunchedEffect
        var last = 0L
        while (true) {
            val n = androidx.compose.runtime.withFrameNanos { it }
            if (last != 0L) t += (n - last) / 1e9f
            last = n
            delay(30) // ~25 fps is plenty for idle motion
        }
    }
    // Timers: a seconds ring that ticks (springs) to each new second.
    val sec = remember { androidx.compose.animation.core.Animatable(0f) }
    val chrono = a.trailing as? Trailing.Chrono
    if (chrono != null) {
        val now = chronoText(chrono.base, chrono.countDown) // ticks once a second
        LaunchedEffect(now) {
            val s = ((System.currentTimeMillis() - chrono.base) / 1000 % 60).toFloat()
            val target = (if (chrono.countDown) 60 - ((chrono.base - System.currentTimeMillis()) / 1000 % 60) else s.toLong()).toFloat() / 60f
            if (target < sec.value) sec.snapTo(target) else sec.animateTo(target, androidx.compose.animation.core.spring(dampingRatio = 0.5f, stiffness = 500f))
        }
    }
    Box(Modifier.size(60.dp), contentAlignment = Alignment.Center) {
        Canvas(Modifier.size(60.dp)) {
            val r = size.minDimension / 2
            when {
                chrono != null -> {
                    drawCircle(accent.copy(alpha = 0.18f), r - 3.dp.toPx(), style = Stroke(4.dp.toPx()))
                    drawArc(accent, -90f, 360f * sec.value, false, Offset(3.dp.toPx(), 3.dp.toPx()),
                        Size(size.width - 6.dp.toPx(), size.height - 6.dp.toPx()), style = Stroke(4.dp.toPx(), cap = StrokeCap.Round))
                }
                a.kind == ActivityKind.CALL || a.kind == ActivityKind.SCREEN_RECORD -> {
                    // Two rings pulsing outwards.
                    for (k in 0..1) {
                        val ph = ((t / 1.6f) + k * 0.5f) % 1f
                        drawCircle(accent.copy(alpha = 0.35f * (1f - ph)), r * (0.55f + 0.45f * ph), style = Stroke(2.dp.toPx()))
                    }
                    drawCircle(accent.copy(alpha = 0.2f), r * 0.55f)
                }
                a.kind == ActivityKind.FLASHLIGHT -> {
                    val b = 0.75f + 0.25f * kotlin.math.sin(t * 2.4f)
                    drawCircle(Brush.radialGradient(0f to accent.copy(alpha = 0.9f * b), 0.5f to accent.copy(alpha = 0.4f * b), 1f to Color.Transparent), r)
                }
                a.progress != null -> {
                    val pr = a.progress
                    drawCircle(accent.copy(alpha = 0.18f), r - 3.dp.toPx(), style = Stroke(4.dp.toPx()))
                    if (pr < 0f) drawArc(accent, t * 300f, 80f, false, Offset(3.dp.toPx(), 3.dp.toPx()),
                        Size(size.width - 6.dp.toPx(), size.height - 6.dp.toPx()), style = Stroke(4.dp.toPx(), cap = StrokeCap.Round))
                    else drawArc(accent, -90f, 360f * pr, false, Offset(3.dp.toPx(), 3.dp.toPx()),
                        Size(size.width - 6.dp.toPx(), size.height - 6.dp.toPx()), style = Stroke(4.dp.toPx(), cap = StrokeCap.Round))
                }
                else -> drawCircle(accent.copy(alpha = 0.16f + 0.05f * kotlin.math.sin(t * 2f)), r * (0.92f + 0.03f * kotlin.math.sin(t * 2f)))
            }
        }
        val g = a.leading
        Box(Modifier.graphicsLayer {
            // A small idle wiggle for timers (each second), otherwise a slow breath.
            if (chrono != null) rotationZ = kotlin.math.sin(sec.value * 60f * 6.283f) * 0f
            val s = 1f + 0.03f * kotlin.math.sin(t * 2f); scaleX = s; scaleY = s
        }) {
            when (g) {
                is Glyph.Glow -> Image(rememberVectorPainter(g.icon), null, colorFilter = ColorFilter.tint(Color.White), modifier = Modifier.size(28.dp))
                else -> GlyphView(g, if (g is Glyph.Picture) 48.dp else 28.dp)
            }
        }
    }
}
