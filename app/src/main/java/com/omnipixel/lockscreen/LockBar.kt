package com.omnipixel.lockscreen

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.spring
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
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
import androidx.compose.material.icons.rounded.MusicNote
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
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.foundation.basicMarquee
import androidx.compose.material.icons.rounded.SkipNext
import androidx.compose.material.icons.rounded.SkipPrevious
import androidx.compose.material.icons.rounded.CallEnd
import androidx.compose.material.icons.rounded.MicOff
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.animation.core.animateFloat
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.layout.positionInRoot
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
import kotlinx.coroutines.launch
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
            Box(Modifier.fillMaxSize().graphicsLayer { alpha = LockScreen.leaveMain.floatValue }) { PlayerLayer(c) }
            Bar()
            Stack(c)
        }
    }
}

/** Torch / camera glyphs on our blurred discs (the stock buttons underneath still take the touches). */
@Composable
private fun Buttons() {
    // Glyphs fade with the discs (wake / sleep 300 ms) instead of popping.
    val shown = LockScreen.buttonsShown.value
    val a by androidx.compose.animation.core.animateFloatAsState(if (shown) 1f else 0f,
        androidx.compose.animation.core.tween(if (shown) 300 else 200), label = "btn")
    if (!shown && a <= 0.001f) return
    val d = LocalDensity.current
    val sc = LockScreen.screenW.value / 1080f
    val size = with(d) { (126f * sc).toDp() }
    val torch = LockScreen.torchState.value
    listOf(42f * sc to true, (1080f - 42f - 126f) * sc to false).forEach { (x, left) ->
        Box(Modifier.offset {
            // With the disc (LockLayer): goo lean / shove, capsule kicks, the tap shake.
            IntOffset((x + LockScreen.discDx(if (left) 0 else 1)).roundToInt(), (2200f * sc).roundToInt())
        }.size(size).graphicsLayer { alpha = a * LockScreen.leaveDisc.floatValue; val k = LockScreen.btnScale[if (left) 0 else 1].floatValue; scaleX = k; scaleY = k }, contentAlignment = Alignment.Center) {
            val icon = if (left) Icons.Rounded.FlashlightOn else Icons.Rounded.PhotoCamera
            Image(rememberVectorPainter(icon), null, colorFilter = ColorFilter.tint(if (left && torch) Color(0xFF17283C) else Color.White),
                modifier = Modifier.size(size * 0.44f))
        }
    }
}

