package com.omnipixel.lockscreen

import android.app.PendingIntent
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.material.icons.rounded.History
import androidx.compose.material.icons.rounded.MusicNote
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.omnipixel.hypercapsule.Expressive
import com.omnipixel.hypercapsule.Haptic
import com.omnipixel.hypercapsule.Island
import com.omnipixel.hypercapsule.IslandLaunch
import com.omnipixel.hypercapsule.sendFromIsland
import com.omnipixel.xposed.Hooks
import de.robv.android.xposed.XposedHelpers
import java.lang.ref.WeakReference

/**
 * Stage 5: Pixel's Now Playing in the bar. SystemUI's AmbientIndicationContainer gets every
 * update through setAmbientMusic (hooked): a recognised song, the "See what's playing" offer, or
 * the search in progress. We mirror it as a low-priority bar item (the stock line is hidden while
 * it shows), offer Play / History / Identify, optionally tap "See what's playing" for the owner
 * once per detection, and optionally hide the mic indicator for Now Playing / ASI during that
 * automatic identification only. Main thread; all wrapped.
 */
object NowPlaying {
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var cur: BarItem.Song? = null
    private var containerRef: WeakReference<Any>? = null
    private var offerIntent: PendingIntent? = null
    private var offerSkipUnlock = false
    /** A new detection = an offer after something else (nothing, a result, a search). */
    private var inOffer = false
    private var autoDoneForOffer = false
    private var lastAutoAt = 0L
    @Volatile private var micUntil = 0L
    @Volatile var raw = "none"; private set
    private var autos = 0
    private val expire = Runnable { LockScreen.guard("npExpire") { cur = null; inOffer = false; LockScreen.onItemsChanged() } }

    /** Packages whose mic use the "hide mic indicator" setting may hide (Now Playing, ASI, its search). */
    private val ID_PKGS = setOf("com.google.intelligence.sense", "com.google.android.as", "com.google.android.as.oss")

    fun item(): BarItem.Song? = if (LockScreen.config.lockNowPlaying) cur else null

    fun onAmbient(container: Any, args: Array<Any?>): Unit = LockScreen.guard("nowPlaying") {
        containerRef = WeakReference(container)
        val text = (args.getOrNull(0) as? CharSequence)?.toString()
        val openI = args.getOrNull(1) as? PendingIntent
        val skipUnlock = args.getOrNull(4) as? Boolean ?: false
        val ext = args.getOrNull(6)
        fun f(o: Any?, n: String): Any? = o?.let { runCatching { XposedHelpers.getObjectField(it, n) }.getOrNull() }
        val title = (f(ext, "songTitle") as? CharSequence)?.toString()?.takeIf { it.isNotBlank() }
        val artist = (f(ext, "artistName") as? CharSequence)?.toString()?.takeIf { it.isNotBlank() }
        val isRec = f(ext, "isRecognitionResult") as? Boolean
        val searching = f(ext, "isSongSearching") as? Boolean == true
        val data = f(ext, "expandedIndicationData")
        val dmp = f(data, "dmpIntent") as? PendingIntent
        val dmpPkg = f(data, "dmpPackageName") as? String
        raw = "text=$text icon=${args.getOrNull(3)} skip=$skipUnlock open=${openI?.creatorPackage} title=$title artist=$artist rec=$isRec search=$searching dmp=$dmpPkg ext=${ext != null}"
        Hooks.log("lock np: $raw")
        main.removeCallbacks(expire)
        if (text.isNullOrBlank() && title == null) {
            cur = null; inOffer = false
            LockScreen.onItemsChanged(); return@guard
        }
        val recognised = isRec == true || (title != null && !searching)
        val offer = !recognised && !searching && openI != null
        val name = title ?: text ?: ""
        // "Song by Artist" without the extended fields: split the stock line.
        val (t2, a2) = if (title == null && recognised && text != null && " by " in text) text.substringBefore(" by ") to text.substringAfter(" by ") else name to artist
        cur = BarItem.Song(t2, a2, searching, offer, dmp, dmpPkg, openI, if (offer) "offer" else if (searching) "search" else "$t2|$a2")
        main.postDelayed(expire, if (recognised) 5 * 60_000L else 3 * 60_000L)
        if (offer) {
            if (!inOffer) { inOffer = true; autoDoneForOffer = false }
            offerIntent = openI; offerSkipUnlock = skipUnlock
            maybeAuto()
        } else inOffer = false
        LockScreen.onItemsChanged()
    }

