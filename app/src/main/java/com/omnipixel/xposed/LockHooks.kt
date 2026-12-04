package com.omnipixel.xposed

import android.view.View
import com.omnipixel.lockscreen.LockScreen
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers

/**
 * SystemUI hooks for OmniPixel's lock screen (feature "Lock screen"). Each is installed on its
 * own and every callback is wrapped; all of them do nothing unless the feature is on.
 * Mapped against Pixel 10 Pro, Android 17, DP11.261002.005 (see docs/HOOKS.md).
 */
object LockHooks {
    private const val VIS_PROVIDER = "com.android.systemui.statusbar.notification.interruption.KeyguardNotificationVisibilityProviderImpl"
    private const val WEATHER_VIEW = "com.google.android.systemui.smartspace.WeatherSmartspaceView"
    private const val VIEW_HOLDER = "androidx.compose.ui.viewinterop.AndroidViewHolder"
    private const val NOTIF_BG = "com.android.systemui.statusbar.notification.row.NotificationBackgroundView"

    private val setMeasured by lazy {
        View::class.java.getDeclaredMethod("setMeasuredDimension", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType).apply { isAccessible = true }
    }

    fun install(cl: ClassLoader, report: (String, String) -> Unit) {
        hook("lockNotifFilter", report) {
            val cls = XposedHelpers.findClass(VIS_PROVIDER, cl)
            XposedBridge.hookAllConstructors(cls, after { LockScreen.visibilityProvider = it.thisObject })
            val n = XposedBridge.hookAllMethods(cls, "shouldHideNotification", after { p ->
                val key = entryKey(p.args[0]) ?: return@after
                if (p.result == true) { LockScreen.noteFilter(key, "stock"); return@after }
                val hide = LockScreen.hideFromLockscreen(key)
                LockScreen.noteFilter(key, if (hide) "ours" else "shown")
                if (hide) p.result = true
            }).size
            check(n > 0) { "shouldHideNotification not found" }
        }
        hook("lockWeather", report) {
            val cls = XposedHelpers.findClass(WEATHER_VIEW, cl)
            fun read(v: Any) {
                val tv = runCatching { XposedHelpers.getObjectField(v, "mView") as? android.widget.TextView }.getOrNull()
                val text = tv?.text?.toString()?.takeIf { it.isNotBlank() }
                val desc = (tv?.contentDescription ?: (v as? View)?.contentDescription)?.toString()
                // DoubleShadowIconDrawable draws through its own RenderNode; take the plain icon inside it.
                val dsid = runCatching { XposedHelpers.getObjectField(v, "mIconDrawable") }.getOrNull()
                val icon = runCatching { (XposedHelpers.getObjectField(dsid, "mIconDrawable") as? android.graphics.drawable.InsetDrawable)?.drawable }.getOrNull()
                    ?: (dsid as? android.graphics.drawable.Drawable)
                // The condition: the description without the temperature ("Rain, 8°C" -> "Rain").
                val cond = desc?.replace(text ?: "\u0000", "")?.trim(' ', ',', '.', ';')?.takeIf { it.isNotBlank() && it.length < 30 }
                Hooks.status["lockWeatherRaw"] = "text=$text desc=$desc icon=${icon != null}"
                LockScreen.onWeather(text?.replace("C", "")?.replace("F", "")?.trim(), cond, icon?.constantState?.newDrawable()?.mutate() ?: icon)
            }
            val n = XposedBridge.hookAllMethods(cls, "onSmartspaceTargetsUpdated", after { p -> (p.thisObject as? View)?.post { runCatching { read(p.thisObject) } } }).size
            XposedBridge.hookAllMethods(cls, "onAttachedToWindow", after { p -> (p.thisObject as? View)?.post { runCatching { read(p.thisObject) } } })
            check(n > 0) { "onSmartspaceTargetsUpdated not found" }
        }
        hook("lockWallOffset", report) {
            val cls = XposedHelpers.findClass("com.android.systemui.wallpapers.ImageWallpaper\$CanvasEngine", cl)
            val n = XposedBridge.hookAllMethods(cls, "onOffsetsChanged", after { p ->
                val x = p.args.getOrNull(0) as? Float ?: return@after
                android.os.Handler(android.os.Looper.getMainLooper()).post { com.omnipixel.lockscreen.WallBlur.onOffset(x) }
            }).size
            check(n > 0) { "onOffsetsChanged not found" }
        }
        hook("lockNoCustomize", report) {
            // Long-press on an empty lock screen area opens "Customize lock screen": off while ours is on.
            val ia = XposedHelpers.findClass("com.android.systemui.keyguard.domain.interactor.KeyguardTouchHandlingInteractor", cl)
            val n = XposedBridge.hookAllMethods(ia, "onLongPress", before { p -> if (LockScreen.active) p.result = null }).size
            check(n > 0) { "onLongPress not found" }
        }
        hook("lockMeasure", report) {
            val cls = XposedHelpers.findClass(VIEW_HOLDER, cl)
            XposedHelpers.findAndHookMethod(cls, "onMeasure", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType, after { p ->
                val v = p.thisObject as View
                if (!LockScreen.active) return@after
                LockScreen.onHolderMeasured(v as android.view.ViewGroup)
                if (v in LockScreen.collapsed) setMeasured.invoke(v, v.measuredWidth, 0)
                else LockScreen.shrunk[v]?.let { d -> setMeasured.invoke(v, v.measuredWidth, (v.measuredHeight - d).coerceAtLeast(0)) }
            })
        }
        hook("lockNowPlaying", report) {
            // Pixel's Now Playing line: every update (song, "See what's playing", searching) goes through here.
            val cls = XposedHelpers.findClass("com.google.android.systemui.ambientmusic.AmbientIndicationContainer", cl)
            val n = XposedBridge.hookAllMethods(cls, "setAmbientMusic", after { p -> com.omnipixel.lockscreen.NowPlaying.onAmbient(p.thisObject, p.args) }).size
            check(n > 0) { "setAmbientMusic not found" }
        }
        hook("lockIdMic", report) {
            // Mic indicator: drop Now Playing / ASI's mic item only during an automatic identification (setting, default off).
            val cls = XposedHelpers.findClass("com.android.systemui.privacy.AppOpsPrivacyItemMonitor", cl)
            val n = XposedBridge.hookAllMethods(cls, "toPrivacyItemLocked", after { p ->
                if (com.omnipixel.lockscreen.NowPlaying.hideMic(p.result)) p.result = null
            }).size
            check(n > 0) { "toPrivacyItemLocked not found" }
        }
        hook("lockTransition", report) {
            // Keyguard transition steps (LOCKSCREEN <-> AOD, -> GONE / UNDEFINED …): our layers follow their value.
            val cls = XposedHelpers.findClass("com.android.systemui.keyguard.data.repository.KeyguardTransitionRepositoryImpl", cl)
            val n = XposedBridge.hookAllMethods(cls, "emitTransition", after { p ->
                val st = p.args[0] ?: return@after
                LockScreen.onTransition(
                    XposedHelpers.getObjectField(st, "from")?.toString() ?: "",
                    XposedHelpers.getObjectField(st, "to")?.toString() ?: "",
                    XposedHelpers.getFloatField(st, "value"),
                    XposedHelpers.getObjectField(st, "transitionState")?.toString() ?: "",
                )
            }).size
            check(n > 0) { "emitTransition not found" }
        }
        hook("lockWakeEarly", report) {
            // The earliest wake signal (power key / tap): it comes ~50-100 ms before the display leaves doze and
            // before the AOD>LOCKSCREEN transition. The AOD player's glow is let go here, so it isn't on screen when
            // the panel leaves its low-power mode and the brightness comes up (qa3: a flicker as the wake started).
            // (Beta 4: the keyguard service's binder stub, an anonymous KeyguardService$N, is called straight from
            // the window manager on a binder thread; the mediator / lifecycle observers follow on the main thread.)
            val targets = (1..6).map { "com.android.systemui.keyguard.KeyguardService\$$it" to "onStartedWakingUp" } + listOf(
                "com.android.systemui.keyguard.KeyguardViewMediator" to "handleNotifyStartedWakingUp",
                "com.android.systemui.statusbar.phone.UnlockedScreenOffAnimationController" to "onStartedWakingUp",
                "com.android.systemui.keyguard.WakefulnessLifecycle" to "dispatchStartedWakingUp",
            )
            var n = 0
            for ((c, m) in targets) {
                val cls = XposedHelpers.findClassIfExists(c, cl) ?: continue
                n += XposedBridge.hookAllMethods(cls, m, before { LockScreen.onStartedWakingUp(c.substringAfterLast('.')) }).size
            }
            check(n > 0) { "no started-waking-up method found" }
        }
        hook("lockBioUnlock", report) {
            // Fingerprint / face unlock without the bouncer: wake-and-unlock (from AOD / screen off) or
            // unlock-collapsing (awake lock screen). Our layers leave in step with the keyguard.
            val cls = XposedHelpers.findClass("com.android.systemui.statusbar.phone.BiometricUnlockController", cl)
            XposedBridge.hookAllConstructors(cls, after { LockScreen.bioController = it.thisObject })
            val n = XposedBridge.hookAllMethods(cls, "startWakeAndUnlock", before { p ->
                val src = p.args.getOrNull(1) ?: return@before
                if (!src.javaClass.name.endsWith("BiometricUnlockSource")) return@before
                LockScreen.onBioUnlock(p.args[0] as Int, src.toString())
            }).size
            check(n > 0) { "startWakeAndUnlock not found" }
        }
        hook("lockShortcutHide", report) {
            // A17 draws the torch / camera shortcuts in Compose (ShortcutElementProvider.KeyguardShortcut;
            // the LaunchableLinearLayouts are 0x0 leftovers). The button itself (background, icon, the
            // shake / press graphicsLayer) is the content lambda KeyguardShortcut hands to Expandable
            // (ShortcutElementProvider$$ExternalSyntheticLambda4, its modifier in field f$2; the composable's
            // own modifier parameter only reaches a placeholder Box). Our discs replace the button: that
            // modifier gets alpha(0) once per lambda (drawing only; touches, hold-to-use and its haptics
            // stay stock), so ours can move (goo, kicks, shake) without uncovering it.
            val alpha = XposedHelpers.findClass("androidx.compose.ui.draw.AlphaKt", cl)
                .getDeclaredMethod("alpha", XposedHelpers.findClass("androidx.compose.ui.Modifier", cl), Float::class.javaPrimitiveType)
            val lam = XposedHelpers.findClass("com.android.systemui.keyguard.ui.composable.elements.ShortcutElementProvider\$\$ExternalSyntheticLambda4", cl)
            val wrapped = java.util.Collections.newSetFromMap(java.util.WeakHashMap<Any, Boolean>())
            val n = XposedBridge.hookAllMethods(lam, "invoke", before { p ->
                if (!LockScreen.active || !LockScreen.config.lockButtons || !wrapped.add(p.thisObject)) return@before
                val m = XposedHelpers.getObjectField(p.thisObject, "f\$2") ?: return@before
                XposedHelpers.setObjectField(p.thisObject, "f\$2", alpha.invoke(null, m, 0f))
                shortcutHits++; Hooks.status["lockShortcutHideHits"] = "$shortcutHits"
            }).size
            check(n > 0) { "shortcut content lambda not found" }
        }
        hook("lockShortcutBlur", report) {
            // Beta 4: the stock torch / camera buttons also get a window blur behind them
            // (ViewRootImpl.createBackgroundBlurDrawable, drawn by SurfaceFlinger, so the alpha(0)
            // above doesn't hide it): a dark disc under ours (the torch's looked permanently dark).
            // Remember those drawables (created once per button) and don't draw them while our discs
            // replace the buttons: an undrawn BackgroundBlurDrawable has no blur region.
            val vri = XposedHelpers.findClass("android.view.ViewRootImpl", cl)
            val bbd = XposedHelpers.findClass("com.android.internal.graphics.drawable.BackgroundBlurDrawable", cl)
            val shortcutBlurs = java.util.Collections.newSetFromMap(java.util.WeakHashMap<Any, Boolean>())
            XposedBridge.hookAllMethods(vri, "createBackgroundBlurDrawable", after { p ->
                val d = p.result ?: return@after
                if (Throwable().stackTrace.any { it.className.contains("ShortcutElementProvider") }) {
                    shortcutBlurs += d; Hooks.status["lockShortcutBlurs"] = "${shortcutBlurs.size}"
                }
            })
            val n = XposedBridge.hookAllMethods(bbd, "draw", before { p ->
                if (p.thisObject in shortcutBlurs && LockScreen.active && LockScreen.config.lockButtons) p.result = null
            }).size
            check(n > 0) { "BackgroundBlurDrawable.draw not found" }
        }
        hook("lockShortcutShake", report) {
            // Tap without holding: stock shakes its (now invisible) button; our disc mirrors that Animatable.
            val cls = XposedHelpers.findClass("com.android.systemui.keyguard.ui.composable.elements.ShortcutElementProvider\$FailureAnimation\$1\$1", cl)
            val n = XposedBridge.hookAllMethods(cls, "invokeSuspend", before { p ->
                val o = p.thisObject
                if (XposedHelpers.getIntField(o, "label") != 0 || !XposedHelpers.getBooleanField(o, "\$triggerFailed")) return@before
                XposedHelpers.getObjectField(o, "\$xAnimation")?.let { LockScreen.onStockShake(it) }
            }).size
            check(n > 0) { "FailureAnimation invokeSuspend not found" }
        }
        hook("lockAodIconsLayout", report) {
            // Player AOD: a new AOD icon container is hidden from its first layout (before its first
            // frame) until LockScreen places it and fades it in (see LockScreen.onIconContainerLayout).
            val cls = XposedHelpers.findClass("com.android.systemui.statusbar.phone.NotificationIconContainer", cl)
            XposedHelpers.findAndHookMethod(cls, "onLayout", Boolean::class.javaPrimitiveType, Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType, Int::class.javaPrimitiveType, Int::class.javaPrimitiveType, after { p ->
                    LockScreen.onIconContainerLayout(p.thisObject as View)
                })
        }
        hook("lockNotifBg", report) {
            val cls = XposedHelpers.findClass(NOTIF_BG, cl)
            XposedHelpers.findAndHookMethod(cls, "onDraw", android.graphics.Canvas::class.java, before { p ->
                if (com.omnipixel.lockscreen.CardMaterial.draw(p.thisObject as View, p.args[0] as android.graphics.Canvas)) p.result = null
            })
        }
        hook("lockDozeDelay", report) {
            // AOD bubble "flicker" (owner, 10 Pro): going to AOD, DozeScreenState keeps the display in
            // STATE_ON for ENTER_DOZE_DELAY = 4000 ms and only then lets it go to DOZE, where the panel
            // switches NBM -> LP_DOZE. The low-power mode maps dim colours differently, so the player's
            // album-colour glow visibly steps ~4 s after the screen went off, long after everything
            // settled. Pull that switch into the sleep transition itself (while the glow is still
            // fading in), where the step can't be seen. Only while our lock screen is active.
            val cls = XposedHelpers.findClass("com.android.systemui.doze.DozeScreenState", cl)
            val n = XposedBridge.hookAllMethods(cls, "transitionTo", after { p ->
                if (!LockScreen.active) return@after
                // Only the 4000 ms AOD case: going to DOZE_AOD with no finger on the under-display
                // sensor (stock's other, 1200 ms delay keeps the display on for a fingerprint auth).
                if ((p.args.getOrNull(1) as? Enum<*>)?.name != "DOZE_AOD") return@after
                val o = p.thisObject
                val fingerDown = runCatching {
                    XposedHelpers.getObjectField(o, "mUdfpsController")?.let { XposedHelpers.getBooleanField(it, "mOnFingerDown") }
                }.getOrNull() == true
                if (fingerDown) return@after
                // Locking from home / an app (keyguard only just came up): the 10 Pro panel's NBM -> LP_DOZE
                // switch still flickered half the screen even when deferred until everything settled
                // (~1.1 s, owner 2026-12-01, with or without music). Stock's 4 s wait doesn't flicker, so
                // keep it there; the player's glow already waits for the switch (glow gate).
                val sinceLock = android.os.SystemClock.uptimeMillis() - LockScreen.lockedAt
                if (sinceLock < 2500L) {
                    // When stock's switch is due: the AOD glow (and the island's flying art) must not be on screen
                    // then (qa3: the island -> AOD flight let the glow in at ~1.6 s, so the 4 s switch stepped it).
                    val due = runCatching {
                        val h = XposedHelpers.getObjectField(o, "mHandler") as android.os.Handler
                        dueIn(h, XposedHelpers.getObjectField(o, "mApplyPendingScreenState") as Runnable)
                    }.getOrNull()
                    LockScreen.notePanelSwitch(android.os.SystemClock.uptimeMillis() + (due ?: 4000L))
                    if (dozeStockLogs++ < 5) Hooks.log("lock: doze display state left stock (locked ${sinceLock} ms ago, switch in ${due ?: "~4000"} ms)")
                    return@after
                }
                val pending = runCatching { XposedHelpers.getByteField(o, "mPendingScreenState").toInt() }.getOrDefault(0)
                if (pending == 0) return@after
                val h = XposedHelpers.getObjectField(o, "mHandler") as? android.os.Handler ?: return@after
                val r = XposedHelpers.getObjectField(o, "mApplyPendingScreenState") as? Runnable ?: return@after
                if (!h.hasCallbacks(r)) return@after
                // Only a long wait (stock's 4000 ms one): an immediate post or a short delay stays stock.
                val due = dueIn(h, r)
                if (due != null && due < 1000L) return@after
                h.removeCallbacks(r)
                h.postDelayed(r, DOZE_ENTER_MS)
                LockScreen.notePanelSwitch(android.os.SystemClock.uptimeMillis() + DOZE_ENTER_MS)
                dozeRequestAt = android.os.SystemClock.uptimeMillis(); dozeDeferring = true
                deferRunnable = r; deferHandler = h
                hookPendingRun(r)
                dozeDelayHits++
                if (dozeDelayHits <= 3) Hooks.log("lock: doze display state $pending in ${DOZE_ENTER_MS} ms (was ${due ?: "?"} ms)")
            }).size
            check(n > 0) { "DozeScreenState.transitionTo not found" }
            // Owner (10 Pro): locking from home / an app with music still flickered half the screen: that
            // screen-off (and the player lifting out of the bar) outlasts 560 ms. When the pending state
            // comes due, wait (40 ms steps, at most 2 s after the request) until nothing is moving. Stock
            // cancels by removing the same runnable, so a wake-up still cancels the re-posted one.
        }
    }

