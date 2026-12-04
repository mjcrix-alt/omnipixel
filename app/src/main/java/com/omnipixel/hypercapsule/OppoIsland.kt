package com.omnipixel.hypercapsule

import android.graphics.Bitmap
import android.graphics.Rect
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.FastOutLinearInEasing
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.BlurEffect
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.TileMode
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Bolt
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.omnipixel.shared.ActivityKind
import com.omnipixel.shared.IslandGeometry
import com.omnipixel.xposed.StatusBarBridge
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sign
import kotlin.math.sin

/*
 * OPPO (ColorOS 16 "Fluid Cloud") style island. Measured behaviour: reference/coloros/notes/island.md.
 *
 * Everything starts and ends at the camera hole: a black dot pops over the camera, stretches
 * ~16 % past its width and relaxes; hiding shrinks linearly back into the hole. Content changes
 * blur-cross-fade with a small "breath". A tap drips the cards out of the pill (pill and cards are
 * drawn as one black shape with a goo neck between them), and they merge back into it on
 * collapse.
 *
 * Reliability rules: the controller's display is the only source of truth (one target at a time,
 * collected with collectLatest), and every phase starts from the values on screen: cards capture
 * their current rect when they merge or regrow, the pill is never snapped while visible. Shapes are
 * drawn on one Canvas from Animatables read at draw time, so morphs don't recompose.
 */

/** Geometry in window (= screen) px. */
private class OGeo(
    val hole: Float, val holeW: Float, val h: Float, val top: Float, val cx: Float, val cy: Float,
    val screenW: Float, val cardLeft: Float, val cardW: Float, val cardTop: Float, val cardGap: Float,
    val cardCorner: Float, val blur: Float, val density: Float,
    /** [cardCorner] follows the screen's corner: compact and media cards share it. */
    val concentric: Boolean = false,
) {
    val pillBottom get() = top + h
    /** OPPO's numbers are at 1080 px wide. */
    val unit get() = screenW / 1080f
    val dot get() = hole + 2 * density
}

private sealed interface Target {
    data class Hidden(val fast: Boolean) : Target
    data class Pill(val key: String) : Target
    data class Stack(val ids: List<String>) : Target
}

/** What the pill is drawing: an activity (read live by id) or a pop-up. */
private class PillContent(val key: String, val activityId: String?, val snapshot: Display)

private enum class CardMode { Drop, Merge, Regrow }

private class CardAnim(val id: String, var last: LiveActivity) {
    val lobe = Animatable(0f)
    val inflate = Animatable(0f)
    val tint = Animatable(0f)
    val content = Animatable(0f)
    val merge = Animatable(0f)
    val regrow = Animatable(0f)
    val fade = Animatable(1f)
    /** Slide when cards above it go away (px, relative to its final place). */
    val yOff = Animatable(0f)
    /** Finger pulling the card up before it collapses (px, <= 0). */
    val drag = Animatable(0f)
    /** Press feedback: the card sinks a little under the finger. */
    val press = Animatable(1f)
    var mode by mutableStateOf(CardMode.Drop)
    /** Rect captured when a merge / regrow starts, so it continues from what's on screen. */
    var from: R4? = null
    /** Composed ahead of a tap (on touch-down) but not shown yet. */
    var warm by mutableStateOf(false)
    var leaving by mutableStateOf(false)
    var finalTop by mutableFloatStateOf(0f)
    var finalH by mutableFloatStateOf(0f)
    var color by mutableStateOf(Color.Black)
    /** Second gradient stop (media: neighbouring hue from the art). */
    var color2 by mutableStateOf(Color.Black)
    /** Soft bloom colour behind the card's icon. */
    var glow by mutableStateOf(Color.Transparent)
    /** Media: the art, tiny and pre-blurred, drawn scaled up as the backdrop. */
    var backdrop by mutableStateOf<ImageBitmap?>(null)
    /** Media card (bigger corners differ; art-tinted, more opaque) vs a compact smoky one. */
    var media by mutableStateOf(false)
    /** Its shape is drawn by the AOD flight instead (its content still fades out in place). */
    var shapeHidden by mutableStateOf(false)
    val shown get() = !warm && !leaving
}

private class OState {
    /** Blur behind the cards (null until the window is attached); on = the system allows it. */
    var blur: CardBlur? = null
    var blurOn by mutableStateOf(false)
    val pillW = Animatable(0f)
    val pillH = Animatable(0f)
    /** 0 = content gone (blurred), 1 = sharp. */
    val content = Animatable(0f)
    /** Press squash (1 = rest). */
    /** Pill opacity while it takes over from an app's window flying into it (1 otherwise). */
    val landAlpha = Animatable(1f)
    /** Vertical offset of the pill from its place (px): where a landing window was. */
    val pillDy = Animatable(0f)
    val pressX = Animatable(1f)
    val pressY = Animatable(1f)
    /** Finger following: sideways rubber band and the pull-down stretch (px). */
    val dragX = Animatable(0f)
    val dragY = Animatable(0f)
    val brackets = Animatable(0f)
    var pill by mutableStateOf<PillContent?>(null)
    val measured = mutableStateMapOf<String, Int>()
    val cards = mutableStateListOf<CardAnim>()
    var handledEmerge = 0
    /** Width of the merged blob just before it flattens into the pill. */
    var kpW = 0f
    /** Slow clock for the cards' idle motion (gradient drift), seconds. */
    var ambient by mutableFloatStateOf(0f)
    var tucked = false
    /** Outline opacity (0..1), and whether the sampler last saw black around the island. */
    val outline = Animatable(0f)
    var aroundBlack by mutableStateOf(false)
    /** Locking with music: the island flying into the AOD player's art circle (see [AodFlight]). */
    var flight by mutableStateOf<Flight?>(null)
    /** Expanding / collapsing music: the one album art travelling between the pill and the media card. */
    var morph by mutableStateOf<ArtMorph?>(null)
}

/**
 * The pill's album art travelling into the expanded media card's art spot (or back): it leaves the
 * pill's art circle, moves and grows to the card's art and rounds its corners into the card's (and
 * the reverse on collapse). While it travels, neither the pill's art nor the card's is drawn, so there
 * is one album art on screen at every frame.
 */
private class ArtMorph(
    /** The media card it goes into / comes out of. */
    val card: CardAnim,
    val art: ImageBitmap,
    /** True: pill -> card (expand); false: card -> pill (collapse). */
    val toCard: Boolean,
    /** Where it starts (screen px) and how card-like its corners are there (0 = circle, 1 = card art). */
    val from: R4, val fromCard: Float,
    /** Composed at the card art's size (px), so it is only ever scaled down. */
    val d0: Float,
) {
    /** 0 = at [from], 1 = at the target (a spring: may pass 1 a little). */
    val p = Animatable(0f)
    /** Where it lands (live: the card's place can still move while it travels). */
    var to: () -> R4? = { null }
    /** The shape carrying it right now (and the margin to keep from its ends): the art is kept inside it. */
    var within: () -> R4? = { null }
    var margin = 0f

    fun rect(): R4 {
        val t = to() ?: return from
        val r = lerpR(from, t, p.value)
        val b = within() ?: return r
        // Never outside the shape that carries it (a merging card narrows faster than the art travels).
        val lo = b.l + margin; val hi = b.r - margin - r.w
        val dx = if (hi < lo) (b.l + b.r) / 2 - (r.l + r.r) / 2 else if (r.l < lo) lo - r.l else if (r.l > hi) hi - r.l else 0f
        return R4(r.l + dx, r.t, r.r + dx, r.b)
    }

    /** 0 = circle, 1 = the card art's rounded square. */
    fun cardness(): Float {
        val e = p.value.coerceIn(0f, 1f)
        return lerpF(fromCard, if (toCard) 1f else 0f, e)
    }
}

/** The media card's art at its resting place in [cd] right now (screen px). */
private fun OGeo.cardArtRect(cd: CardAnim): R4 {
    val x = cardLeft + ART_INSET_X.value * density
    // The card layer moves by yOff + drag; the art trails a drag by 30 % (FlipArt's parallax).
    val y = cd.finalTop + cd.yOff.value + cd.drag.value * 0.7f + ART_INSET_Y.value * density
    val d = ART.value * density
    return R4(x, y, x + d, y + d)
}

/**
 * The art carried inside a shape [r] (a dropping / merging card, or the pill as it grows back): [pad] in
 * from its left end and top, at most [maxD] across and never bigger than the shape, so the travelling
 * art always sits inside the black / tinted shape that carries it.
 */
private fun anchorIn(r: R4, maxD: Float, pad: Float, minD: Float): R4 {
    val d = min(maxD, min(r.h, r.w) - 2 * pad).coerceAtLeast(minD)
    val l = r.l + pad
    val t = r.t + min(pad, (r.h - d) / 2)
    return R4(l, t, l + d, t + d)
}

/** The pill's art circle for a pill [w] wide (MediaRow: the camera hole's size, [inset] in from the left end). */
private fun OGeo.pillArtRect(w: Float): R4 {
    val inset = (h - hole) / 2
    val l = cx - w / 2 + inset
    return R4(l, cy - hole / 2, l + hole, cy + hole / 2)
}

/**
 * The island's way into the always-on player: [from] (the pill, or the expanded media card) travels
 * to the AOD art circle while it closes around its album art; the art grows into that circle and,
 * once the player's glow comes in, dissolves into it.
 */
private class Flight(
    val from: R4, val fromCorner: Float, val fromColor: Color, val fromColor2: Color,
    /** The art's place at the start (the pill's art circle / the card's art): it is the flying art from frame 0. */
    val artFrom: R4?,
    val art: ImageBitmap,
    /** Diameter the art's layer is composed at (the AOD circle's), so it is only ever scaled down. */
    val d0: Float,
    /** From the expanded media card (its colour turns black; its art starts as a rounded square). */
    val fromCard: Boolean = false,
) {
    /** 0 = where it started, 1 = at the AOD circle (a spring: may pass 1 a little). */
    val move = Animatable(0f)
    /** The shape closing around the art: 0 = pill / card, 1 = the art circle. */
    val hug = Animatable(0f)
    /** Art opacity (pill: 1 from the start; card: fades in as the card's own content goes). */
    val artIn = Animatable(if (artFrom != null) 1f else 0f)
    /** Card colour -> black. */
    val black = Animatable(if (fromCard) 0f else 1f)
    /** Dissolve into the glow: 0 = sharp, 1 = gone. */
    val gone = Animatable(0f)
    /** The dissolve blooms out (into the glow) rather than just fading; an abort only fades. */
    var bloom = true
    /** Target (live: the AOD layout moves with burn-in): centre x, centre y, diameter. */
    var tx = 0f; var ty = 0f; var td = 0f
    val sx get() = artFrom?.let { (it.l + it.r) / 2 } ?: ((from.l + from.r) / 2)
    val sy get() = artFrom?.let { (it.t + it.b) / 2 } ?: ((from.t + from.b) / 2)
    val sd get() = artFrom?.w ?: (min(from.w, from.h) * 0.5f)
    /** The art's corner as a fraction of its size: the card art's rounded square -> a circle as it hugs. */
    fun artCorner(): Float = if (!fromCard || artFrom == null) 0.5f else lerpF(ART_CORNER, 0.5f, hug.value.coerceIn(0f, 1f))

    /** The art circle now. */
    fun artRect(): R4 {
        val m = move.value
        val cx = lerpF(sx, tx, m); val cy = lerpF(sy, ty, m)
        val d = max(1f, lerpF(sd, td, m)) * (1f + (if (bloom) 0.35f else 0f) * gone.value)
        return R4(cx - d / 2, cy - d / 2, cx + d / 2, cy + d / 2)
    }

    /** The black (card: tinted) shape now: [from] carried along with the art, closing around it. */
    fun shapeRect(a: R4): R4 {
        val dx = (a.l + a.r) / 2 - sx; val dy = (a.t + a.b) / 2 - sy
        val carried = R4(from.l + dx, from.t + dy, from.r + dx, from.b + dy)
        return lerpR(carried, a, hug.value.coerceIn(0f, 1f))
    }
}

private fun targetOf(c: IslandController): Target {
    if (!c.systemAllows) return Target.Hidden(fast = true)
    return when (val d = c.display) {
        is Display.Hidden, is Display.Expanded -> Target.Hidden(fast = false)
        is Display.Event -> Target.Pill(keyOf(d))
        is Display.Compact -> Target.Pill(keyOf(d))
        is Display.Stack -> Target.Stack(d.activities.map { it.id })
    }
}

private fun keyOf(d: Display): String = when (d) {
    is Display.Event -> "e-${d.event.seq}"
    // A new track counts as new content (blur cross-fade + breath).
    is Display.Compact -> "a-${d.activity.id}" + if (d.activity.kind == ActivityKind.MEDIA) "-${d.activity.title}" else ""
    else -> d.key
}

