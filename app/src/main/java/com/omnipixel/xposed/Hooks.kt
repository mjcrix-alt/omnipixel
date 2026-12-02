package com.omnipixel.xposed

import android.app.Application
import android.service.notification.StatusBarNotification
import android.view.View
import com.omnipixel.hypercapsule.Island
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers

/**
 * All SystemUI-specific hooks live here. Every hook is installed independently and
 * every callback is wrapped so a failure can never throw into SystemUI.
 *
 * Targets were mapped against Pixel 10 Pro, Android 17, build DP11.261002.005.
 * See docs/HOOKS.md for what each hook does and how to re-target after an update.
 */
object Hooks {
    /** hook name -> "ok" or an error message; reported to the settings app. */
    val status = linkedMapOf<String, String>()
    @Volatile private var lastIconFlow: String? = null

    private const val PHONE_STATUS_BAR_VIEW = "com.android.systemui.statusbar.phone.PhoneStatusBarView"
    private const val ANIMATION_SCHEDULER = "com.android.systemui.statusbar.events.SystemStatusAnimationSchedulerImpl"
    private const val STATUS_EVENT = "com.android.systemui.statusbar.events.StatusEvent"
    private const val CHIPS_COMPOSABLE = "com.android.systemui.statusbar.chips.ui.compose.OngoingActivityChipsKt"
    private const val CHIPS_MODEL = "com.android.systemui.statusbar.chips.ui.model.MultipleOngoingActivityChipsModel"
    private const val SHADE_WINDOW_CONTROLLER = "com.android.systemui.shade.NotificationShadeWindowControllerImpl"
    private const val SHADE_WINDOW_STATE = "com.android.systemui.shade.NotificationShadeWindowState"
    private const val NOTIFICATION_LISTENER = "com.android.systemui.statusbar.NotificationListener"
    private const val COMMAND_QUEUE = "com.android.systemui.statusbar.CommandQueue"
    const val APPLICATION = "com.android.systemui.application.impl.SystemUIApplicationImpl"

    @Volatile var chargingHookActive = false
        private set

