package com.omnipixel.lockscreen

import android.content.Context
import android.graphics.CornerPathEffect
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PathMeasure
import android.graphics.Typeface
import com.omnipixel.shared.Ipc

/**
 * The owner's xMorphClock digits, built from Unbounded (variable, OFL; assets/fonts) at runtime:
 * weight 900 stretched 1.1x and rounded (the glass hours and lock minutes), weight 200 as it is
 * (the AOD minutes). Paths are in font units (1000 per em, baseline at y = 0, up is negative),
 * flattened to polylines so the minute tick can trim them along their length.
 */
class Digits private constructor(private val bold: Array<Glyph>, private val thin: Array<Glyph>) {

    /** One digit: its outline, advance and per-contour lengths (for the pen-trace tick). */
    class Glyph(val path: Path, val adv: Float) {
        val contours: List<Path>
        val lengths: FloatArray
        val total: Float

        init {
            val pm = PathMeasure(path, false)
            val list = ArrayList<Path>()
            val lens = ArrayList<Float>()
            do {
                val len = pm.length
                if (len > 0f) {
                    val p = Path(); pm.getSegment(0f, len, p, true); p.close()
                    list += p; lens += len
                }
            } while (pm.nextContour())
            contours = list
            lengths = lens.toFloatArray()
            total = lens.sum()
        }

        private val measures by lazy { contours.map { PathMeasure(it, false) } }

        /** The part of the outline between [from] and [to] (fractions of the whole length). */
        fun segment(from: Float, to: Float, out: Path) {
            out.rewind()
            if (to <= from) return
            val a = from * total; val b = to * total
            var start = 0f
            measures.forEachIndexed { i, pm ->
                val len = lengths[i]
                val s = maxOf(a, start) - start
                val e = minOf(b, start + len) - start
                if (e > s) pm.getSegment(s, e, out, true)
                start += len
            }
        }
    }

    fun bold(d: Int) = bold[d.coerceIn(0, 9)]
    fun thin(d: Int) = thin[d.coerceIn(0, 9)]

    companion object {
        const val STRETCH = 1.1f
        /** Corner rounding of the bold digits, font units (xMorphClock rounds its glyph corners). */
        const val ROUND = 34f
        @Volatile private var cached: Digits? = null

        /** The digits if already loaded (never blocks: safe on the main thread). */
        fun loaded(): Digits? = cached

        /** Loads the font from our APK's assets (SystemUI's process). Call off the main thread. */
        fun load(ctx: Context): Digits? {
            cached?.let { return it }
            return runCatching {
                val assets = ctx.createPackageContext(Ipc.MODULE_PKG, Context.CONTEXT_IGNORE_SECURITY).assets
                fun face(w: Int) = Typeface.Builder(assets, "fonts/Unbounded.ttf")
                    .setFontVariationSettings("'wght' $w").build()
                val b = face(900); val t = face(200)
                val stretch = Matrix().apply { setScale(STRETCH, 1f) }
                val bold = Array(10) { d -> build(b, d, stretch, ROUND) }
                val thin = Array(10) { d -> build(t, d, null, 0f) }
                Digits(bold, thin).also { cached = it }
            }.onFailure { com.omnipixel.xposed.Hooks.log("lock: font load failed: $it") }.getOrNull()
        }

        private fun build(face: Typeface, d: Int, m: Matrix?, round: Float): Glyph {
            val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { typeface = face; textSize = 1000f }
            val s = d.toString()
            val raw = Path()
            p.getTextPath(s, 0, 1, 0f, 0f, raw)
            var adv = p.measureText(s)
            if (m != null) { raw.transform(m); adv *= STRETCH }
            // Variable-font glyphs overlap their contours (the 1's flag, the 4's bar): merge them
            // into one clean outline first, else the strokes show the hidden edges.
            val merged = Path().also { it.op(raw, Path(), Path.Op.UNION) }.takeIf { !it.isEmpty } ?: raw
            // Round the straight corners on the real outline (curves are already smooth), then
            // flatten for trimming.
            val rounded = if (round > 0f) {
                val fp = Paint().apply { style = Paint.Style.FILL; pathEffect = CornerPathEffect(round) }
                Path().also { fp.getFillPath(merged, it) }
            } else merged
            return Glyph(flatten(rounded), adv)
        }

        /** Curves to polylines (Path.approximate), one closed contour per subpath. */
        private fun flatten(src: Path): Path {
            val pts = src.approximate(0.6f)
            val out = Path()
            var i = 0
            var lastFrac = -1f
            var open = false
            while (i < pts.size) {
                val f = pts[i]; val x = pts[i + 1]; val y = pts[i + 2]
                if (!open || f == lastFrac) {
                    if (open) out.close()
                    out.moveTo(x, y); open = true
                } else out.lineTo(x, y)
                lastFrac = f
                i += 3
            }
            if (open) out.close()
            return out
        }
    }
}
