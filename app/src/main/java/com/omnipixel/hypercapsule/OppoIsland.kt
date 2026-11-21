package com.omnipixel.hypercapsule

import android.graphics.Bitmap
import android.graphics.Rect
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
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.BlurEffect
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.TileMode
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.layout.layout
import androidx.compose.foundation.layout.height
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import com.omnipixel.shared.ActivityKind
import com.omnipixel.shared.IslandGeometry
import com.omnipixel.xposed.StatusBarBridge
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

/*
 * OPPO (ColorOS 16 "Fluid Cloud") style island. Measured behaviour: reference/coloros/notes/island.md.
 *
 * Everything starts and ends at the camera hole: a black dot pops over the camera, stretches
 * ~16 % past its width and relaxes; hiding shrinks linearly back into the hole. Content changes
 * blur-cross-fade with a small "breath". A tap drips the cards out of the pill (pill and cards are
 * drawn as one black shape with a goo neck between them), and they merge back into it on
 * collapse. Shapes are drawn on one Canvas from a few Animatables (read only at draw time), so
 * the morphs don't recompose; content sits on top in layers with alpha/blur.
 */

/** Geometry in window (= screen) px. */
private class OGeo(
    val hole: Float, val holeW: Float, val h: Float, val top: Float, val cx: Float, val cy: Float,
    val screenW: Float, val cardLeft: Float, val cardW: Float, val cardTop: Float, val cardGap: Float,
    val cardCorner: Float, val blur: Float, val density: Float,
) {
    val pillBottom get() = top + h
    /** OPPO's numbers are at 1080 px wide. */
    val unit get() = screenW / 1080f
}

private sealed interface Target {
    data class Hidden(val fast: Boolean) : Target
    data class Pill(val key: String) : Target
    data class Stack(val ids: List<String>) : Target
}

/** What the pill is drawing: an activity (read live by id) or a pop-up. */
private class PillContent(val key: String, val activityId: String?, val snapshot: Display)

private class CardAnim(val id: String, var last: LiveActivity) {
    val lobe = Animatable(0f)
    val inflate = Animatable(0f)
    val tint = Animatable(0f)
    val content = Animatable(0f)
    val merge = Animatable(0f)
    val fade = Animatable(1f)
    /** Slide when cards above it go away (px, relative to its final place). */
    val yOff = Animatable(0f)
    var leaving by mutableStateOf(false)
    var finalTop by mutableFloatStateOf(0f)
    var finalH by mutableFloatStateOf(0f)
    var color by mutableStateOf(Color.Black)
}

private class OState {
    val pillW = Animatable(0f)
    val pillH = Animatable(0f)
    /** 0 = content gone (blurred), 1 = sharp. */
    val content = Animatable(0f)
    val press = Animatable(1f)
    val brackets = Animatable(0f)
    var pill by mutableStateOf<PillContent?>(null)
    val measured = mutableStateMapOf<String, Int>()
    val cards = mutableStateListOf<CardAnim>()
    var handledEmerge = 0
    /** Width of the merged blob just before it flattens into the pill (set by mergeCards). */
    var kpW = 0f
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
    val geo = remember(cut, c.statusBarHeight, density.density, c.screenWidth, cfg.offsetXDp, cfg.offsetYDp, cfg.holePadHDp, cfg.holePadVDp) {
        val d = density.density
        val g = IslandGeometry.compute(cut, c.statusBarHeight, d, cfg)
        val sw = c.screenWidth.toFloat()
        val margin = 18 * d
        OGeo(
            hole = g.hole * d, holeW = g.holeW * d, h = g.h * d, top = g.top * d, cx = g.cx * d,
            cy = (g.top + g.h / 2) * d, screenW = sw, cardLeft = margin, cardW = sw - 2 * margin,
            cardTop = g.cutoutBottom * d + 10 * d, cardGap = 10 * d, cardCorner = 26 * d,
            blur = 8 * d, density = d,
        )
    }
    val st = remember { OState() }
    val scope = rememberCoroutineScope()
    IslandLaunch.view = c.windowRef.view