@Composable
internal fun OppoSurface(c: IslandController) {
    val density = LocalDensity.current
    val cut: Rect = c.cutout ?: return
    if (c.screenWidth <= 0) return
    val cfg = c.config
    // The phone's own screen corner (7a and 10 Pro differ): expanded cards are concentric with it.
    val hostV = androidx.compose.ui.platform.LocalView.current
    val displayCorner = remember(hostV, c.screenWidth) {
        runCatching {
            val dsp = hostV.display ?: hostV.context.display
            listOf(android.view.RoundedCorner.POSITION_TOP_LEFT, android.view.RoundedCorner.POSITION_TOP_RIGHT)
                .mapNotNull { dsp?.getRoundedCorner(it)?.radius }.maxOrNull()
        }.getOrNull() ?: 0
    }
    val geo = remember(cut, c.statusBarHeight, density.density, c.screenWidth, cfg.offsetXDp, cfg.offsetYDp, cfg.holePadHDp, cfg.holePadVDp, displayCorner) {
        val d = density.density
        val g = IslandGeometry.compute(cut, c.statusBarHeight, d, cfg)
        val sw = c.screenWidth.toFloat()
        val margin = 18 * d
        // Concentric with the screen's corner: its radius minus the card's inset from the edge (≥ 16 dp).
        val corner = if (displayCorner > 0) max(displayCorner - margin, 16 * d) else 21 * d
        OGeo(
            hole = g.hole * d, holeW = g.holeW * d, h = g.h * d, top = g.top * d, cx = g.cx * d,
            cy = (g.top + g.h / 2) * d, screenW = sw, cardLeft = margin, cardW = sw - 2 * margin,
            cardTop = g.cutoutBottom * d + 10 * d, cardGap = 10 * d, cardCorner = corner,
            concentric = displayCorner > 0,
            blur = 8 * d, density = d,
        )
    }
    val st = remember { OState() }
    val hostView = androidx.compose.ui.platform.LocalView.current
    androidx.compose.runtime.DisposableEffect(hostView) {
        val b = runCatching { CardBlur(hostView) { on -> st.blurOn = on } }.getOrNull()
        st.blur = b
        onDispose { b?.release(); st.blur = null }
    }
    val scope = rememberCoroutineScope()
    IslandLaunch.view = c.windowRef.view
    // A fresh surface (e.g. after switching from Classic) re-sends the status bar room.
    LaunchedEffect(Unit) { lastFootprint = -1 }
    DisposableEffect(Unit) {
        c.probe = {
            val rest = st.pill?.key?.let { st.measured[it] } ?: 0
            "pill=${st.pill?.key} w=${st.pillW.value.roundToInt()}/$rest h=${st.pillH.value.roundToInt()} " +
                "content=${"%.2f".format(st.content.value)} tucked=${st.tucked} cards=" +
                st.cards.joinToString("|") { "${it.id.take(12)}:${it.mode}:${if (it.warm) "warm" else if (it.leaving) "leaving" else "%.2f".format(it.inflate.value)}" }
        }
        onDispose { c.probe = null }
    }

    // ------------------------------------------------------------ the choreography
    LaunchedEffect(geo) {
        snapshotFlow { targetOf(c) }.distinctUntilChanged().collectLatest { t ->
            try {
                c.log("oppo: -> $t (pillW=${st.pillW.value.roundToInt()}, cards=${st.cards.count { it.shown }})")
                c.windowRef.boostFrameRate(1600)
                when (t) {
                    is Target.Hidden -> st.hide(c, geo, t.fast)
                    is Target.Pill -> st.showPill(c, geo, t)
                    is Target.Stack -> st.showStack(c, geo, t)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                c.log("oppo: $t failed: $e")
            }
        }
    }
    // Self-check: never left tucked (invisible on the RenderThread) while meant to show.
    // Only while the island may show: idle, each 2 s resume asked Choreographer for a vsync, which
    // woke the display pipeline (DPU) every 2 s on AOD.
    val healOn = c.systemAllows
    LaunchedEffect(healOn) {
        while (healOn) { delay(2000); c.windowRef.healTuck(st.tucked) }
    }
    // The status bar dips and dims while the cards are out.
    LaunchedEffect(Unit) {
        snapshotFlow { st.cards.any { it.shown } }.collect { StatusBarBridge.dip(it) }
    }
    // Brackets "( )" when more activities wait behind the one in the pill: spring out of its ends.
    val others = (c.display as? Display.Compact)?.bubbles?.size ?: 0
    LaunchedEffect(others > 0) {
        // The brackets springing out push the nearest icons a little.
        if (others > 0) StatusBarBridge.nudge(geo.h * 0.2f * 0.6f, 380L)
        st.brackets.animateTo(if (others > 0) 1f else 0f,
            if (others > 0) spring(dampingRatio = 0.55f, stiffness = 380f) else tween(160))
    }
    // Keep the cards a tap would show composed (invisible, idle) while the pill shows, so the
    // expand never builds them in its first frames; drop the ones no longer there.
    val warmIds = (c.display as? Display.Compact)?.let { d -> listOf(d.activity.id) + d.bubbles.map { it.id } }
    LaunchedEffect(warmIds, st.cards.isEmpty()) {
        if (warmIds == null) return@LaunchedEffect
        delay(400) // after the pill's own entrance
        st.cards.removeAll { it.warm && it.id !in warmIds }
        if (st.cards.none { it.shown }) st.warmCards(c)
    }

    val windowShown by remember { derivedStateOf { st.pillW.value > 0.5f || st.cards.any { it.shown } } }
    LaunchedEffect(windowShown) { c.windowRef.setShown(windowShown) }

    // Outline: Off / on black surroundings (SurfaceFlinger samples around the island) / always.
    val outlineMode = cfg.outline
    // Read live inside the sampling loop: the effect outlives geometry changes (cutout measured late,
    // the owner's island offsets), and a captured geo sampled the wrong place (10 Pro: no outline).
    val geoNow = rememberUpdatedState(geo)
    DisposableEffect(hostView, outlineMode) {
        val s = if (outlineMode == com.omnipixel.shared.IslandOutline.ON_BLACK)
            runCatching { OutlineSampler(hostView) { d -> st.aroundBlack = d } }.getOrNull() else null
        if (s == null) st.aroundBlack = false
        // Follow the island's bounds while it shows (cheap: a rect every 100 ms, re-registered only when it moves).
        val job = if (s == null) null else scope.launch {
            while (true) {
                runCatching { s.update(if (windowShown) islandBounds(st, geoNow.value) else null) }
                kotlinx.coroutines.delay(100)
            }
        }
        onDispose { job?.cancel(); runCatching { s?.release() } }
    }
    val outlineTarget = when (outlineMode) {
        com.omnipixel.shared.IslandOutline.OFF -> 0f
        com.omnipixel.shared.IslandOutline.ALWAYS -> 1f
        com.omnipixel.shared.IslandOutline.ON_BLACK -> if (st.aroundBlack) 1f else 0f
    }
    LaunchedEffect(outlineTarget) { st.outline.animateTo(outlineTarget, tween(250, easing = LinearEasing)) }

    // Touchable region: the pill at its resting size, or the stack of cards.
    val pillKey = st.pill?.key
    val restW = pillKey?.let { st.measured[it] } ?: 0
    val stackBottom = st.cards.filter { it.shown }.maxOfOrNull { it.finalTop + it.finalH } ?: 0f
    val stacked = st.cards.any { it.shown } && c.display is Display.Stack
    // Idle drift for the cards (gradient direction), ~25 fps, only while they show.
    LaunchedEffect(stacked) {
        if (!stacked) return@LaunchedEffect
        var last = 0L
        while (true) {
            val n = withFrameNanos { it }
            if (last != 0L) st.ambient += (n - last) / 1e9f
            last = n
            delay(30)
        }
    }

    LaunchedEffect(stacked, restW, stackBottom, windowShown) {
        val r = when {
            !windowShown -> null
            stacked && stackBottom > 0f -> {
                c.windowRef.ensureHeight((stackBottom + 24 * geo.density).roundToInt())
                Rect(geo.cardLeft.roundToInt(), geo.cardTop.roundToInt(), (geo.cardLeft + geo.cardW).roundToInt(), stackBottom.roundToInt())
            }
            restW > 0 -> {
                val extra = (if (others > 0) geo.h * 0.25f else 0f)
                val l = geo.cx - restW / 2f - extra
                Rect(l.roundToInt(), geo.top.roundToInt(), (geo.cx + restW / 2f + extra).roundToInt(),
                    (geo.pillBottom + 6 * geo.density).roundToInt())
            }
            else -> null
        }
        c.windowRef.setTouchBounds(r)
    }

    Box(Modifier.fillMaxSize()) {
        // The hairline outline, under the shapes, in its own offscreen layer (only while it shows).
        val outlineOn by remember { derivedStateOf { st.outline.value > 0.005f } }
        if (outlineOn) Canvas(Modifier.fillMaxSize().graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }) {
            drawOutline(st, geo, st.outline.value)
        }
        // Black shapes (and tinted cards) for every state, in one pass.
        Canvas(Modifier.fillMaxSize()) { drawShapes(st, geo) }

        // Pill content at its resting place, centred on the camera. The layer is only as big as
        // the content, so the blur stays cheap.
        st.pill?.let { pc ->
            key(pc.key) {
                Layout(content = { PillRow(c, pc, geo, st) { w ->
                    if (st.measured[pc.key] != w) c.log("oppo: measured ${pc.key} = $w (was ${st.measured[pc.key]})")
                    st.measured[pc.key] = w.coerceAtMost((geo.screenW * 0.46f).roundToInt())
                } }) { m, cons ->
                    // Never wider than ~46 % of the screen (long text ellipsizes / fades): the
                    // clock and battery always keep their place.
                    val p = m.first().measure(Constraints(maxWidth = (geo.screenW * 0.46f).roundToInt()))
                    layout(cons.maxWidth, cons.maxHeight) {
                        p.placeWithLayer((geo.cx - p.width / 2f).roundToInt(), geo.top.roundToInt()) {
                            val v = st.content.value
                            alpha = v.coerceIn(0f, 1f)
                            val r = (1f - v) * geo.blur
                            renderEffect = if (r > 0.5f) BlurEffect(r, r, TileMode.Decal) else null
                            scaleX = st.pressX.value * (0.92f + 0.08f * v.coerceIn(0f, 1f))
                            scaleY = st.pressY.value * (0.92f + 0.08f * v.coerceIn(0f, 1f))
                            translationX = st.dragX.value * 0.7f
                            translationY = st.dragY.value * 0.35f
                            // Flying into the AOD player: what's left of the content (fading) goes with the shape.
                            st.flight?.let { f -> val a = f.artRect(); translationX += (a.l + a.r) / 2 - f.sx; translationY += (a.t + a.b) / 2 - f.sy }
                        }
                    }
                }
            }
        }

        // Touch target over the resting pill.
        if (restW > 0 && !stacked) {
            val extra = if (others > 0) geo.h * 0.25f else 0f
            PillTouch(c, st, geo, restW + 2 * extra, scope)
        }

        // Cards.
        CardsLayer(c, st, geo)

        // Expanding / collapsing music: the album art travelling between the pill and the card.
        st.morph?.let { m -> key(m) { MorphArt(m) } }

        // Locking with music: the album art flying into the AOD player (over everything of ours).
        st.flight?.let { f -> key(f) { FlightArt(f) } }
    }
}