@Composable
private fun Bar() {
    run {
        val st = remember { BarAnim() }
        // While the bar fades out (LockScreen.barShow) it keeps its last rect and item.
        val fading by remember { androidx.compose.runtime.derivedStateOf { LockScreen.barShow.floatValue > 0.001f } }
        val live = LockScreen.barVisible.value
        if (!live && !fading) return
        val r = (if (live) LockScreen.barRectState.value else null)?.also { st.rect = it } ?: st.rect ?: return
        val items = LockScreen.items.value
        val idx = LockScreen.barIndex.value.coerceIn(0, (items.size - 1).coerceAtLeast(0))
        val aod = LockScreen.barDozing.value
        // AOD: a recognised song shows instead of the charging item (the outline's fill line
        // still shows the charge).
        val item = (if (live) items.getOrNull(idx)?.let { cur ->
            if (aod && cur is BarItem.Charge) items.firstOrNull { it is BarItem.Song && !it.offer && !it.searching } ?: cur else cur
        } else null) ?: st.last ?: return
        val d = LocalDensity.current
        // Mockup units: the bar is 48 tall there.
        val u = r.height() / 48f
        fun px(v: Float): Dp = with(d) { (v * u).toDp() }
        fun sp(v: Float): TextUnit = with(d) { (v * u).toSp() }
        val wDp = with(d) { r.width().toDp() }; val hDp = with(d) { r.height().toDp() }
        // Item change: a swipe is the goo hand-off (LockScreen.gooFrom: both items show, each in its
        // lobe, see Goo); any other change is a cross-fade. Decided during composition, so the
        // first frame of the change already animates (an effect would start a frame late).
        val gooFrom = LockScreen.gooFrom.value
        // Wake / sleep switch the same item between its AOD and lock layouts: a cross-fade, no slide.
        val key = if (aod) item.id + "@aod" else item.id
        if (st.shown == null) st.shown = key
        if (key != st.shown) {
            val sameItem = st.shown?.removeSuffix("@aod") == item.id
            st.shown = key
            if (gooFrom != null && !aod) { st.xprev = null; st.fadeStart = 0L }
            else {
                st.fadeStart = android.os.SystemClock.uptimeMillis(); st.slide = !sameItem
                // The old content fades out under the new one (never vanishes in one frame).
                st.xprev = st.last; st.xprevAod = st.lastAod
            }
        }
        st.last = item; st.lastAod = aod
        val tick = remember { androidx.compose.runtime.mutableLongStateOf(0L) }
        LaunchedEffect(key) {
            while (st.xprev != null) {
                val now = androidx.compose.runtime.withFrameMillis { android.os.SystemClock.uptimeMillis() }
                tick.longValue = now
                if (now - st.fadeStart > FADE_MS) break
            }
            st.xprev = null
            tick.longValue = android.os.SystemClock.uptimeMillis()
        }
        val itemNow = androidx.compose.runtime.rememberUpdatedState(item)
        val stackT = LockScreen.stackT
        // Captured here (not read from the plain field inside the layer block, which might not re-run).
        val xActive = st.xprev != null
        // The AOD burn-in offset eases in / out with the wake / sleep (as LockLayer's dozeT, 300 ms).
        val dozeK by androidx.compose.animation.core.animateFloatAsState(if (aod) 1f else 0f,
            if (aod) androidx.compose.animation.core.tween(LockLayer.SLEEP_MS.toInt(), easing = androidx.compose.animation.core.CubicBezierEasing(0.4f, 0f, 0.2f, 1f))
            else androidx.compose.animation.core.tween(LockLayer.WAKE_MS.toInt(), easing = androidx.compose.animation.core.CubicBezierEasing(0.2f, 0f, 0f, 1f)), label = "burn")
        val burnX = LockScreen.burnState.value.first * dozeK
        val burnY = LockScreen.barBurnY(LockScreen.burnState.value.second) * dozeK
        val lobes = remember { Goo.Lobes() }
        val lobeR = remember { android.graphics.RectF() }
        /** Goo transform of the content in one lobe (old = the item leaving / the dragged one). */
        fun androidx.compose.ui.graphics.GraphicsLayerScope.gooLayer(leaving: Boolean) {
            val m = LockScreen.gooM.floatValue
            // Read live (layer blocks can run before the recomposition that drops the leaving box):
            // once the hand-off is over, the leaving box is invisible and the item box plain.
            val handoff = LockScreen.gooFrom.value != null
            if (leaving && !handoff) { alpha = 0f; return }
            if (m <= 0.0005f && !handoff) return
            val old = leaving || !handoff
            val dirR = LockScreen.gooDir.intValue > 0
            lobeR.set(0f, 0f, r.width(), r.height())
            Goo.lobes(lobeR, m, LockScreen.gooDir.intValue, lobes)
            val lb = if (old) lobes.old else lobes.new
            val k = Goo.contentScale(lb, lobeR)
            // Anchored at the lobe's outer end: the old lobe's is the trailing end, the new one's the leading end.
            val atRight = if (old) !dirR else dirR
            transformOrigin = androidx.compose.ui.graphics.TransformOrigin(if (atRight) 1f else 0f, 0.5f)
            scaleX = k
            scaleY = (0.82f + 0.18f * k).coerceAtMost(1f)
            translationX = if (atRight) lb.right - lobeR.right else lb.left - lobeR.left
            // Old: blurs as soon as the bud grows, fades with its lobe; new: fades in, sharp by the end.
            val q = if (old) (m / 0.32f).coerceIn(0f, 1f) else 1f - ((m - 0.62f) / 0.33f).coerceIn(0f, 1f)
            val blur = q * 15f * u / 2.917f
            renderEffect = if (blur > 0.5f) androidx.compose.ui.graphics.BlurEffect(blur, blur, androidx.compose.ui.graphics.TileMode.Decal) else null
            alpha *= if (old) (1f - 0.35f * (m / 0.32f).coerceIn(0f, 1f)) * (1f - ((m - 0.45f) / 0.4f).coerceIn(0f, 1f))
                else ((m - 0.3f) / 0.45f).coerceIn(0f, 1f)
        }
        Box(
            Modifier
                .offset { IntOffset((r.left + burnX + LockScreen.barOffset.floatValue).roundToInt(), (r.top + burnY).roundToInt()) }
                .size(wDp, hDp)
                // One detector for tap / touch & hold / sideways drag: a drag can never end as a tap
                // (two separate detectors let a sideways swipe open the stack).
                .pointerInput(Unit) {
                    barGestures(
                        onTap = { LockScreen.onBarTap(itemNow.value) },
                        onLongPress = { val it = itemNow.value; if (!LockPlayer.tryOpen(it)) LockScreen.onBarTap(it) },
                        onDrag = { x -> LockScreen.barDrag(x) },
                        onDragEnd = { x, vx ->
                            val n = LockScreen.items.value.size
                            val go = n > 1 && (abs(x) > 34f * u || (abs(vx) > 900f && abs(x) > 12f * u && kotlin.math.sign(vx) == kotlin.math.sign(x)))
                            if (go) LockScreen.swipe(if (x < 0) 1 else -1) else LockScreen.barRelease()
                        },
                    )
                }
                .graphicsLayer {
                    val now = tick.longValue.coerceAtLeast(st.fadeStart)
                    val f = FADE.getInterpolation(((now - st.fadeStart) / FADE_MS.toFloat()).coerceIn(0f, 1f))
                    val show = LockScreen.barShow.floatValue
                    val stackA = (1f - LockScreen.stackLift(stackT.floatValue)) * LockScreen.barShowAlpha(show)
                    val k = LockScreen.barShowScale(show)
                    val sb = LockScreen.stackLift(stackT.floatValue) * 14f * u / 3f
                    renderEffect = if (sb > 0.5f) androidx.compose.ui.graphics.BlurEffect(sb, sb, androidx.compose.ui.graphics.TileMode.Decal) else null
                    // A two-layer cross-fade animates its layers inside; this one only follows stack / show.
                    alpha = (if (xActive || st.fadeStart == 0L) 1f else f.coerceIn(0f, 1f)) * stackA * LockScreen.leaveMain.floatValue
                    translationX = if (!xActive && st.slide && st.fadeStart != 0L) (1f - f) * 18f * u else 0f
                    // Stack: the content lifts with the blurring capsule (LockLayer moves the capsule the same way).
                    val lift = LockScreen.stackLift(stackT.floatValue)
                    translationY = -LockLayer.STACK_LIFT * u / 2.917f * lift
                    val sc = (if (xActive || st.fadeStart == 0L) 1f else 0.96f + 0.04f * f) * k * (1f + 0.06f * lift)
                    scaleX = sc; scaleY = sc
                },
            contentAlignment = Alignment.CenterStart,
        ) {
            val content: @Composable (BarItem, Boolean) -> Unit = { it, onAod ->
                if (onAod) AodContent(it, ::px, ::sp) else when (it) {
                    is BarItem.Charge -> ChargeContent(it, ::px, ::sp)
                    is BarItem.Act -> ActContent(it.a, ::px, ::sp)
                    is BarItem.Ev -> EventContent(it, ::px, ::sp, aod = false)
                    is BarItem.Song -> SongBarContent(it, ::px, ::sp)
                }
            }
            val xp = st.xprev
            if (xp != null) {
                // Fraction from the composition's own frame tick (recomposes every frame meanwhile).
                val fRaw = FADE.getInterpolation(((tick.longValue.coerceAtLeast(st.fadeStart) - st.fadeStart) / FADE_MS.toFloat()).coerceIn(0f, 1f))
                val fx = fRaw.coerceIn(0f, 1f)
                if (st.slide) {
                    // A different item (e.g. the AOD song <-> the lock screen's charging): one after the
                    // other with a blur, never two texts on top of each other.
                    val lin = ((tick.longValue.coerceAtLeast(st.fadeStart) - st.fadeStart) / FADE_MS.toFloat()).coerceIn(0f, 1f)
                    val outA = 1f - smooth(lin / 0.45f); val inA = smooth((lin - 0.35f) / 0.65f)
                    val outB = (1f - outA) * 12f * u / 2.917f; val inB = (1f - inA) * 12f * u / 2.917f
                    androidx.compose.runtime.key(xp.id + "@x") { Box(Modifier.fillMaxSize().graphicsLayer {
                        alpha = outA; renderEffect = if (outB > 0.5f) androidx.compose.ui.graphics.BlurEffect(outB, outB, androidx.compose.ui.graphics.TileMode.Decal) else null
                    }, contentAlignment = Alignment.CenterStart) { content(xp, st.xprevAod) } }
                    androidx.compose.runtime.key(item.id) { Box(Modifier.fillMaxSize().graphicsLayer {
                        alpha = inA; renderEffect = if (inB > 0.5f) androidx.compose.ui.graphics.BlurEffect(inB, inB, androidx.compose.ui.graphics.TileMode.Decal) else null
                    }, contentAlignment = Alignment.CenterStart) { content(item, aod) } }
                } else {
                    // Same item, AOD <-> lock layout (same places): a plain cross-fade.
                    androidx.compose.runtime.key("old") { Box(Modifier.fillMaxSize().graphicsLayer(alpha = 1f - fx), contentAlignment = Alignment.CenterStart) { content(xp, st.xprevAod) } }
                    androidx.compose.runtime.key(item.id) { Box(Modifier.fillMaxSize().graphicsLayer(alpha = fx), contentAlignment = Alignment.CenterStart) { content(item, aod) } }
                }
            } else {
                // Goo hand-off: the leaving item in the old lobe, the new one in the leading lobe.
                // While dragging (bud) / absorbing back, the one item lives in the old lobe. Keyed by
                // item, so the content survives the hand-off (no re-creation).
                val handoff = gooFrom != null && !aod
                if (handoff) androidx.compose.runtime.key(gooFrom!!.id) {
                    Box(Modifier.fillMaxSize().graphicsLayer { gooLayer(leaving = true) }, contentAlignment = Alignment.CenterStart) { content(gooFrom, false) }
                }
                androidx.compose.runtime.key(item.id) {
                    Box(Modifier.fillMaxSize().graphicsLayer { gooLayer(leaving = false) }, contentAlignment = Alignment.CenterStart) { content(item, aod) }
                }
            }
        }
    }
}

