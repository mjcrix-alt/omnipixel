# HyperCapsule

A Hyper Island–style dynamic island for Pixel SystemUI, styled with Material 3 Expressive.
It's an LSPosed/Vector module that runs inside SystemUI, so unlike an accessibility overlay
the status bar actually makes room for it, and it can replace the stock charging animation.

Built for a rooted **Pixel 10 Pro on Android 17** (build DP11.261002.005). See
[docs/HOOKS.md](docs/HOOKS.md) for exactly what is hooked.

## What it shows

**Live activities** (stay while happening, priority is reorderable): calls (incoming calls
auto-expand with Answer/Decline), screen recording (replaces the status bar chip, with Stop), timers & stopwatch, Live Updates & progress (Maps, Play Store,
Telegram…), media, flashlight.

**Brief pop-ups**: Wi-Fi, hotspot, VPN, Bluetooth, headphones (with battery), airplane mode,
sound mode, adaptive brightness, dark theme, auto-rotate, USB devices, and charging started
(replacing the status bar battery animation).

No ordinary notifications, by design.

**Gestures**: tap to expand · hold to open the app · swipe up to collapse · swipe down to
expand · up to three activities at once: tap a bubble to expand it, drag it onto the pill to make it the main one.

## Install

1. Download the APK from the latest GitHub Actions run (or a release) and install it.
2. In LSPosed, enable **HyperCapsule** with **System UI** in scope.
3. Open HyperCapsule and tap **Restart SystemUI** (needs root), or reboot.
4. The status card should list every hook as `ok`. Use the preview buttons to fine-tune the
   fit around the camera.

If SystemUI crash-loops, the module drops into safe mode automatically after three quick restarts.

## Building

CI builds a release APK on every push (`.github/workflows/build.yml`) and publishes it as a GitHub release: 1.0 first, then 1.1, 1.2, … (1.9 is followed by 2.0). Push a `vX.Y` tag to release a specific version. For updates to install
over each other, set these repository secrets once:

- `SIGNING_KEYSTORE_BASE64`: base64 of a release keystore
- `SIGNING_STORE_PASSWORD`, `SIGNING_KEY_ALIAS`, `SIGNING_KEY_PASSWORD`

Locally: `gradle :app:assembleRelease` (Gradle 8.13, JDK 17, Android SDK 36).