    /** "Identify songs automatically": once per detection, never more than once a minute. */
    private fun maybeAuto() {
        val c = LockScreen.config
        if (!c.lockScreen || !c.lockNowPlaying || !c.lockAutoIdentify || autoDoneForOffer) return
        // Only where the offer is shown (lock screen / AOD), never while the phone is in use.
        if (!LockScreen.keyguard && !LockScreen.dozing) return
        val now = SystemClock.elapsedRealtime()
        if (lastAutoAt != 0L && now - lastAutoAt < 60_000L) return
        autoDoneForOffer = true
        lastAutoAt = now
        micUntil = now + 30_000L
        autos++
        // Slight delay: the offer is drawn first (and the user can still tap it themselves).
        main.postDelayed({ LockScreen.guard("npAuto") { identify(auto = true) } }, 600L)
    }

    /** Taps "See what's playing" the way SystemUI does (no unlock needed when the offer allows it). */
    fun identify(auto: Boolean = false) {
        val pi = offerIntent ?: return
        val cont = containerRef?.get()
        if (offerSkipUnlock && cont != null && runCatching {
                XposedHelpers.callMethod(cont, "sendBroadcastWithoutDismissingKeyguard", pi)
            }.isSuccess) { Hooks.log("lock np: identify (auto=$auto) via container"); return }
        if (auto) return // only the no-unlock path runs unattended
        IslandLaunch.viaKeyguard = true
        try { pi.sendFromIsland() } finally { IslandLaunch.viaKeyguard = false }
    }

    /** Bar tap without the stack: history (recognised) or identify (offer). */
    fun open(s: BarItem.Song) {
        if (s.offer) { identify(); return }
        s.history?.let { send(it) }
    }

    fun play(s: BarItem.Song) { (s.play ?: s.history)?.let { send(it) } }

    private fun send(pi: PendingIntent) {
        IslandLaunch.viaKeyguard = true
        try { pi.sendFromIsland() } finally { IslandLaunch.viaKeyguard = false }
    }

    /** AppOpsPrivacyItemMonitor.toPrivacyItemLocked result: true = drop this mic item. */
    fun hideMic(item: Any?): Boolean {
        if (item == null) return false
        val c = LockScreen.config
        if (!c.lockScreen || !c.lockNowPlaying || !c.lockHideIdMic) return false
        if (SystemClock.elapsedRealtime() > micUntil) return false
        return runCatching {
            val type = XposedHelpers.getObjectField(item, "privacyType").toString()
            val app = XposedHelpers.getObjectField(item, "application")
            val pkg = XposedHelpers.getObjectField(app, "packageName") as String
            "MICROPHONE" in type.uppercase() && pkg in ID_PKGS
        }.getOrDefault(false)
    }

    /** LOCK_DEBUG npoffer / npclear: calls the stock container like AmbientIndicationService would. */
    fun debugOffer(ctx: android.content.Context, container: Any?, show: Boolean) {
        val cont = container ?: containerRef?.get() ?: run { Hooks.log("lock np: no container yet"); return }
        Hooks.log("lock np: debug show=$show on ${cont.javaClass.simpleName}")
        if (!show) { XposedHelpers.callMethod(cont, "setAmbientMusic", null, null, null, 0, false, null, null); return }
        if (!debugReceiver) {
            debugReceiver = true
            ctx.registerReceiver(object : android.content.BroadcastReceiver() {
                override fun onReceive(c: android.content.Context, i: android.content.Intent) { Hooks.log("lock np: TEST identify intent fired") }
            }, android.content.IntentFilter("com.omnipixel.NP_TEST_IDENTIFY"), android.content.Context.RECEIVER_NOT_EXPORTED)
        }
        val pi = PendingIntent.getBroadcast(ctx, 7, android.content.Intent("com.omnipixel.NP_TEST_IDENTIFY").setPackage(ctx.packageName), PendingIntent.FLAG_IMMUTABLE)
        XposedHelpers.callMethod(cont, "setAmbientMusic", "See what's playing", pi, null, 0, true, null, null)
    }
    private var debugReceiver = false

    fun debug() = "item=${cur?.id} autos=$autos micWin=${(micUntil - SystemClock.elapsedRealtime()).coerceAtLeast(0) / 1000}s raw=[$raw]"
}

private val SUB = Color(0xC7FFFFFF)

