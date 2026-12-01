package com.omnipixel.lockscreen

import android.content.res.ColorStateList
import android.graphics.Color
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import java.util.WeakHashMap

/**
 * Lock-screen notifications on the blur sheet: row backgrounds are skipped (hook on
 * NotificationBackgroundView.onDraw, see LockHooks) and the rows' text / chevrons turn white.
 * Original colours are remembered per view and put back as soon as the sheet is off (unlock,
 * shade, AOD), so the shade always shows the stock rows. Re-applied only when the stack's
 * layout changes (rebinds), never per frame.
 */
internal object NotifStyle {
    /** Read by the background hook. */
    @Volatile var active = false; private set
    private val texts = WeakHashMap<TextView, ColorStateList>()
    private val tints = WeakHashMap<ImageView, Pair<ColorStateList?, android.graphics.ColorFilter?>>()
    /** Expand pills -> their own background (put back untouched; see [restoreAll]). */
    private val pills = WeakHashMap<View, android.graphics.drawable.Drawable?>()
    private var lastWalk = 0L
    private var lastSig = 0
    private var walks = 0
    private val idNames = HashMap<Int, String>()

    private val WHITE = ColorStateList.valueOf(Color.argb(240, 255, 255, 255))
    private val SOFT = ColorStateList.valueOf(Color.argb(190, 255, 255, 255))

    fun update(nssl: ViewGroup?, on: Boolean) {
        if (!on || nssl == null) {
            if (active) { active = false; restoreAll(); nssl?.let { invalidateTree(it, 0) } }
            return
        }
        if (!active) { active = true; lastSig = 0; invalidateTree(nssl, 0) }
        // Re-walk at once when the rows change: count, heights, or a row's content views (a re-bind,
        // e.g. the private content revealed after face unlock, makes new TextViews in stock colours;
        // a 250 ms throttle here left them dark-on-dark for ~2 s when no further frame came).
        var sig = nssl.childCount
        for (i in 0 until nssl.childCount) {
            val v = nssl.getChildAt(i); sig = sig * 31 + v.hashCode() + v.height
            sig = sig * 31 + deepSig(v, 0)
        }
        val now = SystemClock.uptimeMillis()
        if (sig == lastSig && now - lastWalk < 2000) return
        lastSig = sig; lastWalk = now
        walkAll(nssl)
        // Inflation finishes asynchronously: check again shortly after (only recolours what changed).
        nsslRef = java.lang.ref.WeakReference(nssl)
        handler.removeCallbacks(recheck); handler.removeCallbacks(recheck2); handler.postDelayed(recheck, 120L); handler.postDelayed(recheck2, 500L)
    }

    /** Identity / visibility of the row's first three levels (content views are re-inflated below the row). */
    private fun deepSig(v: View, depth: Int): Int {
        var h = System.identityHashCode(v) * 7 + v.visibility
        if (v is ViewGroup && depth < 3) for (j in 0 until v.childCount) h = h * 31 + deepSig(v.getChildAt(j), depth + 1)
        return h
    }

    private val handler = android.os.Handler(android.os.Looper.getMainLooper())
    private var nsslRef: java.lang.ref.WeakReference<ViewGroup>? = null
    private val recheck = Runnable { runCatching { if (active) nsslRef?.get()?.let { walkAll(it) } } }
    private val recheck2 = Runnable { runCatching { if (active) nsslRef?.get()?.let { walkAll(it) } } }

    private fun walkAll(nssl: ViewGroup) {
        walks++
        for (i in 0 until nssl.childCount) {
            val v = nssl.getChildAt(i)
            if (v.javaClass.name.endsWith("ExpandableNotificationRow")) walk(v, 0)
            else if (v.javaClass.name.endsWith("NotificationShelf")) shelfIcons(v)
        }
    }

    /**
     * Every background view re-records its drawing: invalidating the stack alone kept the rows' and
     * the overflow pill's cached display lists (the pill came back lavender after a touch).
     */
    private fun invalidateTree(v: View, depth: Int) {
        v.invalidate()
        if (v is ViewGroup && depth < 6) for (i in 0 until v.childCount) invalidateTree(v.getChildAt(i), depth + 1)
    }

