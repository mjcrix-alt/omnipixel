package com.omnipixel.signatures

import android.animation.ValueAnimator
import android.app.Activity
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.os.Handler
import android.os.Looper
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.view.animation.PathInterpolator
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import java.lang.ref.WeakReference
import java.util.WeakHashMap
import kotlin.math.max
import kotlin.math.min

/** Current zoom of Pixel Camera's viewfinder, read from its zoom toggles (null = unknown). */
internal object ZoomWatch {
    @Volatile var zoom: Float? = null
    private val getChildId by lazy { runCatching { AccessibilityNodeInfo::class.java.getDeclaredMethod("getChildId", Int::class.javaPrimitiveType) }.getOrNull() }
    private val virtualId by lazy { runCatching { AccessibilityNodeInfo::class.java.getDeclaredMethod("getVirtualDescendantId", Long::class.javaPrimitiveType) }.getOrNull() }
    private val rx = Regex("^(\\d+(?:[.,]\\d+)?)\\s*[×x]$")
    @Volatile private var failures = 0

    /** Walks the zoom toggles' accessibility tree for the "N×" label of the active toggle. */
    fun read(root: View?) {
        if (root == null || failures > 20) return
        try {
            val prov = root.accessibilityNodeProvider ?: run { failures++; return }
            val gc = getChildId ?: return; val vd = virtualId ?: return
            var found: Float? = null
            val queue = ArrayDeque<Int>(); queue.add(AccessibilityNodeProvider_HOST)
            var visited = 0
            while (queue.isNotEmpty() && visited < 300) {
                val n = prov.createAccessibilityNodeInfo(queue.removeFirst()) ?: continue
                visited++
                val t = n.text?.toString()?.trim()
                if (t != null) rx.find(t)?.let { found = it.groupValues[1].replace(',', '.').toFloatOrNull() }
                for (i in 0 until n.childCount) queue.add((vd.invoke(null, gc.invoke(n, i) as Long) as Int))
            }
            if (found != null) { if (zoom != found) CamLog.i("viewfinder zoom ${found}x"); zoom = found; failures = 0 }
            else if (failures++ == 3) CamLog.i("zoom toggles not readable (visited $visited nodes)")
        } catch (t: Throwable) {
            if (failures++ == 0) CamLog.w("zoom read", t)
        }
    }

    private const val AccessibilityNodeProvider_HOST = -1
}

/**
 * The "Look" row at the top of Pixel Camera's Photo settings sheet, the accent dot on the
 * settings button and the look-name tag on the viewfinder. Views are found by their stable
 * resource names (options_menu_internal_list, options_entry_button, viewfinder_frame...) and
 * styled from the sheet's own rows, so they follow Google's typography and accent colour.
 */
internal object SignatureUi {
    private val main = Handler(Looper.getMainLooper())
    private val attached = WeakHashMap<Activity, Boolean>()
    private var resumed: WeakReference<Activity>? = null
    private var swatchCache: Map<String, Bitmap>? = null
    @Volatile private var swatchJob = false
    var onLookChanged: ((String) -> Unit)? = null
    private const val ROW_TAG = "omnipixel_signature_row"

    fun onResume(a: Activity) {
        CamLog.i("ui resume ${a.javaClass.simpleName}")
        resumed = WeakReference(a)
        if (attached.put(a, true) == null) {
            a.window?.decorView?.viewTreeObserver?.addOnGlobalLayoutListener { runCatching { onLayout(a) }.onFailure { CamLog.w("ui layout", it) } }
        }
        main.removeCallbacks(poll); main.postDelayed(poll, 300)
        runCatching { onLayout(a) }
    }

    fun onPause(a: Activity) { if (resumed?.get() === a) { resumed = null; main.removeCallbacks(poll) } }

    private val poll = object : Runnable {
        override fun run() {
            val a = resumed?.get() ?: return
            runCatching {
                if (PhotoSignatures.lookActive()) ZoomWatch.read(find(a, "compose_zoom"))
                PhotoSignatures.updateMode(isVideo(a))
            }
            main.postDelayed(this, 500)
        }
    }