/**
 * The bar's gestures. Down -> wait: up before the long-press timeout = tap (unless a child button
 * consumed it); a horizontal move past the slop = drag (reported live, then released with its
 * velocity); held still = long press. A vertical move is left alone (LockOverlay hands it to the
 * lock screen: swipe up to unlock).
 */
private suspend fun androidx.compose.ui.input.pointer.PointerInputScope.barGestures(
    onTap: () -> Unit, onLongPress: () -> Unit, onDrag: (Float) -> Unit, onDragEnd: (Float, Float) -> Unit,
) = awaitEachGesture {
    val down = awaitFirstDown(requireUnconsumed = false)
    val slop = viewConfiguration.touchSlop
    var tx = 0f; var ty = 0f
    val vt = androidx.compose.ui.input.pointer.util.VelocityTracker()
    vt.addPosition(down.uptimeMillis, down.position)
    val res = withTimeoutOrNull(viewConfiguration.longPressTimeoutMillis) {
        while (true) {
            val ev = awaitPointerEvent()
            val ch = ev.changes.firstOrNull { it.id == down.id } ?: return@withTimeoutOrNull 0
            if (!ch.pressed) return@withTimeoutOrNull if (ch.isConsumed) 0 else 1
            val d = ch.position - ch.previousPosition
            tx += d.x; ty += d.y
            vt.addPosition(ch.uptimeMillis, ch.position)
            if (abs(tx) > slop && abs(tx) > abs(ty)) { ch.consume(); return@withTimeoutOrNull 2 }
            if (abs(ty) > slop) return@withTimeoutOrNull 0
        }
        @Suppress("UNREACHABLE_CODE") 0
    }
    if (res != 2) com.omnipixel.xposed.Hooks.log("lock: bar gesture ${when (res) { null -> "hold"; 1 -> "tap"; else -> "vertical/cancel" }}")
    when (res) {
        null -> {
            onLongPress()
            while (true) {
                val ev = awaitPointerEvent()
                ev.changes.forEach { it.consume() }
                if (ev.changes.none { it.pressed }) break
            }
        }
        1 -> onTap()
        2 -> {
            // Start from the slop crossing (no jump): the drag counts from here.
            var x = tx - kotlin.math.sign(tx) * slop
            onDrag(x)
            while (true) {
                val ev = awaitPointerEvent()
                val ch = ev.changes.firstOrNull { it.id == down.id } ?: break
                if (!ch.pressed) { vt.addPosition(ch.uptimeMillis, ch.position); break }
                x += ch.position.x - ch.previousPosition.x
                vt.addPosition(ch.uptimeMillis, ch.position)
                ch.consume()
                onDrag(x)
            }
            onDragEnd(x, runCatching { vt.calculateVelocity().x }.getOrDefault(0f))
        }
        else -> Unit
    }
}

/**
 * A tap that is only a tap: cancelled once the finger moves past the touch slop or a child consumed
 * it (Compose's detectTapGestures still fires after a drag that stays inside the bounds, so a
 * swipe across a card closed the stack).
 */
internal fun Modifier.strictTap(key: Any?, onTap: () -> Unit): Modifier = pointerInput(key) {
    awaitEachGesture {
        val down = awaitFirstDown(requireUnconsumed = false)
        val slop = viewConfiguration.touchSlop
        var moved = false
        while (true) {
            val ev = awaitPointerEvent()
            val ch = ev.changes.firstOrNull { it.id == down.id } ?: return@awaitEachGesture
            if ((ch.position - down.position).getDistance() > slop) moved = true
            if (!ch.pressed) {
                if (!moved && !ch.isConsumed) { ch.consume(); onTap() }
                return@awaitEachGesture
            }
        }
    }
}

/** Per-bar animation bookkeeping (plain fields: read in composition / layer blocks, driven by a frame tick). */
private class BarAnim { var rect: android.graphics.RectF? = null; var shown: String? = null; var slide = true; var xprev: BarItem? = null; var xprevAod = false; var lastAod = false; var last: BarItem? = null; var fadeStart = 0L }
private const val FADE_MS = 340L
private fun smooth(x: Float): Float { val t = x.coerceIn(0f, 1f); return t * t * (3f - 2f * t) }
/** Cross-fade: a spring with a small overshoot (as the old spring(0.75, 420)). */
private val FADE = android.view.animation.PathInterpolator(0.25f, 1.1f, 0.4f, 1f)

private val TEXT = Color.White
private val SUB = Color(0xC7FFFFFF)

@Composable
private fun TwoLines(title: String, sub: String?, px: (Float) -> Dp, sp: (Float) -> TextUnit, modifier: Modifier, subColor: Color = SUB,
                     titleColor: Color = TEXT) {
    Column(modifier) {
        FadeText(title, Expressive.text(sp(12.6f), FontWeight.SemiBold, titleColor), px)
        if (!sub.isNullOrBlank()) FadeText(sub, Expressive.text(sp(11.2f), FontWeight.Normal, subColor), px)
    }
}

/**
 * One line of text that never ends in "…": when it doesn't fit it is clipped and fades out over its
 * last ~14 bar units (alpha mask). [marquee]: it also scrolls slowly (song titles), fading at both edges.
 */
