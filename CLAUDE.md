# HyperCapsule — notes for Claude Code

LSPosed/Vector (classic Xposed API 82) module that adds a Hyper Island–style dynamic island to
Pixel SystemUI (Pixel 10 Pro, Android 17, build DP11.261002.005). One APK = settings app + hooks.

## Layout
- `xposed/` — `HookEntry` (xposed_init), `Hooks` (all SystemUI-specific hooks), `StatusBarBridge`
  (widens the status bar cutout spacer), `SafeMode` (crash-loop guard).
- `island/` — runs **inside SystemUI's process**: `Island` (static entry from hooks),
  `IslandController` (state, priority, events, gestures), `IslandWindow` (overlay window +
  touch region), `IslandUi`/`IslandParts`/`IslandTheme` (Compose UI, M3 Expressive springs).
- `island/sources/` — data from public APIs: system events, media sessions, torch, notifications.
- `app/` — settings UI (`MainActivity`, `SettingsScreen`), `ConfigProvider` (SystemUI reads config
  from it), root helper.
- `shared/Config.kt` — config model + IPC action names.

## Rules
- Hook targets in `Hooks.kt` were mapped from the real decompiled SystemUIGoogle.apk; see
  `docs/HOOKS.md`. Don't rename/guess them to fix a compile error — they're strings resolved at
  runtime and don't affect compilation.
- Code under `island/` runs in SystemUI: never let exceptions escape into SystemUI, keep main-thread
  work light, and don't use Material3 *components* there (they load string resources that don't
  exist in SystemUI's context) — foundation + our own drawing only. `material3` is used there only
  for `dynamicDarkColorScheme`/`ColorScheme`.
- Release builds are minified; `proguard-rules.pro` keeps `com.hypercapsule.**`.
- Build with `gradle :app:assembleRelease` (CI: `.github/workflows/build.yml`).