    private fun id(c: Context, name: String) = c.resources.getIdentifier(name, "id", c.packageName)
    private fun find(a: Activity, name: String): View? = id(a, name).takeIf { it != 0 }?.let { a.findViewById(it) }

    /** Video mode: the bottom-left button becomes "Video settings" (and its sheet). */
    fun isVideo(a: Activity): Boolean {
        val b = find(a, "options_entry_button") ?: return false
        return b.contentDescription?.toString()?.contains("Video", true) == true
    }

    private fun onLayout(a: Activity) {
        val on = PhotoSignatures.enabled
        find(a, "options_entry_button")?.let { Dot.update(it, on && PhotoSignatures.currentLook() != SignatureStore.OFF && !isVideo(a)) }
        val list = find(a, "options_menu_internal_list") as? ViewGroup
        if (list == null) return
        val existing = list.findViewWithTag<View>(ROW_TAG)
        val title = (find(a, "bottom_options_text") as? TextView)?.text?.toString()
        if (list.childCount > 0) runCatching { val tv = ArrayList<TextView>(); texts(list.getChildAt(0), tv); tv.getOrNull(1)?.let { PhotoSignatures.setAccent(a, it.currentTextColor) } }
        val photoSheet = !isVideo(a) && (title == null || !title.contains("Video", true))
        if (!on || !photoSheet) { existing?.let { (it.parent as? ViewGroup)?.removeView(it) }; return }
        if (existing != null && list.indexOfChild(existing) == 0) return
        existing?.let { (it.parent as? ViewGroup)?.removeView(it) }
        if (list.childCount == 0) return
        val row = buildRow(a, list) ?: return
        list.addView(row, 0)
        CamLog.i("signature row added to the Photo settings sheet")
    }

    // ------------------------------------------------------------------ row

    private class Style(val labelSize: Float, val labelColor: Int, val labelFace: android.graphics.Typeface?,
                        val valueSize: Float, val accent: Int, val valueFace: android.graphics.Typeface?,
                        val padStart: Int, val padTop: Int, val padEnd: Int)

    private fun texts(v: View, out: MutableList<TextView>) {
        if (v is TextView) out += v
        if (v is ViewGroup) for (i in 0 until v.childCount) texts(v.getChildAt(i), out)
    }

    private fun style(ctx: Context, list: ViewGroup): Style {
        val first = list.getChildAt(0)
        val tv = ArrayList<TextView>(); texts(first, tv)
        val label = tv.getOrNull(0); val value = tv.getOrNull(1)
        val dp = ctx.resources.displayMetrics.density
        return Style(
            label?.textSize ?: 14 * dp, label?.currentTextColor ?: 0xFFE8E2F7.toInt(), label?.typeface,
            value?.textSize ?: 18 * dp, value?.currentTextColor ?: 0xFFABA3FF.toInt(), value?.typeface,
            label?.let { relLeft(it, first) } ?: (14 * dp).toInt(),
            label?.let { relTop(it, first) } ?: (7 * dp).toInt(),
            (14 * dp).toInt(),
        )
    }

    private fun relLeft(v: View, ancestor: View): Int { var x = 0; var c: View? = v; while (c != null && c !== ancestor) { x += c.left; c = c.parent as? View }; return x }
    private fun relTop(v: View, ancestor: View): Int { var y = 0; var c: View? = v; while (c != null && c !== ancestor) { y += c.top; c = c.parent as? View }; return y }