@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
internal fun FadeText(text: String, style: androidx.compose.ui.text.TextStyle, px: (Float) -> Dp, modifier: Modifier = Modifier,
                      marquee: Boolean = false, center: Boolean = false) {
    var boxW by remember { androidx.compose.runtime.mutableIntStateOf(0) }
    var textW by remember(text) { androidx.compose.runtime.mutableIntStateOf(0) }
    val over = boxW > 0 && textW > boxW + 1
    val fadePx = with(LocalDensity.current) { px(14f).toPx() }
    Box(
        modifier
            .clipToBounds()
            .onSizeChanged { boxW = it.width }
            .graphicsLayer { compositingStrategy = androidx.compose.ui.graphics.CompositingStrategy.Offscreen }
            .drawWithContent {
                drawContent()
                if (over && size.width > fadePx * 2) {
                    val f = fadePx / size.width
                    val brush = if (marquee) androidx.compose.ui.graphics.Brush.horizontalGradient(0f to Color.Transparent, f to Color.Black, (1f - f) to Color.Black, 1f to Color.Transparent)
                        else androidx.compose.ui.graphics.Brush.horizontalGradient(0f to Color.Black, (1f - f) to Color.Black, 1f to Color.Transparent)
                    drawRect(brush, blendMode = androidx.compose.ui.graphics.BlendMode.DstIn)
                }
            },
        contentAlignment = if (center && !over) Alignment.Center else Alignment.CenterStart,
    ) {
        BasicText(
            text, style = style, maxLines = 1, softWrap = false, overflow = TextOverflow.Clip,
            onTextLayout = { textW = it.size.width },
            modifier = if (marquee && over) Modifier.fillMaxWidth().basicMarquee(iterations = Int.MAX_VALUE, initialDelayMillis = 1600,
                repeatDelayMillis = 1800, spacing = androidx.compose.foundation.MarqueeSpacing(px(28f)), velocity = px(22f))
                .padding(start = px(10f))
            else Modifier.wrapContentWidth(Alignment.Start, unbounded = true),
        )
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
    val media = a.media
    when {
        media != null -> { MediaBar(a, media, px, sp); return }
        a.kind == ActivityKind.TIMER -> { ClockBar(a, px, sp); return }
        a.kind == ActivityKind.SCREEN_RECORD -> { RecordBar(a, px, sp); return }
        a.kind == ActivityKind.CALL && !a.incoming -> { CallBar(a, px, sp); return }
        a.kind == ActivityKind.LIVE_UPDATE && progressOf(a) != null -> { ProgressBar(a, px, sp); return }
        else -> Unit
    }
    val haptic = LocalHaptics.current
    // ColorOS capsule layout (nowbar-1.mp4): thumbnail inset equally on all sides, two lines,
    // a 33-unit round button on the right inset 7.5 units.
    Row(Modifier.fillMaxSize().padding(start = px(LockScreen.PAD_U), end = px(7.5f)), verticalAlignment = Alignment.CenterVertically) {
        Leading(a, px)
        Spacer(Modifier.width(px(8f)))
        val title = when (a.kind) { ActivityKind.FLASHLIGHT -> "On"; ActivityKind.HOTSPOT -> "Hotspot on"; else -> a.title }
        val sub = when (a.kind) { ActivityKind.FLASHLIGHT -> "Flashlight"; else -> a.subtitle }
        TwoLines(title, sub, px, sp, Modifier.weight(1f))
        Spacer(Modifier.width(px(5f)))
        val btn = 33f
        when {
            a.incoming && a.actions.size >= 2 -> Row {
                a.actions.take(2).forEachIndexed { i, act ->
                    if (i > 0) Spacer(Modifier.width(px(6f)))
                    val bg = when (act.tone) { com.omnipixel.hypercapsule.Tone.Positive -> Color(0xFF3DDC84); com.omnipixel.hypercapsule.Tone.Negative -> Color(0xFFE5484D); else -> Color(0xEBFFFFFF) }
                    CircleIcon(act.icon ?: Icons.Rounded.PowerSettingsNew, bg, Color.White, px(29f), px(15f)) {
                        haptic(com.omnipixel.hypercapsule.Haptic.Button); runCatching { act.run() }
                    }
                }
            }
            a.kind == ActivityKind.FLASHLIGHT -> CircleIcon(Icons.Rounded.PowerSettingsNew, Color(0xF2FFFFFF), Color(0xFF17283C), px(btn), px(17f)) {
                haptic(com.omnipixel.hypercapsule.Haptic.Button); a.actions.firstOrNull()?.let { runCatching { it.run() } }
            }
            // Hotspot: the device count is the second line now.
            a.kind == ActivityKind.HOTSPOT -> Unit
            else -> when (val t = a.trailing) {
                is Trailing.Chrono -> BasicText(chronoText(t.base, t.countDown),
                    style = Expressive.text(sp(17f), FontWeight.Bold, t.tone.color(), tabular = true), maxLines = 1,
                    modifier = Modifier.padding(end = px(7f)))
                is Trailing.Text -> if (t.text != title) BasicText(t.text, style = Expressive.text(sp(14f), FontWeight.SemiBold, t.tone.color()), maxLines = 1,
                    modifier = Modifier.padding(end = px(7f)))
                is Trailing.Progress -> if (t.fraction >= 0f) BasicText("${(t.fraction * 100).roundToInt()}%",
                    style = Expressive.text(sp(16f), FontWeight.Bold, TEXT, tabular = true), modifier = Modifier.padding(end = px(7f)))
                is Trailing.Icon -> Box(Modifier.padding(end = px(5f))) { com.omnipixel.hypercapsule.TrailingView(t, px(24f)) }
                else -> Unit
            }
        }
    }
}

/** The activity's thumbnail in the bar's thumbnail slot. */
@Composable
private fun Leading(a: LiveActivity, px: (Float) -> Dp) {
    val th = LockScreen.THUMB_U
    when (val g = a.leading) {
        is Glyph.Picture -> Image(remember(g.bitmap) { g.bitmap.asImageBitmap() }, null, contentScale = ContentScale.Crop,
            modifier = Modifier.size(px(th)).clip(if (g.circle) CircleShape else RoundedCornerShape(px(6.5f))))
        is Glyph.Glow -> Box(Modifier.size(px(th)).clip(CircleShape).background(Color(0xFFFFC56B)), contentAlignment = Alignment.Center) {
            Image(rememberVectorPainter(g.icon), null, colorFilter = ColorFilter.tint(Color(0xFF3A2400)), modifier = Modifier.size(px(16f)))
        }
        else -> Box(Modifier.size(px(th)), contentAlignment = Alignment.Center) { GlyphView(g, px(22f)) }
    }
}

/** A filled accent disc in the thumbnail slot (stopwatch, timer, recording). */
@Composable
private fun AccentDisc(bg: Color, px: (Float) -> Dp, content: @Composable () -> Unit) {
    Box(Modifier.size(px(LockScreen.THUMB_U)).clip(CircleShape).background(bg), contentAlignment = Alignment.Center) { content() }
}

private val CHIP = Color(0x33FFFFFF)
private val CLOCK_BLUE = Color(0xFF4A86FF)
private val TIMER_AMBER = Color(0xFFFFC56B)
private val REC_RED = Color(0xFFE5484D)
private val CALL_GREEN = Color(0xFF4FD17A)

private fun actionMatching(a: LiveActivity, vararg words: String) =
    a.actions.firstOrNull { act -> words.any { w -> act.label.contains(w, ignoreCase = true) } }

/** The big number of a timer / stopwatch / recording / call: the ticking time, or the app's own text when paused. */
@Composable
private fun bigTime(a: LiveActivity): String? = when (val t = a.trailing) {
    is Trailing.Chrono -> chronoText(t.base, t.countDown)
    is Trailing.Text -> t.text
    else -> null
}

/** Stopwatch / timer: accent disc, the time as the hero (a named timer's name small above it), pause / resume chip. */
@Composable
private fun ClockBar(a: LiveActivity, px: (Float) -> Dp, sp: (Float) -> TextUnit) {
    val haptic = LocalHaptics.current
    val g = a.leading as? Glyph.Vector
    val stopwatch = g?.icon !== com.omnipixel.hypercapsule.Glyphs.Hourglass
    val time = bigTime(a) ?: a.title
    // A timer the user named ("Pasta") shows its name; the generic "Timer" / "Stopwatch" label doesn't.
    val name = a.title.takeIf { !stopwatch && !it.equals("Timer", true) && !it.equals("Stopwatch", true) && it != time }
    Row(Modifier.fillMaxSize().padding(start = px(LockScreen.PAD_U), end = px(7.5f)), verticalAlignment = Alignment.CenterVertically) {
        AccentDisc(if (stopwatch) CLOCK_BLUE else TIMER_AMBER, px) {
            if (!stopwatch) com.omnipixel.hypercapsule.HourglassGlyph(Color(0xFF3A2400), px(16f))
            else Image(rememberVectorPainter(g?.icon ?: Icons.Rounded.Bolt), null, colorFilter = ColorFilter.tint(Color.White), modifier = Modifier.size(px(17f)))
        }
        Spacer(Modifier.width(px(9f)))
        Column(Modifier.weight(1f)) {
            if (name != null) FadeText(name, Expressive.text(sp(10f), FontWeight.Medium, SUB), px)
            FadeText(time, Expressive.text(sp(if (name != null) 19f else 21f), FontWeight.Bold, TEXT, tabular = true), px)
        }
        val act = actionMatching(a, "pause", "resume", "start", "continue")
        if (act != null) {
            val pausing = act.label.contains("pause", ignoreCase = true)
            CircleIcon(if (pausing) Icons.Rounded.Pause else Icons.Rounded.PlayArrow, CHIP, Color.White, px(33f), px(17f)) {
                haptic(com.omnipixel.hypercapsule.Haptic.Button); runCatching { act.run() }
            }
        }
    }
}

/** Screen recording: red dot disc, the elapsed time as the hero, stop chip. */
@Composable
private fun RecordBar(a: LiveActivity, px: (Float) -> Dp, sp: (Float) -> TextUnit) {
    val haptic = LocalHaptics.current
    Row(Modifier.fillMaxSize().padding(start = px(LockScreen.PAD_U), end = px(7.5f)), verticalAlignment = Alignment.CenterVertically) {
        AccentDisc(REC_RED, px) { Box(Modifier.size(px(10f)).clip(CircleShape).background(Color.White)) }
        Spacer(Modifier.width(px(9f)))
        FadeText(bigTime(a) ?: a.title, Expressive.text(sp(21f), FontWeight.Bold, TEXT, tabular = true), px, Modifier.weight(1f))
        val stop = actionMatching(a, "stop", "end", "finish") ?: a.actions.firstOrNull()
        if (stop != null) CircleIcon(Icons.Rounded.Stop, CHIP, Color.White, px(33f), px(17f)) {
            haptic(com.omnipixel.hypercapsule.Haptic.Button); runCatching { stop.run() }
        }
    }
}

/** Ongoing call: photo / initials with a slowly pulsing green ring, small name over the big green call time, mute + hang up. */
@Composable
private fun CallBar(a: LiveActivity, px: (Float) -> Dp, sp: (Float) -> TextUnit) {
    val haptic = LocalHaptics.current
    val pulse = androidx.compose.animation.core.rememberInfiniteTransition(label = "callRing").animateFloat(
        0f, 1f, androidx.compose.animation.core.infiniteRepeatable(
            androidx.compose.animation.core.tween(900, easing = androidx.compose.animation.core.FastOutSlowInEasing),
            androidx.compose.animation.core.RepeatMode.Reverse), label = "callRingT")
    Row(Modifier.fillMaxSize().padding(start = px(LockScreen.PAD_U), end = px(7.5f)), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(px(LockScreen.THUMB_U)).drawBehind {
            val t = pulse.value
            val r = size.minDimension / 2f + px(2.6f).toPx() * (1f + 0.08f * t)
            drawCircle(CALL_GREEN.copy(alpha = 0.9f - 0.55f * t), r, style = androidx.compose.ui.graphics.drawscope.Stroke(px(1.6f).toPx()))
        }, contentAlignment = Alignment.Center) {
            when (val g = a.leading) {
                is Glyph.Picture -> Image(remember(g.bitmap) { g.bitmap.asImageBitmap() }, null, contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize().clip(CircleShape))
                else -> Box(Modifier.fillMaxSize().clip(CircleShape).background(Color(0xFF5B8DEF)), contentAlignment = Alignment.Center) {
                    BasicText(initials(a.title), style = Expressive.text(sp(11f), FontWeight.Bold, Color.White), maxLines = 1)
                }
            }
        }
        Spacer(Modifier.width(px(9f)))
        Column(Modifier.weight(1f)) {
            FadeText(a.title, Expressive.text(sp(10.4f), FontWeight.Medium, SUB), px)
            FadeText(bigTime(a) ?: (a.subtitle ?: "Call"), Expressive.text(sp(19f), FontWeight.Bold, CALL_GREEN, tabular = true), px)
        }
        val mute = actionMatching(a, "mute")
        if (mute != null) {
            val muted = mute.label.contains("unmute", ignoreCase = true)
            CircleIcon(if (muted) Icons.Rounded.MicOff else Icons.Rounded.Mic, CHIP, Color.White, px(29f), px(14f)) {
                haptic(com.omnipixel.hypercapsule.Haptic.Button); runCatching { mute.run() }
            }
            Spacer(Modifier.width(px(6f)))
        }
        val hang = a.actions.lastOrNull { it.tone == com.omnipixel.hypercapsule.Tone.Negative } ?: actionMatching(a, "hang up", "end call")
        if (hang != null) CircleIcon(Icons.Rounded.CallEnd, REC_RED, Color.White, px(29f), px(15f)) {
            haptic(com.omnipixel.hypercapsule.Haptic.Button); runCatching { hang.run() }
        }
    }
}

