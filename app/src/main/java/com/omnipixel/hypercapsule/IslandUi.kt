package com.omnipixel.hypercapsule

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
import androidx.compose.animation.core.FastOutSlowInEasing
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
import androidx.compose.ui.layout.Placeable
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.layoutId
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import com.omnipixel.shared.IslandGeometry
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
 * sits between the leading glyph and the trailing content, and the pill is always centred on
 * the camera, growing equally on both sides. Up to two more activities sit beside it as
 * bubbles. Expanded, it morphs into a centred card. Size changes use AnimatedContent's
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
        // Both styles share the controller and sources; switching is live.
        if (c.config.oppo) OppoSurface(c) else IslandSurface(c)
    }
}

/** Pixel geometry shared by every state, derived from the camera hole and calibration. */
private data class Geo(
    val holeW: Dp, val h: Dp, val top: Dp, val cx: Dp, val screenW: Dp,
    val cutoutBottom: Dp, val leadW: Dp, val cardW: Dp,
    /** The camera hole itself: diameter and centre (no calibration offsets). */
    val hole: Dp, val holeCx: Dp, val holeCy: Dp,
) {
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
            hole = g.hole.dp,
            holeCx = g.holeCx.dp,
            holeCy = g.holeCy.dp,
        )
    }

    // While the system hides the island (shade, AOD, lock screen), keep drawing what was last
    // shown so it can shrink away into the camera, instead of morphing its content to hidden.
    val allowed = c.systemAllows
    val lastShown = remember { arrayOfNulls<Display>(1) }
    val liveDisplay = c.display
    if (allowed) lastShown[0] = liveDisplay
    // While tucking into the camera (you opened the app it belongs to), keep drawing what was
    // showing until it's gone.
    var tucking by remember { mutableStateOf(false) }
    val lastVisible = remember { arrayOfNulls<Display>(1) }
    if (allowed && !tucking && liveDisplay !is Display.Hidden) lastVisible[0] = liveDisplay
    val display = when {
        !allowed -> lastShown[0] ?: Display.Hidden
        tucking -> lastVisible[0] ?: liveDisplay
        else -> liveDisplay
    }
    val isExpanded = display is Display.Expanded
    val isHidden = display is Display.Hidden
    val bubbles = bubblesOf(display)

    // Where the pill's centre goes: on the camera, or mid-screen for the expanded card. The
    // pill is placed around it at whatever width it currently has, so it stays symmetric.
    val targetCx = if (display is Display.Expanded) geo.screenW / 2 else geo.cx
    val centreX by animateFloatAsState(targetCx.value, Expressive.bouncy(), label = "centreX")
    val corner by animateDpAsState(if (isExpanded) 36.dp else geo.h / 2, Expressive.bouncy(), label = "corner")
    val alphaState = animateFloatAsState(if (isHidden) 0f else 1f, Expressive.effectsSlow(), label = "alpha")
    val glowState = animateFloatAsState(if (isExpanded) 1f else 0f, Expressive.effectsSlow(), label = "glow")
    val alpha by alphaState

    // Hide the whole window when there's nothing to draw (shade open, AOD, faded out), so it
    // isn't composited over the shade and SystemUI's main thread isn't animating it.
    // 0 = in place, 1 = tucked into the camera. Quick and layer-only on the way out (the shade
    // is animating on the same thread); springs back out with a little overshoot.
    val away = remember { Animatable(if (allowed) 0f else 1f) }
    LaunchedEffect(allowed) {
        if (allowed) away.animateTo(0f, spring(dampingRatio = 0.55f, stiffness = 380f))
        else away.animateTo(1f, tween(HIDE_MS, easing = FastOutLinearInEasing))
    }
    // Leaving an app whose activity is in the island (e.g. swiping home from the music app,
    // which shrinks into the camera): the island pops back out of the camera with a bounce.
    // It's solid black from the first frame (like the camera hole it grows out of) rather than
    // fading in, so the app's window going in and the island coming out read as one motion.
    // Opening the app an activity belongs to: the island shrinks back into the camera (the
    // reverse of coming out), instead of just fading. Only when nothing else is left to show.
    val tuck = c.tuckSeq
    LaunchedEffect(tuck) {
        if (tuck == 0 || !c.systemAllows || c.display !is Display.Hidden || lastVisible[0] == null) return@LaunchedEffect
        tucking = true
        try {
            away.animateTo(1f, tween(TUCK_MS, easing = FastOutSlowInEasing))
        } finally { tucking = false }
    }
    // Something to show again after tucking away: come back out of the camera. (Before the
    // emerge effect below, so that one wins when both start together.)
    LaunchedEffect(isHidden, tucking) {
        if (!isHidden && !tucking && c.systemAllows && away.value > 0f) {
            away.animateTo(0f, spring(dampingRatio = 0.5f, stiffness = 340f))
        }
    }

    val emerge = c.emergeSeq
    var emerging by remember { mutableStateOf(false) }
    LaunchedEffect(emerge) {
        if (emerge == 0 || !c.systemAllows) return@LaunchedEffect
        emerging = true
        try {
            away.snapTo(1f)
            away.animateTo(0f, spring(dampingRatio = 0.5f, stiffness = 340f))
        } finally { emerging = false }
    }
        val windowShown by remember {
        derivedStateOf {
            (c.systemAllows || away.value < 0.999f) &&
                !(c.systemAllows && c.display is Display.Hidden && alphaState.value < 0.01f)
        }
    }
    LaunchedEffect(windowShown) { c.windowRef.setShown(windowShown) }

    // Size of the compact content / expanded card at their *target* size (AnimatedContent
    // measures the new content at full size straight away). The status bar room and the
    // touchable region are set from these once, up front, not from animated bounds.
    var compactW by remember { mutableIntStateOf(0) }
    var expandedH by remember { mutableIntStateOf(0) }

    // Touchable region = where the island is going to be, applied the moment it starts
    // animating. (Waiting for the bouncy spring to settle left most of the expanded card
    // tap-through for the better part of a second.)
    LaunchedEffect(display.key, compactW, expandedH, bubbles.size, geo, isHidden) {
        if (isHidden) { c.windowTouch(null); return@LaunchedEffect }
        with(density) {
            val top = geo.top.toPx().roundToInt()
            val r: Rect = when (display) {
                is Display.Expanded -> {
                    if (expandedH <= 0) return@LaunchedEffect
                    val left = ((geo.screenW - geo.cardW) / 2).toPx().roundToInt()
                    // Make sure the window is tall enough that no part of the card is cut off.
                    c.windowRef.ensureHeight(top + expandedH + 16.dp.toPx().roundToInt())
                    Rect(left, top, left + geo.cardW.toPx().roundToInt(), top + expandedH)
                }
                else -> {
                    if (compactW <= 0) return@LaunchedEffect
                    val h = geo.h.toPx().roundToInt()
                    val bubble = (BUBBLE_GAP + geo.h).toPx().roundToInt()
                    val touchH = (geo.h + BUBBLE_TOUCH_EXTRA).toPx().roundToInt()
                    val pillLeft = (geo.cx.toPx() - compactW / 2f).roundToInt()
                    Rect(
                        pillLeft - if (bubbles.size >= 2) bubble else 0,
                        top,
                        pillLeft + compactW + if (bubbles.isNotEmpty()) bubble else 0,
                        top + if (bubbles.isNotEmpty()) touchH else h,
                    )
                }
            }
            c.windowTouch(r)
        }
    }

    // Rearranging (a bubble swiped onto the pill, or activities stepping aside for a pop-up and
    // back again): detect it during composition, so the real
    // pill and bubbles are hidden from the very first frame while the overlay moves them.
    val lastDisplay = remember { arrayOfNulls<Display>(1) }
    val releaseDx = remember { mutableMapOf<String, Float>() }
    val swap = remember(display.key, bubbles.joinToString { it.id }) {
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

    // Status bar gap around the camera (wider on whichever side has a bubble).
    LaunchedEffect(compactW, bubbles.size, display.key, isHidden, geo) {
        if (display is Display.Expanded) return@LaunchedEffect // keep last compact footprint
        if (isHidden || compactW <= 0) { c.reportFootprint(0, 0); return@LaunchedEffect }
        with(density) {
            // Reach either side of the camera's centre; the status bar makes room per side, so
            // a bubble on the right doesn't squeeze the clock and icons on the left.
            val half = compactW / 2f
            val bubbleW = (BUBBLE_GAP + geo.h).toPx()
            val margin = 4.dp.toPx()
            val left = half + (if (bubbles.size >= 2) bubbleW else 0f) + margin
            val right = half + (if (bubbles.isNotEmpty()) bubbleW else 0f) + margin
            c.reportFootprint(left.roundToInt(), right.roundToInt())
        }
    }

    // Ask for the display's top refresh rate while the island is morphing (not when it's
    // just being hidden, e.g. under the shade, where a relayout would cost a frame).
    LaunchedEffect(display.key) { if (!isHidden) c.windowRef.boostFrameRate(FRAME_RATE_BOOST_MS) }

    val scope = rememberCoroutineScope()
    val pull = remember { Animatable(Offset.Zero, Offset.VectorConverter) }

    // Nothing to draw while the system hides us: skip the whole tree (no animations or
    // blur running on SystemUI's main thread while the shade is being dragged).
    if (!(allowed || away.value < 0.999f)) return

    Layout(
        content = {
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
                        this.alpha = if (swapping) 0f else if (emerging || tucking) 1f else alpha
                        shape = RoundedCornerShape(corner)
                        clip = true
                    }
                    .background(Expressive.Island)
                    .monetGlow(geo.cutoutBottom - geo.top + 12.dp) { glowState.value }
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
                    // The bounce may overshoot past the target size, but never shrink the
                    // island below what covers the camera.
                    modifier = Modifier.coverCamera(geo),
                    targetState = display,
                    contentKey = { it.key },
                    // Centred, so the camera gap stays on the camera while the size springs.
                    contentAlignment = Alignment.TopCenter,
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
                            is Display.Hidden, is Display.Stack -> Spacer(Modifier.size(geo.holeW, geo.h))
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
                                Box(Modifier.onSizeChanged { if (d.key == display.key) expandedH = it.height }) {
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
            }

            // First extra activity on the right of the pill…
            bubbles.getOrNull(0)?.let { b ->
                key(b.id) {
                    Box(Modifier.layoutId(ID_RIGHT)) {
                        Bubble(
                            a = c.liveById(b.id) ?: b,
                            geo = geo,
                            side = 1,
                            hidden = swapping,
                            appearInstantly = swapping,
                            alpha = { alpha },
                            c = c,
                            onSwipedOnto = { dx -> releaseDx[b.id] = dx },
                        )
                    }
                }
            }
            // …and the second on its left .
            bubbles.getOrNull(1)?.let { b ->
                key(b.id) {
                    Box(Modifier.layoutId(ID_LEFT)) {
                        Bubble(
                            a = c.liveById(b.id) ?: b,
                            geo = geo,
                            side = -1,
                            hidden = swapping,
                            appearInstantly = swapping,
                            alpha = { alpha },
                            c = c,
                            onSwipedOnto = { dx -> releaseDx[b.id] = dx },
                        )
                    }
                }
            }
            // Drawn above (and outside the clips of) the pill and the bubbles.
            if (swapping && swap != null) {
                Box(Modifier.layoutId(ID_OVERLAY)) {
                    SwapOverlay(swap, swapProgress, geo, { compactW }, { alpha }, c)
                }
            }
        },
    ) { measurables, constraints ->
        val p = measurables.first().measure(Constraints())
        val right = measurables.firstOrNull { it.layoutId == ID_RIGHT }?.measure(Constraints())
        val left = measurables.firstOrNull { it.layoutId == ID_LEFT }?.measure(Constraints())
        val overlay = measurables.firstOrNull { it.layoutId == ID_OVERLAY }
            ?.measure(Constraints.fixed(constraints.maxWidth, constraints.maxHeight))
        val holeX = geo.holeCx.toPx()
        val holeY = geo.holeCy.toPx()
        val holeD = geo.hole.toPx()
        // Shrink a piece into the camera hole as `away` goes 0 -> 1 (layer-only, read at draw).
        fun Placeable.PlacementScope.placeTucked(pl: Placeable, px: Int, py: Int, z: Float = 0f) =
            pl.placeWithLayer(px, py, zIndex = z) {
                val a = away.value
                if (a != 0f && pl.width > 0 && pl.height > 0) {
                    transformOrigin = TransformOrigin((holeX - px) / pl.width, (holeY - py) / pl.height)
                    scaleX = 1f + (holeD / pl.width - 1f) * a
                    scaleY = 1f + (holeD / pl.height - 1f) * a
                    // Solid black going into / coming out of the camera; faded under the shade.
                    if (!emerging && !tucking) this.alpha = (1f - a * a).coerceIn(0f, 1f)
                    else if (tucking && a > 0.9f) this.alpha = (1f - a) * 10f
                }
            }
        layout(constraints.maxWidth, constraints.maxHeight) {
            val px = (centreX.dp.toPx() - p.width / 2f).roundToInt()
            val top = geo.top.roundToPx()
            val gap = BUBBLE_GAP.roundToPx()
            placeTucked(p, px, top)
            right?.let { placeTucked(it, px + p.width + gap, top) }
            left?.let { placeTucked(it, px - gap - geo.h.roundToPx(), top) }
            overlay?.place(0, 0, zIndex = 1f)
        }
    }
}

