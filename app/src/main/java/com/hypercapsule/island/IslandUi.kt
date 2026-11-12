package com.hypercapsule.island

import android.graphics.Rect
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.AnimatedVisibilityScope
import androidx.compose.animation.EnterExitState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.AnimationVector1D
import androidx.compose.animation.core.animateFloat
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.unit.IntOffset
import kotlin.math.PI
import kotlin.math.sin
import androidx.compose.animation.core.spring
import androidx.compose.ui.graphics.BlurEffect
import androidx.compose.ui.graphics.TileMode
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.FastOutLinearInEasing
import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Rect as GRect
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.hypercapsule.shared.IslandGeometry
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * The island. Geometry is anchored to the punch-hole: in compact/event states the camera
 * sits between the leading slot and the trailing content, and the pill grows to the right
 * of a fixed leading slot (so the hole never drifts). Expanded, it morphs into a centred
 * card. Size changes use AnimatedContent's SizeTransform with expressive springs, which
 * gives the Hyper Island "stretch" when content changes.
 */
@Composable
fun IslandRoot(c: IslandController) {
    val ctx = LocalContext.current
    val scheme = remember { Expressive.scheme(ctx) }
    CompositionLocalProvider(LocalScheme provides scheme) {
        IslandSurface(c)
    }
}

/** Pixel geometry shared by every state, derived from the cutout and calibration. */
private data class Geo(
    val holeW: Dp, val h: Dp, val top: Dp, val cx: Dp, val screenW: Dp,
    val cutoutBottom: Dp, val leadW: Dp, val cardW: Dp,
)

