# OmniPixel — notes for Claude Code

A suite of mods for a rooted Pixel 10 Pro (Android 17 DP builds). One APK = settings app + all
LSPosed/Vector hooks (classic Xposed API 82); `root-module/` is a KernelSU-format module zipped by
CI with the APK inside. Package `com.omnipixel` (was `com.hypercapsule` before the rename).
Features: **HyperCapsule** (dynamic island). Planned: ColorOS-style motion — the approved design
spec is the mockup artifact linked in memory.

## Layout (app/src/main/java/com/omnipixel/)
- `xposed/` — `HookEntry` (xposed_init; routes per package, honours the root kill switch),
  `KillSwitch` (`omnipixel.safe` prop set by the root module), `SafeMode` (SystemUI crash-loop
  guard), `Hooks` (SystemUI hooks), `StatusBarBridge` (widens the status bar cutout spacer),
  `LauncherHooks` (Pixel Launcher: swipe-home into the island), `ClockHooks` (Google Clock: timer alarms).
- `hypercapsule/` — the HyperCapsule island, runs **inside SystemUI's process**: `Island` (static
  entry from hooks), `IslandController` (state, priority, events, gestures), `IslandWindow`
  (overlay window + touch region), `IslandUi`/`IslandParts`/`IslandTheme` (Compose UI).
- `hypercapsule/sources/` — data from public APIs: system events, media, torch, hotspot,
  notifications, foreground app.
- `app/` — settings UI (`MainActivity`, `SettingsScreen`, grouped by feature), `ConfigProvider`
  (SystemUI reads config from it), root helper (incl. one-time import from old HyperCapsule).
- `signatures/` — Photo Signatures, runs **inside Pixel Camera's process**: `PhotoSignatures` (entry),
  `StillHook` (MediaStore publish hold), `Grader` + `Shaders` + `Gl` (GLES 3.0 still pipeline, Ultra HDR
  gainmap), `JpegMeta` (EXIF/XMP/MPF), `Stamp` (date stamp), `SignatureUi` (sheet rows, dot, tag),
  `Viewfinder` (SurfaceFlinger colour transform), `Signatures` (look store + camera config), `TestHarness`
  (debug only). Framework hooks + stable resource names only; never Google Camera's obfuscated classes.
- `shared/` — config model + IPC action names (`Ipc`), island geometry, `Names` (user-visible feature names).
- `root-module/` — module.prop (`@VERSION@` filled by CI), customize.sh (installs the APK),
  post-fs-data.sh (boot-loop guard → `omnipixel.safe`), service.sh, action.sh (kill switch).

## Rules
- Hook targets in `Hooks.kt` were mapped from the real decompiled SystemUIGoogle.apk; see
  `docs/HOOKS.md`. Don't rename/guess them to fix a compile error — they're strings resolved at
  runtime and don't affect compilation.
- Code under `hypercapsule/` runs in SystemUI: never let exceptions escape into SystemUI, keep
  main-thread work light, and don't use Material3 *components* there (they load string resources
  that don't exist in SystemUI's context) — foundation + our own drawing only. `material3` is used
  there only for `dynamicDarkColorScheme`/`ColorScheme`.
- Every new feature gets its own settings section, its own on/off switch and wrapped hooks; risky
  (system_server) hooks must check `KillSwitch.active()`.
- Release builds are minified; `proguard-rules.pro` keeps `com.omnipixel.**`.
- Build with `gradle :app:assembleRelease` (CI: `.github/workflows/build.yml`, releases ship
  `OmniPixel-x.y.apk` + `OmniPixel-x.y-root.zip`).
