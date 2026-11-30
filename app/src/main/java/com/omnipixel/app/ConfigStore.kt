package com.omnipixel.app

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Binder
import com.omnipixel.shared.Config
import com.omnipixel.shared.Ipc

object ConfigStore {
    private const val PREFS = "config"
    private const val KEY = "json"

    fun hasSaved(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).contains(KEY)

    fun load(ctx: Context): Config =
        Config.fromJson(ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY, null))

    fun save(ctx: Context, c: Config) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY, c.toJson()).apply()
        ctx.sendBroadcast(Intent(Ipc.ACTION_CONFIG_CHANGED).setPackage(Ipc.SYSTEMUI_PKG))
        ctx.sendBroadcast(Intent(Ipc.ACTION_CONFIG_CHANGED).setPackage(Ipc.LAUNCHER_PKG))
    }

    fun broadcast(ctx: Context, action: String, extra: String? = null) {
        val i = Intent(action).setPackage(Ipc.SYSTEMUI_PKG)
        if (extra != null) i.putExtra(Ipc.EXTRA_PREVIEW, extra)
        ctx.sendBroadcast(i)
    }
}

/** Read-only settings for the hooks. Only SystemUI, Pixel Launcher (and ourselves) may read it. */
class ConfigProvider : ContentProvider() {
    override fun onCreate() = true

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?,
                       selectionArgs: Array<out String>?, sortOrder: String?): Cursor? {
        val ctx = context ?: return null
        val callerPkgs = ctx.packageManager.getPackagesForUid(Binder.getCallingUid()).orEmpty()
        if (callerPkgs.none { it == Ipc.SYSTEMUI_PKG || it == Ipc.MODULE_PKG || it == Ipc.LAUNCHER_PKG }) return null
        return MatrixCursor(arrayOf("json")).apply { addRow(arrayOf(ConfigStore.load(ctx).toJson())) }
    }

    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) = 0
}

/**
 * System font state, owned by the root module (/data/adb/omnipixel): [wanted] = the switch,
 * [mounted] = Google Sans Flex is the system's sans-serif right now, [autoOff] = why the module's
 * boot guard turned it off (null if it didn't). Null from [Root.fontState] = no root / no module.
 */
data class FontState(val wanted: Boolean, val mounted: Boolean, val autoOff: String?)

/** Root helpers (the phone is rooted; LSPosed needs it anyway). */
object Root {
    private const val MODULE_FONT_SH = "/data/adb/modules/omnipixel/font.sh"

    /** Reads the root module's font state. Blocking, root. */
    fun fontState(): FontState? = runCatching {
        val (code, out) = exec("[ -f $MODULE_FONT_SH ] || exit 3; sh $MODULE_FONT_SH status")
        if (code != 0) return null
        val kv = out.lines().mapNotNull { l -> l.indexOf('=').takeIf { it > 0 }?.let { l.substring(0, it) to l.substring(it + 1).trim() } }.toMap()
        FontState(kv["wanted"] == "1", kv["mounted"] == "1", kv["autooff"]?.takeIf { it.isNotBlank() })
    }.getOrNull()

    /**
     * Turns the system font on / off for the next boot (the module builds or drops the overlay in
     * post-fs-data). Turning it on clears an earlier automatic switch-off. Blocking, root.
     */
    fun setFont(on: Boolean): String? = runCatching {
        val cmd = if (on) "mkdir -p /data/adb/omnipixel && echo 1 > /data/adb/omnipixel/font_flex && rm -f /data/adb/omnipixel/font_autooff /data/adb/omnipixel/font_pending"
        else "echo 0 > /data/adb/omnipixel/font_flex"
        val (code, out) = exec("[ -f $MODULE_FONT_SH ] || exit 3; $cmd")
        when (code) {
            0 -> null
            3 -> "Install or update the OmniPixel root module first"
            null -> "Timed out waiting for root"
            else -> "Couldn't save (exit $code) ${out.take(120)}"
        }
    }.getOrElse { "Couldn't save: ${it.message}" }

