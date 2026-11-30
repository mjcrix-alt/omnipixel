package com.omnipixel.lockscreen

import android.graphics.Matrix
import android.os.SystemClock
import android.view.Choreographer
import android.view.View
import android.view.ViewGroup
import com.omnipixel.xposed.weakSnapshot
import java.util.WeakHashMap

/**
 * New-notification spring-in (approved mockup "New notification motion"), lock screen and AOD only.
 * A row that arrives while the lock screen rests springs in from slightly smaller and higher (scale
 * 0.92 -> 1 with a small overshoot, -26 dp -> 0, pivot at its top centre) while stock slides the others
 * down; a new AOD icon pops in from 0.6 around its centre. Driven through the view's animation matrix,
 * which stock never sets on rows or icons, so stock's own appear / position animations stay untouched
 * and nothing persists (the matrix is cleared at the end, at once on unlock / shade / bouncer).
 * The unlocked shade and heads-ups are never touched: only views seen while the keyguard shows, and a
 * row is "new" only if it was not attached before (rows / icons seen unlocked are marked as seen).
 */
internal object NotifSpring {
    private val seen = WeakHashMap<View, Boolean>()
    private val running = WeakHashMap<View, Long>()
    private val kind = WeakHashMap<View, Int>()
    private var armedAt = 0L
    private var lastNssl: java.lang.ref.WeakReference<ViewGroup>? = null
    private var lastIcons: java.lang.ref.WeakReference<ViewGroup>? = null
    private val m = Matrix()
    private const val ROW = 0
    private const val ICON = 1
    private const val MS = 460L

    /** Mark everything attached now as seen (no animation): unlocked, first frame, after wake. */
    fun markAll(nssl: ViewGroup?, icons: ViewGroup?) {
        nssl?.let { n -> for (i in 0 until n.childCount) n.getChildAt(i).let { if (isRow(it)) seen[it] = true } }
        icons?.let { g -> for (i in 0 until g.childCount) seen[g.getChildAt(i)] = true }
        armedAt = SystemClock.uptimeMillis()
    }

    private var fAppear: java.lang.reflect.Field? = null
    private var fAppearLooked = false
    /**
     * Stock's own appear (ActivatableNotificationView: a clip reveal, mAppearAnimationFraction 0..1, -1 when
     * none) first draws an empty card for ~250 ms: wait until it is a third done, else the spring is spent
     * before the card has content.
     */
    private fun appearing(v: View): Boolean {
        if (!fAppearLooked) {
            fAppearLooked = true
            var k: Class<*>? = v.javaClass
            while (k != null && fAppear == null) { fAppear = runCatching { k!!.getDeclaredField("mAppearAnimationFraction").apply { isAccessible = true } }.getOrNull(); k = k.superclass }
        }
        val f = runCatching { fAppear?.getFloat(v) }.getOrNull() ?: return false
        return f >= 0f && f < 0.35f
    }

    private fun isRow(v: View) = v.javaClass.name.endsWith("ExpandableNotificationRow")

    /**
     * Per frame on the lock screen / AOD. [rest] = the awake lock screen at rest, [aod] = settled AOD;
     * anything else only marks views as seen.
     */
    fun scan(nssl: ViewGroup?, icons: ViewGroup?, rest: Boolean, aod: Boolean, on: Boolean) {
        val now = SystemClock.uptimeMillis()
        // A container we haven't seen yet (SystemUI start, re-inflation): its children are not new.
        if (nssl != null && lastNssl?.get() !== nssl) { lastNssl = java.lang.ref.WeakReference(nssl); markAll(nssl, null) }
        if (icons != null && lastIcons?.get() !== icons) { lastIcons = java.lang.ref.WeakReference(icons); markAll(null, icons) }
        // Rows re-attached right after a SystemUI start / wake / keyguard return are not new.
        val armed = on && now - armedAt > 900L
        var any = false
        nssl?.let { n ->
            for (i in 0 until n.childCount) {
                val v = n.getChildAt(i)
                if (!isRow(v) || seen.containsKey(v)) continue
                // A new row is attached (often hidden / 0 high) before stock shows it: it counts from the
                // frame it first shows.
                // (Stock's own appear first grows the row from nothing: start once most of it is there, else
                // the spring is spent before anything is visible.)
                if (!v.isShown || v.alpha <= 0f || v.height <= 0 || Rows.actualHeight(v) < v.height * 0.7f || appearing(v)) continue
                seen[v] = true
                if (armed && rest) { start(v, ROW, now); any = true }
            }
        }
        icons?.let { g ->
            for (i in 0 until g.childCount) {
                val v = g.getChildAt(i)
                if (seen.containsKey(v)) continue
                if (!v.isShown || v.width <= 0) continue
                seen[v] = true
                if (armed && aod) { start(v, ICON, now); any = true }
            }
        }
        if (any && rest) LockTicks.arrive()
    }

    private fun start(v: View, k: Int, now: Long) {
        com.omnipixel.xposed.Hooks.log("lock: notif spring ${if (k == ROW) "row" else "icon"} ${v.javaClass.simpleName}")
        val was = running.isEmpty()
        running[v] = now; kind[v] = k
        apply(v, k, 0f)
        if (was) Choreographer.getInstance().postFrameCallback(tick)
    }

    fun busy() = running.isNotEmpty()

    /** Stop at once and clear (unlock, shade, bouncer, detach). */
    fun cancelAll() {
        running.keys.weakSnapshot().forEach { runCatching { it.animationMatrix = null; it.invalidate() } }
        running.clear(); kind.clear()
    }

    private val tick = object : Choreographer.FrameCallback {
        override fun doFrame(t: Long) {
            LockScreen.guard("notifSpring") {
                val now = SystemClock.uptimeMillis()
                val it = running.entries.iterator()
                while (it.hasNext()) {
                    val (v, at) = it.next()
                    val p = ((now - at) / MS.toFloat()).coerceIn(0f, 1f)
                    if (p >= 1f || !v.isAttachedToWindow) { v.animationMatrix = null; v.invalidate(); it.remove(); continue }
                    apply(v, kind[v] ?: ROW, p)
                }
                if (running.isNotEmpty()) Choreographer.getInstance().postFrameCallback(this)
            }
        }
    }

    /** cubic-bezier(.3, 1.35, .4, 1) as in the mockup: a quick rise with ~6 % overshoot. */
    private fun ease(p: Float): Float {
        // Damped spring with the same feel: x(t) = 1 - e^(-z w t) (cos + z/sqrt(1-z^2) sin).
        val z = 0.62f; val w = 9.2f
        val tt = p * (MS / 1000f) * w * 1.6f
        val wd = kotlin.math.sqrt(1f - z * z)
        return 1f - kotlin.math.exp(-z * tt) * (kotlin.math.cos(wd * tt) + z / wd * kotlin.math.sin(wd * tt))
    }

    private fun apply(v: View, k: Int, p: Float) {
        val e = if (p >= 1f) 1f else ease(p)
        val d = v.resources.displayMetrics.density
        m.reset()
        if (k == ROW) {
            val s = 0.92f + 0.08f * e
            m.setScale(s, s, v.width / 2f, 0f)
            m.postTranslate(0f, -26f * d * (1f - e))
        } else {
            val s = 0.6f + 0.4f * e
            m.setScale(s, s, v.width / 2f, v.height / 2f)
        }
        v.animationMatrix = Matrix(m)
        v.invalidate()
        (v.parent as? View)?.invalidate()
    }
}