    /**
     * The pending-state runnable (Beta 4: a lambda doing applyScreenState(mPendingScreenState) then
     * clearing it): when it comes due, wait in 40 ms steps (at most 2 s after the request) until nothing
     * on screen is moving. Skipping run() keeps the pending state; stock still cancels by removing it.
     */
    private fun hookPendingRun(r: Runnable) {
        if (pendingRunHooked) return
        pendingRunHooked = true
        runCatching {
            XposedBridge.hookAllMethods(r.javaClass, "run", object : de.robv.android.xposed.XC_MethodHook() {
                override fun beforeHookedMethod(p: MethodHookParam) {
                    try {
                        if (!dozeDeferring || p.thisObject !== deferRunnable) return
                        val waited = android.os.SystemClock.uptimeMillis() - dozeRequestAt
                        if (LockScreen.active && waited < 2000L && !LockScreen.dozeVisualsSettled()) {
                            val h = deferHandler ?: return
                            h.removeCallbacks(r); h.postDelayed(p.thisObject as Runnable, 40L)
                            p.result = null
                            return
                        }
                        dozeDeferring = false
                        if (dozeSettleLogs++ < 5) Hooks.log("lock: doze display state applied ${waited} ms after the request")
                    } catch (t: Throwable) { dozeDeferring = false }
                }
            })
        }.onFailure { Hooks.log("lock: doze pending hook: $it") }
    }
    private var pendingRunHooked = false
    @Volatile private var deferRunnable: Runnable? = null
    @Volatile private var deferHandler: android.os.Handler? = null
    @Volatile private var dozeRequestAt = 0L
    @Volatile private var dozeDeferring = false
    private var dozeSettleLogs = 0
    private var dozeStockLogs = 0

