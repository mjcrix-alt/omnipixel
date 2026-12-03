# SystemUI hooks

Mapped against **Pixel 10 Pro · Android 17 · build DP11.261002.005** (SystemUIGoogle.apk,
single DEX v041 container, class names not obfuscated).

Only these five areas depend on SystemUI internals. Everything else (calls, timers,
Live Updates, media, flashlight, Wi-Fi, Bluetooth, etc.) uses public Android APIs or
SystemUI's notification listener, so it should survive monthly updates.

Each hook is installed independently in `Hooks.kt`. A failed hook is reported in the
app's status card (e.g. `stockChips: failed: NoSuchMethodError …`) and the rest keep
working.

| Hook | Target | Purpose | If it breaks |
|---|---|---|---|
| `startup` | `com.android.systemui.application.impl.SystemUIApplicationImpl#onCreate` | Starts the island | Nothing works — fix first |
| `statusBarLayout` | `com.android.systemui.statusbar.phone.PhoneStatusBarView#onAttachedToWindow`, `#updateCutoutLocation`; field `mCutoutSpace` | Widens the cutout spacer so the clock and icons slide aside | Island draws over the clock/icons |
| `chargingAnimation` | `com.android.systemui.statusbar.events.SystemStatusAnimationSchedulerImpl#onStatusEvent(StatusEvent)`; event class `BatteryEvent`, field `batteryLevel` | Swallows the stock plug-in battery chip animation, shows the island instead | Both animations play |
| `stockChips` | `com.android.systemui.statusbar.chips.ui.compose.OngoingActivityChipsKt#OngoingActivityChips(MultipleOngoingActivityChipsModel, …)`; model ctor `(List active, List overflow, List inactive)`; chip class `OngoingActivityChipModel$Active`, field `notificationKey` | Hides stock call / Live Update / media chips the island already shows (screen-record, cast, share stay) | Duplicate chip beside the island |
| `shadeState` | `com.android.systemui.shade.NotificationShadeWindowControllerImpl#apply(NotificationShadeWindowState)`; boolean fields `shadeOrQsExpanded`, `qsExpanded`, `panelVisible`, `keyguardShowing`, `keyguardOccluded`, `dozing`, `bouncerShowing` | Hides the island when the shade is open, on AOD, or on the bouncer | Island stays visible over the shade |
| `systemBars` | `com.android.systemui.statusbar.CommandQueue#onSystemBarAttributesChanged` (arg 0 displayId, arg 5 requestedVisibleTypes), `#showTransient` / `#abortTransient` (displayId, types) | Hides the island while the app in front hides the status bar (full screen), unless swiped in | Island stays visible in full-screen apps |
| `notifications` | `com.android.systemui.statusbar.NotificationListener` ctor, `#onNotificationPosted`, `#onNotificationRemoved` | Source for calls, timers, Live Updates | No calls/timers/Live Updates |

`stockChips` also reads the chip's `key` field: the screen-recording chip (`key == "ScreenRecord"`,
no `notificationKey`) is hidden while the island shows the recording, which it picks up from
SystemUI's ongoing notification on the `screen_record` channel. Each distinct chip's key and
fields are logged once (logcat tag `OmniPixel`) to help re-targeting.