@OptIn(FlowPreview::class)
@Composable
private fun IslandSurface(c: IslandController) {
    val density = LocalDensity.current
    val cut: Rect = c.cutout ?: return
    val cfg = c.config
    if (c.screenWidth <= 0) return

    val geo = with(density) {
        val g = IslandGeometry.compute(cut, c.statusBarHeight, this.density, cfg)
        Geo(
            holeW = g.holeW.dp,
            h = g.h.dp,
            top = g.top.dp,
            cx = g.cx.dp,
            screenW = c.screenWidth.toDp(),
            cutoutBottom = g.cutoutBottom.dp,
            leadW = g.leadW.dp,
            cardW = c.screenWidth.toDp() - 24.dp,
        )
    }

    val display = c.display
    val isExpanded = display is Display.Expanded
    val isHidden = display is Display.Hidden

    // Where the pill's left edge goes so the hole stays over the camera.
    val targetX = when (display) {
        is Display.Expanded -> (geo.screenW - geo.cardW) / 2
        is Display.Hidden -> geo.cx - geo.holeW / 2
        else -> geo.cx - geo.holeW / 2 - geo.leadW
    }
    val x by animateFloatAsState(targetX.value, Expressive.bouncy(), label = "x")
    val corner by animateDpAsState(if (isExpanded) 36.dp else geo.h / 2, Expressive.bouncy(), label = "corner")
    val alpha by animateFloatAsState(if (isHidden) 0f else 1f, Expressive.effectsSlow(), label = "alpha")

    // Bounds change on every animation frame. Keep them out of Compose state (writing state
    // here would recompose the whole island each frame) and apply the touch region once the
    // island has settled, instead of relayouting the window every frame.
    val pillBounds = remember { MutableStateFlow<GRect?>(null) }
    val bubbleBounds = remember { MutableStateFlow<GRect?>(null) }
    LaunchedEffect(isHidden) {
        if (isHidden) { c.windowTouch(null); return@LaunchedEffect }
        combine(pillBounds, bubbleBounds) { p, b ->
            listOfNotNull(p, b)
                .map { Rect(it.left.toInt(), it.top.toInt(), it.right.roundToInt(), it.bottom.roundToInt()) }
                .reduceOrNull { a, r -> Rect(a).apply { union(r) } }
        }.debounce(TOUCH_SETTLE_MS).collect { c.windowTouch(it) }
    }

    // Width of the compact content at its *target* size (AnimatedContent measures the new
    // content at full size straight away), so the status bar makes room once, up front,
    // rather than being relaid out on every frame of the animation.
    var compactW by remember { mutableIntStateOf(0) }
    val hasSecondary = (display as? Display.Compact)?.secondary != null

    // Swapping the two running activities (tap on the bubble): detect Compact(a, b) -> Compact(b, a)
    // during composition so the real glyphs are hidden from the very first frame of the swap.
    val lastDisplay = remember { arrayOfNulls<Display>(1) }
    val swap = remember(display.key) {
        val p = lastDisplay[0] as? Display.Compact
        val n = display as? Display.Compact
        if (p != null && n != null && p.secondary != null &&
            p.secondary.id == n.activity.id && n.secondary?.id == p.activity.id
        ) Swap(fromMain = p.activity, fromBubble = p.secondary, oldWidthPx = compactW) else null
    }
    SideEffect { lastDisplay[0] = display }
    val swapProgress = remember(swap) { Animatable(0f) }
    var swapDone by remember { mutableStateOf<Swap?>(null) }
    val swapping = swap != null && swapDone !== swap
    LaunchedEffect(swap) {
        if (swap == null) return@LaunchedEffect
        swapProgress.animateTo(1f, spring(dampingRatio = 0.62f, stiffness = 360f))
        swapDone = swap
    }

    // Status bar gap: symmetric around the camera, wide enough for the wider side.
    LaunchedEffect(compactW, hasSecondary, display.key, isHidden, geo) {
        if (display is Display.Expanded) return@LaunchedEffect // keep last compact footprint
        if (isHidden || compactW <= 0) { c.reportFootprint(0); return@LaunchedEffect }
        with(density) {
            val holeW = geo.holeW.toPx()
            val lead = geo.leadW.toPx()
            val bubble = if (hasSecondary) (6.dp + geo.h).toPx() else 0f
            val right = compactW - lead - holeW + bubble
            val side = max(lead, right)
            c.reportFootprint((holeW + 2 * side + 8.dp.toPx()).roundToInt())
        }
    }

    // Ask for the display's top refresh rate while the island is morphing.
    LaunchedEffect(display.key) { c.windowRef.boostFrameRate(FRAME_RATE_BOOST_MS) }

    Layout(
        content = {
            Row(verticalAlignment = Alignment.Top) {
                Box(
                    Modifier
                        // Alpha and corner are read inside the layer block, so animating them
                        // only updates the layer, without recomposition.
                        .graphicsLayer {
                            this.alpha = alpha
                            shape = RoundedCornerShape(corner)
                            clip = true
                        }
                        .background(Expressive.Island)
                        .onGloballyPositioned { pillBounds.value = it.boundsInWindow() }
                        .pointerInput(Unit) {
                            detectTapGestures(
                                onPress = { c.windowRef.boostFrameRate(FRAME_RATE_BOOST_MS); c.onInteraction() },
                                onTap = { c.onTap() },
                                onLongPress = { c.onLongPress() },
                            )
                        }
                        .pointerInput(Unit) {
                            var total = 0f
                            detectVerticalDragGestures(
                                onDragStart = { total = 0f },
                                onDragEnd = {
                                    if (total < -24.dp.toPx()) c.onSwipe(up = true)
                                    else if (total > 24.dp.toPx()) c.onSwipe(up = false)
                                },
                            ) { change, dy -> total += dy; change.consume() }
                        },
                ) {
                    AnimatedContent(
                        targetState = display,
                        contentKey = { it.key },
                        transitionSpec = {
                            // Old content leaves quickly, new content arrives just after, so the
                            // two never overlap mid-morph; the container size does the stretching.
                            // Each side also blurs (see morphBlur below).
                            (fadeIn(tween(CONTENT_IN_MS, delayMillis = CONTENT_IN_DELAY_MS, easing = LinearOutSlowInEasing)) +
                                scaleIn(Expressive.bouncyFast(), initialScale = 0.86f)) togetherWith
                                (fadeOut(tween(CONTENT_OUT_MS, easing = FastOutLinearInEasing)) +
                                    scaleOut(tween(CONTENT_OUT_MS), targetScale = 0.94f)) using
                                SizeTransform(clip = true) { _, _ -> Expressive.bouncy() }
                        },
                        label = "island",
                    ) { d ->
                        Box(Modifier.morphBlur(this)) {
                        when (d) {
                            is Display.Hidden -> Spacer(Modifier.size(geo.holeW, geo.h))
                            is Display.Event -> CompactRow(d.event.leading, d.event.trailing, geo, hideLeading = false) {
                                if (d.key == display.key) compactW = it
                            }
                            is Display.Compact -> {
                                val a = c.liveById(d.activity.id) ?: d.activity
                                CompactRow(a.leading, a.trailing, geo, hideLeading = swapping) {
                                    if (d.key == display.key) compactW = it
                                }
                            }
                            is Display.Expanded -> {
                                val a = c.liveById(d.activity.id) ?: d.activity
                                ExpandedCard(
                                    a, c,
                                    width = geo.cardW,
                                    topPad = geo.cutoutBottom - geo.top + 12.dp,
                                )
                            }
                        }
                        }
                    }
                }

                val secondary = (display as? Display.Compact)?.secondary
                AnimatedVisibility(
                    visible = secondary != null,
                    enter = fadeIn(Expressive.effects()) + scaleIn(Expressive.bouncyFast(), initialScale = 0.4f),
                    exit = fadeOut(Expressive.effects()) + scaleOut(Expressive.effects(), targetScale = 0.4f),
                ) {
                    val blurScope = this
                    val s = secondary?.let { c.liveById(it.id) ?: it }
                    Box(
                        Modifier
                            .padding(start = 6.dp)
                            .size(geo.h)
                            .clip(CircleShape)
                            .background(Expressive.Island)
                            .onGloballyPositioned { bubbleBounds.value = it.boundsInWindow() }
                            .pointerInput(Unit) { detectTapGestures(onTap = { c.onSecondaryTap() }) },
                        contentAlignment = Alignment.Center,
                    ) {
                        // Swapping activities: the bubble's glyph blurs across too.
                        AnimatedContent(
                            targetState = s,
                            contentKey = { it?.id },
                            transitionSpec = {
                                (fadeIn(tween(CONTENT_IN_MS, delayMillis = CONTENT_IN_DELAY_MS)) +
                                    scaleIn(Expressive.bouncyFast(), initialScale = 0.6f)) togetherWith
                                    fadeOut(tween(CONTENT_OUT_MS))
                            },
                            label = "bubble",
                        ) { b ->
                            Box(Modifier.morphBlur(this).morphBlur(blurScope)) {
                                // Hidden while the swap overlay flies the glyphs across.
                                if (b != null && !swapping) GlyphView(b.leading, geo.h * 0.6f)
                            }
                        }
                    }
                }
                if (secondary == null) LaunchedEffect(Unit) { bubbleBounds.value = null }
            }
            // Drawn above (and outside the clip of) both the pill and the bubble.
            if (swapping && swap != null) {
                SwapOverlay(swap, swapProgress, geo, { compactW }, alpha, c)
            }
        },
    ) { measurables, constraints ->
        val p = measurables.first().measure(Constraints())
        val overlay = measurables.getOrNull(1)?.measure(Constraints.fixed(constraints.maxWidth, constraints.maxHeight))
        layout(constraints.maxWidth, constraints.maxHeight) {
            overlay?.place(0, 0, zIndex = 1f)
            p.place(x.dp.roundToPx(), geo.top.roundToPx())
        }
    }
}