    fun install(cl: ClassLoader, safe: Boolean, guard: SafeMode) {
        hook("startup") {
            XposedHelpers.findAndHookMethod(APPLICATION, cl, "onCreate", after {
                Island.start(it.thisObject as Application, safe, guard)
            })
        }
        if (safe) return

        ShadeMedia.install(cl) { name, result -> status[name] = result }
        LockHooks.install(cl) { name, result -> status[name] = result }
        // Pill app animation, shell side (an open cut short by a swipe home: no full-screen frame at the recents start).
        PillShell.install(cl) { name, result -> status[name] = result }

        hook("statusBarLayout") {
            XposedHelpers.findAndHookMethod(PHONE_STATUS_BAR_VIEW, cl, "onAttachedToWindow", after {
                StatusBarBridge.register(it.thisObject as View)
            })
            XposedHelpers.findAndHookMethod(PHONE_STATUS_BAR_VIEW, cl, "updateCutoutLocation", after {
                StatusBarBridge.onSystemLayout(it.thisObject as View)
            })
        }

        hook("chargingAnimation") {
            val statusEvent = XposedHelpers.findClass(STATUS_EVENT, cl)
            XposedHelpers.findAndHookMethod(ANIMATION_SCHEDULER, cl, "onStatusEvent", statusEvent, before { p ->
                val ev = p.args[0] ?: return@before
                if (ev.javaClass.simpleName != "BatteryEvent") return@before
                val level = runCatching { XposedHelpers.getIntField(ev, "batteryLevel") }.getOrDefault(-1)
                if (Island.onChargingStarted(level)) p.result = null // swallow the stock animation
            })
            chargingHookActive = true
        }

        hook("notifIconsWithChips") {
            // Android hides the status bar's notification icons whenever an ongoing-activity chip
            // is visible. The island replaces those chips, so log what the flow combines.
            val cls = XposedHelpers.findClass("com.android.systemui.statusbar.pipeline.shared.ui.viewmodel.HomeStatusBarViewModelImpl\$isNotificationIconContainerVisibleFlow\$1", cl)
            XposedBridge.hookAllMethods(cls, "invoke", before { p ->
                val desc = p.args.dropLast(1).joinToString { a -> if (a is Boolean) a.toString() else (a?.javaClass?.simpleName ?: "null") }
                if (desc != lastIconFlow) { lastIconFlow = desc; log("iconFlow invoke($desc)") }
                // (shouldBeVisible, anyChipVisible, ?, disableFlags): chips the island replaces
                // mustn't hide the icons; the island makes room by hiding only those under it.
                if (p.args.size >= 3 && p.args[1] == true && Island.shouldHideStockChips()) p.args[1] = false
                status["notifIconFlow"] = desc
            })
        }

        hook("islandIcons") {
            // The status bar's notification icons, minus those the island shows (the
            // notification stays in the shade). The view data class is shared with AOD / shelf
            // icons, so only filter when the status bar's view model builds it.
            val cls = XposedHelpers.findClass("com.android.systemui.statusbar.notification.icon.ui.viewmodel.NotificationIconsViewData", cl)
            val n = XposedBridge.hookAllConstructors(cls, before { p ->
                if (!Island.shouldHideIslandIcons()) return@before
                val i = p.args.indexOfFirst { it is List<*> }
                if (i < 0) return@before
                val list = p.args[i] as List<*>
                if (list.isEmpty()) return@before
                if (Throwable().stackTrace.none { "StatusBarViewModel" in it.className || "StatusBarIcon" in it.className }) return@before
                val kept = list.filter { info ->
                    val key = runCatching { XposedHelpers.getObjectField(info, "notifKey") as? String }.getOrNull()
                    key == null || !Island.handlesNotification(key)
                }
                if (kept.size != list.size) {
                    p.args[i] = java.util.ArrayList(kept)
                    status["islandIconsHidden"] = "${list.size - kept.size} of ${list.size}"
                }
            }).size
            check(n > 0) { "NotificationIconsViewData has no constructors" }
        }

        hook("islandIconsLayout") {
            // The status bar's icon container places its icons in calculateIconXTranslations():
            // after it, icons of notifications the island shows are hidden and the ones after
            // them move back, so there's no gap and nothing waits for SystemUI's next rebuild.
            val cls = XposedHelpers.findClass("com.android.systemui.statusbar.phone.NotificationIconContainer", cl)
            XposedHelpers.findAndHookMethod(cls, "calculateIconXTranslations", after { p ->
                if (!Island.shouldHideIslandIcons()) return@after
                val g = p.thisObject as android.view.ViewGroup
                val states = XposedHelpers.getObjectField(g, "mIconStates") as? Map<*, *> ?: return@after
                var shift = 0f
                var hidden = 0
                val kids = (0 until g.childCount).map { g.getChildAt(it) }
                kids.forEachIndexed { i, v ->
                    val st = states[v] ?: return@forEachIndexed
                    val x = XposedHelpers.getFloatField(st, "mXTranslation")
                    val key = runCatching { (XposedHelpers.getObjectField(v, "mNotification") as? android.service.notification.StatusBarNotification)?.key }.getOrNull()
                    if (key != null && Island.handlesNotification(key)) {
                        val next = kids.drop(i + 1).firstNotNullOfOrNull { n -> states[n]?.let { XposedHelpers.getFloatField(it, "mXTranslation") } }
                        shift += (next ?: (x + v.width)) - x
                        XposedHelpers.setBooleanField(st, "hidden", true)
                        XposedHelpers.setFloatField(st, "mAlpha", 0f)
                        hidden++
                    } else if (shift > 0f) {
                        XposedHelpers.setFloatField(st, "mXTranslation", x - shift)
                    }
                }
                if (hidden > 0) status["islandIconsLayout"] = "hid $hidden, closed ${shift.toInt()} px"
            })
        }

        hook("activityStarter") {
            // SystemUI's own ActivityStarter: island launches go through it with a view, so the
            // real window grows out of the pill / card (ActivityTransitionAnimator), keyguard
            // handled like a notification tap.
            val n = XposedBridge.hookAllConstructors(XposedHelpers.findClass("com.android.systemui.statusbar.phone.ActivityStarterImpl", cl),
                after { p -> com.omnipixel.hypercapsule.IslandLaunch.starter = p.thisObject }).size
            check(n > 0) { "ActivityStarterImpl has no constructors" }
            // Our launches: the real window is drawn above the growing shape (visible as it grows,
            // like ColorOS), not hidden under it until the end.
            val ctrl = XposedHelpers.findClass("com.android.systemui.animation.ActivityTransitionAnimator\$Controller", cl)
            val hooked = listOf(ctrl, XposedHelpers.findClass("com.android.systemui.animation.ViewActivityTransitionController", cl))
                .sumOf { c -> runCatching { XposedBridge.hookAllMethods(c, "isBelowAnimatingWindow", after { p ->
                    if (p.thisObject in com.omnipixel.hypercapsule.IslandLaunch.ours) p.result = true }).size }.getOrDefault(0) }
            status["launchBelow"] = "hooks=$hooked"
            runCatching {
                // Our clip reveal: OPPO-like length and curve, rounded corners (the crop was square).
                val ta = XposedHelpers.findClass("com.android.internal.policy.TransitionAnimation", cl)
                XposedBridge.hookAllMethods(ta, "createClipRevealAnimationLocked", after { p ->
                    if (android.os.SystemClock.uptimeMillis() >= com.omnipixel.hypercapsule.IslandLaunch.activeUntil) return@after
                    val anim = p.result as? android.view.animation.Animation ?: return@after
                    val curve = android.view.animation.PathInterpolator(0.2f, 0f, 0f, 1f)
                    fun tune(a: android.view.animation.Animation) {
                        a.duration = 420; a.interpolator = curve
                        runCatching { android.view.animation.Animation::class.java.getMethod("setHasRoundedCorners", Boolean::class.javaPrimitiveType).invoke(a, true) }
                    }
                    tune(anim)
                    (anim as? android.view.animation.AnimationSet)?.animations?.forEach { child ->
                        // Keep the alpha short: content visible from the start.
                        if (child is android.view.animation.AlphaAnimation) { child.duration = 80 } else tune(child)
                    }
                    status["launchRevealAnim"] = "tuned ${anim.javaClass.simpleName}"
                })
            }.onFailure { log("reveal anim hook: $it") }
            runCatching {
                val dth = XposedHelpers.findClass("com.android.wm.shell.transition.DefaultTransitionHandler", cl)
                XposedBridge.hookAllMethods(dth, "startAnimation", before { p ->
                    val info = p.args.firstOrNull { it?.javaClass?.name == "android.window.TransitionInfo" } ?: return@before
                    // WM drops a PendingIntent sender's animation options; for our launches put
                    // a clip reveal from the pill / card back on the transition here (in Shell).
                    val r = com.omnipixel.hypercapsule.IslandLaunch.revealRect
                    if (r != null && android.os.SystemClock.uptimeMillis() < com.omnipixel.hypercapsule.IslandLaunch.activeUntil) {
                        com.omnipixel.hypercapsule.IslandLaunch.revealRect = null
                        runCatching {
                            val ao = XposedHelpers.callStaticMethod(XposedHelpers.findClass("android.window.TransitionInfo\$AnimationOptions", cl),
                                "makeClipRevealAnimOptions", r.left, r.top, r.width(), r.height())
                            runCatching { XposedHelpers.callMethod(info, "setAnimationOptions", ao) }
                            var n = 0
                            (XposedHelpers.callMethod(info, "getChanges") as List<*>).forEach { c ->
                                runCatching { XposedHelpers.callMethod(c, "setAnimationOptions", ao); n++ }.onFailure { e -> status["launchRevealErr"] = "$e" }
                            }
                            status["launchReveal"] = "set ${r.toShortString()} on $n changes"
                        }.onFailure { status["launchReveal"] = "failed: $it"; log("reveal: $it") }
                    }
                })
            }.onFailure { log("shellDbg hook: $it") }
            // Our launches: no opaque window-background layer over the growing window (it read
            // as an empty dark rectangle until the app's content faded in).
            val ta = XposedHelpers.findClass("com.android.systemui.animation.TransitionAnimator", cl)
            XposedBridge.hookAllMethods(ta, "applyStateToWindowBackgroundLayer", after { p ->
                if (android.os.SystemClock.uptimeMillis() < com.omnipixel.hypercapsule.IslandLaunch.activeUntil)
                    (p.args[0] as? android.graphics.drawable.Drawable)?.alpha = 0
            })
        }

        hook("stockChips") {
            val modelCls = XposedHelpers.findClass(CHIPS_MODEL, cl)
            val ctor = modelCls.getConstructor(List::class.java, List::class.java, List::class.java)
            val n = XposedBridge.hookAllMethods(XposedHelpers.findClass(CHIPS_COMPOSABLE, cl), "OngoingActivityChips", before { p ->
                val model = p.args.firstOrNull() ?: return@before
                if (!modelCls.isInstance(model)) return@before
                p.args[0] = filterChips(model, ctor) ?: return@before
            }).size
            check(n > 0) { "OngoingActivityChips not found" }
        }

        hook("shadeState") {
            XposedHelpers.findAndHookMethod(SHADE_WINDOW_CONTROLLER, cl, "apply",
                XposedHelpers.findClass(SHADE_WINDOW_STATE, cl), after { p ->
                    val s = p.args[0] ?: return@after
                    fun b(name: String) = runCatching { XposedHelpers.getBooleanField(s, name) }.getOrDefault(false)
                    val raw = listOf("shadeOrQsExpanded", "qsExpanded", "panelVisible", "keyguardShowing",
                        "keyguardOccluded", "dozing", "bouncerShowing").joinToString { "$it=${b(it)}" }
                    if (status["shadeRaw"] != raw) { status["shadeRaw"] = raw; log("shade: $raw") }
                    Island.onShadeState(
                        shadeOpen = b("shadeOrQsExpanded") || b("qsExpanded") || (b("panelVisible") && !b("keyguardShowing")),
                        keyguard = b("keyguardShowing") && !b("keyguardOccluded"),
                        dozing = b("dozing"),
                        bouncer = b("bouncerShowing"),
                    )
                })
        }

        // Full-screen apps: the app in front asks for the status bar to be hidden
        // (requestedVisibleTypes, arg 5), and a swipe from the edge shows it transiently.
        hook("systemBars") {
            val cls = XposedHelpers.findClass(COMMAND_QUEUE, cl)
            val attrs = XposedBridge.hookAllMethods(cls, "onSystemBarAttributesChanged", after { p ->
                val display = p.args.getOrNull(0) as? Int ?: return@after
                val visibleTypes = p.args.getOrNull(5) as? Int ?: return@after
                Island.onSystemBars(display, visibleTypes)
            }).size
            XposedBridge.hookAllMethods(cls, "showTransient", after { p ->
                val display = p.args.getOrNull(0) as? Int ?: return@after
                val types = p.args.getOrNull(1) as? Int ?: return@after
                Island.onTransientBars(display, types, shown = true)
            })
            XposedBridge.hookAllMethods(cls, "abortTransient", after { p ->
                val display = p.args.getOrNull(0) as? Int ?: return@after
                val types = p.args.getOrNull(1) as? Int ?: return@after
                Island.onTransientBars(display, types, shown = false)
            })
            check(attrs > 0) { "onSystemBarAttributesChanged not found" }
        }

        hook("notifications") {
            val cls = XposedHelpers.findClass(NOTIFICATION_LISTENER, cl)
            XposedBridge.hookAllConstructors(cls, after { Island.notificationListener = it.thisObject })
            val posted = XposedBridge.hookAllMethods(cls, "onNotificationPosted", after { p ->
                (p.args.firstOrNull() as? StatusBarNotification)?.let(Island::onNotificationPosted)
            }).size
            val removed = XposedBridge.hookAllMethods(cls, "onNotificationRemoved", after { p ->
                (p.args.firstOrNull() as? StatusBarNotification)?.let(Island::onNotificationRemoved)
            }).size
            check(posted > 0 && removed > 0) { "listener methods not found" }
        }
    }

