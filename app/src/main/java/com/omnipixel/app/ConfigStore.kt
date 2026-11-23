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

/** Root helpers (the phone is rooted; LSPosed needs it anyway). */
object Root {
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
