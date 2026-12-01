package com.omnipixel.shared

import android.view.View

/**
 * Debug: every live cross-window blur (BackgroundBlurDrawable) in this process's windows, with its
 * window, rect, radius, alpha and owning view, so a stray SurfaceFlinger blur (screenshots don't show
 * it the way the panel does) can be traced to the code that made it. Reflection on hidden fields;
 * any failure just reports it.
 */
object BlurDump {
    fun dump(): String = runCatching {
        val wmg = Class.forName("android.view.WindowManagerGlobal").getMethod("getInstance").invoke(null)
        val roots = field(wmg, "mRoots") as? List<*> ?: return "no roots"
        val out = StringBuilder()
        for (r in roots) {
            r ?: continue
            val title = runCatching { (r.javaClass.getMethod("getTitle").invoke(r)).toString() }.getOrDefault("?")
            val agg = runCatching { field(r, "mBlurRegionAggregator") }.getOrNull() ?: continue
            val draws = (runCatching { field(agg, "mDrawables") }.getOrNull() as? Collection<*>) ?: emptyList<Any>()
            if (draws.isEmpty()) continue
            out.append(title).append(": ")
            for (d in draws) {
                d ?: continue
                val rect = runCatching { field(d, "mRect") }.getOrNull()
                val radius = runCatching { field(d, "mBlurRadius") }.getOrNull()
                val alpha = runCatching { field(d, "mAlpha") }.getOrNull()
                val vis = runCatching { field(d, "mVisible") }.getOrNull()
                val cb = (d as? android.graphics.drawable.Drawable)?.callback as? View
                val loc = IntArray(2).also { cb?.getLocationOnScreen(it) }
                out.append("[rect=").append(rect).append(" r=").append(radius).append(" a=").append(alpha).append(" vis=").append(vis)
                    .append(" view=").append(cb?.javaClass?.name?.substringAfterLast('.')).append("@").append(loc[0]).append(",").append(loc[1])
                    .append(" ").append(cb?.width).append("x").append(cb?.height).append(" shown=").append(cb?.isShown).append("] ")
            }
            out.append("| ")
        }
        out.toString().ifEmpty { "none" }
    }.getOrElse { "error: $it" }

    private fun field(o: Any, name: String): Any? {
        var c: Class<*>? = o.javaClass
        while (c != null) {
            runCatching { return c.getDeclaredField(name).apply { isAccessible = true }.get(o) }
            c = c.superclass
        }
        throw NoSuchFieldException(name)
    }
}
