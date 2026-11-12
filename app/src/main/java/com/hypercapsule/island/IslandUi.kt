package com.hypercapsule.island

import android.graphics.Rect
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibilityScope
import androidx.compose.animation.EnterExitState
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.AnimationVector1D
import androidx.compose.animation.core.FastOutLinearInEasing
import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect as GRect
import androidx.compose.ui.graphics.BlurEffect
import androidx.compose.ui.graphics.TileMode
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import com.hypercapsule.shared.IslandGeometry
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import androidx.compose.animation.core.VectorConverter
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.input.pointer.util.VelocityTracker
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.sign
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * The island. Geometry is anchored to the punch-hole: in compact/event states the camera
 * sits between the leading slot and the trailing content, and the pill grows to the right
 * of a fixed leading slot (so the hole never drifts). Up to two more activities sit beside
 * it as bubbles. Expanded, it morphs into a centred card. Size changes use AnimatedContent's
 * SizeTransform with bouncy springs, and content blurs in and out.
 */
@Composable
fun IslandRoot(c: IslandController) {
    val ctx = LocalContext.current
    val scheme = remember { Expressive.scheme(ctx) }
    CompositionLocalProvider(
        LocalScheme provides scheme,
        LocalHaptics provides c::haptic,
        LocalSliderHaptic provides c::sliderTick,
    ) {
        IslandSurface(c)
    }
}

/** Pixel geometry shared by every state, derived from the camera hole and calibration. */
private data class Geo(
    val holeW: Dp, val h: Dp, val top: Dp, val cx: Dp, val screenW: Dp,
    val cutoutBottom: Dp, val leadW: Dp, val cardW: Dp,
) {
    /** Left edge of the compact pill (fixed, so the camera gap stays over the hole). */
    val pillLeft get() = cx - holeW / 2 - leadW
}

