package com.omnipixel.signatures

import android.content.Context
import android.provider.Settings
import android.util.Log
import de.robv.android.xposed.XposedBridge
import org.json.JSONObject
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.ZipFile

internal object CamLog {
    const val TAG = "OmniPixelSig"
    fun i(m: String) { runCatching { Log.i(TAG, m) } }
    /** Also goes to the Vector log (survives logcat rotation). */
    fun w(m: String, t: Throwable? = null) {
        runCatching { Log.w(TAG, m, t) }
        runCatching { XposedBridge.log("OmniPixel signatures: $m${t?.let { ": $it" } ?: ""}") }
    }
}

/** Spatial part of a look (the colour part is the LUT). Sizes are in pixels at a 1080-px short side. */
data class SignatureFx(
    val grain: Float, val grainSize: Float, val grainChroma: Float,
    val softenSigma: Float, val softenAmount: Float,
    val sharpenSigma: Float, val sharpenAmount: Float,
    val vignette: Float, val vigRadius: Float, val vigSoftness: Float,
    val chromaNoise: Float, val chromaSize: Float, val chromaPivot: Float,
    val downscaleLong: Int, val jpegQuality: Int,
    /** Colour strength (1 = the LUT as made, >1 pushes further). */
    val strength: Float = 1f,
    /** Dim scenes (indoors, night): the look eases to [indoorStrength] at EV100 <= [indoorEvLow], full at >= [indoorEvHigh]. */
    val indoorStrength: Float = 1f, val indoorEvLow: Float = 6.5f, val indoorEvHigh: Float = 9f,
    /** Lateral chromatic aberration: red/blue shift at the image corners, pixels at a 1080-px short side. */
    val caPx: Float = 0f,
) {
    /** 0..1 multiplier for a scene of [ev] (EV100 from EXIF; null = unknown, full look). */
    fun sceneK(ev: Float?): Float {
        if (ev == null || ev.isNaN() || indoorStrength >= 1f) return 1f
        val t = ((ev - indoorEvLow) / (indoorEvHigh - indoorEvLow)).coerceIn(0f, 1f)
        val s = t * t * (3 - 2 * t)
        return indoorStrength + (1f - indoorStrength) * s
    }

    val needsBlur get() = (softenSigma > 0f && softenAmount > 0f) || (sharpenSigma > 0f && sharpenAmount > 0f)
    val blurSigma get() = if (softenSigma > 0f && softenAmount > 0f) softenSigma else sharpenSigma

    companion object {
        fun parse(o: JSONObject): SignatureFx {
            fun obj(k: String) = o.optJSONObject(k) ?: JSONObject()
            val g = obj("grain"); val s = obj("soften"); val sh = obj("sharpen"); val v = obj("vignette")
            val c = obj("shadowChroma"); val ind = obj("indoor"); val ca = obj("chromaticAberration")
            return SignatureFx(
                g.optDouble("amount", 0.0).toFloat(), g.optDouble("size", 1.0).toFloat(), g.optDouble("chroma", 0.0).toFloat(),
                s.optDouble("sigma", 0.0).toFloat(), s.optDouble("amount", 0.0).toFloat(),
                sh.optDouble("sigma", 0.0).toFloat(), sh.optDouble("amount", 0.0).toFloat(),
                v.optDouble("amount", 0.0).toFloat(), v.optDouble("radius", 0.8).toFloat(), v.optDouble("softness", 0.6).toFloat(),
                c.optDouble("amount", 0.0).toFloat(), c.optDouble("size", 1.0).toFloat(), c.optDouble("pivot", 0.35).toFloat(),
                o.optInt("downscaleLong", 0), o.optInt("jpegQuality", 97).coerceIn(50, 100),
                o.optDouble("strength", 1.0).toFloat().coerceIn(0f, 3f),
                ind.optDouble("strength", 1.0).toFloat().coerceIn(0f, 1f),
                ind.optDouble("evLow", 6.5).toFloat(), ind.optDouble("evHigh", 9.0).toFloat().let { if (it <= ind.optDouble("evLow", 6.5).toFloat()) ind.optDouble("evLow", 6.5).toFloat() + 0.1f else it },
                ca.optDouble("px", 0.0).toFloat().coerceIn(0f, 6f),
            )
        }
    }
}

/**
 * A loaded look: [lut] = n^3 RGB float16 (r fastest), ready for a GL_RGB16F 3D texture.
 * [vfEnc] / [vfLin]: the viewfinder's colour transform fitted offline by looks.py (12 floats: row-major
 * 3x3 then offset) for SurfaceFlinger applying it to encoded values / to linear light; null when the
 * LUT came from an override .cube (the viewfinder then fits it on the phone).
 */