    // ------------------------------------------------------------ the choreography
    LaunchedEffect(geo) {
        snapshotFlow { targetOf(c) }.distinctUntilChanged().collectLatest { t ->
            runCatching {
                c.windowRef.boostFrameRate(1600)
                when (t) {
                    is Target.Hidden -> st.hide(c, geo, t.fast)
                    is Target.Pill -> st.showPill(c, geo, t)
                    is Target.Stack -> st.showStack(c, geo, t)
                }
            }.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it else c.log("oppo: $it") }
        }
    }
    // Brackets "( )" when more activities wait behind the one in the pill.
    val others = (c.display as? Display.Compact)?.bubbles?.size ?: 0
    LaunchedEffect(others > 0) { st.brackets.animateTo(if (others > 0) 1f else 0f, tween(220)) }

    val windowShown by remember { derivedStateOf { st.pillW.value > 0.5f || st.cards.isNotEmpty() } }
    LaunchedEffect(windowShown) { c.windowRef.setShown(windowShown) }

    // Touchable region: the pill at its resting size, or the stack of cards.
    val pillKey = st.pill?.key
    val restW = pillKey?.let { st.measured[it] } ?: 0
    val stackBottom = st.cards.filter { !it.leaving }.maxOfOrNull { it.finalTop + it.finalH } ?: 0f
    val stacked = st.cards.any { !it.leaving } && c.display is Display.Stack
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
        // Black shapes (and tinted cards) for every state, in one pass.
        Canvas(Modifier.fillMaxSize()) { drawShapes(st, geo) }

        // Pill content at its resting place, centred on the camera.
        st.pill?.let { pc ->
            key(pc.key) {
                Layout(
                    content = { PillRow(c, pc, geo) { w -> st.measured[pc.key] = w } },
                    modifier = Modifier.graphicsLayer {
                        val v = st.content.value
                        alpha = v.coerceIn(0f, 1f)
                        val r = (1f - v) * geo.blur
                        renderEffect = if (r > 0.5f) BlurEffect(r, r, TileMode.Decal) else null
                        val s = st.press.value
                        scaleX = s; scaleY = s
                    },
                ) { m, cons ->
                    val p = m.first().measure(Constraints())
                    layout(cons.maxWidth, cons.maxHeight) {
                        p.place((geo.cx - p.width / 2f).roundToInt(), geo.top.roundToInt())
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
    pill = PillContent(keyOf(d), (d as? Display.Compact)?.activity?.id, d)
}

private suspend fun OState.contentIn(ms: Int = 200) = content.animateTo(1f, tween(ms, easing = LinearOutSlowInEasing))
private suspend fun OState.contentOut(ms: Int = 150) = content.animateTo(0f, tween(ms, easing = FastOutLinearInEasing))

private fun IslandController.footprint(geo: OGeo, w: Float) {
    if (w <= 0f) { reportFootprint(0, 0); return }
    val reach = (w / 2f + (if ((display as? Display.Compact)?.bubbles?.isNotEmpty() == true) geo.h * 0.25f else 0f) +
        4 * geo.density).roundToInt()
    reportFootprint(reach, reach)
}

/** Stretch from the current width to ~1.16x [w], then relax to [w]; height to the pill height. */
private suspend fun OState.grow(geo: OGeo, w: Float, landing: Boolean, firstMs: Int = 280) = coroutineScope {
    launch {
        if (landing) {
            pillH.animateTo(geo.h * 1.09f, spring(dampingRatio = 0.85f, stiffness = 700f))
            pillH.animateTo(geo.h, spring(dampingRatio = 1f, stiffness = 260f))
        } else pillH.animateTo(geo.h, spring(dampingRatio = 0.95f, stiffness = 650f))
    }
    launch { delay((firstMs * 0.5f).toLong()); contentIn() }
    pillW.animateTo(w * OVERSHOOT, tween(firstMs, easing = Decelerate))
    delay(50)
    pillW.animateTo(w, tween(450, easing = Standard))
}

/** Dot over the camera (~45 ms), then stretch. */
private suspend fun OState.appear(c: IslandController, geo: OGeo) = coroutineScope {
    setPill(c)
    content.snapTo(0f)
    val key = pill?.key ?: return@coroutineScope
    val w = awaitWidth(key, geo)
    c.footprint(geo, w)
    val landing = c.emergeSeq != handledEmerge
    handledEmerge = c.emergeSeq
    val dot = geo.hole + 2 * geo.density
    pillW.snapTo(geo.hole * 0.35f); pillH.snapTo(geo.hole * 0.35f)
    launch { pillH.animateTo(dot, tween(45, easing = LinearOutSlowInEasing)) }
    pillW.animateTo(dot, tween(45, easing = LinearOutSlowInEasing))
    delay(15)
    grow(geo, w, landing)
}

private suspend fun OState.showPill(c: IslandController, geo: OGeo, t: Target.Pill) {
    if (cards.isNotEmpty()) mergeCards(c, geo, toPill = true)
    else if (pill == null || pillW.value < 1f) appear(c, geo)
    else if (pill?.key != t.key) {
        // Breath: shrink ~15 % while the old content blurs out, hold, then overshoot with the new.
        coroutineScope {
            launch { contentOut(150) }
            pillW.animateTo(pillW.value * 0.85f, tween(200, easing = LinearEasing))
        }
        setPill(c)
        val w = awaitWidth(t.key, geo)
        c.footprint(geo, w)
        delay(30)
        grow(geo, w, landing = false, firstMs = 200)
    } else {
        coroutineScope {
            launch { contentIn() }
            launch { pillH.animateTo(geo.h, spring(dampingRatio = 1f, stiffness = 500f)) }
            measured[t.key]?.let { pillW.animateTo(it.toFloat(), spring(dampingRatio = 1f, stiffness = 400f)) }
        }
    }
    // Follow later width changes (timer digits, "Fast charging"…).
    snapshotFlow { measured[t.key] ?: 0 }.collect { w ->
        if (w > 0 && abs(pillW.targetValue - w) > 1f) {
            c.footprint(geo, w.toFloat())
            pillW.animateTo(w.toFloat(), tween(220, easing = FastOutSlowInEasing))
        }
    }
}

/** Shrink linearly into the camera (~0.85 px/ms at 1080 px), content blurring out first. */
private suspend fun OState.hide(c: IslandController, geo: OGeo, fast: Boolean) {
    // An activity that's re-posted (removed and added back) shouldn't make the pill blink.
    if (!fast && pillW.value > 0.5f && cards.isEmpty()) delay(HIDE_DEBOUNCE_MS)
    StatusBarBridge.setChargingChrome(false, false)
    if (cards.isNotEmpty()) {
        if (fast) {
            coroutineScope { cards.toList().forEach { cd -> launch { cd.fade.animateTo(0f, tween(150)) } } }
            cards.clear()
        } else mergeCards(c, geo, toPill = false)
    }
    val w0 = pillW.value
    if (w0 > 0.5f) {
        val dur = if (fast) 190 else (w0 / (0.85f * geo.unit)).roundToInt().coerceIn(240, 380)
        coroutineScope {
            launch { contentOut(if (fast) 90 else 150) }
            launch { pillH.animateTo(geo.hole * 0.5f, tween(dur, easing = LinearEasing)) }
            pillW.animateTo(0f, tween(dur, easing = LinearEasing))
        }
    }
    pill = null
    c.footprint(geo, 0f)
}

private suspend fun OState.showStack(c: IslandController, geo: OGeo, t: Target.Stack) = coroutineScope {
    val fresh = cards.isEmpty()
    // Cards that went away: fade in place; the others then slide up (see CardsLayer).
    cards.filter { it.id !in t.ids && !it.leaving }.forEach { cd ->
        cd.leaving = true
        launch { cd.fade.animateTo(0f, tween(100)); cards.remove(cd) }
    }
    val added = t.ids.filter { id -> cards.none { it.id == id && !it.leaving } }
    added.forEach { id -> c.liveById(id)?.let { cards += CardAnim(id, it) } }
    // Order like the target (leaving cards keep their place in the list; they're out of the stack).
    val order = t.ids.withIndex().associate { it.value to it.index }
    val sorted = cards.sortedBy { order[it.id] ?: -1 }
    if (sorted != cards.toList()) { cards.clear(); cards.addAll(sorted) }
    if (fresh) {
        c.footprint(geo, 0f)
        // The pill squeezes a little and drains into the camera while the drops fall out.
        launch { contentOut(120) }
        launch {
            pillW.animateTo(pillW.value * 0.94f, tween(25))
            launch { pillH.animateTo(geo.hole * 0.5f, tween(300, easing = LinearEasing)) }
            pillW.animateTo(0f, tween((pillW.value / (0.85f * geo.unit)).roundToInt().coerceIn(220, 340), easing = LinearEasing))
            pill = null
        }
    }
    // Wait until the new cards have been measured, then drop them, the lowest first.
    withTimeoutOrNull(300) { snapshotFlow { added.all { id -> (cards.firstOrNull { it.id == id }?.finalH ?: 0f) > 0f } }.first { it } }
    val drops = cards.filter { it.id in added }
    drops.reversed().forEachIndexed { i, cd -> launch { delay(i * 65L); cd.drop(fresh) } }
    // Drops interrupted by an earlier target change carry on from where they stopped.
    cards.filter { !it.leaving && it.id !in added && (it.inflate.value < 1f || it.content.value < 1f || it.tint.value < 1f) }
        .forEach { cd ->
            launch {
                cd.merge.snapTo(0f)
                cd.fade.snapTo(1f)
                cd.drop(fromPill = false)
            }
        }
}

private suspend fun CardAnim.drop(fromPill: Boolean) = coroutineScope {
    if (lobe.value < 1f) lobe.animateTo(1f, tween(if (fromPill) 70 else 90, easing = LinearEasing))
    launch { tint.animateTo(1f, tween(200, easing = LinearEasing)) }
    launch { delay(90); content.animateTo(1f, tween(170, easing = LinearOutSlowInEasing)) }
    inflate.animateTo(1f, spring(dampingRatio = 0.72f, stiffness = 420f))
}

/** Cards darken, shrink up into the camera and merge; then the pill comes back (or not). */
private suspend fun OState.mergeCards(c: IslandController, geo: OGeo, toPill: Boolean) {
    var restW = geo.holeW * 2.6f
    if (toPill) {
        setPill(c)
        content.snapTo(0f)
        pill?.key?.let { restW = awaitWidth(it, geo) }
    }
    kpW = restW * 0.78f
    coroutineScope {
        cards.toList().forEach { cd ->
            launch { cd.content.animateTo(0f, tween(80)) }
            launch { cd.tint.animateTo(0f, tween(110)) }
            launch {
                delay(20)
                cd.merge.animateTo(1f, tween(150, easing = FastOutLinearInEasing))
                cd.merge.animateTo(2f, tween(100, easing = LinearOutSlowInEasing))
            }
        }
        // The dot comes back first and reaches for the card.
        val dot = geo.hole + 2 * geo.density
        pillW.snapTo(geo.hole * 0.7f); pillH.snapTo(geo.hole * 0.7f)
        launch { pillH.animateTo(dot, tween(25)) }
        pillW.animateTo(dot, tween(25))
        if (toPill) pillW.animateTo(geo.hole * 1.9f, tween(150, easing = FastOutSlowInEasing))
    }
    cards.clear()
    if (toPill) {
        pillW.snapTo(kpW); pillH.snapTo(geo.h * 1.5f)
        c.footprint(geo, restW)
        grow(geo, restW, landing = false)
    } else {
        pillW.snapTo(geo.hole * 1.2f); pillH.snapTo(geo.hole * 1.2f)
    }
}


private const val OVERSHOOT = 1.16f
private const val HIDE_DEBOUNCE_MS = 120L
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
    val f = R4(geo.cardLeft, finalTop + yOff.value, geo.cardLeft + geo.cardW, finalTop + yOff.value + finalH)
    val cx = geo.screenW / 2
    val m = merge.value
    if (m > 0f) {
        val km = centred(cx, f.w * 0.54f, geo.pillBottom - geo.h * 0.35f, f.h * 0.5f)
        val kp = centred(cx, max(kpW, geo.hole), geo.cy - geo.h * 0.75f, geo.h * 1.5f)
        return if (m <= 1f) lerpR(f, km, m) else lerpR(km, kp, (m - 1f).coerceAtMost(1f))
    }
    val lobeW = geo.hole * 1.1f
    val k0 = centred(cx, lobeW * 0.5f, geo.cy - geo.h * 0.1f, geo.h * 0.4f)
    val k1 = centred(cx, lobeW, geo.cy, geo.h / 2 + geo.hole * 0.9f)
    val blobTop = max(f.t - 6 * geo.density, geo.pillBottom + 6 * geo.density)
    val k2 = centred(cx, f.w * 0.44f, blobTop, f.h * 0.49f)
    val a = lobe.value
    val pre = if (a < 0.6f) lerpR(k0, k1, a / 0.6f) else lerpR(k1, k2, (a - 0.6f) / 0.4f)
    val b = inflate.value
    return if (b <= 0f) pre else lerpR(k2, f, b, b.coerceAtMost(1f))
}

private fun DrawScope.drawShapes(st: OState, geo: OGeo) {
    val press = st.press.value
    val pw = st.pillW.value * press
    val ph = min(st.pillH.value, st.pillW.value) * press
    val black = Color.Black
    // Cards (and the goo neck while a drop is still attached to the pill).
    st.cards.forEach { cd ->
        if (cd.finalH <= 0f) return@forEach
        val r = cd.rect(geo, st.kpW)
        if (r.w <= 0.5f || r.h <= 0.5f) return@forEach
        val alpha = cd.fade.value.coerceIn(0f, 1f)
        val settle = if (cd.merge.value > 0f) 1f - cd.merge.value.coerceAtMost(1f) else cd.inflate.value.coerceIn(0f, 1f)
        val corner = lerpF(min(r.w, r.h) / 2, min(geo.cardCorner, min(r.w, r.h) / 2), settle)
        val color = lerp(black, cd.color, cd.tint.value.coerceIn(0f, 1f))
        drawRoundRect(color, Offset(r.l, r.t), Size(r.w, r.h), CornerRadius(corner), alpha = alpha)
        // The neck only exists while the drop is attached: until it pinches off at the start of
        // the inflate, and again once the shrinking card reaches the pill on collapse.
        val neck = when {
            cd.merge.value > 0f -> ((cd.merge.value - 0.65f) / 0.35f).coerceIn(0f, 1f)
            cd.inflate.value > 0f -> (1f - cd.inflate.value / 0.18f).coerceIn(0f, 1f)
            else -> 1f
        }
        if (pw > 1f && neck > 0f) drawNeck(geo, pw, ph, r, alpha, neck)
    }
    // The pill.
    if (pw > 0.5f && ph > 0.5f) {
        drawRoundRect(black, Offset(geo.cx - pw / 2, geo.cy - ph / 2), Size(pw, ph), CornerRadius(ph / 2))
        // "( )" brackets hugging the pill when more activities wait behind it.
        val ba = st.brackets.value * st.content.value.coerceIn(0f, 1f)
        if (ba > 0.01f) {
            val bh = geo.h * 0.62f
            val bw = geo.h * 0.2f
            val gap = geo.h * 0.07f
            val stroke = Stroke(width = max(2f, geo.h * 0.035f))
            val col = BRACKET.copy(alpha = BRACKET.alpha * ba)
            drawArc(col, 125f, 110f, false, Offset(geo.cx - pw / 2 - gap - bw / 2, geo.cy - bh / 2), Size(bw * 2, bh), style = stroke)
            drawArc(col, -55f, 110f, false, Offset(geo.cx + pw / 2 + gap - bw * 1.5f, geo.cy - bh / 2), Size(bw * 2, bh), style = stroke)
        }
    }
}

private val BRACKET = Color(0xB3A6A6A6)

/** A metaball-style neck between the pill and a card that's (nearly) touching it. */
private fun DrawScope.drawNeck(geo: OGeo, pw: Float, ph: Float, r: R4, alpha: Float, strength: Float) {
    val pb = geo.cy + ph / 2
    val gap = r.t - pb
    val maxGap = geo.hole * 0.6f
    if (gap >= maxGap || r.t < geo.cy) return
    val half = min(pw, r.w) * 0.32f
    if (half < 1f) return
    val waist = (if (gap <= 0f) half else half * (1f - gap / maxGap) * 0.8f) * strength
    val y1 = pb - ph * 0.3f
    val y2 = r.t + min(r.h * 0.4f, geo.cardCorner)
    val cx = geo.cx
    val dy = y2 - y1
    val path = Path().apply {
        moveTo(cx - half, y1)
        cubicTo(cx - waist, y1 + dy * 0.35f, cx - waist, y1 + dy * 0.65f, cx - half, y2)
        lineTo(cx + half, y2)
        cubicTo(cx + waist, y1 + dy * 0.65f, cx + waist, y1 + dy * 0.35f, cx + half, y1)
        close()
    }
    drawPath(path, Color.Black, alpha = alpha)
}

// ---------------------------------------------------------------- gestures

@Composable
private fun PillTouch(c: IslandController, st: OState, geo: OGeo, w: Float, scope: kotlinx.coroutines.CoroutineScope) {
    val density = LocalDensity.current
    Layout(
        content = {
            Box(Modifier.pointerInput(Unit) {
                val slop = viewConfiguration.touchSlop
                val swipe = 20.dp.toPx()
                awaitEachGesture {
                    val down = awaitFirstDown()
                    c.windowRef.boostFrameRate(1500)
                    scope.launch { st.press.animateTo(PRESS_SCALE, tween(80)) }
                    fun release() = scope.launch { st.press.animateTo(1f, spring(dampingRatio = 0.6f, stiffness = 600f)) }
                    var total = Offset.Zero
                    var res = -1 // 0 tap, 1 drag, 2 cancelled
                    val inTime = withTimeoutOrNull(LONG_PRESS_MS) {
                        while (res < 0) {
                            val ev = awaitPointerEvent()
                            val ch = ev.changes.firstOrNull { it.id == down.id }
                            if (ch == null) res = 2
                            else if (!ch.pressed) { ch.consume(); res = 0 }
                            else {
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
                            c.onLongPress()
                            do { val e = awaitPointerEvent() } while (e.changes.any { it.pressed })
                        }
                        res == 0 -> { release(); c.onTap() }
                        res == 1 -> {
                            var fired = false
                            while (true) {
                                if (!fired && total.y > swipe && total.y > abs(total.x)) { fired = true; c.openShade() }
                                val e = awaitPointerEvent()
                                val ch = e.changes.firstOrNull { it.id == down.id } ?: break
                                if (!ch.pressed) break
                                total += ch.positionChange()
                                ch.consume()
                            }
                            release()
                            if (!fired && abs(total.x) > swipe && abs(total.x) > abs(total.y)) c.onSwipeSideways()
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

private fun pillRect(geo: OGeo, st: OState): Rect {
    val w = st.pillW.value
    return Rect((geo.cx - w / 2).roundToInt(), geo.top.roundToInt(), (geo.cx + w / 2).roundToInt(), geo.pillBottom.roundToInt())
}

private const val PRESS_SCALE = 0.985f

// ---------------------------------------------------------------- cards

@Composable
private fun CardsLayer(c: IslandController, st: OState, geo: OGeo) {
    val cards = st.cards.toList()
    if (cards.isEmpty()) return
    val density = LocalDensity.current
    val cardWdp = with(density) { geo.cardW.toDp() }
    Layout(
        content = {
            cards.forEach { cd ->
                key(cd.id) {
                    val a = c.liveById(cd.id)?.also { cd.last = it } ?: cd.last
                    cd.color = cardTint(a)
                    // Slide up when a card above goes away (after it has faded).
                    LaunchedEffect(cd) {
                        var last = Float.NaN
                        snapshotFlow { cd.finalTop }.collect { t ->
                            if (!last.isNaN() && t != last && cd.inflate.value > 0.5f) {
                                cd.yOff.snapTo(cd.yOff.value + last - t)
                                cd.yOff.animateTo(0f, tween(220, delayMillis = 140, easing = FastOutSlowInEasing))
                            }
                            last = t
                        }
                    }
                    Box(
                        Modifier
                            .graphicsLayer {
                                val v = cd.content.value.coerceIn(0f, 1f)
                                alpha = v * cd.fade.value.coerceIn(0f, 1f)
                                val r = (1f - v) * geo.blur
                                renderEffect = if (r > 0.5f) BlurEffect(r, r, TileMode.Decal) else null
                                translationY = cd.yOff.value
                            }
                            .pointerInput(cd.id) {
                                val slop = viewConfiguration.touchSlop
                                awaitEachGesture {
                                    val down = awaitFirstDown(requireUnconsumed = false)
                                    var total = Offset.Zero
                                    var moved = false
                                    while (true) {
                                        val e = awaitPointerEvent()
                                        val ch = e.changes.firstOrNull { it.id == down.id } ?: return@awaitEachGesture
                                        if (!ch.pressed) {
                                            if (!moved && !ch.isConsumed) {
                                                val r = cd.rect(geo, st.kpW)
                                                IslandLaunch.source = Rect(r.l.roundToInt(), r.t.roundToInt(), r.r.roundToInt(), r.b.roundToInt())
                                                c.onCardTap(cd.id)
                                            }
                                            return@awaitEachGesture
                                        }
                                        total += ch.positionChange()
                                        if (total.getDistance() > slop) moved = true
                                        // Swipe up: collapse at once (the card doesn't follow the finger).
                                        if (-total.y > slop * 1.5f && -total.y > abs(total.x)) {
                                            c.collapse(feedback = true)
                                            return@awaitEachGesture
                                        }
                                    }
                                }
                            },
                    ) {
                        ExpandedCard(a, c, width = cardWdp, topPad = 20.dp)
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
            y += ps[i].height + geo.cardGap
        }
        layout(cons.maxWidth, cons.maxHeight) {
            cards.forEachIndexed { i, cd -> ps[i].place(geo.cardLeft.roundToInt(), cd.finalTop.roundToInt()) }
        }
    }
}

/** Solid Material You card colour: from the album art for media, else tinted by the activity. */
@Composable
private fun cardTint(a: LiveActivity): Color {
    val s = LocalScheme.current
    val art = (a.leading as? Glyph.Picture)?.bitmap
    if (a.kind == ActivityKind.MEDIA && art != null) {
        val fromArt = remember(art) { artTint(art) }
        if (fromArt != null) return fromArt
    }
    val accent = when (val g = a.leading) {
        is Glyph.Vector -> g.tone.color()
        is Glyph.Glow -> g.tone.color()
        is Glyph.Mono -> g.argb?.let { Color(it) } ?: s.primary
        else -> s.primary
    }
    return lerp(s.surfaceContainerHigh, accent, 0.14f)
}

private fun artTint(b: Bitmap): Color? = runCatching {
    val src = if (b.config == Bitmap.Config.HARDWARE) b.copy(Bitmap.Config.ARGB_8888, false) else b
    val px = Bitmap.createScaledBitmap(src, 1, 1, true).getPixel(0, 0)
    val hsv = FloatArray(3)
    android.graphics.Color.colorToHSV(px, hsv)
    hsv[1] = min(hsv[1], 0.55f)
    hsv[2] = 0.30f
    Color(android.graphics.Color.HSVToColor(hsv))
}.getOrNull()

// ---------------------------------------------------------------- pill content

@Composable
private fun PillRow(c: IslandController, pc: PillContent, geo: OGeo, onWidth: (Int) -> Unit) {
    val density = LocalDensity.current
    val hDp = with(density) { geo.h.toDp() }
    val (leading, trailing, kind) = when (val d = pc.snapshot) {
        is Display.Event -> Triple(d.event.leading, d.event.trailing, null)
        is Display.Compact -> {
            val a = pc.activityId?.let { c.liveById(it) } ?: d.activity
            Triple(a.leading, a.trailing, a.kind)
        }
        else -> return
    }
    Box(Modifier.onSizeChanged { onWidth(it.width) }) {
        when {
            trailing is Trailing.Charging -> ChargingRow(c, trailing, geo)
            kind == ActivityKind.MEDIA -> MediaRow(leading, trailing, geo)
            else -> GenericRow(leading, if (kind == ActivityKind.FLASHLIGHT) Trailing.Text("On", Tone.Tertiary) else trailing, geo, hDp)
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
private fun GenericRow(leading: Glyph, trailing: Trailing, geo: OGeo, hDp: androidx.compose.ui.unit.Dp) {
    val density = LocalDensity.current
    with(density) {
        TwoSides(
            geo, minSide = geo.h * IslandGeometry.LEAD_W,
            left = {
                if (leading is Glyph.Glow) GlowDisc(leading, geo.h)
                else Box(Modifier.size(hDp, hDp).wrapStart(geo.h * IslandGeometry.LEAD_PAD), contentAlignment = Alignment.CenterStart) {
                    GlyphView(leading, hDp * IslandGeometry.GLYPH)
                }
            },
            right = {
                Box(Modifier.height(hDp).padEnd(geo.h * IslandGeometry.TRAIL_PAD), contentAlignment = Alignment.CenterEnd) {
                    TrailingView(trailing, hDp)
                }
            },
        )
    }
}

private fun Modifier.wrapStart(px: Float) = layoutPad(start = px, end = 0f)
private fun Modifier.padEnd(px: Float) = layoutPad(start = px * 0.3f, end = px)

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
private fun MediaRow(leading: Glyph, trailing: Trailing, geo: OGeo) {
    val density = LocalDensity.current
    val playing = (trailing as? Trailing.Equalizer)?.playing ?: false
    val inset = (geo.h - geo.hole) / 2
    with(density) {
        TwoSides(
            geo, minSide = inset + geo.hole + geo.h * 0.12f,
            left = {
                Box(Modifier.layoutPad(inset, geo.h * 0.12f)) {
                    when (leading) {
                        is Glyph.Picture -> Image(
                            bitmap = remember(leading.bitmap) { leading.bitmap.asImageBitmap() },
                            contentDescription = null,
                            contentScale = androidx.compose.ui.layout.ContentScale.Crop,
                            modifier = Modifier.size(geo.hole.toDp()).clip(CircleShape),
                        )
                        else -> Box(Modifier.size(geo.hole.toDp()), contentAlignment = Alignment.Center) {
                            GlyphView(leading, (geo.hole * 0.7f).toDp())
                        }
                    }
                }
            },
            right = { Box(Modifier.layoutPad(geo.h * 0.12f, geo.h * 0.34f)) { Waveform(playing, geo.h) } },
        )
    }
}

/** Static "bracket" shape before anything has played (OPPO: 26/9/14/11/16/26 of 36). */
private val WAIT_BARS = floatArrayOf(26f, 9f, 14f, 11f, 16f, 26f).map { it / 36f }
private val BAR_PERIODS = floatArrayOf(0.72f, 0.61f, 0.84f, 0.67f, 0.9f, 0.78f)

/**
 * Six bars with a procedural ripple (each on its own 0.6–0.9 s cycle plus a travelling wave).
 * The clock only runs while playing, so on pause the bars freeze where they are and no more
 * frames are drawn.
 */
@Composable
private fun Waveform(playing: Boolean, hPx: Float) {
    val density = LocalDensity.current
    var t by remember { mutableFloatStateOf(0f) }
    var played by remember { mutableStateOf(false) }
    LaunchedEffect(playing) {
        if (!playing) return@LaunchedEffect
        played = true
        var last = 0L
        while (true) withFrameNanos { n -> if (last != 0L) t += (n - last) / 1e9f; last = n }
    }
    val barW = hPx * 0.05f
    val pitch = hPx * 0.098f
    val minH = hPx * 0.1f
    val maxH = hPx * 0.41f
    val w = pitch * 5 + barW
    with(density) {
        Canvas(Modifier.size(w.toDp(), maxH.toDp())) {
            val time = t
            for (i in 0 until 6) {
                val f = if (!played) WAIT_BARS[i] else {
                    val own = 0.5f + 0.5f * sin(2 * PI.toFloat() * time / BAR_PERIODS[i] + i * 1.3f)
                    val wave = 0.5f + 0.5f * sin(2 * PI.toFloat() * time / 1.4f - i * 0.75f)
                    (0.55f * own + 0.45f * wave)
                }
                val bh = minH + (maxH - minH) * f.coerceIn(0f, 1f)
                drawRoundRect(BAR, Offset(i * pitch, (size.height - bh) / 2), Size(barW, bh), CornerRadius(barW / 2))
            }
        }
    }
}

private val BAR = Color(0xFFCCCBCB)

// ---------------------------------------------------------------- charging

private val CHARGE_GREEN = Color(0xFF3DDB5C)

/**
 * "Charging NN%" capsule ~0.41 of the screen wide; a fast charger widens it to ~0.5, pushes the
 * clock off the left edge and sends a ring of light across. The status-bar battery icon hides
 * meanwhile (restored when the capsule goes).
 */
@Composable
private fun ChargingRow(c: IslandController, t: Trailing.Charging, geo: OGeo) {
    val density = LocalDensity.current
    var wide by remember { mutableStateOf(false) }
    val flare = remember { Animatable(0f) }
    val label = remember { Animatable(1f) }
    var text by remember { mutableStateOf("Charging") }
    LaunchedEffect(t) {
        StatusBarBridge.setChargingChrome(battery = true, start = false)
        delay(700)
        if (t.fast) {
            delay(250)
            wide = true
            StatusBarBridge.setChargingChrome(battery = true, start = true)
            launch { label.animateTo(0f, tween(110)); text = "Fast charging"; label.animateTo(1f, tween(200)) }
            repeat(2) { flare.snapTo(0f); flare.animateTo(1f, tween(650, easing = FastOutSlowInEasing)) }
        } else {
            flare.animateTo(1f, tween(650, easing = FastOutSlowInEasing))
        }
    }
    DisposableEffect(Unit) { onDispose { StatusBarBridge.setChargingChrome(false, false) } }
    val w = geo.screenW * (if (wide) 0.5f else 0.41f)
    val h = geo.h
    val fs = with(density) { (h * 0.34f).toSp() }
    val sideW = (w - geo.holeW) / 2
    with(density) {
        Box(Modifier.size(w.toDp(), h.toDp()).clip(CircleShape)) {
            // Ring of light from the camera, clipped to the capsule.
            Canvas(Modifier.size(w.toDp(), h.toDp()).graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }) {
                val p = flare.value
                if (p > 0f && p < 1f) {
                    val r = lerpF(geo.hole * 0.2f, w * 0.55f, p)
                    val a = (if (p < 0.15f) p / 0.15f else 1f - (p - 0.15f) / 0.85f).coerceIn(0f, 1f)
                    val ctr = Offset(size.width / 2, size.height / 2)
                    drawCircle(Color.White.copy(alpha = 0.12f * a), r, ctr)
                    drawCircle(
                        Brush.radialGradient(
                            0f to Color.Transparent, ((r - 14 * geo.density) / r).coerceIn(0f, 1f) to Color.Transparent,
                            ((r - 4 * geo.density) / r).coerceIn(0f, 1f) to Color.White.copy(alpha = 0.95f * a),
                            1f to Color.Transparent, center = ctr, radius = r,
                        ),
                        r, ctr, blendMode = BlendMode.Plus,
                    )
                }
            }
            // Label left of the camera, faded out just before it rather than ellipsized.
            Box(
                Modifier.size((sideW - h * 0.3f).toDp(), h.toDp()).offsetPx(h * 0.32f, 0f)
                    .graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen; alpha = label.value }
                    .fadeEnd(h * 0.35f),
                contentAlignment = Alignment.CenterStart,
            ) {
                BasicText(text, style = Expressive.text(fs, color = CHARGE_GREEN), maxLines = 1, softWrap = false, overflow = TextOverflow.Clip)
            }
            // Level and battery right of the camera.
            Box(Modifier.size((sideW - h * 0.26f).toDp(), h.toDp()).offsetPx(w / 2 + geo.holeW / 2, 0f), contentAlignment = Alignment.CenterEnd) {
                androidx.compose.foundation.layout.Row(verticalAlignment = Alignment.CenterVertically) {
                    BasicText("${t.percent}%", style = Expressive.text(fs, FontWeight.SemiBold, CHARGE_GREEN, tabular = true), maxLines = 1)
                    Canvas(Modifier.size((h * 0.5f).toDp(), (h * 0.3f).toDp()).layoutPad(h * 0.08f, 0f)) {
                        val nub = size.width * 0.08f
                        val bw = size.width - nub
                        drawRoundRect(CHARGE_GREEN.copy(alpha = 0.35f), size = Size(bw, size.height), cornerRadius = CornerRadius(size.height * 0.3f))
                        drawRoundRect(CHARGE_GREEN, size = Size(bw * (t.percent / 100f).coerceIn(0.08f, 1f), size.height), cornerRadius = CornerRadius(size.height * 0.3f))
                        drawRoundRect(CHARGE_GREEN, Offset(bw + nub * 0.2f, size.height * 0.3f), Size(nub * 0.8f, size.height * 0.4f), CornerRadius(nub * 0.4f))
                    }
                }
            }
        }
    }
    // (Width changes are followed by the pill through onSizeChanged.)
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
