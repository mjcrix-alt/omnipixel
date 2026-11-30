package com.omnipixel.signatures

import android.content.ContentProviderOperation
import android.content.ContentResolver
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.provider.MediaStore
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Pixel Camera inserts each photo as a pending MediaStore item, writes Google's finished JPEG
 * (HDR+, Night Sight, Super Res Zoom...) and then publishes it with an update that sets
 * IS_PENDING = 0 (seen as ContentResolver.applyBatch on its MediaFS IO thread). We hold that
 * publish: grade the finished file, write it into the still-pending item, then let the publish
 * through. If grading fails or takes longer than [TIMEOUT_MS], Google's file is published untouched.
 * The shutter and capture pipeline are never touched.
 */
internal object StillHook {
    private const val TIMEOUT_MS = 8000L
    private const val MAX_TRACKED = 64

    /** Look and zoom at the moment the photo was taken (insert), per pending uri. */
    private class Shot(val look: String, val stamp: Stamp.Mode, val uiZoom: Float?, val time: Long)
    private val shots = ConcurrentHashMap<String, Shot>()
    @Volatile var ctx: Context? = null
    @Volatile var enabledCache = true

    fun install() {
        XposedBridge.hookAllMethods(ContentResolver::class.java, "insert", object : XC_MethodHook() {
            override fun afterHookedMethod(p: MethodHookParam) {
                runCatching {
                    val uri = p.args.getOrNull(0) as? Uri ?: return
                    val v = p.args.getOrNull(1) as? ContentValues ?: return
                    val res = p.result as? Uri ?: return
                    if (!isImages(uri) || v.getAsInteger(MediaStore.MediaColumns.IS_PENDING) != 1) return
                    val c = ctx ?: return
                    val look = if (enabledCache) CamConfig.look(c) else SignatureStore.OFF
                    val stamp = if (enabledCache) CamConfig.stamp(c) else Stamp.Mode.OFF
                    if (shots.size > MAX_TRACKED) shots.clear()
                    shots[res.toString()] = Shot(look, stamp, ZoomWatch.zoom, System.currentTimeMillis())
                    CamLog.i("shot ${res.lastPathSegment} signature=$look stamp=${stamp.id} uiZoom=${ZoomWatch.zoom}")
                }
            }
        })
        XposedBridge.hookAllMethods(ContentResolver::class.java, "applyBatch", object : XC_MethodHook() {
            override fun beforeHookedMethod(p: MethodHookParam) {
                @Suppress("UNCHECKED_CAST")
                val ops = p.args.getOrNull(1) as? java.util.ArrayList<ContentProviderOperation> ?: return
                for (op in ops) {
                    val uri = runCatching { op.uri }.getOrNull() ?: continue
                    if (!runCatching { op.isUpdate }.getOrDefault(false) || !isImages(uri)) continue
                    val v = opValues(op) ?: continue
                    if (v.getAsInteger(MediaStore.MediaColumns.IS_PENDING) == 0) onPublish(p.thisObject as ContentResolver, uri, v)
                }
            }
        })
        XposedBridge.hookAllMethods(ContentResolver::class.java, "update", object : XC_MethodHook() {
            override fun beforeHookedMethod(p: MethodHookParam) {
                val uri = p.args.getOrNull(0) as? Uri ?: return
                val v = p.args.getOrNull(1) as? ContentValues ?: return
                if (isImages(uri) && v.getAsInteger(MediaStore.MediaColumns.IS_PENDING) == 0) onPublish(p.thisObject as ContentResolver, uri, v)
            }
        })
        CamLog.i("still hook installed")
    }

    /** The values of an update op (public API first; the field is an ArrayMap on Android 11+). */
    private fun opValues(op: ContentProviderOperation): ContentValues? {
        runCatching { return op.resolveValueBackReferences(arrayOf(), 0) }
        return runCatching {
            when (val f = XposedHelpers.getObjectField(op, "mValues")) {
                is ContentValues -> f
                is Map<*, *> -> ContentValues().apply {
                    f.forEach { (k, v) -> when (v) { is Int -> put(k as String, v); is Long -> put(k as String, v); is String -> put(k as String, v); is Boolean -> put(k as String, v); else -> {} } }
                }
                else -> null
            }
        }.onFailure { CamLog.w("op values", it) }.getOrNull()
    }

    private fun isImages(u: Uri) = u.authority == MediaStore.AUTHORITY && u.pathSegments.contains("images")