/** Space between the pill and each bubble. */
private val BUBBLE_GAP = 6.dp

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
    val bubbles = (display as? Display.Compact)?.bubbles.orEmpty()

    // Where the pill's left edge goes so the hole stays over the camera.
    val targetX = when (display) {
        is Display.Expanded -> (geo.screenW - geo.cardW) / 2
        is Display.Hidden -> geo.cx - geo.holeW / 2
        else -> geo.pillLeft
    }
    val x by animateFloatAsState(targetX.value, Expressive.bouncy(), label = "x")
    val corner by animateDpAsState(if (isExpanded) 36.dp else geo.h / 2, Expressive.bouncy(), label = "corner")
    val alphaState = animateFloatAsState(if (isHidden) 0f else 1f, Expressive.effectsSlow(), label = "alpha")
    val alpha by alphaState

    // Hide the whole window when there's nothing to draw (shade open, AOD, faded out), so it
    // isn't composited over the shade and SystemUI's main thread isn't animating it.
    val windowShown by remember {
        derivedStateOf { c.systemAllows && !(c.display is Display.Hidden && alphaState.value < 0.01f) }
    }
    LaunchedEffect(windowShown) { c.windowRef.setShown(windowShown) }

    // Bounds change on every animation frame. Keep them out of Compose state (writing state
    // here would recompose the whole island each frame) and apply the touch region once the
    // island has settled, instead of relayouting the window every frame.
    val pillBounds = remember { MutableStateFlow<GRect?>(null) }
    val bubbleBounds = remember { MutableStateFlow<Map<String, GRect>>(emptyMap()) }
    LaunchedEffect(isHidden) {
        if (isHidden) { c.windowTouch(null); return@LaunchedEffect }
        combine(pillBounds, bubbleBounds) { p, b ->
            (listOfNotNull(p) + b.values)
                .map { Rect(it.left.toInt(), it.top.toInt(), it.right.roundToInt(), it.bottom.roundToInt()) }
                .reduceOrNull { a, r -> Rect(a).apply { union(r) } }
        }.debounce(TOUCH_SETTLE_MS).collect { c.windowTouch(it) }
    }

    // Width of the compact content at its *target* size (AnimatedContent measures the new
    // content at full size straight away), so the status bar makes room once, up front,
    // rather than being relaid out on every frame of the animation.
    var compactW by remember { mutableIntStateOf(0) }

    // Reordering (a bubble swiped onto the pill): detect it during composition, so the real
    // pill and bubbles are hidden from the very first frame while the overlay moves them.
    val lastDisplay = remember { arrayOfNulls<Display>(1) }
    val releaseDx = remember { mutableMapOf<String, Float>() }
    val swap = remember(display.key) {
        detectSwap(lastDisplay[0], display, compactW, releaseDx.toMap()).also { releaseDx.clear() }
    }
    SideEffect { lastDisplay[0] = display }
    val swapProgress = remember(swap) { Animatable(0f) }
    var swapDone by remember { mutableStateOf<Swap?>(null) }
    val swapping = swap != null && swapDone !== swap
    LaunchedEffect(swap) {
        if (swap == null) return@LaunchedEffect
        swapProgress.animateTo(1f, spring(dampingRatio = 0.6f, stiffness = 340f))
        swapDone = swap
    }

    // Status bar gap: symmetric around the camera, wide enough for the wider side.
    LaunchedEffect(compactW, bubbles.size, display.key, isHidden, geo) {
        if (display is Display.Expanded) return@LaunchedEffect // keep last compact footprint
        if (isHidden || compactW <= 0) { c.reportFootprint(0); return@LaunchedEffect }
        with(density) {
            val holeW = geo.holeW.toPx()
            val lead = geo.leadW.toPx()
            val bubbleW = bubbles.size * (BUBBLE_GAP + geo.h).toPx()
            val right = compactW - lead - holeW + bubbleW
            val side = max(lead, right)
            c.reportFootprint((holeW + 2 * side + 8.dp.toPx()).roundToInt())
        }
    }

    // Ask for the display's top refresh rate while the island is morphing (not when it's
    // just being hidden, e.g. under the shade, where a relayout would cost a frame).
    LaunchedEffect(display.key) { if (!isHidden) c.windowRef.boostFrameRate(FRAME_RATE_BOOST_MS) }

    val scope = rememberCoroutineScope()
    val pull = remember { Animatable(Offset.Zero, Offset.VectorConverter) }

    // Nothing to draw while the system hides us: skip the whole tree (no animations or
    // blur running on SystemUI's main thread while the shade is being dragged).
    if (!c.systemAllows) return

    Layout(
        content = {
            Row(verticalAlignment = Alignment.Top) {
                Box(
                    Modifier
                        // Rubber-band stretch while dragging the pill (like the iPhone island):
                        // it stretches towards the finger, anchored on the far side, and
                        // springs back with a bounce on release.
                        .graphicsLayer {
                            val p = pull.value
                            if (p != Offset.Zero && size.width > 0f) {
                                transformOrigin = TransformOrigin(if (p.x >= 0f) 0f else 1f, if (p.y >= 0f) 0f else 1f)
                                scaleX = 1f + abs(p.x) / size.width
                                scaleY = 1f + abs(p.y) / size.height * 0.5f
                            }
                        }
                        // Alpha and corner are read inside the layer block, so animating them
                        // only updates the layer, without recomposition.
                        .graphicsLayer {
                            this.alpha = if (swapping) 0f else alpha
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
                            var total = Offset.Zero
                            val limitX = PULL_LIMIT_X.toPx()
                            val limitY = PULL_LIMIT_Y.toPx()
                            fun release() {
                                scope.launch { pull.animateTo(Offset.Zero, spring(dampingRatio = 0.42f, stiffness = 520f)) }
                            }
                            detectDragGestures(
                                onDragStart = { total = Offset.Zero },
                                onDragEnd = {
                                    // Mostly-vertical swipes still collapse (up) / expand (down).
                                    if (abs(total.y) > abs(total.x)) {
                                        if (total.y < -24.dp.toPx()) c.onSwipe(up = true)
                                        else if (total.y > 24.dp.toPx()) c.onSwipe(up = false)
                                    }
                                    release()
                                },
                                onDragCancel = { release() },
                            ) { change, d ->
                                change.consume()
                                total += d
                                scope.launch { pull.snapTo(Offset(rubber(total.x, limitX), rubber(total.y, limitY))) }
                            }
                        },
                ) {
                    AnimatedContent(
                        targetState = display,
                        contentKey = { it.key },
                        transitionSpec = {
                            if (isReorder(initialState, targetState)) {
                                // The swap overlay does the motion; the pill underneath just
                                // takes its new size and content immediately.
                                EnterTransition.None togetherWith ExitTransition.None using
                                    SizeTransform(clip = true) { _, _ -> snap() }
                            } else {
                                // Old content leaves quickly, new content arrives just after
                                // (each also blurring, see morphBlur); the container stretches.
                                (fadeIn(tween(CONTENT_IN_MS, delayMillis = CONTENT_IN_DELAY_MS, easing = LinearOutSlowInEasing)) +
                                    scaleIn(Expressive.bouncyFast(), initialScale = 0.86f)) togetherWith
                                    (fadeOut(tween(CONTENT_OUT_MS, easing = FastOutLinearInEasing)) +
                                        scaleOut(tween(CONTENT_OUT_MS), targetScale = 0.94f)) using
                                    SizeTransform(clip = true) { _, _ -> Expressive.bouncy() }
                            }
                        },
                        label = "island",
                    ) { d ->
                        Box(if (swapping) Modifier else Modifier.morphBlur(this)) {
                            when (d) {
                                is Display.Hidden -> Spacer(Modifier.size(geo.holeW, geo.h))
                                is Display.Event -> CompactRow(d.event.leading, d.event.trailing, geo) {
                                    if (d.key == display.key) compactW = it
                                }
                                is Display.Compact -> {
                                    val a = c.liveById(d.activity.id) ?: d.activity
                                    CompactRow(a.leading, a.trailing, geo) {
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

                bubbles.forEach { b ->
                    key(b.id) {
                        Bubble(
                            a = c.liveById(b.id) ?: b,
                            geo = geo,
                            hidden = swapping,
                            appearInstantly = swapping,
                            alpha = { alpha },
                            c = c,
                            onBounds = { r -> bubbleBounds.update { it + (b.id to r) } },
                            onGone = { bubbleBounds.update { it - b.id } },
                            onSwipedOnto = { dx -> releaseDx[b.id] = dx },
                        )
                    }
                }
            }
            // Drawn above (and outside the clips of) the pill and the bubbles.
            if (swapping && swap != null) {
                SwapOverlay(swap, swapProgress, geo, { compactW }, { alpha }, c)
            }
        },
    ) { measurables, constraints ->
        val p = measurables.first().measure(Constraints())
        val overlay = measurables.getOrNull(1)?.measure(Constraints.fixed(constraints.maxWidth, constraints.maxHeight))
        layout(constraints.maxWidth, constraints.maxHeight) {
            p.place(x.dp.roundToPx(), geo.top.roundToPx())
            overlay?.place(0, 0, zIndex = 1f)
        }
    }
}

/** Leading glyph | camera gap | trailing content. [onWidth] gets the row's width in px. */
@Composable
private fun CompactRow(leading: Glyph, trailing: Trailing, geo: Geo, onWidth: (Int) -> Unit = {}) {
    Row(
        Modifier.height(geo.h).onSizeChanged { onWidth(it.width) },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier.width(geo.leadW).fillMaxHeight().padding(start = geo.h * IslandGeometry.LEAD_PAD),
            contentAlignment = Alignment.CenterStart,
        ) { GlyphView(leading, geo.h * IslandGeometry.GLYPH) }
        Spacer(Modifier.width(geo.holeW))
        TrailingSlot(trailing, geo)
    }
}

@Composable
private fun TrailingSlot(trailing: Trailing, geo: Geo, modifier: Modifier = Modifier) {
    Box(
        modifier.widthIn(min = geo.leadW).fillMaxHeight()
            .padding(start = 2.dp, end = geo.h * IslandGeometry.TRAIL_PAD),
        contentAlignment = Alignment.CenterEnd,
    ) { TrailingView(trailing, geo.h) }
}

/**
 * A secondary activity beside the pill. Tap to expand it; drag it left onto the pill to make
 * it the main activity (a tick marks the point where letting go will swap).
 */
@Composable
private fun Bubble(
    a: LiveActivity,
    geo: Geo,
    hidden: Boolean,
    appearInstantly: Boolean,
    alpha: () -> Float,
    c: IslandController,
    onBounds: (GRect) -> Unit,
    onGone: () -> Unit,
    onSwipedOnto: (Float) -> Unit,
) {
    val haptics = LocalHaptics.current
    val scope = rememberCoroutineScope()
    val dx = remember { Animatable(0f) }
    val dy = remember { Animatable(0f) }
    val appear = remember { Animatable(if (appearInstantly) 1f else 0f) }
    LaunchedEffect(Unit) { appear.animateTo(1f, Expressive.bouncyFast()) }
    DisposableEffect(Unit) { onDispose(onGone) }

    Box(
        Modifier
            .padding(start = BUBBLE_GAP)
            .size(geo.h)
            // Gestures sit outside the moving layer, so finger positions (and fling velocity)
            // are measured in steady coordinates while the bubble follows the finger.
            .pointerInput(a.id) { detectTapGestures(onTap = { c.onBubbleTap(a.id) }) }
            .pointerInput(a.id) {
                val threshold = (geo.h * SWAP_DISTANCE).toPx()
                val flingVelocity = SWAP_FLING.toPx()
                val velocity = VelocityTracker()
                var armed = false
                fun springBack() = scope.launch {
                    launch { dx.animateTo(0f, Expressive.bouncyFast()) }
                    dy.animateTo(0f, Expressive.bouncyFast())
                }
                // Any direction: thumbs naturally drag down-and-left. Only x decides the swap.
                detectDragGestures(
                    onDragStart = { armed = false; velocity.resetTracking() },
                    onDragEnd = {
                        val vx = velocity.calculateVelocity().x
                        val flung = vx < -flingVelocity && dx.value < -threshold * 0.25f
                        if (dx.value < -threshold || flung) {
                            if (!armed) haptics(Haptic.Tick)
                            onSwipedOnto(dx.value)
                            c.onBubbleSwipe(a.id)
                            // Normally this bubble leaves composition as it becomes the main
                            // activity; spring back in case the swap didn't happen.
                            scope.launch { delay(600); springBack() }
                        } else springBack()
                    },
                    onDragCancel = { springBack() },
                ) { change, d ->
                    change.consume()
                    velocity.addPosition(change.uptimeMillis, change.position)
                    // Free to the left (towards the pill), rubber-banded elsewhere.
                    val nextX = dx.value + if (dx.value + d.x > 0f) d.x * 0.3f else d.x
                    val nextY = dy.value + d.y * 0.25f
                    scope.launch { dx.snapTo(nextX); dy.snapTo(rubber(nextY, (geo.h * 0.4f).toPx())) }
                    val past = nextX < -threshold
                    if (past != armed) { armed = past; if (past) haptics(Haptic.Tick) }
                }
            }
            .graphicsLayer {
                translationX = dx.value
                translationY = dy.value
                val s = 0.4f + 0.6f * appear.value
                scaleX = s; scaleY = s
                this.alpha = if (hidden) 0f else alpha() * appear.value.coerceIn(0f, 1f)
                shape = CircleShape
                clip = true
            }
            .background(Expressive.Island)
            .onGloballyPositioned { onBounds(it.boundsInWindow()) },
        contentAlignment = Alignment.Center,
    ) { GlyphView(a.leading, geo.h * BUBBLE_GLYPH) }
}

/** A reorder of the compact activities, captured when it starts. */
private class Swap(
    /** Previous order: index 0 = pill, then bubbles. */
    val old: List<LiveActivity>,
    /** New order of the same activities (ids). */
    val new: List<String>,
    val oldWidthPx: Int,
    /** Where a dragged bubble was released (px, relative to its slot). */
    val dragDx: Map<String, Float>,
)

private fun ids(d: Display.Compact) = listOf(d.activity.id) + d.bubbles.map { it.id }

/** Same activities, different main one: a swap, not new content. */
private fun isReorder(from: Display, to: Display): Boolean {
    if (from !is Display.Compact || to !is Display.Compact) return false
    if (from.activity.id == to.activity.id) return false
    return ids(from).toSet() == ids(to).toSet()
}

private fun detectSwap(prev: Display?, now: Display, oldWidthPx: Int, dragDx: Map<String, Float>): Swap? {
    if (prev == null || !isReorder(prev, now) || oldWidthPx <= 0) return null
    prev as Display.Compact; now as Display.Compact
    return Swap(listOf(prev.activity) + prev.bubbles, ids(now), oldWidthPx, dragDx)
}

/** Slot geometry in window px: index 0 is the pill, 1.. are bubbles. */
private class Slots(geo: Geo, d: Density) {
    private val pillLeft = with(d) { geo.pillLeft.toPx() }
    private val h = with(d) { geo.h.toPx() }
    private val gap = with(d) { BUBBLE_GAP.toPx() }
    private val leadPad = h * IslandGeometry.LEAD_PAD
    val top = with(d) { geo.top.toPx() }
    val height = h

    fun left(index: Int, pillW: Float) =
        if (index == 0) pillLeft else pillLeft + pillW + gap + (index - 1) * (h + gap)

    fun width(index: Int, pillW: Float) = if (index == 0) pillW else h

    /** Centre x of the activity's glyph in that slot. */
    fun glyphX(index: Int, pillW: Float) =
        if (index == 0) pillLeft + leadPad + h * IslandGeometry.GLYPH / 2 else left(index, pillW) + h / 2

    fun glyphSize(index: Int) = h * if (index == 0) IslandGeometry.GLYPH else BUBBLE_GLYPH
}

/**
 * Moves every activity's black shape and glyph from its old slot to its new one: the pill
 * shrinks into a bubble while the swiped bubble stretches into the pill, merging as they
 * cross. The leaving main fades its trailing content out early, the new main fades its in
 * late. Progress is only read in layout/draw, so nothing recomposes per frame.
 */
@Composable
private fun SwapOverlay(
    swap: Swap,
    progress: Animatable<Float, AnimationVector1D>,
    geo: Geo,
    newWidthPx: () -> Int,
    alpha: () -> Float,
    c: IslandController,
) {
    val density = LocalDensity.current
    val slots = remember(geo, density) { Slots(geo, density) }
    val heightPx = slots.height.roundToInt()
    val blurMax = with(density) { 4.dp.toPx() }

    Box(Modifier.fillMaxSize()) {
        // Draw the one becoming main last, so it's on top as they cross.
        val order = swap.old.sortedBy { if (swap.new.indexOf(it.id) == 0) 1 else 0 }
        order.forEach { act ->
            val from = swap.old.indexOf(act)
            val to = swap.new.indexOf(act.id).coerceAtLeast(0)
            val dx0 = swap.dragDx[act.id] ?: 0f
            val live = c.liveById(act.id) ?: act
            fun t() = progress.value
            fun oldW() = swap.oldWidthPx.toFloat()
            fun newW() = newWidthPx().toFloat().takeIf { it > 0f } ?: oldW()
            fun lerp(a: Float, b: Float) = a + (b - a) * t()
            fun shapeLeft() = lerp(slots.left(from, oldW()) + dx0, slots.left(to, newW()))
            fun shapeWidth() = lerp(slots.width(from, oldW()), slots.width(to, newW())).coerceAtLeast(slots.height)

            Box(
                Modifier
                    .offset { IntOffset(shapeLeft().roundToInt(), slots.top.roundToInt()) }
                    .layout { m, _ ->
                        val w = shapeWidth().roundToInt()
                        val p = m.measure(Constraints.fixed(w, heightPx))
                        layout(w, heightPx) { p.place(0, 0) }
                    }
                    .graphicsLayer {
                        this.alpha = alpha()
                        // A little liquid squash mid-flight.
                        val bump = sin(PI * t().coerceIn(0f, 1f)).toFloat()
                        scaleY = 1f - 0.06f * bump
                        shape = CircleShape
                        clip = true
                    }
                    .background(Expressive.Island),
            ) {
                // Glyph travelling from its old place to its new one, inside the moving shape.
                val gFrom = slots.glyphX(from, oldW()) + dx0
                Box(
                    Modifier
                        .layout { m, _ ->
                            val size = lerp(slots.glyphSize(from), slots.glyphSize(to)).roundToInt()
                            val p = m.measure(Constraints.fixed(size, size))
                            layout(size, size) {
                                val gx = lerp(gFrom, slots.glyphX(to, newW())) - shapeLeft() - size / 2f
                                p.place(gx.roundToInt(), (heightPx - size) / 2)
                            }
                        }
                        .graphicsLayer {
                            val bump = sin(PI * t().coerceIn(0f, 1f)).toFloat()
                            val r = blurMax * bump
                            renderEffect = if (r > 0.5f) BlurEffect(r, r, TileMode.Decal) else null
                        },
                    contentAlignment = Alignment.Center,
                ) { GlyphView(live.leading, geo.h * IslandGeometry.GLYPH) }

                // Trailing content: fades out early when leaving the pill, in late when arriving.
                if (from == 0 || to == 0) {
                    TrailingSlot(
                        live.trailing, geo,
                        Modifier.align(Alignment.CenterEnd).graphicsLayer {
                            this.alpha = if (to == 0) ((t() - 0.55f) / 0.45f).coerceIn(0f, 1f)
                            else (1f - t() / 0.3f).coerceIn(0f, 1f)
                        },
                    )
                }
            }
        }
    }
}

private fun IslandController.windowTouch(r: Rect?) = windowRef.setTouchBounds(r)

private const val BUBBLE_GLYPH = 0.6f
/** Drag a bubble this far left (× pill height) to swap it in. */
private const val SWAP_DISTANCE = 0.5f
/** …or flick it left at least this fast (per second). */
private val SWAP_FLING = 500.dp
private val PULL_LIMIT_X = 18.dp
private val PULL_LIMIT_Y = 10.dp

/** Rubber band: follows the finger at first, then resists, never passing [limit]. */
private fun rubber(d: Float, limit: Float): Float =
    if (limit <= 0f) 0f else sign(d) * limit * (1f - exp(-abs(d) / (limit * 2.5f)))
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
