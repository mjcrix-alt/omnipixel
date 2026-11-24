package com.omnipixel.lockscreen

import android.animation.ValueAnimator
import android.graphics.RectF
import android.view.animation.LinearInterpolator
import android.view.animation.PathInterpolator
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.MusicNote
import androidx.compose.material.icons.rounded.SkipNext
import androidx.compose.material.icons.rounded.SkipPrevious
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.BlurEffect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.TileMode
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.omnipixel.hypercapsule.Expressive
import com.omnipixel.hypercapsule.FlatSeek
import com.omnipixel.hypercapsule.Glyph
import com.omnipixel.hypercapsule.GlyphButton
import com.omnipixel.hypercapsule.Haptic
import com.omnipixel.hypercapsule.Island
import com.omnipixel.hypercapsule.IslandController
import com.omnipixel.hypercapsule.LiveActivity
import com.omnipixel.hypercapsule.PlayPause
import com.omnipixel.hypercapsule.outputIcon
import kotlin.math.roundToInt

/**
 * Stage 4: touch & hold music in the bar -> the full lock-screen player (nowbar.md §3). The date
 * line fades first, the clock shrinks to a small centred line, the wallpaper takes a blur and the
 * album colour, the art grows out of the bar's thumbnail and a controls card unfolds under it; the
 * bar shows the next activity. Tap outside (or hold the art) to close: the exact reverse.
 * Main thread only; everything wrapped by LockScreen.guard.
 */
object LockPlayer {
    val open = mutableStateOf(false)
    /** 0..1, linear in time (550 ms open, 450 ms close); phases are cut out of it. */
    val t = mutableFloatStateOf(0f)
    val act = mutableStateOf<LiveActivity?>(null)
    @Volatile private var mediaId: String? = null
    private var anim: ValueAnimator? = null
    const val OPEN_MS = 550L
    const val CLOSE_MS = 450L
    /** t at which the art lifts off the bar's thumbnail (until then it covers the thumbnail exactly). */
    const val LIFT = 0.2f
    /** The media has left the bar: only once the art lifted off its thumbnail (opening), back at once (closing). */
    @Volatile private var lifted = false
    /**
     * This close started from the fully open player: its phases decelerate into the closed state
     * (time-reversed open curves would end at full speed, i.e. snap into the bar). An interrupted
     * open reverses on the open curves instead, so nothing jumps.
     */
    val cleanClose = mutableStateOf(false)

    /** The player's media leaves the bar while the player is open. */
    fun isOpenFor(a: LiveActivity) = lifted && a.id == mediaId

    fun tryOpen(item: BarItem): Boolean {
        var ok = false
        LockScreen.guard("playerOpen") {
            val a = (item as? BarItem.Act)?.a ?: return@guard
            if (!LockScreen.config.lockPlayer || a.media == null || !LockScreen.keyguard || LockScreen.dozing || open.value) return@guard
            LockScreen.collapseStack(animate = false)
            mediaId = a.id; act.value = a
            tint(a)
            lifted = false; cleanClose.value = false
            open.value = true
            Island.controller?.haptic(Haptic.Long)
            animate(1f)
            LockScreen.onItemsChanged()
            ok = true
        }
        return ok
    }

    fun close(animate: Boolean = true): Unit = LockScreen.guard("playerClose") {
        if (!open.value && t.floatValue == 0f) return@guard
        val was = open.value
        open.value = false
        lifted = false
        cleanClose.value = animate && was && t.floatValue >= 0.999f
        val id = mediaId
        if (animate && was) animate(0f) else { anim?.cancel(); setT(0f); mediaId = null; act.value = null }
        LockScreen.onItemsChanged()
        // The art sinks back into the bar's thumbnail: the bar must show the media again.
        if (animate && was && id != null) LockScreen.focusBar(id)
    }

    /** The bar's activities changed: follow the media (new track, state), close if it went away. */
    fun onItems(acts: List<LiveActivity>) {
        val id = mediaId ?: return
        val a = acts.firstOrNull { it.id == id }
        // The media ended: close the way a tap does (an animation already closing just runs on).
        if (a?.media == null) { if (open.value) close(animate = true); return }
        act.value = a
        tint(a)
    }

    private fun tint(a: LiveActivity) {
        val p = a.media?.palette
        LockScreen.layer()?.playerTint = p?.vibrant ?: p?.accent ?: android.graphics.Color.rgb(70, 90, 140)
    }

    private fun animate(to: Float) {
        anim?.cancel()
        val from = t.floatValue
        val ms = if (to > from) OPEN_MS else CLOSE_MS
        anim = ValueAnimator.ofFloat(from, to).apply {
            duration = (ms * kotlin.math.abs(to - from)).toLong().coerceAtLeast(1L)
            interpolator = LinearInterpolator()
            addUpdateListener { v -> LockScreen.guard("playerAnim") {
                setT(v.animatedValue as Float)
                if (to == 0f && v.animatedFraction >= 1f) { mediaId = null; act.value = null }
            } }
            start()
        }
    }

    private fun setT(v: Float) {
        t.floatValue = v
        if (open.value && !lifted && v >= LIFT) { lifted = true; LockScreen.onItemsChanged() }
        LockScreen.layer()?.let { it.playerT = v; it.playerClosing = cleanClose.value; it.invalidate() }
        LockScreen.applyFold()
        androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
    }

    fun debug() = "open=${open.value} t=${"%.2f".format(t.floatValue)} id=${mediaId != null}"
}

/** Phase curve: a spring with a small overshoot opening; a clean close settles without overshoot. */
private fun ease(p: Float, closing: Boolean) = SpringCurve.phase(p, closing)
private fun lerp(a: Float, b: Float, t: Float) = a + (b - a) * t
private fun phase(t: Float, from: Float, len: Float) = ((t - from) / len).coerceIn(0f, 1f)