/** The flying album art: composed at the AOD circle's size, scaled / moved / dissolved on its layer only. */
@Composable
private fun FlightArt(f: Flight) {
    val d = LocalDensity.current
    Box(
        Modifier
            .size(with(d) { f.d0.toDp() })
            .graphicsLayer {
                val a = f.artRect()
                transformOrigin = TransformOrigin(0f, 0f)
                translationX = a.l; translationY = a.t
                val s = a.w / f.d0
                scaleX = s; scaleY = s
                val g = f.gone.value.coerceIn(0f, 1f)
                alpha = (f.artIn.value.coerceIn(0f, 1f) * (1f - g * g)).coerceIn(0f, 1f)
                // Local px (the layer is scaled): ~30 px on screen at the circle's size.
                val blur = g * 30f * f.d0 / 305f
                renderEffect = if (blur > 0.5f) BlurEffect(blur, blur, TileMode.Decal) else null
                clip = true
                val k = f.artCorner()
                shape = if (k >= 0.5f) CircleShape else androidx.compose.foundation.shape.RoundedCornerShape(f.d0 * k)
            },
    ) {
        Image(f.art, null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
    }
}

/** The album art travelling between the pill and the media card (composed at the card art's size). */
@Composable
private fun MorphArt(m: ArtMorph) {
    val d = LocalDensity.current
    Box(
        Modifier
            .size(with(d) { m.d0.toDp() })
            .graphicsLayer {
                val a = m.rect()
                transformOrigin = TransformOrigin(0f, 0f)
                translationX = a.l; translationY = a.t
                val s = a.w / m.d0
                scaleX = s; scaleY = a.h / m.d0
                // Corner in the layer's own px: half its size (a circle) -> the card art's corner.
                val k = m.cardness().coerceIn(0f, 1f)
                shape = androidx.compose.foundation.shape.RoundedCornerShape(lerpF(m.d0 / 2, m.d0 * ART_CORNER, k))
                clip = true
            },
    ) {
        Image(m.art, null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
    }
}

// ---------------------------------------------------------------- choreography

private val Decelerate = CubicBezierEasing(0.22f, 0.9f, 0.32f, 1f)
private val Standard = CubicBezierEasing(0.4f, 0f, 0.2f, 1f)

private suspend fun OState.awaitWidth(key: String, geo: OGeo): Float =
    withTimeoutOrNull(400) { snapshotFlow { measured[key] ?: 0 }.first { it > 0 }.toFloat() } ?: (geo.holeW * 3)

private fun OState.setPill(c: IslandController) {
    val d = c.display
    if (d !is Display.Compact && d !is Display.Event) return
    val key = keyOf(d)
    // Only keep widths we can still need (the old content stays drawn while it fades).
    val keep = setOfNotNull(key, pill?.key)
    measured.keys.retainAll(keep)
    pill = PillContent(key, (d as? Display.Compact)?.activity?.id, d)
}

private suspend fun OState.contentIn(ms: Int = 220) = content.animateTo(1f, tween(ms, easing = LinearOutSlowInEasing))
private suspend fun OState.contentOut(ms: Int = 150) = content.animateTo(0f, tween(ms, easing = FastOutLinearInEasing))

/** Status bar room: only on real changes (each one makes the status bar relayout for a while). */
private var lastFootprint = -1
/** [peak]: the width the pill will overshoot to, so the status bar makes room ahead of it. */
private fun IslandController.footprint(geo: OGeo, w: Float, peak: Float = 1f) {
    val reach = if (w <= 0f) 0 else (w * peak / 2f + (if ((display as? Display.Compact)?.bubbles?.isNotEmpty() == true) geo.h * 0.25f else 0f) +
        4 * geo.density).roundToInt()
    if (reach == lastFootprint || (reach > 0 && lastFootprint > 0 && abs(reach - lastFootprint) < 4 * geo.density)) return
    lastFootprint = reach
    reportFootprint(reach, reach)
}

/**
 * Stretch from the current width to ~1.16x [w], then relax to [w]; height to the pill height.
 * Each phase re-reads the latest measured width (content can re-measure after the first frame).
 */
private suspend fun OState.grow(c: IslandController, geo: OGeo, w0: Float, landing: Boolean, firstMs: Int = 280, overshoot: Float = OVERSHOOT) = coroutineScope {
    val key = pill?.key
    fun w() = key?.let { measured[it]?.toFloat() } ?: w0
    launch {
        if (landing) {
            // The window "lands" in the island: squash taller, then settle (haptic at the peak).
            pillH.animateTo(geo.h * 1.09f, spring(dampingRatio = 0.85f, stiffness = 700f))
            c.haptic(Haptic.Land)
            pillH.animateTo(geo.h, spring(dampingRatio = 1f, stiffness = 260f))
        } else pillH.animateTo(geo.h, spring(dampingRatio = 0.95f, stiffness = 650f))
    }
    launch { delay((firstMs * 0.3f).toLong()); contentIn() }
    // The status bar leans out with the overshoot and settles back with it.
    StatusBarBridge.nudge((overshoot - 1f) * w() / 2f * NUDGE, (firstMs + 500).toLong(), scale = !landing)
    pillW.animateTo(w() * overshoot, tween(firstMs, easing = Decelerate))
    delay(50)
    pillW.animateTo(w(), tween(450, easing = Standard))
    if (abs(pillW.value - w()) > 1f) pillW.animateTo(w(), spring(dampingRatio = 0.9f, stiffness = 500f))
    // Settled: the room can shrink back to the resting width (icons return after the pill).
    c.footprint(geo, w())
}

/** Dot over the camera (~45 ms), then stretch. */
private suspend fun OState.appear(c: IslandController, geo: OGeo) = coroutineScope {
    setPill(c)
    content.snapTo(0f)
    val key = pill?.key ?: return@coroutineScope
    val w = awaitWidth(key, geo)
    // Room for the overshoot first; the icons get a head start before the pill grows.
    c.footprint(geo, w, OVERSHOOT)
    val landing = c.emergeSeq != handledEmerge
    if (!landing) delay(ROOM_LEAD_MS)
    handledEmerge = c.emergeSeq
    // An app's window flew into the camera (no landing rect): the island grows out of the camera
    // like a normal appearance, from the hole itself, right away.
    val lr = if (landing) c.takeLandingRect() else null
    if (landing && lr != null) {
        // The island takes over in solid black at the window's own rect, so the window becomes the
        // pill; it then finishes the shrink to the pill and lands with a squash and a small widen.
        landAlpha.snapTo(0f)
        run {
            val rw = lr[2] - lr[0]; val rh = lr[3] - lr[1]
            pillW.snapTo(rw); pillH.snapTo(min(rh, rw))
            pillDy.snapTo((lr[1] + lr[3]) / 2f - geo.cy)
        }
        // Solid at once: it appears over the window's identical black capsule (a fade showed a
        // grey see-through capsule for a few frames).
        landAlpha.snapTo(1f)
        launch { pillDy.animateTo(0f, spring(dampingRatio = 1f, stiffness = 700f)) }
        coroutineScope {
            launch { pillH.animateTo(geo.h * 0.96f, tween(130, easing = Decelerate)) }
            pillW.animateTo(w * 0.97f, tween(130, easing = Decelerate))
        }
        grow(c, geo, w, landing = true, firstMs = 200, overshoot = 1.06f)
        return@coroutineScope
    }
    landAlpha.snapTo(1f)
    val dot = geo.dot
    // Invisible until now, so starting from a small dot is not a jump. After a fly-in the window
    // has just gone into the camera: start at the hole's size so it reads as coming back out.
    val from = if (landing) geo.hole else geo.hole * 0.35f
    pillW.snapTo(from); pillH.snapTo(from)
    launch { pillH.animateTo(dot, tween(45, easing = LinearOutSlowInEasing)) }
    pillW.animateTo(dot, tween(45, easing = LinearOutSlowInEasing))
    delay(15)
    grow(c, geo, w, landing)
}

private suspend fun OState.showPill(c: IslandController, geo: OGeo, t: Target.Pill) {
    untuck(c)
    if (cards.none { it.shown }) morph = null
    if (cards.any { it.shown }) mergeCards(c, geo, toPill = true)
    else if (pill == null || pillW.value < 1f) appear(c, geo)
    else if (pill?.key != t.key) {
        // Breath: shrink ~15 % of the resting width while the old content blurs out, hold empty,
        // then overshoot with the new. Always from the resting width, so quick changes in a row
        // don't keep shrinking it.
        val oldRest = pill?.key?.let { measured[it]?.toFloat() } ?: pillW.value
        coroutineScope {
            launch { contentOut(150) }
            // …and leans in while the pill breathes in.
            StatusBarBridge.nudge(-0.15f * oldRest / 2f * NUDGE, 230L)
            pillW.animateTo(oldRest * 0.85f, tween(200, easing = LinearEasing))
        }
        setPill(c)
        val w = awaitWidth(t.key, geo)
        c.footprint(geo, w, OVERSHOOT)
        delay(ROOM_LEAD_MS)
        grow(c, geo, w, landing = false, firstMs = 200)
    } else {
        coroutineScope {
            launch { contentIn() }
            launch { pillH.animateTo(geo.h, spring(dampingRatio = 1f, stiffness = 500f)) }
            measured[t.key]?.let { pillW.animateTo(it.toFloat(), spring(dampingRatio = 0.8f, stiffness = 400f)) }
        }
    }
    c.log("oppo: settled pill ${t.key} w=${pillW.value.roundToInt()}")
    // Tell the launcher this app's pill, so a window flying into it aims at exactly this rect.
    (pill?.snapshot as? Display.Compact)?.activity?.pkg?.let { pkg ->
        c.notePill(pkg, measured[t.key]?.toFloat() ?: pillW.value, geo.h, geo.cx, geo.cy)
    }
    // Follow later width changes (timer digits, "Fast charging"…).
    snapshotFlow { measured[t.key] ?: 0 }.collect { w ->
        if (w > 0 && abs(pillW.targetValue - w) > 1f) {
            val wider = w > pillW.targetValue
            c.footprint(geo, w.toFloat(), if (wider) 1.04f else 1f)
            if (wider) delay(ROOM_LEAD_MS)
            pillW.animateTo(w.toFloat(), spring(dampingRatio = 0.9f, stiffness = 500f))
        }
    }
}

private fun OState.untuck(c: IslandController) {
    if (!tucked) return
    tucked = false
    c.windowRef.untuck(animated = pillW.value > 0.5f || cards.any { it.shown })
}

/** Shrink linearly into the camera (~0.85 px/ms at 1080 px), content blurring out first. */
private suspend fun OState.hide(c: IslandController, geo: OGeo, fast: Boolean) {
    StatusBarBridge.setChargingChrome(false, false)
    val visible = pillW.value > 0.5f || cards.any { it.shown }
    // Locking with music in the island: it flies into the AOD player instead of into the camera.
    // The offer is normally made as the system state changes (IslandController.offerAodFlight); if it
    // wasn't (order of events differs between phones / releases), the hide offers what it shows itself.
    val showing = if (visible) (cards.firstOrNull { it.shown && it.media }?.id ?: pill?.activityId?.takeIf { pillW.value >= 1f }) else null
    val plan = if (!fast) null else AodFlight.current() ?: showing?.let { id ->
        if (c.liveById(id)?.media == null) null
        else { c.log("aod flight: hide found no plan for $id (${AodFlight.last}): offering now"); if (c.offerAtHide(id)) AodFlight.current() else null }
    }
    if (plan != null) {
        // (Not consumed: the lock's sleep may come after this and reads it too; it goes stale by itself.)
        if (visible && flyToAod(c, geo, plan.id)) return
        AodFlight.failed = true
        c.log("aod flight: not flown: ${if (!visible) "nothing on screen" else AodFlight.notFlown} (pill=${pill?.activityId} cards=${cards.count { it.shown }})")
    } else if (fast && showing != null && c.liveById(showing)?.media != null) {
        c.log("aod flight: not flying (no accepted plan: ${AodFlight.last}): tuck into the camera")
    }
    if (fast && visible) {
        // Shade / screen off: SystemUI's main thread is busy, so the shrink runs on the
        // RenderThread (whole window into the hole), then the state is cleared while invisible.
        val w = max(pillW.value, geo.dot)
        tucked = true
        c.windowRef.tuck(geo.cx, geo.cy, (geo.hole * 0.4f / w).coerceIn(0.02f, 1f), 0.3f, FAST_HIDE_MS)
        delay(FAST_HIDE_MS + 20)
        clearAll(c, geo)
        untuck(c)
        return
    }
    // An activity that's re-posted (removed and added back) shouldn't make the pill blink.
    if (visible && cards.none { it.shown }) delay(HIDE_DEBOUNCE_MS)
    untuck(c)
    if (cards.any { it.shown }) mergeCards(c, geo, toPill = false)
    val w0 = pillW.value
    if (w0 > 0.5f) {
        val dur = (w0 / (0.85f * geo.unit)).roundToInt().coerceIn(240, 380)
        coroutineScope {
            launch { contentOut(150) }
            launch { pillH.animateTo(geo.hole * 0.5f, tween(dur, easing = LinearEasing)) }
            pillW.animateTo(0f, tween(dur, easing = LinearEasing))
        }
    }
    clearAll(c, geo)
}

/**
 * Locking with music in the island (see [AodFlight]): the pill (or the expanded media card) travels
 * down into the always-on player's art circle, closing around its album art as it goes; the art
 * holds there until the player's glow comes in and then dissolves into it. False = can't (no art,
 * nothing of [id] on screen): the caller tucks into the camera as usual.
 */
private suspend fun OState.flyToAod(c: IslandController, geo: OGeo, id: String): Boolean {
    val a = c.liveById(id) ?: (pill?.snapshot as? Display.Compact)?.activity?.takeIf { it.id == id }
    val bmp = ((a?.leading ?: (pill?.snapshot as? Display.Compact)?.activity?.leading) as? Glyph.Picture)?.bitmap
        ?: run { AodFlight.notFlown = "no album art bitmap"; return false }
    val tgt = AodFlight.target?.invoke() ?: run { AodFlight.notFlown = "no AOD target (lock screen layer missing)"; return false }
    val card = cards.firstOrNull { it.shown && it.id == id }
    val f: Flight
    if (card != null) {
        val r = card.rect(geo, kpW)
        val corner = if (card.media || geo.concentric) geo.cardCorner else geo.cardCorner * COMPACT_CORNER
        // The card's own art is the flying one from frame 0 (the card's art is hidden: LocalArtHidden).
        val art = morph?.takeIf { it.card === card }?.rect() ?: geo.cardArtRect(card)
        f = Flight(r, min(corner, min(r.w, r.h) / 2), card.color, card.color2, art, bmp.asImageBitmap(), tgt[2], fromCard = true)
    } else {
        if (pill?.activityId != id || pillW.value < 1f) {
            AodFlight.notFlown = "the pill shows ${pill?.activityId} (w=${pillW.value.roundToInt()}), not $id"; return false
        }
        val pw = pillW.value; val ph = min(pillH.value, pw)
        val top = geo.cy + pillDy.value - ph / 2
        val r = R4(geo.cx - pw / 2, top, geo.cx + pw / 2, top + ph)
        // MediaRow: the art circle (the camera hole's size) sits in from the content's left end; the
        // content is laid out at its measured width (the shape may be mid-overshoot / mid-landing).
        val cw = pill?.key?.let { measured[it]?.toFloat() } ?: pw
        val art = morph?.rect() ?: geo.pillArtRect(cw)
        f = Flight(r, ph / 2, Color.Black, Color.Black, art, bmp.asImageBitmap(), tgt[2])
    }
    f.tx = tgt[0]; f.ty = tgt[1]; f.td = tgt[2]
    StatusBarBridge.setChargingChrome(false, false)
    val t0 = android.os.SystemClock.uptimeMillis()
    AodFlight.aborted = false; AodFlight.handBack = false; AodFlight.holding = false
    AodFlight.flying = true
    AodFlight.startedAt = t0
    AodFlight.last = "flying ${if (card != null) "card" else "pill"} from ${f.from.l.roundToInt()},${f.from.t.roundToInt()} " +
        "${f.from.w.roundToInt()}x${f.from.h.roundToInt()} to ${f.tx.roundToInt()},${f.ty.roundToInt()} d${f.td.roundToInt()}"
    c.log("aod flight: ${AodFlight.last}")
    // Top refresh rate for the travel only (qa3): a 3 s vote ran out while the art / glow sat still on the dozing
    // screen, and a refresh-rate change there is a visible step on a dim picture (10 Pro, 120 Hz).
    c.windowRef.boostFrameRate(TRAVEL_MS + 100L)
    try {
        // The flight takes over from the pill / card in the same frame: their shapes stop drawing
        // (the flight draws the same shape at the same place), their content fades out on top.
        flight = f
        // (Same frame: an art travelling between the pill and the card hands over to the flight.)
        morph = null
        coroutineScope {
            if (card != null) {
                cards.filter { it.shown }.forEach { cd ->
                    launch { cd.content.animateTo(0f, tween(110, easing = LinearEasing)) }
                    if (cd === card) cd.shapeHidden = true
                    else launch { cd.fade.animateTo(0f, tween(140, easing = LinearEasing)) }
                }
            } else {
                pillW.snapTo(0f)
                launch { contentOut(90) }
            }
            // Follow the AOD layout while flying (burn-in offset settles as the screen dozes).
            val follow = launch {
                while (true) {
                    AodFlight.target?.invoke()?.let { f.tx = it[0]; f.ty = it[1]; f.td = it[2] }
                    delay(32)
                }
            }
            launch { f.hug.animateTo(1f, tween(340, easing = CubicBezierEasing(0.3f, 0f, 0.1f, 1f))) }
            if (card != null) launch { f.black.animateTo(1f, tween(320, easing = LinearEasing)) }
            // Travel: eased, slow to leave the camera (SystemUI's main thread is busiest in the first
            // ~100 ms of a screen-off: a spring's quick start showed as a jump there), quick through
            // the middle, a long soft landing in the circle.
            val travel = launch { f.move.animateTo(1f, tween(TRAVEL_MS, easing = CubicBezierEasing(0.5f, 0f, 0.12f, 1f))) }
            // Hold at the circle until the player's glow comes in (its gate waits for the panel's
            // doze mode), then dissolve into it; no player / a wake: go sooner.
            // A fresh lock leaves the panel's LP_DOZE switch at stock's ~4 s and the glow waits for it (qa3, owner
            // 10 Pro: the glow / art on screen through that switch flickered): the art holds, then dissolves so it
            // is gone DISSOLVE_MS + SWITCH_CLEAR_MS before the switch; the glow comes in after it.
            var lastTall = 0L
            while (true) {
                val up = android.os.SystemClock.uptimeMillis()
                val now = up - t0
                AodFlight.holding = now > TRAVEL_MS && f.hug.value >= 1f
                if (AodFlight.aborted) break
                val open = AodFlight.playerOpen?.invoke() == true
                val g = AodFlight.glow?.invoke() ?: 0f
                val sw = AodFlight.panelSwitchAt?.invoke() ?: 0L
                val holdMax = if (sw > 0L) (sw - t0 - DISSOLVE_MS - SWITCH_CLEAR_MS).coerceIn(TRAVEL_MS + 60L, HOLD_FRESH_MAX_MS) else HOLD_MAX_MS
                if (now > 420 && (g > 0.04f || (!open && now > 700) || now > holdMax)) break
                // The window stays tall for as long as the art is out (the offer's 3.5 s may not cover a long hold).
                if (up - lastTall > 500L) { lastTall = up; c.windowRef.fullHeightFor(1500) }
                delay(16)
            }
            val aborted = AodFlight.aborted
            f.bloom = !aborted
            AodFlight.last = "${if (aborted) "aborted" else "dissolving"} at ${android.os.SystemClock.uptimeMillis() - t0} ms"
            c.log("aod flight: ${AodFlight.last}")
            AodFlight.holding = false
            // Woken while it waited at the circle: the player's cover is drawn over it in its place now.
            // (Only once the cover has drawn, plus a frame: the cover is the lock screen window's, which showed its
            // first frame one frame after this one, so snapping at once left no art at all for that frame (qa3
            // w2c/fw_2.5 3.08 s); a fixed two-frame wait and fade left two arts as the cover moved off (w3e/fw_2.2).
            // A wake during the hold is likely now that a fresh lock holds the art for ~2.5 s.)
            if (aborted && AodFlight.handBack) {
                val tw = android.os.SystemClock.uptimeMillis()
                while (AodFlight.coverDrawnAt < tw - 30L && android.os.SystemClock.uptimeMillis() - tw < 150L) withFrameNanos { }
                withFrameNanos { }
                f.gone.snapTo(1f)
            }
            else if (aborted) f.gone.animateTo(1f, tween(160, easing = LinearEasing))
            else f.gone.animateTo(1f, tween(DISSOLVE_MS, easing = CubicBezierEasing(0.4f, 0f, 0.6f, 1f)))
            travel.cancel(); follow.cancel()
        }
    } finally {
        flight = null
        AodFlight.flying = false; AodFlight.holding = false
        // (Also when cancelled: the island came back mid-flight; it starts again from nothing.)
        kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) { clearAll(c, geo) }
    }
    c.log("aod flight: done in ${android.os.SystemClock.uptimeMillis() - t0} ms")
    return true
}

/** Flight: top of the screen to the AOD circle. */
private const val TRAVEL_MS = 640
/** Flight: the longest the art waits at the AOD circle for the glow (ms after the flight began). */
private const val HOLD_MAX_MS = 2200L
/** Flight: the art dissolving into the glow (the glow's own fade-in is 600 ms). */
private const val DISSOLVE_MS = 600
/** Flight, fresh lock: the art is fully gone this long before the panel's doze-mode switch. */
private const val SWITCH_CLEAR_MS = 250L
/** Flight, fresh lock: the longest hold at the circle while the glow waits for the panel's switch. */
private const val HOLD_FRESH_MAX_MS = 4200L

/** Nothing on screen: make the state say so too. */
private suspend fun OState.clearAll(c: IslandController, geo: OGeo) {
    pillW.snapTo(0f); pillH.snapTo(0f); content.snapTo(0f); landAlpha.snapTo(1f); pillDy.snapTo(0f)
    dragX.snapTo(0f); dragY.snapTo(0f)
    morph = null
    cards.clear()
    pill = null
    measured.clear()
    c.footprint(geo, 0f)
    c.log("oppo: settled hidden")
}

private suspend fun OState.showStack(c: IslandController, geo: OGeo, t: Target.Stack) = coroutineScope {
    untuck(c)
    val fresh = cards.none { it.shown }
    // Cards that went away: fade in place; the others then slide up (see CardsLayer).
    cards.filter { it.id !in t.ids && it.shown }.forEach { cd ->
        cd.leaving = true
        launch { cd.fade.animateTo(0f, tween(100)); cards.remove(cd) }
    }
    cards.removeAll { it.warm && it.id !in t.ids }
    // New cards (reusing ones composed on touch-down).
    val added = mutableListOf<String>()
    t.ids.forEach { id ->
        val existing = cards.firstOrNull { it.id == id && !it.leaving }
        when {
            existing == null -> c.liveById(id)?.let { cards += CardAnim(id, it); added += id }
            existing.warm -> { existing.warm = false; added += id }
        }
    }
    // Order like the target (leaving cards keep their place in the list; they're out of the stack).
    val order = t.ids.withIndex().associate { it.value to it.index }
    val sorted = cards.sortedBy { order[it.id] ?: -1 }
    if (sorted != cards.toList()) { cards.clear(); cards.addAll(sorted) }
    // Music in the pill expanding into its card: its album art leaves the pill's art circle and travels
    // into the card's art spot (ArtMorph). Taken over in this frame, so the pill's art never fades in place.
    val pillId = pill?.activityId
    val pillArt = pillId?.takeIf { fresh && pillW.value >= 1f && content.value > 0.5f && it in added }?.let { id ->
        val a = c.liveById(id)
        ((a?.leading as? Glyph.Picture)?.bitmap)?.takeIf { a.kind == ActivityKind.MEDIA }
    }
    val morphCard = pillArt?.let { cards.firstOrNull { cd -> cd.id == pillId && cd.shown } }
    if (pillArt != null && morphCard != null) {
        val w = pill?.key?.let { measured[it]?.toFloat() } ?: pillW.value
        val artD = ART.value * geo.density
        val pad = ART_INSET_X.value * geo.density
        morph = ArtMorph(morphCard, pillArt.asImageBitmap(), toCard = true, from = geo.pillArtRect(w), fromCard = 0f, d0 = artD)
            .also { m ->
                // Carried by the card as it drops and grows (inside its shape), ending exactly on its art.
                m.to = { if (morphCard.finalH > 0f) anchorIn(morphCard.rect(geo, kpW), artD, pad, geo.hole * 0.5f) else null }
            }
    } else morph?.let { m ->
        // Caught mid-way (a re-run of the stack): keep going to the card it belongs to, else drop it.
        if (!(m.toCard && m.card.shown && cards.contains(m.card))) morph = null
    }
    // The pill squeezes a little and drains into the camera while the drops fall out (and any
    // pill left over from an interrupted expand drains too). Its content stays composed (only
    // faded) so collapsing back doesn't have to rebuild it.
    if (pillW.value > 0f || content.value > 0f) {
        launch { contentOut(120) }
        launch {
            if (fresh) pillW.animateTo(pillW.value * 0.94f, tween(25))
            launch { pillH.animateTo(geo.hole * 0.5f, tween(300, easing = LinearEasing)) }
            pillW.animateTo(0f, tween((pillW.value / (0.85f * geo.unit)).roundToInt().coerceIn(120, 340), easing = LinearEasing))
        }
    }
    // Wait until the new cards have been measured, then drop them, the lowest first.
    withTimeoutOrNull(300) { snapshotFlow { added.all { id -> (cards.firstOrNull { it.id == id }?.finalH ?: 0f) > 0f } }.first { it } }
    val drops = cards.filter { it.id in added }
    val userTap = fresh && android.os.SystemClock.uptimeMillis() - c.userExpandAt < 1000
    // Lowest first; each next ≈ 12 ms later. Black while falling; then the material and content
    // come in bottom card first, working up (the card nearest the island last).
    drops.reversed().forEachIndexed { i, cd ->
        launch {
            delay(i * CASCADE_MS)
            cd.drop(fresh && !pillGone(), revealDelay = 120L + i * 35L) { if (i == 0 && userTap) c.haptic(Haptic.Pinch) }
        }
    }
    // The travelling art: off with its card's drop (the drop's lobe first), lands as the card settles.
    morph?.takeIf { it.toCard }?.let { m ->
        launch {
            val i = drops.reversed().indexOf(m.card).coerceAtLeast(0)
            delay(i * CASCADE_MS + 40L)
            m.p.animateTo(1f, spring(dampingRatio = 0.86f, stiffness = 360f))
            if (morph === m) morph = null
        }
    }
    // Cards caught mid-merge (or mid-drop) grow back from wherever they are.
    cards.filter { it.shown && it.id !in added && (it.mode != CardMode.Drop || it.inflate.value < 1f || it.content.value < 1f) }
        .forEach { cd -> launch { cd.regrowFrom(geo, kpW) } }
    c.log("oppo: settled stack ${t.ids}")
}

private fun OState.pillGone() = pillW.value < 1f

private suspend fun CardAnim.drop(fromPill: Boolean, revealDelay: Long = 120L, onPinch: () -> Unit = {}) = coroutineScope {
    mode = CardMode.Drop
    if (lobe.value < 1f) lobe.animateTo(1f, tween(if (fromPill) 60 else 80, easing = LinearEasing))
    onPinch()
    launch { delay(revealDelay); tint.animateTo(1f, tween(130, easing = LinearEasing)) }
    launch { delay(revealDelay + 10); content.animateTo(1f, tween(150, easing = LinearEasing)) }
    inflate.animateTo(1f, spring(dampingRatio = 0.78f, stiffness = 420f))
}

private suspend fun CardAnim.regrowFrom(geo: OGeo, kpW: Float) = coroutineScope {
    from = rect(geo, kpW)
    mode = CardMode.Regrow
    regrow.snapTo(0f)
    fade.snapTo(1f)
    launch { drag.animateTo(0f, spring(dampingRatio = 0.8f, stiffness = 500f)) }
    launch { tint.animateTo(1f, tween(200)) }
    launch { content.animateTo(1f, tween(300, easing = LinearEasing)) }
    regrow.animateTo(1f, spring(dampingRatio = 0.75f, stiffness = 420f))
}

/** Cards darken, shrink up into the camera and merge; then the pill comes back (or not). */
private suspend fun OState.mergeCards(c: IslandController, geo: OGeo, toPill: Boolean) {
    // An app is growing out of a card: the cards just fade in place (a merge back into the
    // island at the same time read as a second animation).
    if (android.os.SystemClock.uptimeMillis() - c.launchAt < 600) {
        val going = cards.filter { it.shown }
        coroutineScope { going.forEach { cd -> launch { cd.fade.animateTo(0f, tween(110)) } } }
        morph = null
        cards.removeAll(going)
        cards.removeAll { it.warm || it.leaving }
        if (toPill) { setPill(c); content.snapTo(0f) }
        return
    }
    var restW = geo.holeW * 2.6f
    if (toPill) {
        val same = pill?.key == keyOf(c.display)
        if (!same) { setPill(c); content.snapTo(0f) }
        pill?.key?.let { restW = awaitWidth(it, geo) }
    }
    kpW = restW * 0.78f
    val merging = cards.filter { it.shown }
    // Collapsing into music in the pill: the card's album art travels back into the pill's art circle
    // (ArtMorph) instead of fading out with the card while the pill fades its own in.
    val prev = morph
    val back = if (!toPill) null else pill?.activityId?.let { id ->
        val cd = merging.firstOrNull { it.id == id } ?: return@let null
        val a = c.liveById(id) ?: cd.last
        val bmp = (a.leading as? Glyph.Picture)?.bitmap?.takeIf { a.kind == ActivityKind.MEDIA } ?: return@let null
        val start = prev?.takeIf { it.card === cd }
        val inset = (geo.h - geo.hole) / 2
        val rest = geo.pillArtRect(restW)
        ArtMorph(cd, bmp.asImageBitmap(), toCard = false, from = start?.rect() ?: geo.cardArtRect(cd),
            fromCard = start?.cardness() ?: 1f, d0 = ART.value * geo.density).also { m ->
            // Carried inside the merging card, then inside the pill as it grows back, ending on the
            // pill's art circle (where the pill's own art is laid out).
            fun carrier(): R4 = if (cards.contains(cd)) cd.rect(geo, kpW) else {
                val pw = pillW.value; val ph = min(pillH.value, pw)
                R4(geo.cx - pw / 2, geo.cy + pillDy.value - ph / 2, geo.cx + pw / 2, geo.cy + pillDy.value + ph / 2)
            }
            m.to = {
                if (!cards.contains(cd) && pillW.value >= restW) rest
                else anchorIn(carrier(), geo.hole, inset, geo.hole * 0.5f)
            }
            m.within = { if (!cards.contains(cd) && pillW.value >= restW) null else carrier() }
            m.margin = inset
        }
    }
    morph = back
    cards.removeAll { it.warm || it.leaving }
    merging.forEach { cd -> cd.from = cd.rect(geo, kpW); cd.mode = CardMode.Merge; cd.merge.snapTo(0f) }
    // (One scope for the whole merge: the art lands while the pill grows back.)
    coroutineScope {
        // The art goes up as the cards rise and lands in the pill as it settles; it hands over to the
        // pill's own art once the pill's content is in (so the art never dims in between).
        back?.let { m ->
            launch {
                m.p.animateTo(1f, spring(dampingRatio = 0.95f, stiffness = 520f))
                withTimeoutOrNull(900) { snapshotFlow { content.value }.first { it >= 0.98f } }
                if (morph === m) morph = null
            }
        }
        coroutineScope {
            merging.forEachIndexed { i, cd ->
                // Like ColorOS: content dims and the material turns back to black, top card first;
                // then the cards narrow and rise into the island one after another and merge.
                launch { delay(i * 15L); cd.content.animateTo(0f, tween(90)) }
                launch { delay(i * 15L); cd.tint.animateTo(0f, tween(100, easing = LinearEasing)) }
                launch {
                    delay(i * 18L)
                    cd.merge.animateTo(1f, tween(150, easing = LinearEasing))
                    cd.merge.animateTo(2f, tween(100, easing = LinearOutSlowInEasing))
                }
            }
            // The dot comes back first (from whatever is left of the pill) and reaches for the card.
            val dot = geo.dot
            if (pillW.value < geo.hole * 0.7f) { pillW.snapTo(geo.hole * 0.7f); pillH.snapTo(geo.hole * 0.7f) }
            launch { pillH.animateTo(dot, tween(40)) }
            pillW.animateTo(dot, tween(40))
            if (toPill) pillW.animateTo(geo.hole * 1.9f, tween(140, easing = FastOutSlowInEasing))
        }
        cards.removeAll(merging)
        if (toPill) {
            // The merged blob is exactly the pill's shape here (see CardAnim.rect), so swap them.
            pillW.snapTo(kpW); pillH.snapTo(geo.h * 1.5f)
            // Only when you closed it (not when it folds away on its own).
            if (android.os.SystemClock.uptimeMillis() - c.userCollapseAt < 1500) c.haptic(Haptic.Merge)
            c.footprint(geo, restW)
            grow(c, geo, restW, landing = false)
        } else {
            pillW.snapTo(geo.hole * 1.2f); pillH.snapTo(geo.hole * 1.2f)
        }
    }
}

private const val OVERSHOOT = 1.16f
/** The status bar starts making room this long before the pill grows (icons stay ahead). */
private const val ROOM_LEAD_MS = 32L
/** Pill fading in over an app's window landing in the island. */
private const val LAND_FADE_MS = 50
/** Settled cards: wash opacity over the blur behind them, and that blur's radius (px). */
private const val WASH_ALPHA = 0.92f
private const val BLUR_PX = 40f
/** Compact cards: ColorOS smoky material ≈ rgb(62,62,57) at ~74 %, corners ≈ 70 px (vs 56 media). */
private const val SMOKE_ALPHA = 0.74f
private const val COMPACT_CORNER = 1.25f
private val SMOKE = Color(0xFF3E3E39)
private val SMOKE_END = Color(0xFF3A3A37)
/** ColorOS cascade: each droplet leaves the island this long after the one below it. */
private const val CASCADE_MS = 12L
/** Status bar nudge per px of the pill's change on each side (ColorOS ≈ 2 px at 720 for ±22 px). */
private const val NUDGE = 0.3f
private const val HIDE_DEBOUNCE_MS = 120L
private const val FAST_HIDE_MS = 190L
private const val LONG_PRESS_MS = 500L

// ---------------------------------------------------------------- drawing

private fun lerpF(a: Float, b: Float, t: Float) = a + (b - a) * t

private class R4(val l: Float, val t: Float, val r: Float, val b: Float) {
    val w get() = r - l
    val h get() = b - t
}

private fun lerpR(a: R4, b: R4, th: Float, tv: Float = th) =
    R4(lerpF(a.l, b.l, th), lerpF(a.t, b.t, tv), lerpF(a.r, b.r, th), lerpF(a.b, b.b, tv))

private fun centred(cx: Float, w: Float, top: Float, h: Float) = R4(cx - w / 2, top, cx + w / 2, top + h)

/** Where a card is right now, from its animation progress. */
private fun CardAnim.rect(geo: OGeo, kpW: Float): R4 {
    val y = finalTop + yOff.value + drag.value
    val f = R4(geo.cardLeft, y, geo.cardLeft + geo.cardW, y + finalH)
    val cx = geo.screenW / 2
    when (mode) {
        CardMode.Merge -> {
            val m = merge.value
            val start = from ?: f
            val km = centred(cx, finalH.coerceAtLeast(1f).let { f.w * 0.54f }, geo.pillBottom - geo.h * 0.35f, f.h * 0.5f)
            val kp = centred(cx, max(kpW, geo.hole), geo.cy - geo.h * 0.75f, geo.h * 1.5f)
            return if (m <= 1f) lerpR(start, km, m) else lerpR(km, kp, (m - 1f).coerceAtMost(1f))
        }
        CardMode.Regrow -> {
            val g = regrow.value
            return lerpR(from ?: f, f, g, g.coerceAtMost(1f))
        }
        CardMode.Drop -> Unit
    }
    val lobeW = geo.hole * 1.1f
    val k0 = centred(cx, lobeW * 0.5f, geo.cy - geo.h * 0.1f, geo.h * 0.4f)
    val k1 = centred(cx, lobeW, geo.cy, geo.h / 2 + geo.hole * 0.9f)
    // ColorOS: a separate black droplet pinches off the island and falls to its slot, widening
    // as it falls (width trails the fall, then overshoots a little).
    val k2 = centred(cx, lobeW * 1.5f, geo.pillBottom - geo.h * 0.1f, geo.h * 0.8f)
    val a = lobe.value
    val pre = if (a < 0.6f) lerpR(k0, k1, a / 0.6f) else lerpR(k1, k2, (a - 0.6f) / 0.4f)
    val b = inflate.value
    if (b <= 0f) return pre
    val bv = b.coerceAtMost(1f)
    val bw = if (b < 1f) b * b * (1.6f - 0.6f * b) else b
    return lerpR(k2, f, bw, bv)
}

/** How "settled" (card-like rather than blob-like) a card is: drives its corner radius. */
private fun CardAnim.settle(): Float = when (mode) {
    CardMode.Drop -> inflate.value.coerceIn(0f, 1f)
    CardMode.Merge -> 1f - merge.value.coerceIn(0f, 1f)
    CardMode.Regrow -> regrow.value.coerceIn(0f, 1f)
}

/** How strongly a card is still joined to the pill by the goo neck. */
private fun CardAnim.neck(): Float = when (mode) {
    CardMode.Drop -> if (inflate.value > 0f) (1f - inflate.value / 0.18f).coerceIn(0f, 1f) else 1f
    CardMode.Merge -> ((merge.value - 0.6f) / 0.4f).coerceIn(0f, 1f)
    CardMode.Regrow -> 0f
}

private val neckPath = Path()
private val cardPath = Path()

private fun DrawScope.drawShapes(st: OState, geo: OGeo) {
    val dx = st.dragX.value
    val pull = st.dragY.value
    // The pill stretches towards a sideways drag (and a little taller when pulled down).
    val pw = (st.pillW.value + abs(dx) * 0.35f) * st.pressX.value
    val ph = min(st.pillH.value, st.pillW.value) * st.pressY.value
    val pcx = geo.cx + dx
    val black = Color.Black
    // Cards (and the goo neck while a drop is still attached to the pill).
    st.cards.forEach { cd ->
        if (cd.warm || cd.finalH <= 0f || cd.shapeHidden) return@forEach
        val r0 = cd.rect(geo, st.kpW)
        val ps = cd.press.value
        val r = if (ps == 1f) r0 else R4(
            r0.l + r0.w * (1 - ps) / 2, r0.t + r0.h * (1 - ps) / 2, r0.r - r0.w * (1 - ps) / 2, r0.b - r0.h * (1 - ps) / 2)
        if (r.w <= 0.5f || r.h <= 0.5f) return@forEach
        val alpha = cd.fade.value.coerceIn(0f, 1f)
        val cc = if (cd.media || geo.concentric) geo.cardCorner else geo.cardCorner * COMPACT_CORNER
        val corner = lerpF(min(r.w, r.h) / 2, min(cc, min(r.w, r.h) / 2), cd.settle())
        val tint = cd.tint.value.coerceIn(0f, 1f)
        // Black while it drips out of the pill; the colour comes in as it detaches. Settled, the
        // card is a translucent wash (ColorOS media card) over a soft blur of what's behind it.
        // The blur region only exists once the card has its final corners: SurfaceFlinger applies
        // a new region's radius late, so a region added mid-drop showed square corners for a
        // frame. Until then the card is opaque (black → wash), as ColorOS's falling droplets are.
        val glass = st.blurOn && cd.settle() >= 0.999f && cd.mode == CardMode.Drop || st.blurOn && cd.mode == CardMode.Regrow && cd.regrow.value >= 0.999f
        val wash = if (!glass) 1f else if (cd.media) WASH_ALPHA else SMOKE_ALPHA
        // The blur drawable clears what's under it (a hole the blur shows through): draw it first,
        // then the black and the wash over it (drawn after, it erased the black: pale flashes).
        if (glass && tint > 0f) st.blur?.draw(this, cd, r.l, r.t, r.r, r.b, corner, BLUR_PX.roundToInt(), alpha * tint)
        // Black under the wash such that the card's total opacity goes from 1 to the material's
        // (never dips mid-way and shows the blur through a half-black card).
        val baseA = if (glass) 1f - tint * (1f - wash) / (1f - tint * wash).coerceAtLeast(0.001f) else 1f
        drawRoundRect(black, Offset(r.l, r.t), Size(r.w, r.h), CornerRadius(corner), alpha = alpha * baseA)
        if (tint > 0f) {
            // Rounded-rect draws with the gradients as brushes (no clipPath: an anti-aliased path
            // clip cost several ms of GPU a frame).
            val a = alpha * tint * wash
            val cr = CornerRadius(corner)
            drawRoundRect(Brush.horizontalGradient(listOf(cd.color, cd.color2), startX = r.l, endX = r.r),
                Offset(r.l, r.t), Size(r.w, r.h), cr, alpha = a)
            // Media: the art's colour bleeding softly out from behind it (top left).
            if (cd.media) {
                val gx = r.l + 58 * geo.density; val gy = r.t + 58 * geo.density
                drawRoundRect(Brush.radialGradient(0f to cd.glow.copy(alpha = 0.45f), 1f to Color.Transparent,
                    center = Offset(gx, gy), radius = r.w * 0.5f), Offset(r.l, r.t), Size(r.w, r.h), cr, alpha = alpha * tint)
            }
        }
        val neck = cd.neck()
        if (pw > 1f && neck > 0f) drawNeck(geo, pcx, pw, ph, r, alpha, neck)
    }
    // Blur regions of cards that weren't drawn this frame are cleared (else they stay on screen).
    st.blur?.endFrame(this)
    // Locking with music: the pill / media card on its way into the AOD player (its art is drawn above, FlightArt).
    st.flight?.let { f ->
        val a = f.artRect()
        val r = f.shapeRect(a)
        if (r.w > 0.5f && r.h > 0.5f) {
            val hug = f.hug.value.coerceIn(0f, 1f)
            val corner = min(lerpF(f.fromCorner, a.w / 2, hug), min(r.w, r.h) / 2)
            val alpha = (1f - f.gone.value).coerceIn(0f, 1f)
            val k = f.black.value.coerceIn(0f, 1f)
            if (k >= 1f) drawRoundRect(black, Offset(r.l, r.t), Size(r.w, r.h), CornerRadius(corner), alpha = alpha)
            else drawRoundRect(Brush.horizontalGradient(listOf(lerp(f.fromColor, black, k), lerp(f.fromColor2, black, k)), startX = r.l, endX = r.r),
                Offset(r.l, r.t), Size(r.w, r.h), CornerRadius(corner), alpha = alpha)
        }
    }
    // The pill.
    if (pw > 0.5f && ph > 0.5f) {
        val top = geo.cy + st.pillDy.value - ph / 2
        drawRoundRect(black, Offset(pcx - pw / 2, top), Size(pw, ph + pull * 0.5f), CornerRadius(ph / 2), alpha = st.landAlpha.value.coerceIn(0f, 1f))
        // "( )" brackets hugging the pill when more activities wait behind it: they spring out of
        // the pill's ends and track its width.
        val ba = st.brackets.value * st.content.value.coerceIn(0f, 1f)
        if (ba > 0.01f) {
            val bh = geo.h * 0.62f * (0.6f + 0.4f * ba)
            val bw = geo.h * 0.2f
            val gap = geo.h * 0.07f * ba - geo.h * 0.12f * (1f - ba)
            val stroke = Stroke(width = max(3f, geo.h * 0.05f), cap = androidx.compose.ui.graphics.StrokeCap.Round)
            val col = BRACKET.copy(alpha = (BRACKET.alpha * ba).coerceIn(0f, 1f))
            drawArc(col, 125f, 110f, false, Offset(pcx - pw / 2 - gap - bw / 2, geo.cy - bh / 2), Size(bw * 2, bh), style = stroke)
            drawArc(col, -55f, 110f, false, Offset(pcx + pw / 2 + gap - bw * 1.5f, geo.cy - bh / 2), Size(bw * 2, bh), style = stroke)
        }
    }
}

/** The "( )" brackets are island black (ColorOS: dark slivers hugging the pill). */
private val BRACKET = Color(0xF2000000)

/**
 * Goo neck between the pill and a card that's (nearly) touching it: two concave sides that pinch
 * in as the gap grows, like two metaballs pulling apart. The path object is reused.
 */
private fun DrawScope.drawNeck(geo: OGeo, cx: Float, pw: Float, ph: Float, r: R4, alpha: Float, strength: Float) {
    if (buildNeck(geo, cx, pw, ph, r, strength)) drawPath(neckPath, Color.Black, alpha = alpha)
}

/** Builds the goo neck into [neckPath]; false when there's no neck this frame. */
private fun buildNeck(geo: OGeo, cx: Float, pw: Float, ph: Float, r: R4, strength: Float): Boolean {
    val pb = geo.cy + ph / 2
    val gap = r.t - pb
    val maxGap = geo.hole * 0.6f
    if (gap >= maxGap || r.t < geo.cy) return false
    val half = min(pw, r.w) * 0.32f
    if (half < 1f) return false
    // Pinch: full width when overlapping, a thin waist just before it snaps.
    val pinch = if (gap <= 0f) 1f else (1f - gap / maxGap)
    val waist = half * pinch * pinch * 0.85f * strength
    val y1 = pb - ph * 0.3f
    val y2 = r.t + min(r.h * 0.4f, geo.cardCorner)
    val dy = y2 - y1
    neckPath.reset()
    neckPath.moveTo(cx - half, y1)
    neckPath.cubicTo(cx - half * 0.9f, y1 + dy * 0.3f, cx - waist, y1 + dy * 0.45f, cx - waist, y1 + dy * 0.5f)
    neckPath.cubicTo(cx - waist, y1 + dy * 0.55f, cx - half * 0.9f, y1 + dy * 0.7f, cx - half, y2)
    neckPath.lineTo(cx + half, y2)
    neckPath.cubicTo(cx + half * 0.9f, y1 + dy * 0.7f, cx + waist, y1 + dy * 0.55f, cx + waist, y1 + dy * 0.5f)
    neckPath.cubicTo(cx + waist, y1 + dy * 0.45f, cx + half * 0.9f, y1 + dy * 0.3f, cx + half, y1)
    neckPath.close()
    return true
}

/** The outline: a hairline of white around the island's black shapes (pill, cards, necks). */
private val OUTLINE = Color(0x2EFFFFFF)
private const val OUTLINE_DP = 0.9f

/**
 * Hairline around the island's shapes as one outline (merged where the pill, a neck and a card
 * touch): each shape stroked twice the hairline wide, then every shape's interior cleared, so only
 * the outer half of the strokes stays. Drawn in its own offscreen layer under the shapes (the clear
 * must not punch through anything else, and translucent cards must not show it through).
 */
private fun DrawScope.drawOutline(st: OState, geo: OGeo, k: Float) {
    val w = OUTLINE_DP * geo.density
    val stroke = Stroke(width = 2 * w)
    val dx = st.dragX.value
    val pull = st.dragY.value
    val pw = (st.pillW.value + abs(dx) * 0.35f) * st.pressX.value
    val ph = min(st.pillH.value, st.pillW.value) * st.pressY.value
    val pcx = geo.cx + dx
    for (pass in 0..1) {
        val clear = pass == 1
        fun rr(l: Float, t: Float, ww: Float, hh: Float, corner: Float, a: Float) {
            if (clear) drawRoundRect(Color.Black, Offset(l, t), Size(ww, hh), CornerRadius(corner), blendMode = BlendMode.Clear)
            else drawRoundRect(OUTLINE, Offset(l, t), Size(ww, hh), CornerRadius(corner), alpha = (k * a).coerceIn(0f, 1f), style = stroke)
        }
        st.cards.forEach { cd ->
            if (cd.warm || cd.finalH <= 0f || cd.shapeHidden) return@forEach
            val r0 = cd.rect(geo, st.kpW)
            val ps = cd.press.value
            val r = if (ps == 1f) r0 else R4(
                r0.l + r0.w * (1 - ps) / 2, r0.t + r0.h * (1 - ps) / 2, r0.r - r0.w * (1 - ps) / 2, r0.b - r0.h * (1 - ps) / 2)
            if (r.w <= 0.5f || r.h <= 0.5f) return@forEach
            val alpha = cd.fade.value.coerceIn(0f, 1f)
            val cc = if (cd.media || geo.concentric) geo.cardCorner else geo.cardCorner * COMPACT_CORNER
            val corner = lerpF(min(r.w, r.h) / 2, min(cc, min(r.w, r.h) / 2), cd.settle())
            rr(r.l, r.t, r.w, r.h, corner, alpha)
            val neck = cd.neck()
            if (pw > 1f && neck > 0f && buildNeck(geo, pcx, pw, ph, r, neck)) {
                if (clear) drawPath(neckPath, Color.Black, blendMode = BlendMode.Clear)
                else drawPath(neckPath, OUTLINE, alpha = (k * alpha).coerceIn(0f, 1f), style = stroke)
            }
        }
        if (pw > 0.5f && ph > 0.5f) {
            val top = geo.cy + st.pillDy.value - ph / 2
            rr(pcx - pw / 2, top, pw, ph + pull * 0.5f, ph / 2, st.landAlpha.value.coerceIn(0f, 1f))
        }
    }
}

/** Screen rect around everything the island shows (for the sampler), or null when nothing shows. */
private fun islandBounds(st: OState, geo: OGeo): Rect? {
    var l = Float.MAX_VALUE; var t = Float.MAX_VALUE; var r = -Float.MAX_VALUE; var b = -Float.MAX_VALUE
    val pw = st.pillW.value; val ph = min(st.pillH.value, pw)
    if (pw > 0.5f && ph > 0.5f) {
        l = geo.cx - pw / 2; r = geo.cx + pw / 2; t = geo.cy - ph / 2; b = geo.cy + ph / 2
    }
    st.cards.forEach { cd ->
        if (!cd.shown || cd.finalH <= 0f) return@forEach
        val c = cd.rect(geo, st.kpW)
        l = min(l, c.l); t = min(t, c.t); r = max(r, c.r); b = max(b, c.b)
    }
    if (r <= l || b <= t) return null
    val m = 8 * geo.density
    return Rect((l - m).roundToInt().coerceAtLeast(0), (t - m).roundToInt().coerceAtLeast(0),
        (r + m).roundToInt().coerceAtMost(geo.screenW.roundToInt()), (b + m).roundToInt())
}

// ---------------------------------------------------------------- gestures

/** Rubber band: follows the finger at first, then resists, never passing [limit]. */
private fun rubber(d: Float, limit: Float): Float =
    if (limit <= 0f) 0f else sign(d) * limit * (1f - exp(-abs(d) / (limit * 1.6f)))

@Composable
private fun PillTouch(c: IslandController, st: OState, geo: OGeo, w: Float, scope: CoroutineScope) {
    val density = LocalDensity.current
    Layout(
        content = {
            Box(Modifier.pointerInput(Unit) {
                val slop = viewConfiguration.touchSlop
                val swipe = 20.dp.toPx()
                val flingV = 700.dp.toPx()
                val limitX = 22.dp.toPx()
                val limitY = 12.dp.toPx()
                awaitEachGesture {
                    val down = awaitFirstDown()
                    c.windowRef.boostFrameRate(1500)
                    // Squash a little (wider than tall), and get the cards composed now so the
                    // tap's expand doesn't have to build them in its first frame.
                    scope.launch { st.pressX.animateTo(0.985f, tween(80)) }
                    scope.launch { st.pressY.animateTo(0.965f, tween(80)) }
                    StatusBarBridge.lean(true)
                    st.warmCards(c)
                    fun release(vx: Float = 0f) {
                        StatusBarBridge.lean(false)
                        scope.launch { st.pressX.animateTo(1f, spring(dampingRatio = 0.45f, stiffness = 700f)) }
                        scope.launch { st.pressY.animateTo(1f, spring(dampingRatio = 0.45f, stiffness = 700f)) }
                        scope.launch { st.dragX.animateTo(0f, spring(dampingRatio = 0.55f, stiffness = 450f), initialVelocity = vx * 0.5f) }
                        scope.launch { st.dragY.animateTo(0f, spring(dampingRatio = 0.6f, stiffness = 500f)) }
                    }
                    val vt = VelocityTracker()
                    vt.addPosition(down.uptimeMillis, down.position)
                    var total = Offset.Zero
                    var res = -1 // 0 tap, 1 drag, 2 cancelled
                    val inTime = withTimeoutOrNull(LONG_PRESS_MS) {
                        while (res < 0) {
                            val ev = awaitPointerEvent()
                            val ch = ev.changes.firstOrNull { it.id == down.id }
                            if (ch == null) res = 2
                            else if (!ch.pressed) { ch.consume(); res = 0 }
                            else {
                                vt.addPosition(ch.uptimeMillis, ch.position)
                                total += ch.positionChange()
                                if (total.getDistance() > slop) res = 1
                            }
                        }
                        true
                    } != null
                    when {
                        !inTime -> {
                            release()
                            IslandLaunch.source = pillRect(geo, st)
                            IslandLaunch.sourceRadius = 0f
                            IslandLaunch.sourceColor = 0xFF000000.toInt()
                            c.onLongPress()
                            do { val e = awaitPointerEvent() } while (e.changes.any { it.pressed })
                        }
                        res == 0 -> { release(); c.onTap() }
                        res == 1 -> {
                            var fired = false
                            var armed = false
                            while (true) {
                                // A light tick as the drag passes the point where letting go acts.
                                val past = abs(total.x) > swipe && abs(total.x) > abs(total.y)
                                if (past != armed) { armed = past; if (past) c.haptic(Haptic.Threshold) }
                                // Follow the finger: sideways rubber band, a stretch when pulled down.
                                val sideways = abs(total.x) >= abs(total.y)
                                scope.launch {
                                    st.dragX.snapTo(if (sideways) rubber(total.x, limitX) else 0f)
                                    st.dragY.snapTo(if (!sideways && total.y > 0) rubber(total.y, limitY) else 0f)
                                }
                                if (!fired && total.y > swipe && total.y > abs(total.x)) { fired = true; c.openShade() }
                                val e = awaitPointerEvent()
                                val ch = e.changes.firstOrNull { it.id == down.id } ?: break
                                if (!ch.pressed) break
                                vt.addPosition(ch.uptimeMillis, ch.position)
                                total += ch.positionChange()
                                ch.consume()
                            }
                            val v = vt.calculateVelocity()
                            release(v.x)
                            val flung = abs(v.x) > flingV && abs(v.x) > abs(v.y)
                            if (!fired && abs(total.x) > abs(total.y) && (abs(total.x) > swipe || flung)) c.onSwipeSideways()
                        }
                        else -> release()
                    }
                }
            })
        },
    ) { m, cons ->
        val wi = w.roundToInt()
        val hi = (geo.h + 6 * density.density).roundToInt()
        val p = m.first().measure(Constraints.fixed(wi, hi))
        layout(cons.maxWidth, cons.maxHeight) { p.place((geo.cx - w / 2).roundToInt(), geo.top.roundToInt()) }
    }
}

/** Compose the cards a tap would show, invisibly, while the finger is still down. */
private fun OState.warmCards(c: IslandController) {
    if (cards.any { it.shown }) return
    c.ordered().forEach { a -> if (cards.none { it.id == a.id }) cards += CardAnim(a.id, a).also { it.warm = true } }
}

private fun pillRect(geo: OGeo, st: OState): Rect {
    val w = st.pillW.value
    return Rect((geo.cx - w / 2).roundToInt(), geo.top.roundToInt(), (geo.cx + w / 2).roundToInt(), geo.pillBottom.roundToInt())
}

// ---------------------------------------------------------------- cards

@Composable
private fun CardsLayer(c: IslandController, st: OState, geo: OGeo) {
    val cards = st.cards.toList()
    if (cards.isEmpty()) return
    val density = LocalDensity.current
    val scheme = LocalScheme.current
    val cardScope = rememberCoroutineScope()
    val cardWdp = with(density) { geo.cardW.toDp() }
    Layout(
        content = {
            cards.forEach { cd ->
                // Keyed by the card object (ids can repeat while one copy fades out).
                key(cd) {
                    val a = c.liveById(cd.id)?.also { cd.last = it } ?: cd.last
                    // Card colours ease to a new track's colours instead of jumping. Worked out
                    // without composable calls, so every track composes the same.
                    val look = cardLook(a, c, scheme)
                    val tint by animateColorAsState(look.base, tween(420), label = "tint")
                    val tint2 by animateColorAsState(look.end, tween(420), label = "tint2")
                    val glow by animateColorAsState(look.glow, tween(420), label = "glow")
                    val bd = remember(look.backdrop) { look.backdrop?.asImageBitmap() }
                    cd.color = tint
                    cd.color2 = tint2
                    cd.glow = glow
                    cd.backdrop = bd
                    cd.media = a.kind == ActivityKind.MEDIA
                    LaunchedEffect(cd) { st.blur?.prepare(cd) }
                    // Slide up when a card above goes away (after it has faded).
                    LaunchedEffect(cd) {
                        var last = Float.NaN
                        snapshotFlow { cd.finalTop }.collect { t ->
                            if (!last.isNaN() && t != last && cd.inflate.value > 0.5f && !cd.warm) {
                                cd.yOff.snapTo(cd.yOff.value + last - t)
                                cd.yOff.animateTo(0f, spring(dampingRatio = 0.85f, stiffness = 380f))
                            }
                            last = t
                        }
                    }
                    Box(
                        Modifier
                            .graphicsLayer {
                                if (cd.warm) { alpha = 0f; return@graphicsLayer }
                                // Card-level: a quick blur-in; the elements then stagger (LocalReveal).
                                val v = cd.content.value.coerceIn(0f, 1f)
                                alpha = (v * 2.5f).coerceAtMost(1f) * cd.fade.value.coerceIn(0f, 1f)
                                // No card-sized blur (≈5 ms a frame on the RenderThread): the elements'
                                // own staggered fade / rise / scale does the reveal.
                                translationY = cd.yOff.value + cd.drag.value
                                scaleX = cd.press.value; scaleY = cd.press.value
                            }
                            .pointerInput(cd.id) {
                                val slop = viewConfiguration.touchSlop
                                val pullLimit = 28.dp.toPx()
                                val fire = 22.dp.toPx()
                                awaitEachGesture {
                                    val down = awaitFirstDown(requireUnconsumed = false)
                                    if (cd.warm) return@awaitEachGesture
                                    cardScope.launch { cd.press.animateTo(0.975f, tween(90)) }
                                    var total = Offset.Zero
                                    var moved = false
                                    while (true) {
                                        val e = awaitPointerEvent()
                                        val ch = e.changes.firstOrNull { it.id == down.id } ?: break
                                        if (!ch.pressed) {
                                            if (!moved && !ch.isConsumed) {
                                                val r = cd.rect(geo, st.kpW)
                                                IslandLaunch.source = Rect(r.l.roundToInt(), r.t.roundToInt(), r.r.roundToInt(), r.b.roundToInt())
                                                IslandLaunch.sourceColor = cd.color.toArgb()
                                                IslandLaunch.sourceRadius = if (cd.media || geo.concentric) geo.cardCorner else geo.cardCorner * COMPACT_CORNER
                                                c.onCardTap(cd.id)
                                            }
                                            break
                                        }
                                        total += ch.positionChange()
                                        if (total.getDistance() > slop) moved = true
                                        // Swipe up: the card follows a little (rubber band), then collapses.
                                        if (-total.y > slop && -total.y > abs(total.x)) {
                                            st.cards.forEach { o -> cardScope.launch { o.drag.snapTo(rubber(total.y + slop, pullLimit)) } }
                                            if (-total.y > fire) {
                                                c.collapse(feedback = true)
                                                break
                                            }
                                        }
                                    }
                                    if (!moved || -total.y <= fire) st.cards.forEach { o -> springBack(cardScope, o) }
                                    cardScope.launch { cd.press.animateTo(1f, spring(dampingRatio = 0.5f, stiffness = 600f)) }
                                }
                            },
                    ) {
                        CompositionLocalProvider(
                            LocalReveal provides { if (cd.warm) 0f else cd.content.value },
                            LocalCardDrag provides { cd.drag.value },
                            LocalCardAccent provides look.accent,
                            // One album art: while the island's travelling art (expand / collapse / AOD
                            // flight) stands in for this card's, the card doesn't draw its own.
                            LocalArtHidden provides { st.morph?.card === cd || st.flight != null },
                        ) {
                            ExpandedCard(a, c, width = cardWdp, topPad = 20.dp, oppo = true)
                        }
                    }
                }
            }
        },
    ) { ms, cons ->
        val ps = ms.map { it.measure(Constraints(maxWidth = geo.cardW.roundToInt())) }
        var y = geo.cardTop
        cards.forEachIndexed { i, cd ->
            if (cd.leaving) return@forEachIndexed
            cd.finalTop = y
            cd.finalH = ps[i].height.toFloat()
            if (!cd.warm) y += ps[i].height + geo.cardGap
        }
        layout(cons.maxWidth, cons.maxHeight) {
            cards.forEachIndexed { i, cd -> ps[i].place(geo.cardLeft.roundToInt(), cd.finalTop.roundToInt()) }
        }
    }
}

private fun springBack(scope: CoroutineScope, cd: CardAnim) {
    if (cd.drag.value != 0f) scope.launch { cd.drag.animateTo(0f, spring(dampingRatio = 0.6f, stiffness = 500f)) }
}

/**
 * Solid Material You card colour: from the album art for media, else tinted by the activity.
 * A plain function on purpose: it used to be a composable that returned from inside an inline
 * lambda (`palette?.let { return … }`), and whether it did changed with every track (palette not
 * ready yet), which corrupted Compose's slot table and crashed SystemUI on "next track".
 */
private fun cardTint(a: LiveActivity, s: androidx.compose.material3.ColorScheme): Color {
    val palette = if (a.kind == ActivityKind.MEDIA) a.media?.palette else null
    if (palette != null) return Color(palette.container)
    val accent = when (val g = a.leading) {
        is Glyph.Vector -> toneColor(g.tone, s)
        is Glyph.Glow -> toneColor(g.tone, s)
        is Glyph.Mono -> g.argb?.let { Color(it) } ?: s.primary
        else -> s.primary
    }
    return lerp(s.surfaceContainerHigh, accent, 0.14f)
}

/** A card's colours: gradient base → end, accent (buttons, rings), glow (bloom), media backdrop. */
private class CardLook(val base: Color, val end: Color, val accent: Color, val glow: Color, val backdrop: Bitmap?)

private fun hsv(h: Float, s: Float, v: Float) =
    Color(android.graphics.Color.HSVToColor(floatArrayOf(((h % 360) + 360) % 360, s.coerceIn(0f, 1f), v.coerceIn(0f, 1f))))

/**
 * ColorOS media-card colours from one colour: a dark, desaturated wash (≈ L 25–30 %) warmer on the
 * left, slightly cooler on the right; the colour itself (brighter) bleeds from the top-left corner.
 */
private fun lookFrom(c: Color, accent: Color? = null): CardLook {
    val hsvA = FloatArray(3)
    android.graphics.Color.colorToHSV(c.toArgb(), hsvA)
    val h = hsvA[0]
    val grey = hsvA[1] < 0.08f
    val s = if (grey) 0.04f else (hsvA[1] * 0.7f).coerceIn(0.32f, 0.5f)
    return CardLook(hsv(h, s * 1.1f, 0.36f), hsv(h - 18f, s * 0.85f, 0.31f),
        accent ?: hsv(h, (s * 1.6f).coerceAtMost(0.7f), 0.97f), hsv(h, if (grey) 0.05f else (s * 1.8f).coerceAtMost(0.8f), 0.62f), null)
}

/**
 * Each kind of card has its own colour: media the album art's, calls green, torch amber, hotspot
 * teal, recording red, timers and Live Updates the app's own colour; Monet when nothing is known.
 */
private fun cardLook(a: LiveActivity, c: IslandController, s: androidx.compose.material3.ColorScheme): CardLook {
    val p = a.media?.palette
    if (a.kind == ActivityKind.MEDIA && p != null) return lookFrom(Color(p.container), Color(p.accent))
    fun smoke(accent: Color) = CardLook(SMOKE, SMOKE_END, accent, Color.Transparent, null)
    return when (a.kind) {
        ActivityKind.CALL -> smoke(Color(0xFF34C759))
        ActivityKind.FLASHLIGHT -> smoke(Color(0xFFFFB238))
        ActivityKind.HOTSPOT -> smoke(Color(0xFF2FD3C0))
        ActivityKind.SCREEN_RECORD -> smoke(Color(0xFFF2473A))
        ActivityKind.TIMER -> smoke(Color(0xFF3D8BFF))
        else -> {
            val appColor = a.pkg?.let { c.appPalette(it) }?.vibrant?.let { Color(it) }
            smoke(appColor?.let { lookFrom(it).accent } ?: s.primary)
        }
    }
}

private fun toneColor(t: Tone, s: androidx.compose.material3.ColorScheme): Color = when (t) {
    Tone.Primary -> s.primary
    Tone.Secondary -> s.secondary
    Tone.Tertiary -> s.tertiary
    Tone.Positive -> Expressive.Positive
    Tone.Negative -> Expressive.Negative
    Tone.Muted -> s.onSurfaceVariant
    Tone.OnSurface -> s.onSurface
    Tone.ClockBlue -> Color(0xFF4A86FF)
    Tone.NavGreen -> Color(0xFF4ADE80)
}

// ---------------------------------------------------------------- pill content

@Composable
private fun PillRow(c: IslandController, pc: PillContent, geo: OGeo, st: OState, onWidth: (Int) -> Unit) {
    val density = LocalDensity.current
    val hDp = with(density) { geo.h.toDp() }
    val parts: Triple<Glyph, Trailing, ActivityKind?>? = when (val d = pc.snapshot) {
        is Display.Event -> Triple(d.event.leading, d.event.trailing, null)
        is Display.Compact -> {
            val a = pc.activityId?.let { c.liveById(it) } ?: d.activity
            Triple(a.leading, a.trailing, a.kind)
        }
        else -> null
    }
    if (parts == null) return
    val (leading, trailing, kind) = parts
    // The two sides come in one after the other (glyph first), each with a small scale.
    val lead = Modifier.graphicsLayer {
        // Flying into the AOD player: the flight draws this art (same place at its first frame).
        if (st.flight != null) { alpha = 0f; return@graphicsLayer }
        // Expanding / collapsing: the art is the travelling one (ArtMorph) until it has landed here.
        if (st.morph != null && kind == ActivityKind.MEDIA) { alpha = 0f; return@graphicsLayer }
        val p = (st.content.value / 0.75f).coerceIn(0f, 1f)
        alpha = p; scaleX = 0.85f + 0.15f * p; scaleY = scaleX
    }
    val trail = Modifier.graphicsLayer {
        val p = ((st.content.value - 0.2f) / 0.8f).coerceIn(0f, 1f)
        alpha = p; scaleX = 0.85f + 0.15f * p; scaleY = scaleX
    }
    Box(Modifier.onSizeChanged { onWidth(it.width) }) {
        when {
            trailing is Trailing.Charging -> ChargingRow(trailing, geo)
            kind == ActivityKind.MEDIA -> MediaRow(leading, trailing, geo, lead, trail)
            else -> GenericRow(leading, if (kind == ActivityKind.FLASHLIGHT) Trailing.Text("On", Tone.Tertiary) else trailing, geo, hDp, lead, trail)
        }
    }
}

/** Two sides of the camera of equal width (the wider one wins), camera gap in the middle. */
@Composable
private fun TwoSides(geo: OGeo, minSide: Float, left: @Composable () -> Unit, right: @Composable () -> Unit) {
    Layout(content = { Box { left() }; Box { right() } }) { (l, r), _ ->
        val h = geo.h.roundToInt()
        val lp = l.measure(Constraints(maxHeight = h))
        val rp = r.measure(Constraints(maxHeight = h))
        val side = maxOf(lp.width, rp.width, minSide.roundToInt())
        val gap = geo.holeW.roundToInt()
        layout(side * 2 + gap, h) {
            lp.place(0, (h - lp.height) / 2)
            rp.place(side * 2 + gap - rp.width, (h - rp.height) / 2)
        }
    }
}

@Composable
private fun GenericRow(leading: Glyph, trailing: Trailing, geo: OGeo, hDp: Dp, lead: Modifier, trail: Modifier) {
    TwoSides(
        geo, minSide = geo.h * IslandGeometry.LEAD_W,
        left = {
            Box(lead) {
                if (leading is Glyph.Glow) GlowDisc(leading, geo.h)
                else Box(Modifier.size(hDp, hDp).layoutPad(geo.h * IslandGeometry.LEAD_PAD, 0f), contentAlignment = Alignment.CenterStart) {
                    GlyphView(leading, hDp * IslandGeometry.GLYPH)
                }
            }
        },
        right = {
            Box(trail.height(hDp).layoutPad(geo.h * IslandGeometry.TRAIL_PAD * 0.3f, geo.h * IslandGeometry.TRAIL_PAD), contentAlignment = Alignment.CenterEnd) {
                OppoTrailing(trailing, hDp)
            }
        },
    )
}

/** Trailing content; changing numbers roll (timer digits, percentages). */
@Composable
private fun OppoTrailing(t: Trailing, h: Dp) {
    val fontSize = (h.value * 0.42f).androidx_sp()
    when (t) {
        is Trailing.Chrono -> RollingText(chronoText(t.base, t.countDown), Expressive.text(fontSize, color = t.tone.color(), tabular = true))
        is Trailing.Level -> RollingText("${t.percent}%", Expressive.text(fontSize, FontWeight.SemiBold, Expressive.Positive, tabular = true))
        is Trailing.Text -> if (t.text.length <= 8) RollingText(t.text, Expressive.text(fontSize, color = t.tone.color(), tabular = true))
            else TrailingView(t, h)
        else -> TrailingView(t, h)
    }
}

private fun Float.androidx_sp() = androidx.compose.ui.unit.TextUnit(this, androidx.compose.ui.unit.TextUnitType.Sp)

/**
 * Text whose characters roll when they change: the old one slides up and blurs out, the new one
 * comes up from below (timer digits, percentages). Unchanged characters stay put.
 */
@Composable
internal fun RollingText(text: String, style: TextStyle) {
    Row {
        text.forEachIndexed { i, ch -> key(i, text.length) { RollingChar(ch, style) } }
    }
}

@Composable
private fun RollingChar(ch: Char, style: TextStyle) {
    var shown by remember { mutableStateOf(ch) }
    var previous by remember { mutableStateOf<Char?>(null) }
    val p = remember { Animatable(1f) }
    var hPx by remember { mutableIntStateOf(0) }
    LaunchedEffect(ch) {
        if (ch == shown) return@LaunchedEffect
        previous = shown
        shown = ch
        try {
            p.snapTo(0f)
            p.animateTo(1f, spring(dampingRatio = 0.8f, stiffness = 520f))
        } finally {
            // Interrupted by the next tick (a stopwatch ticks constantly): never leave the old
            // digit stranded mid-roll.
            previous = null
        }
    }
    // Clipped to its own line box: a rolling digit never draws above or below the text line.
    Box(Modifier.onSizeChanged { hPx = it.height }.clipToBounds()) {
        previous?.let { old ->
            BasicText(old.toString(), style = style, modifier = Modifier.graphicsLayer {
                val v = p.value.coerceIn(0f, 1f)
                translationY = -v * hPx * 0.55f
                alpha = 1f - v
            })
        }
        BasicText(shown.toString(), style = style, modifier = Modifier.graphicsLayer {
            if (previous == null) return@graphicsLayer
            val v = p.value
            translationY = (1f - v) * hPx * 0.55f
            alpha = v.coerceIn(0f, 1f)
        })
    }
}

/** Horizontal padding in px. */
private fun Modifier.layoutPad(start: Float, end: Float) = this.layout { m, c ->
    val s = start.roundToInt(); val e = end.roundToInt()
    val p = m.measure(c.copy(minWidth = 0, maxWidth = if (c.hasBoundedWidth) (c.maxWidth - s - e).coerceAtLeast(0) else c.maxWidth))
    layout(p.width + s + e, p.height) { p.place(s, 0) }
}

/** Flashlight: a glowing accent disc as tall as the pill, flush with its left end. */
@Composable
private fun GlowDisc(g: Glyph.Glow, hPx: Float) {
    val density = LocalDensity.current
    val accent = g.tone.color()
    val d = with(density) { hPx.toDp() }
    Box(Modifier.size(d), contentAlignment = Alignment.Center) {
        Canvas(Modifier.size(d)) {
            drawCircle(
                Brush.radialGradient(
                    0f to accent.copy(alpha = 0.95f), 0.45f to accent.copy(alpha = 0.55f), 1f to Color.Transparent,
                    center = center, radius = size.minDimension / 2,
                ),
            )
        }
        Image(rememberVectorPainter(g.icon), null, colorFilter = ColorFilter.tint(Color.White), modifier = Modifier.size(d * 0.46f))
    }
}

/** Album art as a circle the size of the camera hole, six-bar waveform on the right. */
@Composable
private fun MediaRow(leading: Glyph, trailing: Trailing, geo: OGeo, lead: Modifier, trail: Modifier) {
    val density = LocalDensity.current
    val playing = (trailing as? Trailing.Equalizer)?.playing ?: false
    val inset = (geo.h - geo.hole) / 2
    with(density) {
        TwoSides(
            geo, minSide = inset + geo.hole + geo.h * 0.12f,
            left = {
                Box(lead.layoutPad(inset, geo.h * 0.12f)) {
                    val bmp = (leading as? Glyph.Picture)?.bitmap
                    if (bmp != null) ArtCircle(bmp, geo.hole.toDp())
                    else Box(Modifier.size(geo.hole.toDp()), contentAlignment = Alignment.Center) {
                        GlyphView(leading, (geo.hole * 0.7f).toDp())
                    }
                }
            },
            right = { Box(trail.layoutPad(geo.h * 0.12f, geo.h * 0.34f)) { Waveform(playing, geo.h) } },
        )
    }
}

/** Circular art; a new picture (art arriving late) cross-fades in with a slight scale-down. */
@Composable
private fun ArtCircle(bmp: Bitmap, size: Dp) {
    val img = remember(bmp) { bmp.asImageBitmap() }
    var current by remember { mutableStateOf(img) }
    var old by remember { mutableStateOf<ImageBitmap?>(null) }
    val p = remember { Animatable(1f) }
    LaunchedEffect(img) {
        if (img == current) return@LaunchedEffect
        old = current; current = img
        p.snapTo(0f); p.animateTo(1f, tween(260, easing = FastOutSlowInEasing))
        old = null
    }
    Box(Modifier.size(size).clip(CircleShape)) {
        old?.let { Image(it, null, contentScale = ContentScale.Crop, modifier = Modifier.size(size)) }
        Image(current, null, contentScale = ContentScale.Crop, modifier = Modifier.size(size).graphicsLayer {
            if (old == null) return@graphicsLayer
            val v = p.value
            alpha = v; scaleX = 1.12f - 0.12f * v; scaleY = scaleX
        })
    }
}

/** Static "bracket" shape before anything has played (OPPO: 26/9/14/11/16/26 of 36). */
private val WAIT_BARS = floatArrayOf(26f, 9f, 14f, 11f, 16f, 26f).map { it / 36f }
private val BAR_PERIODS = floatArrayOf(0.72f, 0.61f, 0.84f, 0.67f, 0.9f, 0.78f)
private val BAR_PERIODS2 = floatArrayOf(1.31f, 1.07f, 1.53f, 1.19f, 1.41f, 0.97f)

/**
 * Six bars with a procedural ripple: each bar mixes two of its own cycles (0.6–0.9 s and ~1.2 s)
 * with a wave travelling across, shaped with smoothstep so peaks are round. The clock speeds up /
 * slows down over ~180 ms on play / pause, so the bars glide to a stop (and stay frozen there:
 * no frames are drawn while paused). Updated at ~60 fps, which is plenty for 4 px bars.
 */
@Composable
internal fun Waveform(playing: Boolean, hPx: Float) {
    val density = LocalDensity.current
    var t by remember { mutableFloatStateOf(0f) }
    var speed by remember { mutableFloatStateOf(0f) }
    var played by remember { mutableStateOf(false) }
    // Bars ease from the waiting shape into the ripple when playback first starts.
    val mix = remember { Animatable(0f) }
    LaunchedEffect(playing) {
        if (playing && !played) { played = true; launch { mix.animateTo(1f, tween(300, easing = FastOutSlowInEasing)) } }
        val target = if (playing) 1f else 0f
        var last = 0L
        while (true) {
            val n = withFrameNanos { it }
            val dt = if (last == 0L) 0f else ((n - last) / 1e9f).coerceAtMost(0.05f)
            last = n
            speed += (target - speed) * (dt / 0.09f).coerceAtMost(1f)
            if (abs(target - speed) < 0.01f) speed = target
            t += dt * speed
            if (!playing && speed == 0f) break
            delay(9) // every other frame at 120 Hz
        }
    }
    val barW = hPx * 0.05f
    val pitch = hPx * 0.098f
    val minH = hPx * 0.1f
    val maxH = hPx * 0.41f
    val w = pitch * 5 + barW
    with(density) {
        Canvas(Modifier.size(w.toDp(), maxH.toDp())) {
            val time = t
            val m = mix.value
            for (i in 0 until 6) {
                val own = 0.5f + 0.5f * sin(2 * PI.toFloat() * time / BAR_PERIODS[i] + i * 1.3f)
                val slow = 0.5f + 0.5f * sin(2 * PI.toFloat() * time / BAR_PERIODS2[i] + i * 0.7f)
                val wave = 0.5f + 0.5f * sin(2 * PI.toFloat() * time / 1.4f - i * 0.75f)
                val raw = (0.45f * own + 0.2f * slow + 0.35f * wave).coerceIn(0f, 1f)
                val shaped = raw * raw * (3f - 2f * raw)
                val f = lerpF(WAIT_BARS[i], shaped, m)
                val bh = minH + (maxH - minH) * f
                drawRoundRect(BAR, Offset(i * pitch, (size.height - bh) / 2), Size(barW, bh), CornerRadius(barW / 2))
            }
        }
    }
}

private val BAR = Color(0xFFCCCBCB)

// ---------------------------------------------------------------- charging

private val CHARGE_GREEN = Color(0xFF3DDB5C)

/**
 * Charging capsule (notes/charging.md, mockup scene "chome"): grows out of the camera like any
 * pill, sized by its content and centred on the camera so it always fits: bolt + "Charging" left
 * of the camera, "NN%" + a battery glyph right of it. The status bar's two sides slide off the
 * screen meanwhile (StatusBarBridge.push) and come back when it goes. Content comes in label first,
 * then the value, the battery fills up to the level, then a ring of light blooms from the camera
 * and sweeps out (ease-in, ≈650 ms). A fast charger turns the label into "Fast charging" (the
 * capsule widens smoothly) and sends a second ring.
 */
@Composable
private fun ChargingRow(t: Trailing.Charging, geo: OGeo) {
    val density = LocalDensity.current
    var fast by remember { mutableStateOf(false) }
    val flare = remember { Animatable(0f) }
    val labelIn = remember { Animatable(0f) }
    val valueIn = remember { Animatable(0f) }
    val fill = remember { Animatable(0f) }
    LaunchedEffect(t) {
        StatusBarBridge.setChargingChrome(battery = true, start = true)
        delay(140)
        launch { labelIn.animateTo(1f, spring(dampingRatio = 0.8f, stiffness = 380f)) }
        delay(80)
        launch { valueIn.animateTo(1f, spring(dampingRatio = 0.8f, stiffness = 380f)) }
        launch { fill.animateTo((t.percent / 100f).coerceIn(0.04f, 1f), tween(800, easing = FastOutSlowInEasing)) }
        delay(420)
        flare.snapTo(0f); flare.animateTo(1f, tween(650, easing = LinearEasing))
        if (t.fast) {
            fast = true
            delay(120)
            flare.snapTo(0f); flare.animateTo(1f, tween(650, easing = LinearEasing))
        }
    }
    DisposableEffect(Unit) { onDispose { StatusBarBridge.setChargingChrome(false, false) } }
    val h = geo.h
    val fs = with(density) { (h * 0.33f).toSp() }
    val pad = h * 0.34f
    with(density) {
        Box(Modifier.clip(CircleShape)) {
            // Ring of light from the camera, clipped to the capsule.
            Canvas(Modifier.matchParentSize().graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }) {
                val p = flare.value
                if (p > 0f && p < 1f) {
                    val r = lerpF(geo.hole * 0.25f, size.width * 0.55f, p * p)
                    val a = (if (p < 0.12f) p / 0.12f else 1f - ((p - 0.6f) / 0.4f).coerceIn(0f, 1f))
                    val ctr = Offset(size.width / 2, size.height / 2)
                    drawCircle(Color.White.copy(alpha = 0.08f * a), r, ctr)
                    drawCircle(
                        Brush.radialGradient(
                            0f to Color.Transparent, ((r - 14 * geo.density) / r).coerceIn(0f, 1f) to Color.Transparent,
                            ((r - 4 * geo.density) / r).coerceIn(0f, 1f) to Color.White.copy(alpha = 0.9f * a),
                            1f to Color.Transparent, center = ctr, radius = r,
                        ),
                        r, ctr, blendMode = BlendMode.Plus,
                    )
                }
            }
            // ColorOS layout (notes/charging.md, frames/charging): "Charging" on the left of the camera,
            // "NN%" + a solid battery on the right, both sides the same width so the pill stays centred
            // on the camera; label from 0.35 h, value to 0.28 h from the ends. No bolt (pass 9 had one,
            // and the row was wider than the pill's 46 % cap: Compose centred the over-wide row inside
            // it, which clipped the bolt and made the pill lopsided). A label that doesn't fit its
            // side fades out before the camera ("Fast chargin…"), as on ColorOS.
            // ColorOS leaves only the hole itself free (x 511–569 for a 58 px hole), not our wider camera gap.
            val gap = geo.hole + geo.h * 0.12f
            val maxSide = ((geo.screenW * 0.46f - gap) / 2f).toInt()
            ChargeSides(
                geo, maxSide = maxSide, gapPx = gap,
                left = {
                    Box(
                        Modifier.layoutPad(h * 0.3f, h * 0.08f).graphicsLayer {
                            val v = labelIn.value
                            alpha = v.coerceIn(0f, 1f); translationX = (1f - v) * h * 0.25f
                        },
                    ) {
                        SwapText(if (fast) "Fast charging" else "Charging", Expressive.text(fs, color = CHARGE_GREEN))
                    }
                },
                right = {
                    Row(
                        Modifier.layoutPad(h * 0.08f, h * 0.26f).graphicsLayer {
                            val v = valueIn.value
                            alpha = v.coerceIn(0f, 1f); translationX = -(1f - v) * h * 0.25f
                        },
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        RollingText("${t.percent}%", Expressive.text(fs, color = CHARGE_GREEN, tabular = true))
                        Canvas(Modifier.layoutPad(h * 0.1f, 0f).size((h * 0.45f).toDp(), (h * 0.27f).toDp())) {
                            // Solid battery like ColorOS: a dim body filled to the level, small nub.
                            val nub = size.width * 0.08f
                            val gapN = size.width * 0.04f
                            val bw = size.width - nub - gapN
                            val cr = CornerRadius(size.height * 0.3f)
                            drawRoundRect(CHARGE_GREEN.copy(alpha = 0.3f), Offset.Zero, Size(bw, size.height), cr)
                            clipRect(right = bw * fill.value) { drawRoundRect(CHARGE_GREEN, Offset.Zero, Size(bw, size.height), cr) }
                            drawRoundRect(CHARGE_GREEN.copy(alpha = if (fill.value >= 0.995f) 1f else 0.3f), Offset(bw + gapN, size.height * 0.3f),
                                Size(nub, size.height * 0.4f), CornerRadius(nub / 2))
                        }
                    }
                },
            )
        }
    }
}