private fun initials(name: String): String =
    name.split(' ', '-').filter { it.isNotBlank() && it[0].isLetter() }.take(2).joinToString("") { it.take(1).uppercase() }.ifBlank { "•" }

private fun progressOf(a: LiveActivity): Float? = (a.progress ?: (a.trailing as? Trailing.Progress)?.fraction)?.takeIf { it >= 0f }

private val TIME_LEFT = Regex("""\d+\s*(h|hr|hrs|min|mins|s|sec|secs)\b""", RegexOption.IGNORE_CASE)

/** Live Update with progress: the most specific line (fading at the edge) over a thin track; time left or percent on the right. */
@Composable
private fun ProgressBar(a: LiveActivity, px: (Float) -> Dp, sp: (Float) -> TextUnit) {
    val p = progressOf(a) ?: 0f
    val line = a.subtitle?.takeIf { it.isNotBlank() } ?: a.title
    val right = TIME_LEFT.find(line)?.value ?: "${(p * 100).roundToInt()}%"
    Row(Modifier.fillMaxSize().padding(start = px(LockScreen.PAD_U), end = px(12f)), verticalAlignment = Alignment.CenterVertically) {
        Leading(a, px)
        Spacer(Modifier.width(px(8f)))
        Column(Modifier.weight(1f)) {
            FadeText(line, Expressive.text(sp(12.6f), FontWeight.SemiBold, TEXT), px)
            Box(Modifier.padding(top = px(4f)).fillMaxWidth().height(px(3f)).clip(RoundedCornerShape(50)).background(Color(0x38FFFFFF))) {
                Box(Modifier.fillMaxHeight().fillMaxWidth(p.coerceIn(0f, 1f)).clip(RoundedCornerShape(50)).background(Color.White))
            }
        }
        Spacer(Modifier.width(px(8f)))
        BasicText(right, style = Expressive.text(sp(14f), FontWeight.Bold, TEXT, tabular = true), maxLines = 1, softWrap = false)
    }
}

