package com.omnipixel.signatures

import android.app.Activity
import android.app.Application
import android.content.Context
import android.database.ContentObserver
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers

/**
 * Photo Signatures for Pixel Camera (com.google.android.GoogleCamera). Only framework boundaries are
 * hooked — Application start, Activity resume/pause, SurfaceView's holder, ContentResolver — and
 * Google Camera's views are found by stable resource names. No obfuscated classes, no integer ids.
 * Every hook is wrapped: on any failure Google Camera behaves as stock.
 */
object PhotoSignatures {
    @Volatile var enabled = true
        private set
    @Volatile var accent = 0xFFABA3FF.toInt()
        private set
    private var app: Context? = null
    @Volatile private var look = SignatureStore.OFF
    @Volatile private var video = false
    private val main by lazy { Handler(Looper.getMainLooper()) }

    fun install() {
        // Hold the module APK open now: an OmniPixel update deletes this path while the camera lives on.
        SignatureStore.openModule()
        safely("context") {
            XposedHelpers.findAndHookMethod(android.app.Instrumentation::class.java, "callApplicationOnCreate", Application::class.java,
                object : XC_MethodHook() { override fun afterHookedMethod(p: MethodHookParam) { runCatching { onApp(p.args[0] as Context) }.onFailure { CamLog.w("start", it) } } })
        }
        safely("activity") {
            // Instrumentation is what ActivityThread calls (Activity.onResume itself can be inlined).
            XposedBridge.hookAllMethods(android.app.Instrumentation::class.java, "callActivityOnResume", object : XC_MethodHook() {
                override fun afterHookedMethod(p: MethodHookParam) { runCatching { onResume(p.args[0] as Activity) }.onFailure { CamLog.w("resume", it) } }
            })
            XposedBridge.hookAllMethods(android.app.Instrumentation::class.java, "callActivityOnPause", object : XC_MethodHook() {
                override fun afterHookedMethod(p: MethodHookParam) { runCatching { SignatureUi.onPause(p.args[0] as Activity) } }
            })
        }
        safely("still") { StillHook.install() }
        SignatureUi.onLookChanged = { id -> runCatching { select(id) }.onFailure { CamLog.w("select", it) } }
        CamLog.i("Photo Signatures installed")
    }

    private fun safely(what: String, f: () -> Unit) = try { f() } catch (t: Throwable) { CamLog.w("hook $what failed", t) }
    private fun prefs(c: Context) = c.getSharedPreferences("omnipixel_photo_signatures", Context.MODE_PRIVATE)

    private fun onApp(c: Context) {
        if (app != null) return
        app = c; StillHook.ctx = c
        refreshEnabled(c)
        accent = prefs(c).getInt("accent", accent)
        look = CamConfig.look(c)
        runCatching {
            c.contentResolver.registerContentObserver(Settings.Global.getUriFor(CamConfig.GLOBAL_KEY), false, object : ContentObserver(main) {
                override fun onChange(selfChange: Boolean) { refreshEnabled(c); applyViewfinder() }
            })
        }
        // Warm up off the main thread: index, current look and the GPU context, so the first photo is quick.
        Grader.onGl {
            SignatureStore.readIndex()
            if (look != SignatureStore.OFF) SignatureStore.get(c, look)
        }
        applyViewfinder()
        TestHarness.register(c)
    }

    private fun refreshEnabled(c: Context) {
        enabled = CamConfig.enabled(c)
        StillHook.enabledCache = enabled
        Viewfinder.wanted = enabled
        Viewfinder.diagScale = if (CamConfig.debug(c)) runCatching { Settings.Global.getString(c.contentResolver, "omnipixel_photo_signatures_vfdiag")?.toFloat() }.getOrNull() ?: 0f else 0f
        Viewfinder.diagTarget = if (CamConfig.debug(c)) runCatching { Settings.Global.getString(c.contentResolver, "omnipixel_photo_signatures_vftarget") }.getOrNull() ?: "" else ""
        Viewfinder.setSpace(runCatching { Settings.Global.getString(c.contentResolver, Viewfinder.SPACE_KEY) }.getOrNull())
        CamLog.i("enabled=$enabled")
    }

    private fun onResume(a: Activity) {
        if (a.packageName != a.applicationContext.packageName) return
        app?.let { refreshEnabled(it); look = CamConfig.look(it) }
        SignatureUi.onResume(a)
        Viewfinder.attach(a)
        applyViewfinder()
    }

    fun currentLook() = look
    fun lookActive() = enabled && look != SignatureStore.OFF

    fun setAccent(c: Context, color: Int) {
        if (color == accent) return
        accent = color; runCatching { prefs(c).edit().putInt("accent", color).apply() }
    }

    fun updateMode(isVideo: Boolean) {
        if (isVideo != video) { video = isVideo; CamLog.i("mode: ${if (isVideo) "video" else "photo"}") }
        applyViewfinder()
    }

    private fun select(id: String) {
        val c = app ?: return
        look = id
        CamConfig.setLook(c, id)
        CamLog.i("look selected: $id")
        SignatureUi.currentActivity()?.let { a -> SignatureUi.showTag(a, SignatureStore.name(id)) }
        applyViewfinder()
    }

    /** Viewfinder mix: look on in Photo mode up to the zoom limit; off (fading) otherwise. */
    private fun applyViewfinder() {
        val c = app ?: return
        val id = look
        if (!enabled || id == SignatureStore.OFF) { main.post { Viewfinder.setLook(null, 0f) }; return }
        val z = ZoomWatch.zoom
        val mix = if (video || (z != null && z > SignatureStore.maxZoom)) 0f else 1f
        val cached = SignatureStore.cached(id)
        if (cached != null) main.post { Viewfinder.setLook(cached, mix) }
        else Grader.onGl { SignatureStore.get(c, id)?.let { l -> main.post { if (look == id) Viewfinder.setLook(l, mix) } } }
    }
}