/**
 * The charging pill's two sides: equal width (the wider content, at most [maxSide]) so the pill is
 * symmetric about the camera; left content hugs the left end, right content the right end. Content
 * wider than its side is clipped with a soft fade at the camera end.
 */
@Composable
private fun ChargeSides(geo: OGeo, maxSide: Int, gapPx: Float, left: @Composable () -> Unit, right: @Composable () -> Unit) {
    val h = geo.h.roundToInt()
    val fadePx = geo.h * 0.3f
    var leftOver by remember { mutableStateOf(false) }
    var rightOver by remember { mutableStateOf(false) }
    Layout(content = {
        Box(Modifier.clipToBounds().graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }.drawWithContent {
            drawContent()
            if (leftOver) {
                val st = ((size.width - fadePx) / size.width).coerceIn(0f, 1f)
                drawRect(Brush.horizontalGradient(0f to Color.Black, st to Color.Black, 1f to Color.Transparent), blendMode = BlendMode.DstIn)
            }
        }) { left() }
        Box(Modifier.clipToBounds()) { right() }
    }) { (l, r), _ ->
        val ln = l.maxIntrinsicWidth(h); val rn = r.maxIntrinsicWidth(h)
        val side = maxOf(ln, rn, (geo.h * 1.2f).roundToInt()).coerceAtMost(maxSide)
        leftOver = ln > side; rightOver = rn > side
        val lp = l.measure(Constraints(minWidth = side, maxWidth = side, maxHeight = h))
        val rp = r.measure(Constraints(maxWidth = side, maxHeight = h))
        val gap = gapPx.roundToInt()
        layout(side * 2 + gap, h) {
            lp.place(0, (h - lp.height) / 2)
            rp.place(side * 2 + gap - rp.width, (h - rp.height) / 2)
        }
    }
}