/** Music: art, then the title (fades / scrolls when long) over previous · play-pause chip · next. */
@Composable
private fun MediaBar(a: LiveActivity, m: com.omnipixel.hypercapsule.MediaState, px: (Float) -> Dp, sp: (Float) -> TextUnit) {
    val haptic = LocalHaptics.current
    Row(Modifier.fillMaxSize().padding(start = px(LockScreen.PAD_U), end = px(9f)), verticalAlignment = Alignment.CenterVertically) {
        Leading(a, px)
        Spacer(Modifier.width(px(8f)))
        Column(Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally) {
            FadeText(a.title, Expressive.text(sp(10f), FontWeight.SemiBold, TEXT), px, Modifier.fillMaxWidth(), marquee = true, center = true)
            // The controls fill the lower part of the pill (owner: bigger buttons).
            Row(Modifier.fillMaxWidth(), horizontalArrangement = androidx.compose.foundation.layout.Arrangement.SpaceEvenly,
                verticalAlignment = Alignment.CenterVertically) {
                SkipGlyph(Icons.Rounded.SkipPrevious, -1f, m.previous, px) { haptic(com.omnipixel.hypercapsule.Haptic.Button) }
                val play = MediaGlyphs.rememberPlayState(m.playing)
                MediaGlyphs.PressBox(px(27f), true, {
                    haptic(com.omnipixel.hypercapsule.Haptic.Button); play.tap(); runCatching { m.playPause() }
                }) { pressed ->
                    val s = MediaGlyphs.pressScale(pressed)
                    Box(Modifier.size(px(27f)).graphicsLayer { scaleX = s; scaleY = s }.clip(CircleShape).background(CHIP), contentAlignment = Alignment.Center) {
                        MediaGlyphs.PlayPauseMorph(play.shown, px(16f), Color.White)
                    }
                }
                SkipGlyph(Icons.Rounded.SkipNext, 1f, m.next, px) { haptic(com.omnipixel.hypercapsule.Haptic.Button) }
            }
        }
    }
}

/**
 * Previous / next: a plain rounded glyph (19 units) at ~82 % white with a full 27-unit touch target
 * (dimmed when unavailable); a tap slides it out in its direction ([dir]) while a fresh one comes in.
 */
@Composable
private fun SkipGlyph(icon: ImageVector, dir: Float, run: (() -> Unit)?, px: (Float) -> Dp, onTap: () -> Unit) {
    val kick = MediaGlyphs.rememberKick()
    val launch = MediaGlyphs.kickLauncher(kick)
    MediaGlyphs.PressBox(px(27f), run != null, { onTap(); launch(); runCatching { run?.invoke() } }) { pressed ->
        val s = MediaGlyphs.pressScale(pressed)
        MediaGlyphs.SkipSlide(icon, dir, kick, px(19f), Color.White.copy(alpha = if (run != null) 0.82f else 0.3f),
            Modifier.graphicsLayer { scaleX = s; scaleY = s })
    }
}

@Composable
private fun EventContent(ev: BarItem.Ev, px: (Float) -> Dp, sp: (Float) -> TextUnit, aod: Boolean) {
    val e = ev.e
    Row(Modifier.fillMaxSize().padding(start = px(LockScreen.PAD_U), end = px(12f)), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(px(LockScreen.THUMB_U)), contentAlignment = Alignment.Center) { GlyphView(e.leading, px(22f)) }
        Spacer(Modifier.width(px(8f)))
        val tt = e.trailing as? Trailing.Text
        if (tt != null) {
            // ColorOS two-line form ("On / Flashlight"): the state, then what it is (the capsule is
            // too short for "Auto-rotate enabled" + "Auto" on one line).
            TwoLines(tt.text, e.type.label, px, sp, Modifier.weight(1f),
                titleColor = if (aod) Color(0xC7EBF2FA) else TEXT, subColor = if (aod) Color(0x80EBF2FA) else SUB)
        } else {
            FadeText(e.type.label, Expressive.text(sp(12.6f), FontWeight.SemiBold, if (aod) Color(0xC7EBF2FA) else TEXT), px, Modifier.weight(1f))
            if (!aod) com.omnipixel.hypercapsule.TrailingView(e.trailing, px(26f))
        }
    }
}

private fun chargeLines(ch: BarItem.Charge): Pair<String, String> {
    val state = when { ch.full -> "Charged"; ch.paused -> "Not charging"; ch.fast -> "Fast charging"; else -> "Charging" }
    val w = ch.watts?.let { if (it >= 10f) "${it.roundToInt()} W" else "%.1f W".format(it) } ?: "—"
    val eta = if (!ch.full && ch.etaMs > 0) {
        val min = (ch.etaMs / 60_000).toInt()
        " · full in " + if (min >= 60) "${min / 60} h ${min % 60} min" else "$min min"
    } else ""
    return state to (w + eta)
}

/** The capsule's short form (it is only 490 px wide): "Fast charging" / "Full in 1 h 3 min". */
private fun chargeBarLines(ch: BarItem.Charge): Pair<String, String> {
    val state = when { ch.full -> "Charged"; ch.paused -> "Not charging"; ch.fast -> "Fast charging"; else -> "Charging" }
    val sub = when {
        ch.full -> "Battery full"
        ch.paused -> "Plugged in"
        ch.etaMs > 0 -> (ch.etaMs / 60_000).toInt().let { min -> "Full in " + if (min >= 60) "${min / 60} h ${min % 60} min" else "$min min" }
        else -> ch.watts?.let { if (it >= 10f) "${it.roundToInt()} W" else "%.1f W".format(it) } ?: "Plugged in"
    }
    return state to sub
}

private val GREEN = Color(0xFF4FD17A)
private val BLUE = Color(0xFF4CC3FF)

/** The level as a ring around its number (ColorOS keeps the charge inside the capsule's icon, not a fill under the text). */
@Composable
private fun ChargeRing(level: Int, accent: Color, size: Dp, stroke: Dp, textSize: TextUnit, track: Color, textColor: Color) {
    Box(Modifier.size(size), contentAlignment = Alignment.Center) {
        Canvas(Modifier.fillMaxSize()) {
            val sw = stroke.toPx()
            val inset = sw / 2f
            val arcSize = androidx.compose.ui.geometry.Size(this.size.width - sw, this.size.height - sw)
            val tl = androidx.compose.ui.geometry.Offset(inset, inset)
            drawArc(track, 0f, 360f, false, tl, arcSize, style = androidx.compose.ui.graphics.drawscope.Stroke(sw))
            drawArc(accent, -90f, 360f * level.coerceIn(0, 100) / 100f, false, tl, arcSize,
                style = androidx.compose.ui.graphics.drawscope.Stroke(sw, cap = androidx.compose.ui.graphics.StrokeCap.Round))
        }
        BasicText("$level", style = Expressive.text(textSize, FontWeight.Bold, textColor, tabular = true), maxLines = 1)
    }
}

@Composable
private fun ChargeContent(ch: BarItem.Charge, px: (Float) -> Dp, sp: (Float) -> TextUnit) {
    val (state, line) = chargeBarLines(ch)
    Row(Modifier.fillMaxSize().padding(start = px(LockScreen.PAD_U), end = px(12f)), verticalAlignment = Alignment.CenterVertically) {
        // Plug-in: the ring fills up to the level with a soft glow behind it.
        val pulse = LockScreen.chargePulse.floatValue
        val fillK = if (pulse > 0f) ((pulse - 0.08f) / 0.42f).coerceIn(0f, 1f).let { 1f - (1f - it) * (1f - it) * (1f - it) } else 1f
        val glowK = if (pulse > 0f) kotlin.math.sin(((pulse - 0.05f) / 0.8f).coerceIn(0f, 1f) * Math.PI.toFloat()) else 0f
        val accent = if (ch.fast) BLUE else GREEN
        Box(contentAlignment = Alignment.Center, modifier = Modifier.drawBehind {
            if (glowK > 0.01f) drawCircle(androidx.compose.ui.graphics.Brush.radialGradient(listOf(accent.copy(alpha = 0.55f * glowK), Color.Transparent), center, size.minDimension * 0.95f), size.minDimension * 0.95f)
        }) {
            ChargeRing((ch.level * fillK).toInt(), accent, px(LockScreen.THUMB_U), px(2.6f), sp(10.5f), Color(0x33FFFFFF), TEXT)
        }
        Spacer(Modifier.width(px(8f)))
        TwoLines(state, line, px, sp, Modifier.weight(1f), titleColor = if (ch.fast) Color(0xFFBFE6FF) else TEXT)
    }
}

