# OmniPixel

A suite of mods for a rooted Pixel: an LSPosed/Vector module (the OmniPixel app) plus a
KernelSU-format root module. Features:

- **HyperCapsule** — a Hyper Island–style dynamic island for Pixel SystemUI, styled with
  Material 3 Expressive. It runs inside SystemUI, so unlike an accessibility overlay the status
  bar actually makes room for it, and it can replace the stock charging animation.
- Coming next: ColorOS-style motion (app open/close, unlock, shade and Quick Settings).

The rest of this section describes HyperCapsule.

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

1. Download `OmniPixel-x.y-root.zip` from the latest release and flash it in your root manager
   (KernelSU / Magisk / APatch). It installs the OmniPixel app too. (Or install
   `OmniPixel-x.y.apk` on its own, without the root module's safety net.)
2. In LSPosed, enable **OmniPixel** with **System UI**, **Pixel Launcher** and **Clock** in scope.
3. Open OmniPixel and tap **Restart SystemUI** (needs root), or reboot.
4. The status card should list every hook as `ok`. Use the preview buttons to fine-tune the
   fit around the camera.

Safety nets:
- If SystemUI crash-loops, OmniPixel drops into safe mode automatically after three quick restarts.
- The root module counts boots that don't finish; after two in a row it switches every OmniPixel
  hook off (`omnipixel.safe=1`). Its **Action** button in the root manager turns all hooks off or
  back on by hand.

Upgrading from the old HyperCapsule app (`com.hypercapsule`): OmniPixel imports its island
settings on first launch (with root); then uninstall HyperCapsule.

## Building

CI builds a release APK and the root-module zip (`root-module/`, with the APK inside) on every push (`.github/workflows/build.yml`) and publishes it as a GitHub release: 1.0 first, then 1.1, 1.2, … (1.9 is followed by 2.0). Push a `vX.Y` tag to release a specific version. For updates to install
over each other, set these repository secrets once:

- `SIGNING_KEYSTORE_BASE64`: base64 of a release keystore
- `SIGNING_STORE_PASSWORD`, `SIGNING_KEY_ALIAS`, `SIGNING_KEY_PASSWORD`

Locally: `gradle :app:assembleRelease` (Gradle 8.13, JDK 17, Android SDK 36).
