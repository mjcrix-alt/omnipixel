package com.omnipixel.lockscreen

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.spring
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Bolt
import androidx.compose.material.icons.rounded.FlashlightOff
import androidx.compose.material.icons.rounded.FlashlightOn
import androidx.compose.material.icons.rounded.PhotoCamera
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.PowerSettingsNew
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import com.omnipixel.hypercapsule.Expressive
import com.omnipixel.hypercapsule.Glyph
import com.omnipixel.hypercapsule.GlyphView
import com.omnipixel.hypercapsule.IslandController
import com.omnipixel.hypercapsule.LiveActivity
import com.omnipixel.hypercapsule.LocalHaptics
import com.omnipixel.hypercapsule.LocalScheme
import com.omnipixel.hypercapsule.Trailing
import com.omnipixel.hypercapsule.Waveform
import com.omnipixel.hypercapsule.chronoText
import com.omnipixel.hypercapsule.color
import com.omnipixel.shared.ActivityKind
import kotlin.math.abs
import kotlin.math.roundToInt

/** The bar's content (its blurred capsule is drawn by [LockLayer]); positioned on the bar rect. */
@Composable
fun LockBar(c: IslandController) {
    val ctx = LocalContext.current
    val scheme = remember { Expressive.scheme(ctx) }
    CompositionLocalProvider(LocalScheme provides scheme, LocalHaptics provides c::haptic) {
        androidx.compose.runtime.SideEffect { LockScreen.composeInfo = "composed buttons=${LockScreen.buttonsShown.value} bar=${LockScreen.barVisible.value} rect=${LockScreen.barRectState.value}" }
        // The root gives its children tight (full-screen) constraints: give ours loose ones.
        Box(Modifier.fillMaxSize()) {
            Buttons()
            Bar()
        }
    }
}

/** Torch / camera glyphs on our blurred discs (the stock buttons underneath still take the touches). */
@Composable
private fun Buttons() {
    if (!LockScreen.buttonsShown.value) return
    val d = LocalDensity.current
    val sc = LockScreen.screenW.value / 1080f
    val size = with(d) { (126f * sc).toDp() }
    val torch = LockScreen.torchState.value
    listOf(42f * sc to true, (1080f - 42f - 126f) * sc to false).forEach { (x, left) ->
        Box(Modifier.offset { IntOffset(x.roundToInt(), (2200f * sc).roundToInt()) }.size(size), contentAlignment = Alignment.Center) {
            val icon = if (left) Icons.Rounded.FlashlightOn else Icons.Rounded.PhotoCamera
            Image(rememberVectorPainter(icon), null, colorFilter = ColorFilter.tint(if (left && torch) Color(0xFF17283C) else Color.White),
                modifier = Modifier.size(size * 0.44f))
        }
    }
}

@Composable
private fun Bar() {
    run {
        val r = LockScreen.barRectState.value ?: return
        if (!LockScreen.barVisible.value) return
        val items = LockScreen.items.value
        val idx = LockScreen.barIndex.value.coerceIn(0, (items.size - 1).coerceAtLeast(0))
        val item = items.getOrNull(idx) ?: return
        val aod = LockScreen.barDozing.value
        val d = LocalDensity.current
        // Mockup units: the bar is 48 tall there.
        val u = r.height() / 48f
        fun px(v: Float): Dp = with(d) { (v * u).toDp() }
        fun sp(v: Float): TextUnit = with(d) { (v * u).toSp() }
        val wDp = with(d) { r.width().toDp() }; val hDp = with(d) { r.height().toDp() }
        // Spring cross-fade when the item changes (swipe / new activity).
        val anim = remember { Animatable(1f) }
        var shown by remember { mutableStateOf(item.id) }
        var dir by remember { mutableStateOf(1) }
        LaunchedEffect(item.id) {
            if (item.id != shown) {
                shown = item.id
                anim.snapTo(0f)
                anim.animateTo(1f, spring(dampingRatio = 0.75f, stiffness = 420f))
            }
        }
        val burnX = if (aod) LockScreen.burnState.value.first else 0f
        val burnY = if (aod) LockScreen.burnState.value.second else 0f
        Box(
            Modifier
                .offset { IntOffset((r.left + burnX).roundToInt(), (r.top + burnY).roundToInt()) }
                .size(wDp, hDp)
                .pointerInput(items.size) {
                    var acc = 0f
                    detectHorizontalDragGestures(
                        onDragStart = { acc = 0f },
                        onDragEnd = {
                            if (abs(acc) > 40f * u) { dir = if (acc < 0) 1 else -1; LockScreen.swipe(dir) }
                        },
                    ) { _, dx -> acc += dx }
                }
                .pointerInput(item.id) { detectTapGestures(onTap = { LockScreen.open(item) }) }
                .graphicsLayer {
                    alpha = anim.value
                    translationX = (1f - anim.value) * 18f * u * dir
                    val sc = 0.96f + 0.04f * anim.value
                    scaleX = sc; scaleY = sc
                },
            contentAlignment = Alignment.CenterStart,
        ) {
            if (aod) AodContent(item, ::px, ::sp) else when (item) {
                is BarItem.Charge -> ChargeContent(item, ::px, ::sp)
                is BarItem.Act -> ActContent(item.a, ::px, ::sp)
                is BarItem.Ev -> EventContent(item, ::px, ::sp, aod = false)
            }
        }
    }
}