class Look(val id: String, val name: String, val hdr: Boolean, val fx: SignatureFx, val lutSize: Int, val lut: ByteBuffer,
           val vfEnc: FloatArray? = null, val vfLin: FloatArray? = null)

/**
 * Looks bundled in the module APK (assets/signatures, made by tools/photo-signatures/looks.py), with
 * per-look overrides from /sdcard/OmniPixel/PhotoSignatures/<id>.cube|.json (read directly if the
 * camera may, else from the copy the OmniPixel app syncs into the camera's external files dir).
 */
object SignatureStore {
    @Volatile var modulePath: String? = null
    const val OFF = "off"
    /** Built-in names, also used before the assets are read (UI). */
    val builtIn = linkedMapOf("leica" to "Leica Vibrant", "dirty" to "DirtyArse Leica", "koda" to "Kodachrome Fuji", "sony" to "Sony T200")
    @Volatile var maxZoom = 30.0f
        private set
    /** 35 mm-equivalent focal length taken as "1x" when estimating zoom from EXIF. */
    @Volatile var mainFocal35 = 24.0f
        private set
    @Volatile var order: List<String> = builtIn.keys.toList()
        private set
    private val cache = HashMap<String, Look>()
    @Volatile private var indexRead = false

    fun assetBytes(name: String) = asset(name)

    /**
     * The module APK, opened once and kept open. Pixel Camera's process lives for days (it stays
     * cached for the lock-screen camera), while every OmniPixel update installs the APK under a new
     * /data/app path and deletes the old one: re-opening [modulePath] then failed
     * (NoSuchFileException) and every photo stayed untouched ("signature unavailable"). An open
     * ZipFile keeps the old file readable, so the assets always match the code that is running.
     */
    @Volatile private var zip: ZipFile? = null

    /** Opens the APK now (called when the camera hooks install, while [modulePath] still exists). */
    fun openModule() { runCatching { moduleZip() }.onFailure { CamLog.w("open module apk", it) } }

    @Synchronized private fun moduleZip(): ZipFile? {
        zip?.let { return it }
        val paths = listOfNotNull(modulePath, currentApkPath()).distinct()
        for (p in paths) {
            val z = runCatching { ZipFile(p) }.getOrNull() ?: continue
            zip = z
            if (p != modulePath) CamLog.i("module apk reopened at $p")
            return z
        }
        error("module apk not found (${paths.joinToString()})")
    }

    /** Where the module APK is now (after an update), via the app's own package info. */
    private fun currentApkPath(): String? = runCatching {
        val c = StillHook.ctx ?: return null
        c.packageManager.getApplicationInfo("com.omnipixel", 0).sourceDir
    }.getOrNull()

    private fun asset(name: String): ByteArray? {
        if (modulePath == null) return null
        return runCatching {
            val z = moduleZip() ?: return null
            z.getEntry("assets/signatures/$name")?.let { e -> z.getInputStream(e).use { it.readBytes() } }
        }.onFailure { CamLog.w("asset $name", it); synchronized(this) { zip = null } }.getOrNull()
    }

    private fun overrideDirs(ctx: Context?): List<File> = listOfNotNull(
        File("/sdcard/OmniPixel/PhotoSignatures"),
        ctx?.getExternalFilesDir(null)?.let { File(it, "OmniPixel/PhotoSignatures") },
    )

    private fun override(ctx: Context?, name: String): ByteArray? {
        for (d in overrideDirs(ctx)) {
            val f = File(d, name)
            val b = runCatching { if (f.isFile) f.readBytes() else null }.getOrNull()
            if (b != null) { CamLog.i("override $f"); return b }
        }
        return null
    }

    fun readIndex() {
        if (indexRead) return
        indexRead = true
        runCatching {
            val o = JSONObject(String(asset("index.json") ?: return))
            maxZoom = o.optDouble("maxZoom", 30.0).toFloat()
            mainFocal35 = o.optDouble("mainFocal35", 24.0).toFloat()
            val a = o.optJSONArray("looks")
            if (a != null) order = (0 until a.length()).map { a.getString(it) }
        }.onFailure { CamLog.w("index", it) }
    }

    fun name(id: String) = if (id == OFF) com.omnipixel.shared.Names.SIGNATURE_OFF else cache[id]?.name ?: builtIn[id] ?: id