    private fun buildRow(a: Activity, list: ViewGroup): View? {
        val s = style(a, list)
        val dp = a.resources.displayMetrics.density
        val ids = listOf(SignatureStore.OFF) + SignatureStore.order
        var cur = PhotoSignatures.currentLook()
        val row = LinearLayout(a).apply {
            orientation = LinearLayout.VERTICAL; tag = ROW_TAG
            setPadding(s.padStart, s.padTop, 0, (12 * dp).toInt())
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
        }
        val label = TextView(a).apply { text = com.omnipixel.shared.Names.SIGNATURE_ROW; setTextSize(TypedValue.COMPLEX_UNIT_PX, s.labelSize); setTextColor(s.labelColor); typeface = s.labelFace }
        val value = TextView(a).apply { text = SignatureStore.name(cur); setTextSize(TypedValue.COMPLEX_UNIT_PX, s.valueSize); setTextColor(s.accent); typeface = s.valueFace }
        row.addView(label); row.addView(value)
        val scroll = HorizontalScrollView(a).apply { isHorizontalScrollBarEnabled = false; overScrollMode = View.OVER_SCROLL_NEVER; clipToPadding = false }
        val strip = LinearLayout(a).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, (12 * dp).toInt(), s.padEnd, 0) }
        scroll.addView(strip)
        row.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        val swatches = ArrayList<SwatchView>()
        val unselectedFill = sampleButtonFill(list) ?: 0xFF1E103F.toInt()
        for (lid in ids) {
            val item = LinearLayout(a).apply {
                orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL
                setPadding((4 * dp).toInt(), 0, (4 * dp).toInt(), 0)
                isClickable = true; isFocusable = true
                contentDescription = "${com.omnipixel.shared.Names.SIGNATURE_ROW}: ${SignatureStore.name(lid)}"
                accessibilityDelegate = object : View.AccessibilityDelegate() {
                    override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfo) {
                        super.onInitializeAccessibilityNodeInfo(host, info)
                        info.isCheckable = true; info.isChecked = lid == cur
                    }
                }
            }
            val sw = SwatchView(a, lid, s.accent, unselectedFill, swatchCache?.get(lid)).apply { setSelectedNow(lid == cur) }
            swatches += sw
            item.addView(sw, LinearLayout.LayoutParams((56 * dp).toInt(), (56 * dp).toInt()))
            item.addView(TextView(a).apply {
                text = SignatureStore.name(lid); setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f); typeface = s.labelFace
                setTextColor(s.labelColor); gravity = Gravity.CENTER_HORIZONTAL; maxLines = 2
                setPadding(0, (6 * dp).toInt(), 0, 0)
            }, LinearLayout.LayoutParams((74 * dp).toInt(), ViewGroup.LayoutParams.WRAP_CONTENT))
            item.setOnClickListener {
                if (cur == lid) return@setOnClickListener
                cur = lid
                swatches.forEach { it.animateSelected(it.lookId == lid) }
                value.text = SignatureStore.name(lid)
                item.performHapticFeedback(android.view.HapticFeedbackConstants.CLOCK_TICK)
                onLookChanged?.invoke(lid)
            }
            strip.addView(item)
        }
        // Centre the selected swatch once laid out.
        scroll.post { val i = ids.indexOf(cur).coerceAtLeast(0); strip.getChildAt(i)?.let { scroll.scrollTo(max(0, it.left - (scroll.width - it.width) / 2), 0) } }
        if (swatchCache == null && !swatchJob) {
            swatchJob = true
            Thread {
                val m = runCatching { makeSwatches(a) }.onFailure { CamLog.w("swatches", it) }.getOrNull()
                main.post { swatchJob = false; if (m != null) { swatchCache = m; swatches.forEach { it.setThumb(m[it.lookId]) } } }
            }.start()
        }
        // a hairline under our row, like the mockup
        row.foreground = object : Drawable() {
            val p = Paint().apply { color = 0x14FFFFFF }
            override fun draw(c: Canvas) { val b = bounds; c.drawRect(b.left + s.padStart.toFloat(), b.bottom - dp, b.right.toFloat() - s.padEnd, b.bottom.toFloat(), p) }
            override fun setAlpha(alpha: Int) {}
            override fun setColorFilter(cf: ColorFilter?) {}
            @Deprecated("") override fun getOpacity() = PixelFormat.TRANSLUCENT
        }
        val box = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL; tag = ROW_TAG }
        row.tag = null
        box.addView(row)
        box.addView(dateRow(a, s, unselectedFill))
        return box
    }

    /** "Date stamp" row in Google's own style: label + value, three option buttons on the right. */
    private fun dateRow(a: Activity, s: Style, fill: Int): View {
        val dp = a.resources.displayMetrics.density
        val modes = listOf(Stamp.Mode.OFF, Stamp.Mode.DIGICAM, Stamp.Mode.MODERN)
        fun label(m: Stamp.Mode) = when (m) { Stamp.Mode.OFF -> com.omnipixel.shared.Names.DATE_OFF; Stamp.Mode.DIGICAM -> com.omnipixel.shared.Names.DATE_DIGICAM; Stamp.Mode.MODERN -> com.omnipixel.shared.Names.DATE_MODERN }
        var cur = CamConfig.stamp(a)
        val row = LinearLayout(a).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setPadding(s.padStart, (10 * dp).toInt(), s.padEnd, (10 * dp).toInt())
        }
        val col = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL }
        col.addView(TextView(a).apply { text = com.omnipixel.shared.Names.DATE_STAMP; setTextSize(TypedValue.COMPLEX_UNIT_PX, s.labelSize); setTextColor(s.labelColor); typeface = s.labelFace })
        val value = TextView(a).apply { text = label(cur); setTextSize(TypedValue.COMPLEX_UNIT_PX, s.valueSize); setTextColor(s.accent); typeface = s.valueFace }
        col.addView(value)
        row.addView(col, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        val buttons = ArrayList<OptionButton>()
        for (m in modes) {
            val b = OptionButton(a, m, s.accent, fill).apply {
                setSelectedNow(m == cur)
                contentDescription = "${com.omnipixel.shared.Names.DATE_STAMP}: ${label(m)}"
                setOnClickListener {
                    if (cur == m) return@setOnClickListener
                    cur = m; CamConfig.setStamp(a, m); value.text = label(m)
                    buttons.forEach { it.animateSelected(it.mode == m) }
                    performHapticFeedback(android.view.HapticFeedbackConstants.CLOCK_TICK)
                    CamLog.i("date stamp: ${m.id}")
                }
            }
            buttons += b
            row.addView(b, LinearLayout.LayoutParams((42 * dp).toInt(), (42 * dp).toInt()))
        }
        return row
    }

    /** Google's unselected option-button colour, read from a button already in the sheet. */
    private fun sampleButtonFill(list: ViewGroup): Int? = runCatching {
        val btns = ArrayList<View>()
        fun walk(v: View) { if (v is android.widget.ImageButton) btns += v; if (v is ViewGroup) for (i in 0 until v.childCount) walk(v.getChildAt(i)) }
        for (i in 0 until list.childCount) list.getChildAt(i).takeIf { it.tag == null }?.let { walk(it) }
        for (b in btns) {
            if (b.width <= 0) continue
            val bm = Bitmap.createBitmap(b.width, b.height, Bitmap.Config.ARGB_8888)
            b.draw(Canvas(bm))
            // A rounded square (unselected) still covers its corner area; a circle (selected) doesn't.
            val corner = bm.getPixel((b.width * 0.14f).toInt(), (b.height * 0.14f).toInt())
            val edge = bm.getPixel((b.width * 0.5f).toInt(), (b.height * 0.1f).toInt())
            bm.recycle()
            if (Color.alpha(corner) > 200 && Color.alpha(edge) > 200) return@runCatching edge
        }
        null
    }.getOrNull()

    /** Square-to-circle option button like Google's (Off / Digicam / Modern). */
    private class OptionButton(ctx: Context, val mode: Stamp.Mode, val accent: Int, val fill: Int) : View(ctx) {
        private var t = 0f
        private var anim: ValueAnimator? = null
        private val dp = ctx.resources.displayMetrics.density
        private val bg = Paint(Paint.ANTI_ALIAS_FLAG)
        private val fg = Paint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER }
        private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 2f * dp; strokeCap = Paint.Cap.ROUND }
        private val onAccent = blend(accent, Color.BLACK, 0.72f)
        init { isClickable = true; isFocusable = true }
        fun setSelectedNow(s: Boolean) { t = if (s) 1f else 0f; invalidate() }
        fun animateSelected(s: Boolean) {
            anim?.cancel()
            anim = ValueAnimator.ofFloat(t, if (s) 1f else 0f).apply {
                duration = 320; interpolator = PathInterpolator(0.2f, 0f, 0f, 1f)
                addUpdateListener { t = it.animatedValue as Float; invalidate() }; start()
            }
        }
        override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
            super.onInitializeAccessibilityNodeInfo(info); info.isCheckable = true; info.isChecked = t > 0.5f
        }
        override fun onDraw(c: Canvas) {
            val w = width.toFloat(); val h = height.toFloat()
            val inset = 3 * dp; val r = RectF(inset, inset, w - inset, h - inset)
            val rad = r.width() * (0.28f + 0.22f * t)
            bg.color = blendArgb(fill, accent, t)
            c.drawRoundRect(r, rad, rad, bg)
            val ink = blendArgb(Color.WHITE, onAccent, t)
            val cx = w / 2; val cy = h / 2
            when (mode) {
                Stamp.Mode.OFF -> { stroke.color = ink; val rr = r.width() * 0.26f; c.drawCircle(cx, cy, rr, stroke); c.drawLine(cx - rr * 0.7f, cy - rr * 0.7f, cx + rr * 0.7f, cy + rr * 0.7f, stroke) }
                Stamp.Mode.DIGICAM -> {
                    fg.color = blendArgb(0xFFFFB066.toInt(), 0xFF7A3300.toInt(), t); fg.textSize = 11.5f * dp
                    fg.typeface = android.graphics.Typeface.create(android.graphics.Typeface.MONOSPACE, android.graphics.Typeface.BOLD)
                    c.drawText("'" + java.text.SimpleDateFormat("yy", java.util.Locale.US).format(java.util.Date()), cx, cy - (fg.ascent() + fg.descent()) / 2, fg)
                }
                Stamp.Mode.MODERN -> {
                    fg.color = ink; fg.textSize = 10.5f * dp; fg.typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL)
                    val d = java.util.Date()
                    val txt = java.text.SimpleDateFormat(if (android.text.format.DateFormat.getDateFormatOrder(context).firstOrNull() == 'M') "MM/dd" else "dd/MM", java.util.Locale.getDefault()).format(d)
                    c.drawText(txt, cx, cy - (fg.ascent() + fg.descent()) / 2, fg)
                }
            }
        }
    }

    private fun blendArgb(a: Int, b: Int, t: Float): Int = Color.argb(
        (Color.alpha(a) * (1 - t) + Color.alpha(b) * t).toInt(), (Color.red(a) * (1 - t) + Color.red(b) * t).toInt(),
        (Color.green(a) * (1 - t) + Color.green(b) * t).toInt(), (Color.blue(a) * (1 - t) + Color.blue(b) * t).toInt())

    /** The bundled CC0 sample graded by each look on the CPU (tiny image), for the swatches. */
    private fun makeSwatches(ctx: Context): Map<String, Bitmap> {
        val bytes = SignatureStore.assetBytes("swatch.jpg") ?: return emptyMap()
        val src = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return emptyMap()
        val out = HashMap<String, Bitmap>()
        out[SignatureStore.OFF] = src
        val px = IntArray(src.width * src.height); src.getPixels(px, 0, src.width, 0, 0, src.width, src.height)
        for (id in SignatureStore.order) {
            val l = SignatureStore.get(ctx, id) ?: continue
            val o = IntArray(px.size)
            for (i in px.indices) o[i] = cpuLut(l, px[i])
            out[id] = Bitmap.createBitmap(o, src.width, src.height, Bitmap.Config.ARGB_8888)
        }
        return out
    }

    private fun cpuLut(l: Look, c: Int): Int {
        val n = l.lutSize; val buf = l.lut
        fun at(r: Int, g: Int, b: Int, k: Int) = android.util.Half.toFloat(buf.getShort(((b * n + g) * n + r) * 6 + k * 2))
        val f = floatArrayOf(((c shr 16) and 0xFF) / 255f * (n - 1), ((c shr 8) and 0xFF) / 255f * (n - 1), (c and 0xFF) / 255f * (n - 1))
        val i0 = IntArray(3) { min(n - 2, f[it].toInt()) }
        val d = FloatArray(3) { f[it] - i0[it] }
        val res = FloatArray(3)
        for (k in 0 until 3) {
            var acc = 0f
            for (db in 0..1) for (dg in 0..1) for (dr in 0..1) {
                val w = (if (dr == 1) d[0] else 1 - d[0]) * (if (dg == 1) d[1] else 1 - d[1]) * (if (db == 1) d[2] else 1 - d[2])
                acc += w * at(i0[0] + dr, i0[1] + dg, i0[2] + db, k)
            }
            res[k] = acc
        }
        fun ch(v: Float) = (v.coerceIn(0f, 1f) * 255f + 0.5f).toInt()
        return Color.rgb(ch(res[0]), ch(res[1]), ch(res[2]))
    }

    fun blend(a: Int, b: Int, t: Float): Int = Color.rgb(
        (Color.red(a) * (1 - t) + Color.red(b) * t).toInt(), (Color.green(a) * (1 - t) + Color.green(b) * t).toInt(),
        (Color.blue(a) * (1 - t) + Color.blue(b) * t).toInt())

    /** Rounded square that morphs into a circle with an accent ring when selected (Google's button style). */
    private class SwatchView(ctx: Context, val lookId: String, val accent: Int, val fill: Int, private var thumb: Bitmap?) : View(ctx) {
        private var t = 0f   // 0 = square, 1 = circle + ring
        private var anim: ValueAnimator? = null
        private val dp = ctx.resources.displayMetrics.density
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 2.5f * ctx.resources.displayMetrics.density; color = accent }
        private val icon = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 2f * ctx.resources.displayMetrics.density; color = Color.WHITE; strokeCap = Paint.Cap.ROUND }
        private val r = RectF(); private val path = android.graphics.Path(); private val m = android.graphics.Matrix()

        fun setThumb(b: Bitmap?) { thumb = b; invalidate() }
        fun setSelectedNow(s: Boolean) { t = if (s) 1f else 0f; invalidate() }
        fun animateSelected(s: Boolean) {
            anim?.cancel()
            anim = ValueAnimator.ofFloat(t, if (s) 1f else 0f).apply {
                duration = 320; interpolator = PathInterpolator(0.2f, 0f, 0f, 1f)
                addUpdateListener { t = it.animatedValue as Float; invalidate() }
                start()
            }
        }

        override fun onDraw(c: Canvas) {
            val w = width.toFloat(); val h = height.toFloat()
            val inset = 5 * dp * t + 3 * dp * (1 - t)
            r.set(inset, inset, w - inset, h - inset)
            val rad = (r.width() * 0.25f) + (r.width() * 0.25f) * t
            path.reset(); path.addRoundRect(r, rad, rad, android.graphics.Path.Direction.CW)
            c.save(); c.clipPath(path)
            val b = thumb
            if (lookId == SignatureStore.OFF || b == null) {
                c.drawColor(fill)
                if (lookId == SignatureStore.OFF) {
                    val cx = w / 2; val cy = h / 2; val rr = r.width() * 0.22f
                    c.drawCircle(cx, cy, rr, icon)
                    c.drawLine(cx - rr * 0.7f, cy - rr * 0.7f, cx + rr * 0.7f, cy + rr * 0.7f, icon)
                }
            } else {
                val s = max(r.width() / b.width, r.height() / b.height)
                m.setScale(s, s); m.postTranslate(r.centerX() - b.width * s / 2, r.centerY() - b.height * s / 2)
                c.drawBitmap(b, m, paint)
            }
            c.restore()
            if (t > 0.01f) {
                ring.alpha = (255 * t).toInt()
                val o = ring.strokeWidth / 2 + 1.2f * dp
                c.drawRoundRect(r.left - o, r.top - o, r.right + o, r.bottom + o, rad + o, rad + o, ring)
            }
        }
    }

    // ------------------------------------------------------------------ dot + tag

    private object Dot {
        private val dots = WeakHashMap<View, DotDrawable>()
        fun update(btn: View, show: Boolean) {
            val d = dots.getOrPut(btn) { DotDrawable(btn).also { btn.overlay.add(it) } }
            if (d.show != show) { d.show = show; d.bounds = android.graphics.Rect(0, 0, btn.width, btn.height); d.invalidateSelf(); btn.invalidate() }
            if (d.bounds.width() != btn.width) { d.bounds = android.graphics.Rect(0, 0, btn.width, btn.height) }
        }
    }

    private class DotDrawable(val btn: View) : Drawable() {
        var show = false
        private val dp = btn.resources.displayMetrics.density
        private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
        private val edge = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.BLACK }
        override fun draw(c: Canvas) {
            if (!show) return
            fill.color = PhotoSignatures.accent
            val b = bounds; val r = 4.5f * dp
            val cx = b.right - b.width() * 0.17f; val cy = b.top + b.height() * 0.17f
            c.drawCircle(cx, cy, r + 2 * dp, edge); c.drawCircle(cx, cy, r, fill)
        }
        override fun setAlpha(alpha: Int) {}
        override fun setColorFilter(cf: ColorFilter?) {}
        @Deprecated("") override fun getOpacity() = PixelFormat.TRANSLUCENT
    }

    /** Brief look-name tag at the top-left of the viewfinder when switching. */
    fun showTag(a: Activity, text: String) {
        val vf = find(a, "viewfinder_frame") ?: return
        val tag = tags.getOrPut(vf) { TagDrawable(vf).also { vf.overlay.add(it) } }
        tag.bounds = android.graphics.Rect(0, 0, vf.width, vf.height)
        tag.show(text)
    }
    private val tags = WeakHashMap<View, TagDrawable>()

    private class TagDrawable(val v: View) : Drawable() {
        private val dp = v.resources.displayMetrics.density
        private var text = ""; private var a = 0f
        private var anim: ValueAnimator? = null
        private val bg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xB3000000.toInt() }
        private val tp = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; textSize = 13 * dp; isFakeBoldText = true }
        fun show(t: String) {
            text = t; anim?.cancel()
            anim = ValueAnimator.ofFloat(0f, 1f, 1f, 0f).apply {
                duration = 2200; addUpdateListener { a = it.animatedValue as Float; invalidateSelf(); v.invalidate() }; start()
            }
        }
        override fun draw(c: Canvas) {
            if (a <= 0.01f || text.isEmpty()) return
            val pad = 12 * dp; val h = 30 * dp; val w = tp.measureText(text) + 2 * pad
            val x = 12 * dp; val y = 12 * dp
            bg.alpha = (0xB3 * a).toInt(); tp.alpha = (255 * a).toInt()
            c.drawRoundRect(x, y, x + w, y + h, h / 2, h / 2, bg)
            c.drawText(text, x + pad, y + h / 2 - (tp.descent() + tp.ascent()) / 2, tp)
        }
        override fun setAlpha(alpha: Int) {}
        override fun setColorFilter(cf: ColorFilter?) {}
        @Deprecated("") override fun getOpacity() = PixelFormat.TRANSLUCENT
    }

    fun currentActivity(): Activity? = resumed?.get()
}