    /**
     * Photo Signatures on/off for Pixel Camera: a global setting the camera reads (it can't see our
     * provider), plus custom signatures copied from /sdcard/OmniPixel/PhotoSignatures into the camera's own
     * files dir (it may not read other apps' files). Blocking, root. Null = ok, else a message.
     */
    fun setPhotoSignatures(on: Boolean): String? = runCatching {
        val cam = "com.google.android.GoogleCamera"
        val v = if (on) 1 else 0
        val dst = "/data/media/0/Android/data/$cam/files/OmniPixel"
        val src = "/data/media/0/OmniPixel/PhotoSignatures"
        val cmd = "settings put global omnipixel_photo_signatures $v; " +
            "u=${'$'}(stat -c %u /data/data/$cam 2>/dev/null); " +
            "if [ -n \"${'$'}u\" ]; then mkdir -p $dst/PhotoSignatures; echo $v > $dst/enabled; rm -f $dst/PhotoSignatures/*; " +
            "for f in $src/*.cube $src/*.json; do [ -f \"${'$'}f\" ] && cp \"${'$'}f\" $dst/PhotoSignatures/; done; " +
            "chown -R ${'$'}u:1078 /data/media/0/Android/data/$cam/files; chmod -R ug+rwX /data/media/0/Android/data/$cam/files; restorecon -R /data/media/0/Android/data/$cam 2>/dev/null; fi; true"
        val (code, out) = exec(cmd)
        if (code == 0) null else "Couldn't apply ${com.omnipixel.shared.Names.SIGNATURES} (exit $code) ${out.take(120)}"
    }.getOrElse { "Couldn't apply ${com.omnipixel.shared.Names.SIGNATURES}: ${it.message}" }

    /**
     * Picture-in-picture off (app-op ignore) for [off], back to default for [on]. Blocking, root.
     * Used for "Go into the island instead of picture-in-picture".
     */
    fun setPip(off: Collection<String>, on: Collection<String>): String? = runCatching {
        val cmd = (off.map { "appops set $it PICTURE_IN_PICTURE ignore" } + on.map { "appops set $it PICTURE_IN_PICTURE default" })
            .joinToString("; ").ifBlank { return null }
        val (code, out) = exec(cmd)
        if (code == 0) null else "PiP setting failed (exit $code) ${out.take(120)}"
    }.getOrElse { "PiP setting failed: ${it.message}" }

    /**
     * Kills SystemUI so the system restarts it (it's a persistent process). Blocking — call off
     * the main thread. Returns null on success, otherwise a message to show the user.
     */
    fun restartSystemUi(): String? {
        // pidof matches the exact process name (not :screenshot etc.); fall back to killall/pkill.
        val cmd = "pid=\$(pidof com.android.systemui); " +
            "if [ -n \"\$pid\" ]; then kill \$pid; " +
            "else killall com.android.systemui || pkill -f com.android.systemui; fi"
        val (code, out) = try {
            exec(cmd)
        } catch (e: java.io.IOException) {
            return "Couldn't run su — is the phone rooted? (${e.message})"
        } catch (e: Exception) {
            return "Restart failed: ${e.message}"
        }
        return when {
            code == 0 -> null
            code == null -> "Timed out waiting for root — approve OmniPixel in your root manager"
            out.contains("denied", true) || out.contains("not allowed", true) || out.contains("permission", true) ->
                "Root denied — grant OmniPixel root in Magisk / KernelSU / APatch"
            else -> "Restart failed (exit $code)${if (out.isNotBlank()) ": ${out.trim().take(200)}" else ""}"
        }
    }

    /**
     * The island settings saved by the old HyperCapsule app (com.hypercapsule), if it's still
     * installed: read once with root so calibration etc. carry over to OmniPixel. Blocking.
     */
    fun readOldHyperCapsuleConfig(): String? = runCatching {
        val (code, out) = exec("cat /data/data/com.hypercapsule/shared_prefs/config.xml")
        if (code != 0) return null
        val raw = Regex("<string name=\"json\">(.*?)</string>", RegexOption.DOT_MATCHES_ALL).find(out)?.groupValues?.get(1)
            ?: return null
        raw.replace("&quot;", "\"").replace("&apos;", "'").replace("&lt;", "<").replace("&gt;", ">").replace("&amp;", "&")
            .takeIf { it.trimStart().startsWith("{") }
    }.getOrNull()

    /** Runs [cmd] as root. Returns (exit code or null on timeout, combined output). */
    private fun exec(cmd: String): Pair<Int?, String> {
        val p = ProcessBuilder("su", "-c", cmd).redirectErrorStream(true).start()
        p.outputStream.close()
        val out = StringBuilder()
        val reader = Thread { runCatching { out.append(p.inputStream.bufferedReader().readText()) } }
            .apply { isDaemon = true; start() }
        // Generous timeout: the user may need to answer a root prompt the first time.
        val done = p.waitFor(30, java.util.concurrent.TimeUnit.SECONDS)
        if (!done) { p.destroy(); return null to "" }
        reader.join(1000)
        return p.exitValue() to out.toString()
    }
}
