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
    /** 0..1, linear in time (450 ms open, 400 ms close); phases are cut out of it. */
    val t = mutableFloatStateOf(0f)
    val act = mutableStateOf<LiveActivity?>(null)
    @Volatile private var mediaId: String? = null
    private var anim: ValueAnimator? = null
    const val OPEN_MS = 450L
    const val CLOSE_MS = 400L

    /** The player's media leaves the bar while the player is open. */
    fun isOpenFor(a: LiveActivity) = open.value && a.id == mediaId

    fun tryOpen(item: BarItem): Boolean {
        var ok = false
        LockScreen.guard("playerOpen") {
            val a = (item as? BarItem.Act)?.a ?: return@guard
            if (!LockScreen.config.lockPlayer || a.media == null || !LockScreen.keyguard || LockScreen.dozing || open.value) return@guard
            LockScreen.collapseStack(animate = false)
            mediaId = a.id; act.value = a
            tint(a)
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
        if (animate && was) animate(0f) else { anim?.cancel(); setT(0f); mediaId = null; act.value = null }
        LockScreen.onItemsChanged()
    }

    /** The bar's activities changed: follow the media (new track, state), close if it went away. */
    fun onItems(acts: List<LiveActivity>) {
        val id = mediaId ?: return
        val a = acts.firstOrNull { it.id == id }
        if (a?.media == null) { if (open.value || t.floatValue > 0f) close(animate = false); return }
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
        LockScreen.layer()?.let { it.playerT = v; it.invalidate() }
        LockScreen.applyFold()
        androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
    }

    fun debug() = "open=${open.value} t=${"%.2f".format(t.floatValue)} id=${mediaId != null}"
}

private val OVERSHOOT = PathInterpolator(0.2f, 1.18f, 0.35f, 1f)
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
    // The bar's thumbnail (where the art grows from): bar rect 198..882 x 2200..2326, thumb 34/48 of its height.
    val bar = RectF(198f * sc, 2200f * sc, 882f * sc, 2326f * sc)
    val u = bar.height() / 48f
    val thumbX = bar.left + 7f * u; val thumbY = bar.top + 7f * u; val thumb = 34f * u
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
                    val p = phase(tState.floatValue, 0.33f, 0.47f)
                    val e = OVERSHOOT.getInterpolation(p)
                    transformOrigin = TransformOrigin(0f, 0f)
                    val s0 = thumb / artS
                    val s = lerp(s0, 1f, e)
                    scaleX = s; scaleY = s
                    translationX = lerp(thumbX - artX, 0f, e)
                    translationY = lerp(thumbY - artY, 0f, e)
                    alpha = (p * 5f).coerceIn(0f, 1f)
                    val blur = (1f - phase(tState.floatValue, 0.5f, 0.3f)) * 28f * sc
                    renderEffect = if (blur > 0.5f) BlurEffect(blur, blur, TileMode.Decal) else null
                    clip = true
                    // Local radius (it scales with the layer): the thumbnail's 9 units at the start, 40 px at the end.
                    shape = RoundedCornerShape(dp(lerp(9f * u / s0.coerceAtLeast(0.01f), 40f * sc, e.coerceIn(0f, 1f))))
                }
                .pointerInput(Unit) { detectTapGestures(onLongPress = { LockPlayer.close() }, onTap = { }) },
        ) {
            when (val g = a.leading) {
                is Glyph.Picture -> Image(remember(g.bitmap) { g.bitmap.asImageBitmap() }, null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
                else -> Box(Modifier.fillMaxSize().background(wash), contentAlignment = Alignment.Center) {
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
                    val e = OVERSHOOT.getInterpolation(p)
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