    /** Drop stock chips the island is already showing; keep everything else (screen record, cast…). */
    private fun filterChips(model: Any, ctor: java.lang.reflect.Constructor<*>): Any? {
        if (!Island.shouldHideStockChips()) return null
        fun filter(name: String): List<Any?>? {
            val list = XposedHelpers.getObjectField(model, name) as? List<*> ?: return null
            return list.filter { chip ->
                if (chip == null || !chip.javaClass.name.endsWith("\$Active")) return@filter true
                val key = runCatching { XposedHelpers.getObjectField(chip, "notificationKey") as? String }.getOrNull()
                if (key != null && Island.handlesNotification(key)) return@filter false
                // Screen recording has no notification key on its chip; match the chip's own key.
                val chipKey = runCatching { XposedHelpers.getObjectField(chip, "key") as? String }.getOrNull()
                logChipOnce(chip, chipKey, key)
                !(chipKey == SCREEN_RECORD_CHIP_KEY && Island.handlesScreenRecord())
            }
        }
        val active = filter("active") ?: return null
        val overflow = filter("overflow") ?: return null
        val inactive = XposedHelpers.getObjectField(model, "inactive") as? List<*> ?: return null
        return ctor.newInstance(active, overflow, inactive)
    }

    private const val SCREEN_RECORD_CHIP_KEY = "ScreenRecord"
    private val seenChips = java.util.Collections.synchronizedSet(mutableSetOf<String>())

