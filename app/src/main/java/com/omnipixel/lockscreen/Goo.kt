package com.omnipixel.lockscreen

import android.graphics.Bitmap
import android.graphics.RectF
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * The bar's sideways hand-off between activities, as ColorOS does it (nowbar.md §1, measured on
 * nowbar-1.mp4 at 21.1 / 22.3 / 24.6 s): everything happens inside the capsule's own footprint.
 * Two lobes share the capsule's mass: the old item's lobe is anchored at the trailing end, the
 * new item's at the leading end (the side the next item comes from). [m] (0..1) is the share
 * of the new lobe: while the finger drags, a small bud grows at the leading end (m up to ~0.35)
 * and the capsule gives way; on release the mass swaps (peanut with a pinched neck around 0.5)
 * and the old lobe ends as a bud at the trailing end that is absorbed. Lobes merge with a smooth
 * union (metaball neck); the shape is rasterised into an alpha mask each frame of the hand-off.
 */
object Goo {
    class Lobes {
        val old = RectF()
        val new = RectF()
        /** Lobe heights (px); a lobe narrower than its height is a vertical pill (a bud). */
        var oldH = 0f
        var newH = 0f
    }

    /** Outward overshoot of both lobes' outer ends (px), largest mid-swap. */
    fun over(h: Float, m: Float) = h * 0.13f * kotlin.math.sin(Math.PI.toFloat() * m.coerceIn(0f, 1f))

    /** Lobe rects of the goo for bar rect [r] at share [m]; [dir] > 0 = the new lobe on the right. */
    fun lobes(r: RectF, m: Float, dir: Int, out: Lobes): Lobes {
        val w = r.width(); val h = r.height()
        val mm = m.coerceIn(0f, 1f)
        // While one lobe is still (or again) a bud, it stands apart from the other (detached bud).
        // It opens as the bud appears and closes as it is absorbed: zero at both ends (no jump).
        val t = min(mm, 1f - mm)
        val gap = h * 0.34f * (t / 0.05f).coerceIn(0f, 1f) * (1f - ((t - 0.1f) / 0.14f).coerceIn(0f, 1f))
        val ov = over(h, mm)
        val avail = w + 2f * ov - gap
        val wn = avail * mm; val wo = avail - wn
        fun lh(lw: Float) = h * min(1f, 0.46f + 0.54f * lw / (0.7f * h)) * (lw / (0.2f * h)).coerceIn(0f, 1f)
        val cy = r.centerY()
        out.oldH = lh(wo); out.newH = lh(wn)
        if (dir > 0) {
            out.old.set(r.left - ov, cy - out.oldH / 2, r.left - ov + wo, cy + out.oldH / 2)
            out.new.set(r.right + ov - wn, cy - out.newH / 2, r.right + ov, cy + out.newH / 2)
        } else {
            out.old.set(r.right + ov - wo, cy - out.oldH / 2, r.right + ov, cy + out.oldH / 2)
            out.new.set(r.left - ov, cy - out.newH / 2, r.left - ov + wn, cy + out.newH / 2)
        }
        return out
    }

    /** Signed distance to a rounded box (fully rounded on its short side). */
    private fun sdPill(px: Float, py: Float, b: RectF): Float {
        val hw = b.width() / 2; val hh = b.height() / 2
        if (hw <= 0.01f || hh <= 0.01f) return 1e6f
        val rr = min(hw, hh)
        val qx = abs(px - b.centerX()) - (hw - rr)
        val qy = abs(py - b.centerY()) - (hh - rr)
        val ox = max(qx, 0f); val oy = max(qy, 0f)
        return sqrt(ox * ox + oy * oy) + min(max(qx, qy), 0f) - rr
    }

    /** Polynomial smooth minimum: a neck of width ~[k] where the two shapes come close. */
    private fun smin(a: Float, b: Float, k: Float): Float {
        val hh = (k - abs(a - b)).coerceAtLeast(0f) / k
        return min(a, b) - hh * hh * k * 0.25f
    }

    private var bmp: Bitmap? = null
    private var px = IntArray(0)
    /** Where the last mask sits on screen (its bitmap's top-left; 1 bitmap px = 1 screen px). */
    var maskX = 0f; private set
    var maskY = 0f; private set

    /**
     * Rasterises the goo of [l] (bar height [h]) into an ARGB mask (white, coverage in alpha, 1 px
     * anti-aliased edge). Returns the bitmap (reused) or null when nothing is visible.
     */
    fun mask(l: Lobes, h: Float): Bitmap? {
        val k = h * 0.36f
        val bx0 = min(l.old.left, l.new.left) - 4f
        val bx1 = max(l.old.right, l.new.right) + 4f
        val cy = (l.old.centerY().takeIf { l.oldH > 0f } ?: l.new.centerY())
        val half = h / 2 + 4f
        val w = (bx1 - bx0).toInt().coerceAtLeast(1); val hgt = (2 * half).toInt().coerceAtLeast(1)
        val b = bmp?.takeIf { it.width >= w && it.height >= hgt } ?: Bitmap.createBitmap(w + 64, hgt + 8, Bitmap.Config.ARGB_8888).also { bmp = it; px = IntArray(it.width * it.height) }
        val bw = b.width; val bh = b.height
        maskX = bx0; maskY = cy - half
        val y0 = maskY
        // Symmetric about the centre line: compute the top half and mirror it.
        val mid = (bh + 1) / 2
        var any = false
        for (yy in 0 until mid) {
            val py = y0 + yy + 0.5f
            val row = yy * bw; val mrow = (bh - 1 - yy) * bw
            for (xx in 0 until bw) {
                val pxx = bx0 + xx + 0.5f
                val v = if (xx >= w + 2) 0 else {
                    val d = smin(sdPill(pxx, py, l.old), sdPill(pxx, py, l.new), k)
                    val cov = (0.5f - d).coerceIn(0f, 1f)
                    if (cov > 0f) any = true
                    (cov * 255f + 0.5f).toInt() shl 24 or 0xFFFFFF
                }
                px[row + xx] = v; px[mrow + xx] = v
            }
        }
        if (!any) return null
        b.setPixels(px, 0, bw, 0, 0, bw, bh)
        return b
    }

    /** Content transform for a lobe: x scale (pivot at the lobe's outer end), y scale, shift (px). */
    fun contentScale(lobe: RectF, r: RectF) = (lobe.width() / r.width()).coerceIn(0.2f, 1.1f)
}
