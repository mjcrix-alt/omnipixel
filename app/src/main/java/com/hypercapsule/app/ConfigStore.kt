package com.hypercapsule.app

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Binder
import com.hypercapsule.shared.Config
import com.hypercapsule.shared.Ipc

object ConfigStore {
    private const val PREFS = "config"
    private const val KEY = "json"

    fun load(ctx: Context): Config =
        Config.fromJson(ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY, null))

    fun save(ctx: Context, c: Config) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY, c.toJson()).apply()
        ctx.sendBroadcast(Intent(Ipc.ACTION_CONFIG_CHANGED).setPackage(Ipc.SYSTEMUI_PKG))
    }

    fun broadcast(ctx: Context, action: String, extra: String? = null) {
        val i = Intent(action).setPackage(Ipc.SYSTEMUI_PKG)
        if (extra != null) i.putExtra(Ipc.EXTRA_PREVIEW, extra)
        ctx.sendBroadcast(i)
    }
}

/** Read-only settings for SystemUI. Only SystemUI (and ourselves) may read it. */
class ConfigProvider : ContentProvider() {
    override fun onCreate() = true

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?,
                       selectionArgs: Array<out String>?, sortOrder: String?): Cursor? {
        val ctx = context ?: return null
        val callerPkgs = ctx.packageManager.getPackagesForUid(Binder.getCallingUid()).orEmpty()
        if (callerPkgs.none { it == Ipc.SYSTEMUI_PKG || it == Ipc.MODULE_PKG }) return null
        return MatrixCursor(arrayOf("json")).apply { addRow(arrayOf(ConfigStore.load(ctx).toJson())) }
    }

    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) = 0
}

/** Root helpers (the phone is rooted; LSPosed needs it anyway). */
object Root {
    fun restartSystemUi(): Boolean = run("killall com.android.systemui || pkill -f com.android.systemui")

    private fun run(cmd: String): Boolean = runCatching {
        Runtime.getRuntime().exec(arrayOf("su", "-c", cmd)).waitFor() == 0
    }.getOrDefault(false)
}