/** Leading glyph | camera gap | trailing content. [onWidth] gets the row's width in px. */
@Composable
private fun CompactRow(
    leading: Glyph,
    trailing: Trailing,
    geo: Geo,
    hideLeading: Boolean,
    onWidth: (Int) -> Unit = {},
) {
    Row(
        Modifier.height(geo.h).onSizeChanged { onWidth(it.width) },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier.width(geo.leadW).fillMaxHeight().padding(start = geo.h * 0.3f),
            contentAlignment = Alignment.CenterStart,
        ) { if (!hideLeading) GlyphView(leading, geo.h * 0.62f) }
        Spacer(Modifier.width(geo.holeW))
        Box(
            Modifier.widthIn(min = geo.leadW).fillMaxHeight().padding(start = 2.dp, end = geo.h * 0.34f),
            contentAlignment = Alignment.CenterEnd,
        ) { TrailingView(trailing, geo.h) }
    }
}

private fun IslandController.windowTouch(r: Rect?) = windowRef.setTouchBounds(r)

/** A swap of the main activity and the bubble, captured when it starts. */
private class Swap(val fromMain: LiveActivity, val fromBubble: LiveActivity, val oldWidthPx: Int)

/**
 * Flies the two leading glyphs into each other's places along crossing arcs: the main one
 * out to the bubble, the bubble's one into the pill. They swell and blur slightly mid-flight.
 * Positions are window coordinates; [newWidthPx] is read every frame (it settles once the
 * new compact content has been measured), and the progress is only read in layout/draw.
 */