    /** ms until [r] runs on [h] (its queued Message's `when`), or null if that can't be read. */
    private fun dueIn(h: android.os.Handler, r: Runnable): Long? = runCatching {
        val q = h.looper.queue
        synchronized(q) {
            var m = XposedHelpers.getObjectField(q, "mMessages") as? android.os.Message
            var n = 0
            while (m != null && n++ < 500) {
                if (m.target === h && m.callback === r) return@runCatching m.`when` - android.os.SystemClock.uptimeMillis()
                m = XposedHelpers.getObjectField(m, "next") as? android.os.Message
            }
            null
        }
    }.getOrNull()

    /**
     * When the display may enter DOZE after the screen goes off (stock: 4000 ms). After the sleep fade
     * (lock layer 440 ms, player 520 ms, stock ~500 ms) so the screen is black + white AOD text at the
     * switch: at 240 ms the panel's NBM -> LP_DOZE switch landed mid-fade and half the screen flickered
     * (owner, 10 Pro). The player's glow waits for the switch before fading in (LockPlayer glow gate).
     */
    private const val DOZE_ENTER_MS = 560L
    @Volatile private var dozeDelayHits = 0

    @Volatile var keyErr = "none"
    @Volatile private var shortcutHits = 0
    /** NotificationEntry's key (the first failure is kept in [keyErr] for the status dump). */
    private fun entryKey(e: Any?): String? = try {
        // A17: PipelineEntry.key is a plain field (R8 removed getKey()); older builds have the getter.
        (runCatching { XposedHelpers.getObjectField(e, "key") as? String }.getOrNull()
            ?: runCatching { XposedHelpers.callMethod(e, "getKey") as? String }.getOrNull()
            ?: (XposedHelpers.callMethod(XposedHelpers.callMethod(e, "getSbn"), "getKey") as? String))
    } catch (t: Throwable) {
        if (keyErr == "none") keyErr = "${e?.javaClass?.name}: ${t.javaClass.simpleName}: ${t.message} / ${t.cause}"
        null
    }

    private inline fun hook(name: String, report: (String, String) -> Unit, block: () -> Unit) {
        report(name, try { block(); "ok" } catch (t: Throwable) {
            Hooks.log("hook '$name' failed: $t"); "failed: ${t.javaClass.simpleName}: ${t.message}"
        })
    }

    private fun before(fn: (XC_MethodHook.MethodHookParam) -> Unit) = object : XC_MethodHook() {
        override fun beforeHookedMethod(param: MethodHookParam) { try { fn(param) } catch (t: Throwable) { Hooks.log("lock hook: $t") } }
    }

    private fun after(fn: (XC_MethodHook.MethodHookParam) -> Unit) = object : XC_MethodHook() {
        override fun afterHookedMethod(param: MethodHookParam) { try { fn(param) } catch (t: Throwable) { Hooks.log("lock hook: $t") } }
    }
}