/** A label that cross-fades (with a short rise) when its text changes. */
@Composable
private fun SwapText(text: String, style: TextStyle) {
    var shown by remember { mutableStateOf(text) }
    var old by remember { mutableStateOf<String?>(null) }
    val p = remember { Animatable(1f) }
    LaunchedEffect(text) {
        if (text == shown) return@LaunchedEffect
        old = shown; shown = text
        p.snapTo(0f); p.animateTo(1f, tween(240, easing = FastOutSlowInEasing))
        old = null
    }
    Box {
        old?.let { BasicText(it, style = style, maxLines = 1, softWrap = false, modifier = Modifier.graphicsLayer { alpha = 1f - p.value }) }
        BasicText(shown, style = style, maxLines = 1, softWrap = false, modifier = Modifier.graphicsLayer {
            if (old == null) return@graphicsLayer
            alpha = p.value; translationY = (1f - p.value) * 6.dp.toPx()
        })
    }
}

private fun Modifier.offsetPx(x: Float, y: Float) = this.layout { m, cons ->
    val p = m.measure(cons)
    layout(p.width, p.height) { p.place(x.roundToInt(), y.roundToInt()) }
}

/** Fades the last [px] of the content to transparent (needs an offscreen layer). */
private fun Modifier.fadeEnd(px: Float) = this.drawWithContent {
    drawContent()
    val start = ((size.width - px) / size.width).coerceIn(0f, 1f)
    drawRect(Brush.horizontalGradient(0f to Color.Black, start to Color.Black, 1f to Color.Transparent), blendMode = BlendMode.DstIn)
}

@Suppress("unused")
private val keepOrigin = TransformOrigin.Center