    /** Runs on the camera's IO thread, inside its publish call. Never throws. */
    private fun onPublish(cr: ContentResolver, uri: Uri, values: ContentValues) {
        val shot = shots.remove(uri.toString())
        val t0 = System.currentTimeMillis()
        if (shot != null) CamLog.i("publish ${uri.lastPathSegment}: ${t0 - shot.time} ms after capture (signature=${shot.look} stamp=${shot.stamp.id})")
        try {
            val c = ctx ?: return
            if (shot == null) return CamLog.i("publish ${uri.lastPathSegment}: not seen at capture, untouched")
            var lookId = shot.look
            if (lookId == SignatureStore.OFF && shot.stamp == Stamp.Mode.OFF) return
            if (!CamConfig.enabled(c)) return
            val name = values.getAsString(MediaStore.MediaColumns.DISPLAY_NAME) ?: ""
            val mime = values.getAsString(MediaStore.MediaColumns.MIME_TYPE)
            if (mime != null && mime != "image/jpeg") return CamLog.i("$name: $mime, untouched")
            val orig = cr.openInputStream(uri)?.use { it.readBytes() } ?: return CamLog.w("$name: can't read")
            if (orig.size < 4 || orig[0] != 0xFF.toByte() || orig[1] != 0xD8.toByte()) return CamLog.i("$name: not a JPEG, untouched")
            JpegMeta.skipReason(orig)?.let { return CamLog.i("$name: skipped ($it), untouched") }
            // The signature never applies above the zoom limit or at unknown zoom; the date stamp may.
            var zoom = Float.NaN
            if (lookId != SignatureStore.OFF) {
                val why = gate(orig, shot.uiZoom)
                if (why != null) { CamLog.i("$name: signature not applied ($why)"); lookId = SignatureStore.OFF } else zoom = lastZoom
            }
            val stamp = Stamp.spec(c, shot.stamp, JpegMeta.dateTimeOriginal(orig))
            if (lookId == SignatureStore.OFF && stamp == null) return CamLog.i("$name: nothing to do, untouched")
            if (CamConfig.debug(c)) saveOriginal(c, name, orig)
            val look = if (lookId == SignatureStore.OFF) null else SignatureStore.get(c, lookId) ?: return CamLog.w("$name: signature $lookId unavailable, untouched")
            val cancelled = AtomicBoolean(false)
            val seed = (shot.time xor (shot.time ushr 32)).toInt() xor name.hashCode()
            val task = Grader.onGl { Grader.grade(orig, look, seed, stamp) { cancelled.get() } }
            val res = try { task.get(TIMEOUT_MS, TimeUnit.MILLISECONDS) } catch (t: Throwable) {
                cancelled.set(true)
                CamLog.w("$name: grading failed or timed out after ${System.currentTimeMillis() - t0} ms, Google's photo kept", t.cause ?: t)
                return
            }
            // Write the graded file into the still-pending item; on any error put Google's back.
            try {
                cr.openFileDescriptor(uri, "rwt")?.use { fd -> java.io.FileOutputStream(fd.fileDescriptor).use { it.write(res.bytes); it.fd.sync() } }
                    ?: error("no fd")
            } catch (t: Throwable) {
                CamLog.w("$name: write failed, restoring Google's photo", t)
                runCatching { cr.openFileDescriptor(uri, "rwt")?.use { fd -> java.io.FileOutputStream(fd.fileDescriptor).use { it.write(orig) } } }
                return
            }
            CamLog.i("graded $name signature=$lookId stamp=${shot.stamp.id} ev=${Grader.lastSceneEv?.let { "%.1f".format(it) }} ${res.w}x${res.h} hdr=${res.hdr} zoom=${"%.2f".format(zoom)} gpu=${res.gpuMs}ms total=${res.totalMs}ms held=${System.currentTimeMillis() - t0}ms ${orig.size / 1024}->${res.bytes.size / 1024} KB")
        } catch (t: Throwable) {
            CamLog.w("publish hook error (photo untouched)", t)
        }
    }

    @Volatile private var lastZoom = 1f

    /**
     * Why a photo stays untouched (Motion Photo / Portrait / depth, unknown zoom, above the zoom
     * limit) or null to grade it. Zoom = EXIF DigitalZoomRatio x (FocalLengthIn35mmFilm / main
     * camera's 35 mm), cross-checked with the viewfinder's zoom toggle when it could be read.
     */
    fun gate(orig: ByteArray, uiZoom: Float?): String? {
        JpegMeta.skipReason(orig)?.let { return "skipped ($it)" }
        val (dz, f35) = JpegMeta.zoomTags(orig)
        val exifZoom = if (dz == null && f35 == null) null else (if (dz == null || dz <= 0f) 1f else dz) * ((f35 ?: SignatureStore.mainFocal35) / SignatureStore.mainFocal35)
        val zoom = listOfNotNull(exifZoom, uiZoom).maxOrNull() ?: return "zoom unknown"
        lastZoom = zoom
        if (zoom > SignatureStore.maxZoom) return "zoom ${"%.1f".format(zoom)}x > ${SignatureStore.maxZoom}x"
        return null
    }

    private fun saveOriginal(c: Context, name: String, b: ByteArray) {
        runCatching {
            val d = File(c.getExternalFilesDir(null), "OmniPixel/originals").apply { mkdirs() }
            File(d, name.ifEmpty { "${System.currentTimeMillis()}.jpg" }).writeBytes(b)
        }.onFailure { CamLog.w("debug original", it) }
    }
}