/** Bar content (lock screen) for a Now Playing item. */
@Composable
internal fun SongBarContent(s: BarItem.Song, px: (Float) -> Dp, sp: (Float) -> TextUnit) {
    Row(Modifier.fillMaxSize().padding(start = px(9f), end = px(9f)), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(px(30f)).clip(CircleShape).background(Color(0x33FFFFFF)), contentAlignment = Alignment.Center) {
            Image(rememberVectorPainter(if (s.offer || s.searching) Icons.Rounded.GraphicEq else Icons.Rounded.MusicNote), null,
                colorFilter = ColorFilter.tint(Color.White), modifier = Modifier.size(px(18f)))
        }
        Spacer(Modifier.width(px(10f)))
        val (t, sub) = songLines(s)
        Column(Modifier.weight(1f)) {
            BasicText(t, style = Expressive.text(sp(13.5f), FontWeight.Medium, Color.White), maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (!sub.isNullOrBlank()) BasicText(sub, style = Expressive.text(sp(11.5f), FontWeight.Normal, SUB), maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        if (s.offer) Pill("Identify", px, sp) { NowPlaying.identify() }
    }
}

internal fun songLines(s: BarItem.Song): Pair<String, String?> = when {
    s.searching -> "Listening…" to "Identifying the song"
    s.offer -> "Identify song" to "Music playing nearby"
    else -> s.title to (s.artist ?: "Now Playing")
}

@Composable
private fun Pill(label: String, px: (Float) -> Dp, sp: (Float) -> TextUnit, onClick: () -> Unit) {
    Box(Modifier.clip(RoundedCornerShape(50)).background(Color(0xEBFFFFFF))
        .pointerInput(Unit) { detectTapGestures { Island.controller?.haptic(Haptic.Button); LockScreen.guard("npPill") { onClick() } } }
        .padding(horizontal = px(12f), vertical = px(7f))) {
        BasicText(label, style = Expressive.text(sp(12.5f), FontWeight.SemiBold, Color(0xFF17283C)))
    }
}

/** The stack's card for a Now Playing item: the song with Play / History, or the Identify page. */
@Composable
internal fun SongCard(s: BarItem.Song) {
    Column(Modifier.fillMaxWidth().padding(start = 20.dp, end = 18.dp, top = 16.dp, bottom = 16.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(44.dp).clip(CircleShape).background(Color(0x33FFFFFF)), contentAlignment = Alignment.Center) {
                Image(rememberVectorPainter(if (s.offer || s.searching) Icons.Rounded.GraphicEq else Icons.Rounded.MusicNote), null,
                    colorFilter = ColorFilter.tint(Color.White), modifier = Modifier.size(24.dp))
            }
            Spacer(Modifier.width(12.dp))
            val (t, sub) = songLines(s)
            Column(Modifier.weight(1f)) {
                BasicText(t, style = Expressive.text(19.sp, FontWeight.SemiBold, Color.White), maxLines = 1, overflow = TextOverflow.Ellipsis)
                sub?.let { BasicText(it, style = Expressive.text(15.sp, FontWeight.Normal, SUB), maxLines = 1, overflow = TextOverflow.Ellipsis) }
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
            when {
                s.offer -> CardButton(Icons.Rounded.GraphicEq, "Identify song", Modifier.weight(1f), primary = true) { NowPlaying.identify() }
                s.searching -> Unit
                else -> {
                    val app = when (s.playPkg) { "com.google.android.apps.youtube.music" -> "YT Music"; "com.spotify.music" -> "Spotify"; null -> null; else -> "app" }
                    if (s.play != null) CardButton(Icons.Rounded.PlayArrow, if (app != null) "Play on $app" else "Play", Modifier.weight(1f), primary = true) {
                        NowPlaying.play(s); LockScreen.collapseStack()
                    }
                    if (s.history != null) CardButton(Icons.Rounded.History, "History", Modifier.weight(1f), primary = false) {
                        NowPlaying.open(s); LockScreen.collapseStack()
                    }
                }
            }
        }
    }
}

@Composable
private fun CardButton(icon: ImageVector, label: String, modifier: Modifier, primary: Boolean, onClick: () -> Unit) {
    Row(
        modifier.height(48.dp).clip(RoundedCornerShape(50)).background(if (primary) Color(0xEBFFFFFF) else Color(0x29FFFFFF))
            .pointerInput(label) { detectTapGestures { Island.controller?.haptic(Haptic.Button); LockScreen.guard("npButton") { onClick() } } },
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.Center,
    ) {
        val fg = if (primary) Color(0xFF17283C) else Color.White
        Image(rememberVectorPainter(icon), null, colorFilter = ColorFilter.tint(fg), modifier = Modifier.size(20.dp))
        Spacer(Modifier.width(8.dp))
        BasicText(label, style = Expressive.text(15.sp, FontWeight.SemiBold, fg), maxLines = 1)
    }
}