    @Synchronized fun get(ctx: Context?, id: String): Look? {
        if (id == OFF) return null
        cache[id]?.let { return it }
        readIndex()
        val t0 = System.nanoTime()
        val look = runCatching {
            val json = JSONObject(String(override(ctx, "$id.json") ?: asset("$id.json") ?: return null))
            val cube = override(ctx, "$id.cube")
            val (n, buf) = if (cube != null) parseCube(cube) else parseBin(asset(json.optString("lut", "$id.lut")) ?: return null)
            fun vf(space: String): FloatArray? = if (cube != null) null else json.optJSONObject("viewfinder")?.optJSONObject(space)?.let { o ->
                val m = o.optJSONArray("m"); val off = o.optJSONArray("o")
                if (m == null || off == null || m.length() != 9 || off.length() != 3) null
                else FloatArray(12) { i -> (if (i < 9) m.getDouble(i) else off.getDouble(i - 9)).toFloat() }
            }
            Look(id, json.optString("name", builtIn[id] ?: id), json.optBoolean("hdr", true), SignatureFx.parse(json), n, buf, vf("enc"), vf("lin"))
        }.onFailure { CamLog.w("load look $id", it) }.getOrNull() ?: return null
        cache[id] = look
        CamLog.i("look $id loaded (${look.lutSize}^3) in ${(System.nanoTime() - t0) / 1_000_000} ms")
        return look
    }

    fun cached(id: String): Look? = synchronized(this) { cache[id] }

    @Synchronized fun clear() { cache.clear(); indexRead = false }

    private fun parseBin(b: ByteArray): Pair<Int, ByteBuffer> {
        require(String(b, 0, 6) == "OPLUT1") { "bad lut magic" }
        val bb = ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN)
        val n = bb.getInt(8)
        require(n in 2..129 && b.size >= 12 + n * n * n * 6) { "bad lut size $n" }
        val out = ByteBuffer.allocateDirect(n * n * n * 6).order(ByteOrder.nativeOrder())
        out.put(b, 12, n * n * n * 6).flip()
        return n to out
    }

    /** .cube text (any size up to 129, domain 0..1) -> float16 buffer. */
    private fun parseCube(b: ByteArray): Pair<Int, ByteBuffer> {
        var n = 0
        var out: ByteBuffer? = null
        var count = 0
        String(b).lineSequence().forEach { raw ->
            val s = raw.trim()
            if (s.isEmpty() || s[0] == '#') return@forEach
            if (s.startsWith("LUT_3D_SIZE")) {
                n = s.substringAfter("LUT_3D_SIZE").trim().toInt()
                require(n in 2..129) { "bad cube size $n" }
                out = ByteBuffer.allocateDirect(n * n * n * 6).order(ByteOrder.nativeOrder())
                return@forEach
            }
            if (!(s[0].isDigit() || s[0] == '-' || s[0] == '.')) return@forEach
            val o = out ?: return@forEach
            val p = s.split(' ', '\t').filter { it.isNotEmpty() }
            if (p.size < 3 || count >= n * n * n) return@forEach
            for (k in 0 until 3) o.putShort(android.util.Half.toHalf(p[k].toFloat()))
            count++
        }
        val o = out
        require(o != null && count == n * n * n) { "cube has $count of ${n * n * n} entries" }
        o.flip()
        return n to o
    }
}

/**
 * Camera-side settings. The on/off switch comes from the OmniPixel app (it writes the global
 * setting [GLOBAL_KEY] with root); the chosen signature and date stamp are stored in the
 * camera's own preferences.
 */
object CamConfig {
    const val GLOBAL_KEY = "omnipixel_photo_signatures"
    const val GLOBAL_DEBUG = "omnipixel_photo_signatures_debug"
    private const val PREFS = "omnipixel_photo_signatures"

    fun enabled(ctx: Context): Boolean {
        val v = runCatching { Settings.Global.getString(ctx.contentResolver, GLOBAL_KEY) }
            .onFailure { CamLog.w("can't read $GLOBAL_KEY", it) }.getOrNull()
        if (v != null) return v != "0"
        // Fallback: a file the app writes into the camera's external files dir.
        val f = ctx.getExternalFilesDir(null)?.let { File(it, "OmniPixel/enabled") }
        return runCatching { f?.takeIf { it.isFile }?.readText()?.trim() != "0" }.getOrDefault(true)
    }

    fun debug(ctx: Context) = runCatching { Settings.Global.getString(ctx.contentResolver, GLOBAL_DEBUG) == "1" }.getOrDefault(false)

    private fun prefs(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    fun look(ctx: Context): String = runCatching { prefs(ctx).getString("look", SignatureStore.OFF) }.getOrNull() ?: SignatureStore.OFF
    fun setLook(ctx: Context, id: String) { runCatching { prefs(ctx).edit().putString("look", id).apply() } }
    fun stamp(ctx: Context): Stamp.Mode = Stamp.Mode.of(runCatching { prefs(ctx).getString("stamp", null) }.getOrNull())
    fun setStamp(ctx: Context, m: Stamp.Mode) { runCatching { prefs(ctx).edit().putString("stamp", m.id).apply() } }
}