@Composable
private fun SwapOverlay(
    swap: Swap,
    progress: Animatable<Float, AnimationVector1D>,
    geo: Geo,
    newWidthPx: () -> Int,
    alpha: Float,
    c: IslandController,
) {
    val density = LocalDensity.current
    val pillX = geo.cx - geo.holeW / 2 - geo.leadW
    val mainSize = geo.h * 0.62f
    val bubbleSize = geo.h * 0.6f
    val centreY = geo.top + geo.h / 2
    val lead = Offset(with(density) { (pillX + geo.h * 0.3f + mainSize / 2).toPx() }, with(density) { centreY.toPx() })
    fun bubbleCentre(widthPx: Int) = with(density) {
        Offset(pillX.toPx() + widthPx + (6.dp + geo.h / 2).toPx(), centreY.toPx())
    }
    val arc = with(density) { 5.dp.toPx() }
    val blurMax = with(density) { 5.dp.toPx() }

    @Composable
    fun Flying(glyph: Glyph, size: Dp, from: () -> Offset, to: () -> Offset, arcSign: Float) {
        Box(
            Modifier
                .offset {
                    val t = progress.value
                    val a = from(); val b = to()
                    val bump = sin(PI * t.coerceIn(0f, 1f)).toFloat()
                    val half = size.toPx() / 2
                    IntOffset(
                        (a.x + (b.x - a.x) * t - half).roundToInt(),
                        (a.y + (b.y - a.y) * t - half + arcSign * arc * bump).roundToInt(),
                    )
                }
                .size(size)
                .graphicsLayer {
                    val bump = sin(PI * progress.value.coerceIn(0f, 1f)).toFloat()
                    this.alpha = alpha
                    scaleX = 1f + 0.18f * bump
                    scaleY = scaleX
                    val r = blurMax * bump
                    renderEffect = if (r > 0.5f) BlurEffect(r, r, TileMode.Decal) else null
                },
            contentAlignment = Alignment.Center,
        ) { GlyphView(glyph, size) }
    }

    Box(Modifier.fillMaxSize()) {
        val main = c.liveById(swap.fromMain.id) ?: swap.fromMain
        val bub = c.liveById(swap.fromBubble.id) ?: swap.fromBubble
        // Old main glyph: pill -> new bubble position (over the top).
        Flying(main.leading, bubbleSize, { lead }, { bubbleCentre(newWidthPx()) }, arcSign = -1f)
        // Old bubble glyph: old bubble position -> pill (underneath).
        Flying(bub.leading, mainSize, { bubbleCentre(swap.oldWidthPx) }, { lead }, arcSign = 1f)
    }
}

private const val TOUCH_SETTLE_MS = 48L
private const val FRAME_RATE_BOOST_MS = 1200L
private const val CONTENT_OUT_MS = 110
private const val CONTENT_IN_MS = 230
private const val CONTENT_IN_DELAY_MS = 60

/**
 * Blurs content while it enters or leaves (sharp when fully visible). The radius is read in
 * the layer block, so it animates without recomposition; no RenderEffect when sharp.
 */
@Composable
private fun Modifier.morphBlur(scope: AnimatedVisibilityScope): Modifier {
    val blur by scope.transition.animateFloat(
        transitionSpec = { spring(dampingRatio = 1f, stiffness = 420f) },
        label = "blur",
    ) { if (it == EnterExitState.Visible) 0f else Expressive.MORPH_BLUR_DP }
    return graphicsLayer {
        val r = blur.dp.toPx()
        renderEffect = if (r > 0.5f) BlurEffect(r, r, TileMode.Decal) else null
    }
}