The OPPO-style charging capsule hides the status-bar battery icon and slides the clock side away
without any extra hook: `StatusBarBridge` finds the views in the registered `PhoneStatusBarView`
(`system_icons` → its `ComposeView` child is the Android 17 battery; the start-side container is the
spacer's left neighbour) and only changes their alpha/visibility/translation, restoring them after.
Swipe-down on the pill opens the shade through the public-ish `StatusBarManager#expandNotificationsPanel`
(SystemUI holds `EXPAND_STATUS_BAR`).

The island itself is a separate window (`TYPE_NAVIGATION_BAR_PANEL`, 2024) added from
SystemUI's process. Its touchable area is restricted with the hidden
`ViewTreeObserver.OnComputeInternalInsetsListener` (reported as `touchRegion` in the status card).

## Re-targeting after an update

```sh
adb shell pm path com.android.systemui
adb pull /system_ext/priv-app/SystemUIGoogle/SystemUIGoogle.apk
# jadx needs checksum verification off for DEX v041 containers:
jadx -Pdex-input.verify-checksum=no --no-res -d out SystemUIGoogle.apk
```

Then search `out/sources` for the class/method names in the table above and update
`Hooks.kt` where they moved.

## Safety

`SafeMode` counts SystemUI starts in SystemUI's device-protected data dir and resets the
count after 30 s of uptime. Three quick starts in a row (a crash loop) and the module only
installs the startup hook plus a small receiver; the app shows **Safe mode** with a
**Re-arm & restart SystemUI** button. Disabling the module in LSPosed and rebooting always works too.

# Pixel Camera hooks (Photo Signatures)

Mapped on Pixel Camera 10.4.117 (Pixel 7a, Android 17 QPR3 Beta 4). Only framework methods are hooked and
Google Camera's views are found by resource **name**; nothing depends on its obfuscated classes.

| Hook | Target | Purpose | If it breaks |
|---|---|---|---|
| `context` | `android.app.Instrumentation#callApplicationOnCreate` | App context, config, warm-up | Nothing happens (stock camera) |
| `activity` | `android.app.Instrumentation#callActivityOnResume` / `#callActivityOnPause` (`Activity#onResume` is inlined) | Sheet rows, dot, viewfinder attach, zoom/mode polling | No UI (photos still follow the saved choice) |
| `capture` | `android.content.ContentResolver#insert` (images, `is_pending=1`) | Remembers signature, stamp and zoom at capture | Photos are left untouched |
| `publish` | `android.content.ContentResolver#applyBatch` (update op with `is_pending=0`; values via `ContentProviderOperation#resolveValueBackReferences`) and `#update` | Holds Pixel Camera's publish while the photo is graded | Photos are left untouched |

Views used (by resource name): `options_entry_button` (dot; "Video settings" content description = video
mode), `options_menu_internal_list` (our two rows go first), `bottom_options_text`, `viewfinder_frame`
(its `SurfaceView`), `compose_zoom` (zoom toggle labels read through the accessibility node provider).

Pixel Camera's viewfinder: preview frames go to a PRIVATE `ImageReader` (never touched) and native code
(`libgcastartup`) draws them into a child layer it creates on the viewfinder SurfaceView's window
(`ASurfaceControl_createFromWindow`, `ASurfaceTransaction_setBuffer`, layer `buffer-flinger`). The preview
tint is `SurfaceControl.Transaction#setColorTransform` (hidden) on the SurfaceView's SurfaceControl, which
the child layer inherits; SurfaceFlinger applies it to encoded values.

Saving: insert pending `_PXL_<uuid>.jpg` → write → rewrite final → `applyBatch` rename + `is_pending=0` on
Pixel Camera's `MediaFS-IO` thread. The grade runs on our own GL thread; the shutter path is never blocked.

# Pixel Launcher hooks added for the pill app motion (Session 9, `xposed/AppMotionHooks.kt`)
The app-motion hooks live in `AppMotionHooks.kt` (comments there name the reason for each). Added in Session 9:

| Key | Target | What it does | If it breaks |
|---|---|---|---|
| `backCard` (before) | `com.android.quickstep.LauncherBackAnimationController#applyTransform(RectF, float)` | Drops a late back-card transform once our release bridge has drawn that vsync or the close owns the leash | A held frame at some back-gesture releases |
| `proxyZoom` | `com.android.quickstep.inputconsumers.RecentsViewContainerInputConsumer#onMotionEvent` (reads `mLocationOnScreen`) | Gives forwarded taps back the exact offset the consumer took off (taps during a close's landing land where touched) | Falls back to the zoom-based mapping (r27) |

Added in Session 13 (SystemUI side in `xposed/PillShell.kt`):

| Key | Target | What it does | If it breaks |
|---|---|---|---|
| `pillShellWall` (before) | `com.android.wm.shell.recents.RecentsTransitionHandler$RecentsController#finishInner` (finishT and the wallpaper change from `RecentsTransitionHandler#startAnimation`) | A tap that cuts a close short finishes the recents transition; the launcher's current wallpaper zoom (broadcast `com.omnipixel.PILL_WALL`) is written into the transition's finish transaction so the wallpaper doesn't jump to 1x for a frame | One-frame wallpaper un-zoom at such taps (the r46-r52 behaviour) |

Added in Session 19 (SystemUI side in `xposed/PillShell.kt`):

| Key | Target | What it does | If it breaks |
|---|---|---|---|
| `pillShellFinish` (before) | `com.android.wm.shell.transition.RemoteTransitionHandler$1#onTransitionFinished` and `OneShotRemoteHandler$2#onTransitionFinished` (reads `val$finishTransaction`, `val$info`); `SurfaceControl.Transaction#merge` (after) and `#apply` (before) follow that transaction into the one `Transitions#onFinish` applies | A launch cut short by a swipe home: the cut pill (broadcast `com.omnipixel.PILL_GAP`) is written onto the task's leash in the shell's merged finish transaction at the moment it is applied, on the launcher's frame grid (waits up to 12 ms on the binder thread for the broadcast) | The launcher's own guessed pill in the finish (r58d): a jump ahead or a held frame at ~1 in 6 cuts |