    private fun name(v: View): String {
        if (v.id == View.NO_ID) return ""
        return idNames.getOrPut(v.id) { runCatching { v.resources.getResourceEntryName(v.id) }.getOrDefault("") }
    }

    private fun walk(v: View, depth: Int) {
        if (depth > 14) return
        when (v) {
            is TextView -> {
                if (v !in texts) texts[v] = v.textColors
                val n = name(v)
                val c = if (n == "time" || n == "time_divider" || n == "header_text" || n == "header_text_divider" || n == "text") SOFT else WHITE
                if (v.textColors != c) v.setTextColor(c)
            }
            is ImageView -> {
                val n = name(v)
                if (n == "expand_button_icon" || n == "expand_button" ) {
                    if (v !in tints) tints[v] = v.imageTintList to v.colorFilter
                    if (v.imageTintList != WHITE) v.imageTintList = WHITE
                }
            }
        }
        if (v is ViewGroup) {
            if (name(v) == "expand_button_pill") {
                // Our own pill drawable instead of tinting the view: clearing a view tint later also
                // wipes the tint inside stock's drawable (Beta 4: white pills in the dark shade).
                val bg = v.background
                if (bg !is OurPill) {
                    pills[v] = bg
                    v.background = OurPill()
                }
            }
            for (i in 0 until v.childCount) walk(v.getChildAt(i), depth + 1)
        }
    }

    /** The overflow pill's icons: white on the sheet material. */
    private val icons = WeakHashMap<ImageView, android.graphics.ColorFilter?>()
    private val WHITE_FILTER = android.graphics.PorterDuffColorFilter(Color.WHITE, android.graphics.PorterDuff.Mode.SRC_IN)
    private fun shelfIcons(v: View) {
        if (v is ViewGroup) for (i in 0 until v.childCount) shelfIcons(v.getChildAt(i))
        if (v is ImageView && v.javaClass.name.endsWith("StatusBarIconView")) {
            if (v !in icons) icons[v] = v.colorFilter
            if (v.colorFilter !== WHITE_FILTER) v.colorFilter = WHITE_FILTER
        }
    }

    fun restoreAll() {
        active = false
        icons.forEach { (v, f) -> runCatching { v.colorFilter = f } }
        icons.clear()
        texts.forEach { (v, c) -> runCatching { v.setTextColor(c) } }
        tints.forEach { (v, p) -> runCatching { v.imageTintList = p.first; v.colorFilter = p.second } }
        pills.forEach { (v, d) -> runCatching { if (v.background is OurPill) v.background = d } }
        // Setting the view tint back to null also wipes the tint stock put on the pill's DRAWABLE
        // (NotificationExpandButton.updateColors), leaving a solid white pill in the dark shade (owner,
        // 10 Pro, 2026-12-01). Let each expand button re-apply its own colours.
        pills.keys.forEach { v -> recolorExpandButton(v) }
        tints.keys.forEach { v -> recolorExpandButton(v) }
        texts.clear(); tints.clear(); pills.clear()
    }

    /** The lock screen's expand pill: faint white on the card material. */
    private class OurPill : android.graphics.drawable.GradientDrawable() {
        init { setColor(Color.argb(36, 255, 255, 255)); cornerRadius = 999f }
    }

    private var recolorLogged = false
    private fun recolorExpandButton(v: View) {
        var p: View? = v
        var i = 0
        while (p != null && i++ < 3) {
            if (p.javaClass.name.endsWith("NotificationExpandButton")) {
                runCatching { de.robv.android.xposed.XposedHelpers.callMethod(p, "updateColors") }
                    .onFailure { if (!recolorLogged) { recolorLogged = true; com.omnipixel.xposed.Hooks.log("notif: expand button recolor failed: $it") } }
                return
            }
            p = p.parent as? View
        }
    }

    fun debug() = "active=$active walks=$walks texts=${texts.size}"
}
