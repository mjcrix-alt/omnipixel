package com.hypercapsule.island

import android.graphics.Rect
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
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

@Composable
private fun IslandSurface(c: IslandController) {
    val density = LocalDensity.current
    val cut: Rect = c.cutout ?: return
    val cfg = c.config
    if (c.screenWidth <= 0) return

    val geo = with(density) {
        val padH = cfg.holePadHDp.dp
        val padV = cfg.holePadVDp.dp
        // The camera hole is round, but on Pixels the cutout's bounding rect can run from the
        // top of the screen down to the hole, so its height overstates the hole. Use the
        // smaller side as the hole's diameter and centre on the hole itself.
        val hole = minOf(cut.width(), cut.height()).toDp()
        val holeCy = cut.bottom.toDp() - hole / 2
        var h = hole + padV * 2
        if (c.statusBarHeight > 0) h = h.coerceAtMost(c.statusBarHeight.toDp())
        Geo(
            holeW = hole + padH * 2,
            h = h,
            top = (holeCy - h / 2 + cfg.offsetYDp.dp).coerceAtLeast(0.dp),
            cx = cut.exactCenterX().toDp() + cfg.offsetXDp.dp,
            screenW = c.screenWidth.toDp(),
            cutoutBottom = cut.bottom.toDp(),
            leadW = h * 1.25f,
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
    val x by animateFloatAsState(targetX.value, Expressive.spatial(), label = "x")
    val corner by animateDpAsState(if (isExpanded) 36.dp else geo.h / 2, Expressive.spatial(), label = "corner")
    val alpha by animateFloatAsState(if (isHidden) 0f else 1f, Expressive.effectsSlow(), label = "alpha")

    var pillBounds by remember { mutableStateOf<GRect?>(null) }
    var bubbleBounds by remember { mutableStateOf<GRect?>(null) }

    // Touchable region = pill (+ bubble); nothing while hidden.
    LaunchedEffect(pillBounds, bubbleBounds, isHidden) {
        val r = if (isHidden) null else listOfNotNull(pillBounds, bubbleBounds)
            .map { Rect(it.left.toInt(), it.top.toInt(), it.right.roundToInt(), it.bottom.roundToInt()) }
            .reduceOrNull { a, b -> Rect(a).apply { union(b) } }
        c.windowTouch(r)
    }

    // Status bar gap: symmetric around the camera, wide enough for the wider side.
    LaunchedEffect(pillBounds, bubbleBounds, display.key) {
        val pb = pillBounds
        if (display is Display.Expanded) return@LaunchedEffect // keep last compact footprint
        if (isHidden || pb == null) { c.reportFootprint(0); return@LaunchedEffect }
        with(density) {
            val holeW = geo.holeW.toPx()
            val camLeft = geo.cx.toPx() - holeW / 2
            val camRight = camLeft + holeW
            val right = max(pb.right, bubbleBounds?.right ?: 0f)
            val side = max(camLeft - pb.left, right - camRight)
            c.reportFootprint((holeW + 2 * side + 8.dp.toPx()).roundToInt())
        }
    }

    Layout(
        content = {
            Row(verticalAlignment = Alignment.Top) {
                Box(
                    Modifier
                        .graphicsLayer { this.alpha = alpha }
                        .clip(RoundedCornerShape(corner))
                        .background(Expressive.Island)
                        .onGloballyPositioned { pillBounds = it.boundsInWindow() }
                        .pointerInput(Unit) {
                            detectTapGestures(
                                onPress = { c.onInteraction() },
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
                            (fadeIn(Expressive.effects()) + scaleIn(Expressive.spatialFast(), initialScale = 0.9f)) togetherWith
                                (fadeOut(Expressive.effects()) + scaleOut(Expressive.effects(), targetScale = 0.95f)) using
                                SizeTransform(clip = true) { _, _ -> Expressive.spatial() }
                        },
                        label = "island",
                    ) { d ->
                        when (d) {
                            is Display.Hidden -> Spacer(Modifier.size(geo.holeW, geo.h))
                            is Display.Event -> CompactRow(d.event.leading, d.event.trailing, geo)
                            is Display.Compact -> {
                                val a = c.liveById(d.activity.id) ?: d.activity
                                CompactRow(a.leading, a.trailing, geo)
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

                val secondary = (display as? Display.Compact)?.secondary
                AnimatedVisibility(
                    visible = secondary != null,
                    enter = fadeIn(Expressive.effects()) + scaleIn(Expressive.spatialFast(), initialScale = 0.4f),
                    exit = fadeOut(Expressive.effects()) + scaleOut(Expressive.effects(), targetScale = 0.4f),
                ) {
                    val s = secondary?.let { c.liveById(it.id) ?: it }
                    Box(
                        Modifier
                            .padding(start = 6.dp)
                            .size(geo.h)
                            .clip(CircleShape)
                            .background(Expressive.Island)
                            .onGloballyPositioned { bubbleBounds = it.boundsInWindow() }
                            .pointerInput(Unit) { detectTapGestures(onTap = { c.onSecondaryTap() }) },
                        contentAlignment = Alignment.Center,
                    ) {
                        if (s != null) GlyphView(s.leading, geo.h * 0.6f)
                    }
                }
                if (secondary == null) LaunchedEffect(Unit) { bubbleBounds = null }
            }
        },
    ) { measurables, constraints ->
        val p = measurables.first().measure(Constraints())
        layout(constraints.maxWidth, constraints.maxHeight) {
            p.place(x.dp.roundToPx(), geo.top.roundToPx())
        }
    }
}

/** Leading glyph | camera gap | trailing content. */
@Composable
private fun CompactRow(leading: Glyph, trailing: Trailing, geo: Geo) {
    Row(Modifier.height(geo.h), verticalAlignment = Alignment.CenterVertically) {
        Box(
            Modifier.width(geo.leadW).fillMaxHeight().padding(start = geo.h * 0.3f),
            contentAlignment = Alignment.CenterStart,
        ) { GlyphView(leading, geo.h * 0.62f) }
        Spacer(Modifier.width(geo.holeW))
        Box(
            Modifier.widthIn(min = geo.leadW).fillMaxHeight().padding(start = 2.dp, end = geo.h * 0.34f),
            contentAlignment = Alignment.CenterEnd,
        ) { TrailingView(trailing, geo.h) }
    }
}

private fun IslandController.windowTouch(r: Rect?) = windowRef.setTouchBounds(r)