    /** Logs each distinct stock chip once (key, notification key, fields) to help re-targeting. */
    private fun logChipOnce(chip: Any, chipKey: String?, notificationKey: String?) {
        val id = "${chip.javaClass.name}|$chipKey|${notificationKey != null}"
        if (!seenChips.add(id)) return
        val fields = runCatching { chip.javaClass.declaredFields.joinToString { it.name } }.getOrDefault("?")
        log("chip: key=$chipKey notificationKey=$notificationKey fields=[$fields]")
    }

    private inline fun hook(name: String, block: () -> Unit) {
        status[name] = try {
            block(); "ok"
        } catch (t: Throwable) {
            log("hook '$name' failed: $t")
            "failed: ${t.javaClass.simpleName}: ${t.message}"
        }
    }

    private fun before(fn: (XC_MethodHook.MethodHookParam) -> Unit) = object : XC_MethodHook() {
        override fun beforeHookedMethod(param: MethodHookParam) {
            try { fn(param) } catch (t: Throwable) { log("$t") }
        }
    }

    /** Logs to the LSPosed log and to logcat (tag OmniPixel) so it can be read over adb. */
    fun log(msg: String) {
        runCatching { XposedBridge.log("OmniPixel: $msg") }
        runCatching { android.util.Log.i("OmniPixel", msg) }
    }

    private fun after(fn: (XC_MethodHook.MethodHookParam) -> Unit) = object : XC_MethodHook() {
        override fun afterHookedMethod(param: MethodHookParam) {
            try { fn(param) } catch (t: Throwable) { log("$t") }
        }
    }
}