/**
 * Leading glyph | camera gap | trailing content, with both sides the same width (that of the
 * wider side), so the camera is always in the middle. [onWidth] gets the row's width in px.
 */
@Composable
private fun CompactRow(leading: Glyph, trailing: Trailing, geo: Geo, onWidth: (Int) -> Unit = {}) {
    Layout(
        content = {
            Box(
                Modifier.fillMaxHeight().padding(start = geo.h * IslandGeometry.LEAD_PAD),
                contentAlignment = Alignment.CenterStart,
            ) { GlyphView(leading, geo.h * IslandGeometry.GLYPH) }
            TrailingSlot(trailing, geo)
        },
        modifier = Modifier.height(geo.h).onSizeChanged { onWidth(it.width) },
    ) { (lead, trail), constraints ->
        val h = geo.h.roundToPx()
        val t = trail.measure(Constraints(minHeight = h, maxHeight = h))
        val side = max(t.width, geo.leadW.roundToPx())
        val l = lead.measure(Constraints.fixed(side, h))
        val gap = geo.holeW.roundToPx()
        layout(side * 2 + gap, h) {
            l.place(0, 0)
            t.place(side * 2 + gap - t.width, 0)
        }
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
    /** Which side of the pill it sits on: +1 right, -1 left. It's dragged the other way. */
    side: Int,
    hidden: Boolean,
    appearInstantly: Boolean,
    alpha: () -> Float,
    c: IslandController,
    onSwipedOnto: (Float) -> Unit,
) {
    val haptics = LocalHaptics.current
    val scope = rememberCoroutineScope()
    val dx = remember { Animatable(0f) }
    val dy = remember { Animatable(0f) }
    val appear = remember { Animatable(if (appearInstantly) 1f else 0f) }
    LaunchedEffect(Unit) { appear.animateTo(1f, Expressive.bouncyFast()) }
    val towards = -side.toFloat() // direction of the pill along x

    // The touch target is taller than the bubble (it extends below it), since thumbs land low.
    Box(
        Modifier
            .size(geo.h, geo.h + BUBBLE_TOUCH_EXTRA)
            // Gestures sit outside the moving layer, so finger positions (and fling velocity)
            // are measured in steady coordinates while the bubble follows the finger.
            .pointerInput(a.id) { detectTapGestures(onTap = { c.onBubbleTap(a.id) }) }
            .pointerInput(a.id, side) {
                val threshold = SWAP_SWIPE.toPx()
                val flingVelocity = SWAP_FLING.toPx()
                val velocity = VelocityTracker()
                // Raw finger travel, accumulated here: reading the Animatable instead would
                // drop every move event that arrives before the next frame.
                var travel = Offset.Zero
                var armed = false
                fun shown(t: Offset): Offset {
                    val along = t.x * towards // + towards the pill
                    val x = if (along >= 0f) t.x else t.x * 0.3f // resist moving away
                    return Offset(x, rubber(t.y * 0.35f, (geo.h * 0.4f).toPx()))
                }
                fun springBack() = scope.launch {
                    launch { dx.animateTo(0f, Expressive.bouncyFast()) }
                    dy.animateTo(0f, Expressive.bouncyFast())
                }
                // Any direction: thumbs drag diagonally. Only travel towards the pill counts.
                detectDragGestures(
                    onDragStart = { travel = Offset.Zero; armed = false; velocity.resetTracking() },
                    onDragEnd = {
                        val v = velocity.calculateVelocity().x * towards
                        val along = travel.x * towards
                        val flung = v > flingVelocity && along > 0f
                        // A short swipe is enough: towards the pill, or a clear swipe up/down
                        // (anything except pulling it away from the pill).
                        val vertical = abs(travel.y) > threshold * 1.5f && along > -threshold
                        if (along > threshold || flung || vertical) {
                            if (!armed) haptics(Haptic.Tick)
                            onSwipedOnto(shown(travel).x)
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
                    travel += d
                    val o = shown(travel)
                    scope.launch { dx.snapTo(o.x); dy.snapTo(o.y) }
                    val past = travel.x * towards > threshold
                    if (past != armed) { armed = past; if (past) haptics(Haptic.Tick) }
                }
            },
        contentAlignment = Alignment.TopCenter,
    ) {
        Box(
            Modifier
                .size(geo.h)
                .graphicsLayer {
                    translationX = dx.value
                    translationY = dy.value
                    val s = 0.4f + 0.6f * appear.value
                    scaleX = s; scaleY = s
                    this.alpha = if (hidden) 0f else alpha() * appear.value.coerceIn(0f, 1f)
                    shape = CircleShape
                    clip = true
                }
                .background(Expressive.Island),
            contentAlignment = Alignment.Center,
        ) { GlyphView(a.leading, geo.h * BUBBLE_GLYPH) }
    }
}

/** Something in a compact slot: an activity, or a pop-up in the pill. */
private class Item(val id: String, val leading: Glyph, val trailing: Trailing, val isActivity: Boolean)

private fun bubblesOf(d: Display) = when (d) {
    is Display.Compact -> d.bubbles
    is Display.Event -> d.bubbles
    else -> emptyList()
}

/** What's in each slot (0 = pill, then bubbles), or null for states without slots. */
private fun itemsOf(d: Display): List<Item>? {
    fun Iterable<LiveActivity>.items() = map { Item(it.id, it.leading, it.trailing, isActivity = true) }
    return when (d) {
        is Display.Compact -> (listOf(d.activity) + d.bubbles).items()
        is Display.Event -> listOf(Item(d.key, d.event.leading, d.event.trailing, isActivity = false)) + d.bubbles.items()
        else -> null
    }
}

/** A rearrangement of the compact slots, captured when it starts. */
private class Swap(
    /** Previous slots: index 0 = pill, then bubbles. */
    val old: List<Item>,
    /** New slots. */
    val new: List<Item>,
    val oldWidthPx: Int,
    /** Where a dragged bubble was released (px, relative to its slot). */
    val dragDx: Map<String, Float>,
)

/** At least one activity changes slot (rather than new content simply replacing old). */
private fun isReorder(from: Display, to: Display): Boolean {
    val a = itemsOf(from) ?: return false
    val b = itemsOf(to) ?: return false
    val newSlot = b.withIndex().filter { it.value.isActivity }.associate { it.value.id to it.index }
    return a.withIndex().any { (i, item) -> item.isActivity && newSlot[item.id]?.let { it != i } == true }
}

private fun detectSwap(prev: Display?, now: Display, oldWidthPx: Int, dragDx: Map<String, Float>): Swap? {
    if (prev == null || !isReorder(prev, now) || oldWidthPx <= 0) return null
    return Swap(itemsOf(prev)!!, itemsOf(now)!!, oldWidthPx, dragDx)
}

/** Slot geometry in window px: index 0 is the pill, 1.. are bubbles. */
private class Slots(geo: Geo, d: Density) {
    private val cx = with(d) { geo.cx.toPx() }
    private val h = with(d) { geo.h.toPx() }
    private val gap = with(d) { BUBBLE_GAP.toPx() }
    private val leadPad = h * IslandGeometry.LEAD_PAD
    val top = with(d) { geo.top.toPx() }
    val height = h

    /** 0 = pill, 1 = bubble right of it, 2 = bubble left of it. */
    fun left(index: Int, pillW: Float) = when (index) {
        0 -> cx - pillW / 2
        1 -> cx + pillW / 2 + gap
        else -> cx - pillW / 2 - gap - h
    }

    fun width(index: Int, pillW: Float) = if (index == 0) pillW else h

    /** Centre x of the activity's glyph in that slot. */
    fun glyphX(index: Int, pillW: Float) =
        left(index, pillW) + if (index == 0) leadPad + h * IslandGeometry.GLYPH / 2 else h / 2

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
        // Every item in either arrangement. Moving ones are drawn on top (the one becoming main
        // last), so an activity visibly slides out of the pill, uncovering the pop-up beneath.
        val all = swap.old + swap.new.filter { n -> swap.old.none { it.id == n.id } }
        val order = all.sortedBy { item ->
            val from = swap.old.indexOfFirst { it.id == item.id }
            val to = swap.new.indexOfFirst { it.id == item.id }
            when { from < 0 || to < 0 -> 0; to == 0 -> 2; else -> 1 }
        }
        order.forEach { item ->
            val from = swap.old.indexOfFirst { it.id == item.id } // -1: appearing
            val to = swap.new.indexOfFirst { it.id == item.id }   // -1: leaving
            val dx0 = swap.dragDx[item.id] ?: 0f
            val live = if (item.isActivity) c.liveById(item.id) else null
            val leading = live?.leading ?: item.leading
            val trailing = live?.trailing ?: item.trailing
            fun t() = progress.value
            fun oldW() = swap.oldWidthPx.toFloat()
            fun newW() = newWidthPx().toFloat().takeIf { it > 0f } ?: oldW()
            fun lerp(a: Float, b: Float) = a + (b - a) * t()
            // Something appearing in (or leaving) the pill takes the pill's place throughout;
            // a bubble appearing or leaving stays put in its slot and fades.
            fun fromLeft() = when {
                from >= 0 -> slots.left(from, oldW()) + dx0
                to == 0 -> slots.left(0, oldW())
                else -> slots.left(to, newW())
            }
            fun fromWidth() = when { from >= 0 -> slots.width(from, oldW()); to == 0 -> oldW(); else -> slots.height }
            fun toLeft() = when { to >= 0 -> slots.left(to, newW()); from == 0 -> slots.left(0, newW()); else -> slots.left(from, oldW()) }
            fun toWidth() = when { to >= 0 -> slots.width(to, newW()); from == 0 -> newW(); else -> slots.height }
            fun shapeLeft() = lerp(fromLeft(), toLeft())
            fun shapeWidth() = lerp(fromWidth(), toWidth()).coerceAtLeast(slots.height)
            fun shapeAlpha() = when {
                from < 0 && to != 0 -> t().coerceIn(0f, 1f)
                to < 0 && from != 0 -> (1f - t()).coerceIn(0f, 1f)
                to < 0 -> (1f - (t() - 0.5f) / 0.5f).coerceIn(0f, 1f) // old pop-up: under the new main
                else -> 1f
            }
            fun glyphAlpha() = when {
                from < 0 -> ((t() - 0.25f) / 0.5f).coerceIn(0f, 1f)
                to < 0 -> (1f - t() / 0.35f).coerceIn(0f, 1f)
                else -> 1f
            }
            val gFromSlot = if (from >= 0) from else 0
            val gToSlot = if (to >= 0) to else 0

            Box(
                Modifier
                    .offset { IntOffset(shapeLeft().roundToInt(), slots.top.roundToInt()) }
                    .layout { m, _ ->
                        val w = shapeWidth().roundToInt()
                        val p = m.measure(Constraints.fixed(w, heightPx))
                        layout(w, heightPx) { p.place(0, 0) }
                    }
                    .graphicsLayer {
                        this.alpha = alpha() * shapeAlpha()
                        // A little liquid squash mid-flight.
                        val bump = sin(PI * t().coerceIn(0f, 1f)).toFloat()
                        scaleY = 1f - 0.06f * bump
                        shape = CircleShape
                        clip = true
                    }
                    .background(Expressive.Island),
            ) {
                // Glyph travelling from its old place to its new one, inside the moving shape.
                val gFrom = slots.glyphX(gFromSlot, if (from >= 0) oldW() else newW()) + dx0
                Box(
                    Modifier
                        .layout { m, _ ->
                            val size = lerp(slots.glyphSize(gFromSlot), slots.glyphSize(gToSlot)).roundToInt()
                            val p = m.measure(Constraints.fixed(size, size))
                            layout(size, size) {
                                val gTo = slots.glyphX(gToSlot, if (to >= 0) newW() else oldW())
                                val gx = lerp(gFrom, gTo) - shapeLeft() - size / 2f
                                p.place(gx.roundToInt(), (heightPx - size) / 2)
                            }
                        }
                        .graphicsLayer {
                            this.alpha = glyphAlpha()
                            val bump = sin(PI * t().coerceIn(0f, 1f)).toFloat()
                            val r = blurMax * bump
                            renderEffect = if (r > 0.5f) BlurEffect(r, r, TileMode.Decal) else null
                        },
                    contentAlignment = Alignment.Center,
                ) { GlyphView(leading, geo.h * IslandGeometry.GLYPH) }

                // Trailing content: fades out early when leaving the pill, in late when arriving.
                if (from == 0 || to == 0) {
                    TrailingSlot(
                        trailing, geo,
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

/** At least as big as the camera gap (centred), so a shrinking bounce never uncovers the lens. */
private fun Modifier.coverCamera(geo: Geo) = layout { m, c ->
    val p = m.measure(c)
    val w = max(p.width, geo.holeW.roundToPx())
    val h = max(p.height, geo.h.roundToPx())
    layout(w, h) { p.place((w - p.width) / 2, 0) }
}

private const val BUBBLE_GLYPH = 0.6f
/** Extra touch height below each bubble (thumbs tend to land low). */
private val BUBBLE_TOUCH_EXTRA = 14.dp
/** Tucking into the camera when the shade opens. */
private const val HIDE_MS = 170
/** Shrinking back into the camera when you open the activity's app. */
private const val TUCK_MS = 280
private const val ID_LEFT = "leftBubble"
private const val ID_RIGHT = "rightBubble"
private const val ID_OVERLAY = "swapOverlay"
/** A swipe this long on a bubble (towards the pill) swaps it in… */
private val SWAP_SWIPE = 12.dp
/** …or a flick towards the pill at least this fast (per second). */
private val SWAP_FLING = 300.dp
private val PULL_LIMIT_X = 18.dp
private val PULL_LIMIT_Y = 10.dp

/** Rubber band: follows the finger at first, then resists, never passing [limit]. */
private fun rubber(d: Float, limit: Float): Float =
    if (limit <= 0f) 0f else sign(d) * limit * (1f - exp(-abs(d) / (limit * 2.5f)))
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