/** The player's art and controls (drawn under the bar, above our canvas layer). */
@Composable
fun PlayerLayer(c: IslandController) {
    val visible by remember { derivedStateOf { LockPlayer.t.floatValue > 0.001f || LockPlayer.open.value } }
    if (!visible) return
    val a = LockPlayer.act.value ?: return
    val m = a.media ?: return
    val d = LocalDensity.current
    val sc = LockScreen.screenW.value / 1080f
    val tState = LockPlayer.t
    // The bar's thumbnail (where the art grows from): LockScreen.barRectFor, thumb THUMB_U of 48 units.
    val bar = LockScreen.barRectFor(sc)
    val u = bar.height() / 48f
    val thumbX = bar.left + LockScreen.PAD_U * u; val thumbY = bar.top + LockScreen.PAD_U * u; val thumb = LockScreen.THUMB_U * u
    val artX = 100f * sc; val artY = 430f * sc; val artS = 880f * sc
    val ctlY = artY + artS + 34f * sc
    fun dp(px: Float) = with(d) { px.toDp() }
    val wash = Color(m.palette?.container ?: 0xFF1C2431.toInt()).copy(alpha = 0.72f)

    Box(Modifier.fillMaxSize().pointerInput(Unit) { detectTapGestures(onTap = { LockPlayer.close() }) }) {
        // Art: from the bar's thumbnail to the big card (slight overshoot), blurred until it lands.
        Box(
            Modifier
                .offset { IntOffset(artX.roundToInt(), artY.roundToInt()) }
                .size(dp(artS))
                .graphicsLayer {
                    val p = phase(tState.floatValue, LockPlayer.LIFT, 1f - LockPlayer.LIFT)
                    val e = ease(p, LockPlayer.cleanClose.value)
                    transformOrigin = TransformOrigin(0f, 0f)
                    val s0 = thumb / artS
                    val s = lerp(s0, 1f, e)
                    scaleX = s; scaleY = s
                    translationX = lerp(thumbX - artX, 0f, e)
                    translationY = lerp(thumbY - artY, 0f, e)
                    // Always opaque: it lifts off / sinks into the thumbnail it exactly covers (the
                    // bar, drawn above, shows the same picture at that spot).
                    val blur = (1f - phase(tState.floatValue, 0.5f, 0.3f)) * 28f * sc
                    renderEffect = if (blur > 0.5f) BlurEffect(blur, blur, TileMode.Decal) else null
                    clip = true
                    // Local radius (it scales with the layer): the thumbnail's 9 units at the start, 40 px at the end.
                    shape = RoundedCornerShape(dp(lerp(9f * u / s0.coerceAtLeast(0.01f), 40f * sc, e.coerceIn(0f, 1f))))
                }
                .pointerInput(Unit) { detectTapGestures(onLongPress = { LockPlayer.close() }, onTap = { }) },
        ) {
            // A new track cross-fades its art.
            androidx.compose.animation.Crossfade((a.leading as? Glyph.Picture)?.bitmap, animationSpec = androidx.compose.animation.core.tween(320), label = "art") { bmp ->
                if (bmp != null) Image(remember(bmp) { bmp.asImageBitmap() }, null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
                else Box(Modifier.fillMaxSize().background(wash), contentAlignment = Alignment.Center) {
                    Image(rememberVectorPainter(Icons.Rounded.MusicNote), null, colorFilter = ColorFilter.tint(Color.White), modifier = Modifier.size(dp(260f * sc)))
                }
            }
        }
        // Controls: unfold under the art.
        Column(
            Modifier
                .offset { IntOffset(artX.roundToInt(), ctlY.roundToInt()) }
                .width(dp(artS))
                .graphicsLayer {
                    val p = phase(tState.floatValue, 0.45f, 0.45f)
                    val e = ease(p, LockPlayer.cleanClose.value)
                    transformOrigin = TransformOrigin(0.5f, 0f)
                    alpha = p
                    scaleY = lerp(0.82f, 1f, e); scaleX = lerp(0.94f, 1f, e)
                    translationY = (1f - e) * 40f * sc
                    val blur = (1f - phase(tState.floatValue, 0.55f, 0.25f)) * 20f * sc
                    renderEffect = if (blur > 0.5f) BlurEffect(blur, blur, TileMode.Decal) else null
                }
                .clip(RoundedCornerShape(dp(40f * sc)))
                .background(wash)
                .pointerInput(Unit) { detectTapGestures { } }
                .padding(horizontal = 22.dp, vertical = 18.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            BasicText(a.title, style = Expressive.text(22.sp, FontWeight.Bold, Color.White), maxLines = 1, overflow = TextOverflow.Ellipsis)
            a.subtitle?.takeIf { it.isNotBlank() }?.let {
                BasicText(it, style = Expressive.text(15.sp, FontWeight.Normal, Color(0xB3FFFFFF)), maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            Spacer(Modifier.height(2.dp))
            FlatSeek(m, c, visible = true)
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                Spacer(Modifier.width(30.dp))
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(28.dp)) {
                    GlyphButton(Icons.Rounded.SkipPrevious, 38.dp, enabled = m.previous != null) { m.previous?.invoke() }
                    PlayPause(m.playing) { m.playPause() }
                    GlyphButton(Icons.Rounded.SkipNext, 38.dp, enabled = m.next != null) { m.next?.invoke() }
                }
                GlyphButton(outputIcon(m.output), 30.dp) { c.runOutputSwitcher(a) }
            }
        }
    }
}