private val TEXT = Color.White
private val SUB = Color(0xC7FFFFFF)

@Composable
private fun TwoLines(title: String, sub: String?, px: (Float) -> Dp, sp: (Float) -> TextUnit, modifier: Modifier, subColor: Color = SUB,
                     titleColor: Color = TEXT) {
    Column(modifier) {
        BasicText(title, style = Expressive.text(sp(13.5f), FontWeight.Medium, titleColor), maxLines = 1, overflow = TextOverflow.Ellipsis)
        if (!sub.isNullOrBlank()) BasicText(sub, style = Expressive.text(sp(11.5f), FontWeight.Normal, subColor), maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun CircleIcon(icon: ImageVector, bg: Color, fg: Color, size: Dp, iconSize: Dp, onClick: (() -> Unit)? = null) {
    Box(
        Modifier.size(size).clip(CircleShape).background(bg)
            .then(if (onClick != null) Modifier.pointerInput(onClick) { detectTapGestures(onTap = { onClick() }) } else Modifier),
        contentAlignment = Alignment.Center,
    ) {
        Image(rememberVectorPainter(icon), null, colorFilter = ColorFilter.tint(fg), modifier = Modifier.size(iconSize))
    }
}

@Composable
private fun ActContent(a: LiveActivity, px: (Float) -> Dp, sp: (Float) -> TextUnit) {
    val haptic = LocalHaptics.current
    Row(Modifier.fillMaxSize().padding(start = px(7f), end = px(7f)), verticalAlignment = Alignment.CenterVertically) {
        when (val g = a.leading) {
            is Glyph.Picture -> Image(remember(g.bitmap) { g.bitmap.asImageBitmap() }, null, contentScale = ContentScale.Crop,
                modifier = Modifier.size(px(34f)).clip(RoundedCornerShape(px(9f))))
            is Glyph.Glow -> Box(Modifier.size(px(34f)).clip(CircleShape).background(Color(0xFFFFC56B)), contentAlignment = Alignment.Center) {
                Image(rememberVectorPainter(g.icon), null, colorFilter = ColorFilter.tint(Color(0xFF3A2400)), modifier = Modifier.size(px(18f)))
            }
            else -> Box(Modifier.size(px(34f)), contentAlignment = Alignment.Center) { GlyphView(g, px(26f)) }
        }
        Spacer(Modifier.width(px(9f)))
        val m = a.media
        val title = when (a.kind) { ActivityKind.FLASHLIGHT -> "On"; else -> a.title }
        val sub = when (a.kind) { ActivityKind.FLASHLIGHT -> "Flashlight"; else -> a.subtitle }
        TwoLines(title, sub, px, sp, Modifier.weight(1f))
        Spacer(Modifier.width(px(6f)))
        when {
            a.incoming && a.actions.size >= 2 -> Row {
                a.actions.take(2).forEachIndexed { i, act ->
                    if (i > 0) Spacer(Modifier.width(px(8f)))
                    val bg = when (act.tone) { com.omnipixel.hypercapsule.Tone.Positive -> Color(0xFF3DDC84); com.omnipixel.hypercapsule.Tone.Negative -> Color(0xFFE5484D); else -> Color(0xEBFFFFFF) }
                    CircleIcon(act.icon ?: Icons.Rounded.PowerSettingsNew, bg, Color.White, px(34f), px(17f)) {
                        haptic(com.omnipixel.hypercapsule.Haptic.Button); runCatching { act.run() }
                    }
                }
            }
            m != null -> CircleIcon(if (m.playing) Icons.Rounded.Pause else Icons.Rounded.PlayArrow, Color(0xEBFFFFFF), Color(0xFF17283C), px(34f), px(16f)) {
                haptic(com.omnipixel.hypercapsule.Haptic.Button); runCatching { m.playPause() }
            }
            a.kind == ActivityKind.FLASHLIGHT -> CircleIcon(Icons.Rounded.PowerSettingsNew, Color(0xEBFFFFFF), Color(0xFF17283C), px(34f), px(16f)) {
                haptic(com.omnipixel.hypercapsule.Haptic.Button); a.actions.firstOrNull()?.let { runCatching { it.run() } }
            }
            else -> when (val t = a.trailing) {
                is Trailing.Chrono -> BasicText(chronoText(t.base, t.countDown),
                    style = Expressive.text(sp(19f), FontWeight.Bold, t.tone.color(), tabular = true), maxLines = 1,
                    modifier = Modifier.padding(end = px(9f)))
                is Trailing.Text -> BasicText(t.text, style = Expressive.text(sp(15f), FontWeight.SemiBold, t.tone.color()), maxLines = 1,
                    modifier = Modifier.padding(end = px(9f)))
                is Trailing.Progress -> if (t.fraction >= 0f) BasicText("${(t.fraction * 100).roundToInt()}%",
                    style = Expressive.text(sp(17f), FontWeight.Bold, TEXT, tabular = true), modifier = Modifier.padding(end = px(9f)))
                else -> Unit
            }
        }
    }
}

@Composable
private fun EventContent(ev: BarItem.Ev, px: (Float) -> Dp, sp: (Float) -> TextUnit, aod: Boolean) {
    val e = ev.e
    Row(Modifier.fillMaxSize().padding(start = px(9f), end = px(14f)), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(px(30f)), contentAlignment = Alignment.Center) { GlyphView(e.leading, px(24f)) }
        Spacer(Modifier.width(px(10f)))
        BasicText(e.type.label, style = Expressive.text(sp(13.5f), FontWeight.Medium, if (aod) Color(0xC7EBF2FA) else TEXT),
            maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
        if (!aod) com.omnipixel.hypercapsule.TrailingView(e.trailing, px(30f))
    }
}

private fun chargeLines(ch: BarItem.Charge): Pair<String, String> {
    val state = when { ch.full -> "Charged"; ch.fast -> "Fast charging"; else -> "Charging" }
    val w = ch.watts?.let { if (it >= 10f) "${it.roundToInt()} W" else "%.1f W".format(it) } ?: "—"
    val eta = if (!ch.full && ch.etaMs > 0) {
        val min = (ch.etaMs / 60_000).toInt()
        " · full in " + if (min >= 60) "${min / 60} h ${min % 60} min" else "$min min"
    } else ""
    return state to (w + eta)
}

private val GREEN = Color(0xFF4FD17A)
private val BLUE = Color(0xFF4CC3FF)

@Composable
private fun ChargeContent(ch: BarItem.Charge, px: (Float) -> Dp, sp: (Float) -> TextUnit) {
    val (state, line) = chargeLines(ch)
    Row(Modifier.fillMaxSize().padding(start = px(9f), end = px(16f)), verticalAlignment = Alignment.CenterVertically) {
        CircleIcon(Icons.Rounded.Bolt, if (ch.fast) BLUE else GREEN, if (ch.fast) Color(0xFF06243D) else Color(0xFF0B2A16), px(30f), px(18f))
        Spacer(Modifier.width(px(10f)))
        TwoLines(state, line, px, sp, Modifier.weight(1f), titleColor = if (ch.fast) Color(0xFFBFE6FF) else TEXT)
        BasicText("${ch.level}%", style = Expressive.text(sp(19f), FontWeight.Bold, TEXT, tabular = true), maxLines = 1)
    }
}

/** AOD: dim text only (the outline capsule is drawn by LockLayer). */
@Composable
private fun AodContent(item: BarItem, px: (Float) -> Dp, sp: (Float) -> TextUnit) {
    val dimT = Color(0xC7EBF2FA); val dimS = Color(0x80EBF2FA)
    when (item) {
        is BarItem.Ev -> EventContent(item, px, sp, aod = true)
        is BarItem.Charge -> {
            val (state, line) = chargeLines(item)
            Row(Modifier.fillMaxSize().padding(start = px(9f), end = px(16f)), verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(px(30f)).border(px(1.3f), Color(0x73EBF2FA), CircleShape), contentAlignment = Alignment.Center) {
                    Image(rememberVectorPainter(Icons.Rounded.Bolt), null, colorFilter = ColorFilter.tint(Color(0xBFEBF2FA)), modifier = Modifier.size(px(17f)))
                }
                Spacer(Modifier.width(px(10f)))
                TwoLines(state, line, px, sp, Modifier.weight(1f), subColor = dimS, titleColor = dimT)
                BasicText("${item.level}%", style = Expressive.text(sp(19f), FontWeight.Bold, dimT, tabular = true), maxLines = 1)
            }
        }
        is BarItem.Act -> {
            val a = item.a
            Row(Modifier.fillMaxSize().padding(horizontal = px(14f)), verticalAlignment = Alignment.CenterVertically) {
                if (a.media != null) {
                    Box(Modifier.size(px(18f), px(16f))) { Waveform(false, with(LocalDensity.current) { px(16f).toPx() }) }
                    Spacer(Modifier.width(px(8f)))
                }
                Column(Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally) {
                    val title = if (a.kind == ActivityKind.FLASHLIGHT) "Flashlight on" else a.title
                    BasicText(title, style = Expressive.text(sp(13f), FontWeight.Medium, dimT), maxLines = 1, overflow = TextOverflow.Ellipsis)
                    // No per-second updates on AOD (low power): the subtitle only.
                    val sub = a.subtitle
                    if (!sub.isNullOrBlank()) BasicText(sub, style = Expressive.text(sp(11.5f), FontWeight.Normal, dimS), maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }
    }
}