/** AOD: dim text only (the outline capsule is drawn by LockLayer). */
@Composable
private fun AodContent(item: BarItem, px: (Float) -> Dp, sp: (Float) -> TextUnit) {
    val dimT = Color(0xC7EBF2FA); val dimS = Color(0x80EBF2FA)
    when (item) {
        is BarItem.Ev -> EventContent(item, px, sp, aod = true)
        is BarItem.Song -> Row(Modifier.fillMaxSize().padding(horizontal = px(14f)), verticalAlignment = Alignment.CenterVertically) {
            Image(rememberVectorPainter(Icons.Rounded.MusicNote), null, colorFilter = ColorFilter.tint(Color(0xBFEBF2FA)), modifier = Modifier.size(px(16f)))
            Spacer(Modifier.width(px(8f)))
            val (t, sub) = songLines(item)
            Column(Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally) {
                FadeText(t, Expressive.text(sp(13f), FontWeight.Medium, dimT), px, center = true)
                if (!sub.isNullOrBlank()) FadeText(sub, Expressive.text(sp(11.5f), FontWeight.Normal, dimS), px, center = true)
            }
        }
        is BarItem.Charge -> {
            val (state, line) = chargeBarLines(item)
            Row(Modifier.fillMaxSize().padding(start = px(LockScreen.PAD_U), end = px(12f)), verticalAlignment = Alignment.CenterVertically) {
                ChargeRing(item.level, Color(0x99EBF2FA), px(LockScreen.THUMB_U), px(2f), sp(10.5f), Color(0x26EBF2FA), dimT)
                Spacer(Modifier.width(px(8f)))
                TwoLines(state, line, px, sp, Modifier.weight(1f), subColor = dimS, titleColor = dimT)
            }
        }
        is BarItem.Act -> {
            val a = item.a
            // Same places as the lock-screen content (thumbnail slot, two lines), so wake / sleep is
            // a colour cross-fade, not two layouts sliding over each other.
            Row(Modifier.fillMaxSize().padding(start = px(LockScreen.PAD_U), end = px(12f)), verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(px(LockScreen.THUMB_U)), contentAlignment = Alignment.Center) {
                    if (a.media != null) Box(Modifier.size(px(18f), px(16f))) { Waveform(false, with(LocalDensity.current) { px(16f).toPx() }) }
                }
                Spacer(Modifier.width(px(8f)))
                val title = if (a.kind == ActivityKind.FLASHLIGHT) "Flashlight on" else a.title
                // No per-second updates on AOD (low power): the subtitle only.
                TwoLines(title, a.subtitle, px, sp, Modifier.weight(1f), subColor = dimS, titleColor = dimT)
            }
        }
    }
}

// ---------------------------------------------------------------- stage 2: the card stack



/**
 * Tap on the bar: the bar's activities inflate out of it as a stack of cards (ColorOS, nowbar-1.mp4
 * at 28.7 s, measured at 60 fps): each card starts as a blurred copy at the capsule's size and
 * place, scales up and rises (top card first, each lower one 33 ms later), sharp by ~45 % and
 * settling with a slight overshoot by ~300 ms. The stack sits under the clock. Collapse is the
 * reverse with a quick start: the cards blur at once, shrink and fall into the capsule (~330 ms).
 * Tap outside collapses. The blur behind comes from LockLayer (stackT).
 */
@Composable
private fun Stack(c: IslandController) {
    val visible by remember { androidx.compose.runtime.derivedStateOf { LockScreen.stackT.floatValue > 0.001f || LockScreen.stackOpen.value } }
    // Cards whose activity ended while the stack shows: kept (at their old place) for their exit.
    val leaving = remember { androidx.compose.runtime.mutableStateMapOf<String, Pair<Int, BarItem>>() }
    val prev = remember { arrayOf<List<BarItem>>(emptyList()) }
    if (!visible) { prev[0] = emptyList(); if (leaving.isNotEmpty()) leaving.clear(); return }
    val now = LockScreen.stackItems()
    val ids = now.map { it.id }.toSet()
    prev[0].forEachIndexed { i, it -> if (it.id !in ids && it.id !in leaving) leaving[it.id] = i to it }
    ids.forEach { leaving.remove(it) }
    prev[0] = now
    val list = now.toMutableList().also { l -> leaving.values.sortedBy { it.first }.forEach { (i, it) -> l.add(i.coerceAtMost(l.size), it) } }
    if (list.isEmpty()) return
    val d = LocalDensity.current
    val sc = LockScreen.screenW.value / 1080f
    val bar = LockScreen.barRectState.value ?: LockScreen.barRectFor(sc)
    val cardW = 996f * sc
    val gap = 22f * sc
    val n = list.size
    Box(Modifier.fillMaxSize().strictTap(Unit) { LockScreen.collapseStack() }) {
        androidx.compose.ui.layout.Layout(content = {
            list.forEachIndexed { i, it ->
                androidx.compose.runtime.key(it.id) {
                    StackCard(it, i, n, bar, with(d) { cardW.toDp() }, c, gone = it.id in leaving, onGone = { leaving.remove(it.id) })
                }
            }
        }) { ms, cons ->
            val cw = cardW.roundToInt()
            val ps = ms.map { it.measure(androidx.compose.ui.unit.Constraints(minWidth = cw, maxWidth = cw)) }
            val total = ps.sumOf { it.height } + gap * (ps.size - 1)
            // Under the clock (ColorOS: the top card ~70 px below it); pushed up if it would reach the bar.
            val top = minOf(LockScreen.layer()?.clockBottom()?.plus(70f * sc) ?: (380f * sc), bar.top - 60f * sc - total)
                .coerceAtLeast(260f * sc)
            layout(cons.maxWidth, cons.maxHeight) {
                var y = top
                for (i in ps.indices) {
                    ps[i].place((cons.maxWidth - cw) / 2, y.roundToInt())
                    y += ps[i].height + gap
                }
            }
        }
    }
}

/** Card colours: the media's art colour, else a dark smoke; accents per kind like the island's cards. */
private fun cardWash(item: BarItem): Color = when {
    item is BarItem.Act && item.a.media?.palette != null -> Color(item.a.media!!.palette!!.container).copy(alpha = 0.78f)
    else -> Color(0xB8141B26)
}

private fun cardAccent(item: BarItem): Color? = when (item) {
    is BarItem.Act -> when (item.a.kind) {
        ActivityKind.MEDIA -> item.a.media?.palette?.accent?.let { Color(it) }
        ActivityKind.CALL -> Color(0xFF34C759)
        ActivityKind.FLASHLIGHT -> Color(0xFFFFB238)
        ActivityKind.HOTSPOT -> Color(0xFF2FD3C0)
        ActivityKind.SCREEN_RECORD -> Color(0xFFF2473A)
        ActivityKind.TIMER -> Color(0xFF3D8BFF)
        else -> null
    }
    else -> null
}

private fun expOut(p: Float, k: Float): Float = ((1f - kotlin.math.exp(-k * p)) / (1f - kotlin.math.exp(-k))).coerceIn(0f, 1f)

/** Collapse: quick start (the cards react at once), gentle landing in the capsule. */
private val STACK_CLOSE = android.view.animation.PathInterpolator(0.3f, 0.55f, 0.25f, 1f)

@Composable
private fun StackCard(item: BarItem, i: Int, n: Int, bar: android.graphics.RectF, width: Dp, c: IslandController,
                      gone: Boolean = false, onGone: () -> Unit = {}) {
    val pos = remember { FloatArray(4) }
    val placed = remember { BooleanArray(1) }
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    // FLIP: when another card comes or goes while the stack shows, slide to the new place (spring).
    val shift = remember { Animatable(0f) }
    // A card that arrives while the stack is already open springs in; a leaving one shrinks away.
    val life = remember { Animatable(if (LockScreen.stackT.floatValue >= 0.999f) 0f else 1f) }
    LaunchedEffect(gone) {
        if (gone) { life.animateTo(0f, androidx.compose.animation.core.tween(220)); onGone() }
        else life.animateTo(1f, spring(dampingRatio = 0.78f, stiffness = 420f))
    }
    val corner = 30.dp
    val wash = cardWash(item)
    val t = LockScreen.stackT
    val inTotal = LockScreen.STACK_IN_MS + (n - 1) * LockScreen.STACK_LAG_MS
    // This card's own clock (0..1): lower cards trail the top one by 33 ms.
    fun prog(): Float = ((t.floatValue * inTotal - i * LockScreen.STACK_LAG_MS) / LockScreen.STACK_IN_MS).coerceIn(0f, 1f)
    val reveal: () -> Float = { ((prog() - 0.08f) / 0.4f).coerceIn(0f, 1f) * life.value.coerceIn(0f, 1f) }
    Box(
        Modifier
            .onPlaced {
                val p = it.positionInRoot()
                val oldY = pos[1]
                pos[0] = p.x; pos[1] = p.y; pos[2] = it.size.width.toFloat(); pos[3] = it.size.height.toFloat()
                if (placed[0] && oldY != p.y && LockScreen.stackT.floatValue >= 0.999f) scope.launch {
                    shift.snapTo(shift.value + oldY - p.y)
                    shift.animateTo(0f, spring(dampingRatio = 0.8f, stiffness = 380f))
                }
                placed[0] = true
            }
            .graphicsLayer {
                val p = prog()
                // A close from the fully open stack has its own curve; an interrupted one just runs back.
                val closing = LockScreen.stackCleanClose.value
                // Motion: open = spring step (slight overshoot); close = quick start, soft landing.
                // Rise: ColorOS's top card covers 39 / 57 / 69 / 81 / 91 / 96 % of the way at 50 / 100 /
                // 150 / 200 / 250 / 283 ms (nowbar-1.mp4 28.8 s, 60 fps): a fast start that decelerates
                // over the whole ~300 ms, no visible overshoot. Normalised exponential, k = 3, 330 ms.
                val e = if (closing) 1f - STACK_CLOSE.getInterpolation(1f - p) else expOut(p, 3f)
                // Scale is full by ~150 ms, with the small springy settle.
                val es = if (closing) e else SpringCurve.open((p * 1.6f).coerceAtMost(1f))
                val w = pos[2].takeIf { it > 0f } ?: size.width
                val h = pos[3].takeIf { it > 0f } ?: size.height
                val s0 = (bar.width() / w).coerceIn(0.2f, 1f)
                val k = s0 + (1f - s0) * es
                transformOrigin = androidx.compose.ui.graphics.TransformOrigin.Center
                scaleX = k; scaleY = k
                // From the capsule's centre to the card's place.
                val dx = bar.centerX() - (pos[0] + w / 2f)
                val dy = bar.centerY() - (pos[1] + h / 2f)
                translationX = dx * (1f - e)
                translationY = dy * (1f - e) + shift.value
                // Blurred while small: sharp by ~45 % opening; blurs at once closing.
                // ColorOS collapse: fully blurred within ~2 frames, then shrinks / falls blurred.
                val blurK = if (closing) ((1f - p) / 0.12f).coerceIn(0f, 1f) else 1f - ((p - 0.05f) / 0.33f).coerceIn(0f, 1f)
                val blur = blurK * (if (closing) 32f else 26f) * density / 2.625f
                renderEffect = if (blur > 0.5f) androidx.compose.ui.graphics.BlurEffect(blur, blur, androidx.compose.ui.graphics.TileMode.Decal) else null
                // Closing: fades as it lands, cross-fading with the capsule that re-forms (LockScreen.stackLift).
                alpha = (if (closing) (p / 0.4f) else (p / 0.15f)).coerceIn(0f, 1f)
                val l = life.value
                if (l < 0.999f) {
                    val lk = 0.9f + 0.1f * l
                    scaleX *= lk; scaleY *= lk
                    alpha *= l.coerceIn(0f, 1f)
                    translationY += (1f - l) * 40f
                }
                clip = false
            }
            .clip(RoundedCornerShape(corner))
            .background(wash)
            .strictTap(item.id) { LockScreen.openFromStack(item) },
    ) {
        androidx.compose.runtime.CompositionLocalProvider(
            com.omnipixel.hypercapsule.LocalReveal provides reveal,
            com.omnipixel.hypercapsule.LocalCardAccent provides cardAccent(item),
        ) {
            when (item) {
                is BarItem.Act -> com.omnipixel.hypercapsule.ExpandedCard(item.a, c, width, 16.dp, oppo = true)
                is BarItem.Charge -> ChargeCard(item)
                is BarItem.Song -> SongCard(item)
                is BarItem.Ev -> Unit
            }
        }
    }
}

private fun lerpF(a: Float, b: Float, t: Float) = a + (b - a) * t

/** Charging in the stack: bolt, state, watts / time to full, level and a bar. */
@Composable
private fun ChargeCard(ch: BarItem.Charge) {
    val (state, line) = chargeLines(ch)
    val accent = if (ch.fast) BLUE else GREEN
    Column(Modifier.fillMaxWidth().padding(start = 20.dp, end = 20.dp, top = 16.dp, bottom = 18.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            CircleIcon(Icons.Rounded.Bolt, accent, if (ch.fast) Color(0xFF06243D) else Color(0xFF0B2A16), 40.dp, 24.dp)
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                BasicText(state, style = Expressive.text(androidx.compose.ui.unit.TextUnit(19f, androidx.compose.ui.unit.TextUnitType.Sp), FontWeight.SemiBold, Color.White), maxLines = 1)
                BasicText(line, style = Expressive.text(androidx.compose.ui.unit.TextUnit(15f, androidx.compose.ui.unit.TextUnitType.Sp), FontWeight.Normal, SUB), maxLines = 1)
            }
            BasicText("${ch.level}%", style = Expressive.text(androidx.compose.ui.unit.TextUnit(30f, androidx.compose.ui.unit.TextUnitType.Sp), FontWeight.Bold, Color.White, tabular = true))
        }
        Spacer(Modifier.size(12.dp))
        Box(Modifier.fillMaxWidth().height(8.dp).clip(RoundedCornerShape(50)).background(Color(0x24FFFFFF))) {
            Box(Modifier.fillMaxWidth(ch.level / 100f).fillMaxHeight().clip(RoundedCornerShape(50)).background(accent))
        }
    }
}
