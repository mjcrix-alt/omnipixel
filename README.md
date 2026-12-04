# OmniPixel

ColorOS-inspired mods for a rooted Pixel, in one LSPosed/Vector module (the OmniPixel app) plus a
KernelSU-format root module for safety nets.

> **Status: work in progress.** The dynamic island and the lock screen are in daily use. The app
> animations and Photo Signatures are **very much unfinished**: expect rough edges, frequent changes
> and the occasional bug. Developed on a Pixel 10 Pro and a Pixel 7a; other Pixels and Android
> builds are untested and may lose features whose hooks don't match.

## Features

- **Dynamic island (HyperCapsule).** A dynamic island inside Pixel SystemUI, in two styles: OPPO
  (ColorOS 16 "Fluid Cloud" motion) or Classic (Hyper Island style), with Material You colours.
  Because it runs inside SystemUI, the status bar really makes room for it. Calls, music, timers,
  Live Updates, screen recording, charging and quick system pop-ups. See [Dynamic island](#dynamic-island).
- **Lock screen and always-on display.** A ColorOS-style lock screen. See [Lock screen](#lock-screen).
  - A custom clock, plus date, weather and the next alarm.
  - A "Now Bar" for the current activity, with a full music player.
  - Notifications on one blurred sheet. New ones spring in on the lock screen and always-on display.
  - The album art travels between the island, the lock screen player and the always-on display.
- **Unlock animation.** When you unlock, the lock screen blurs away and every home screen icon
  flies in from around the centre, blurred at first and staggered by distance.
- **App animations** *(unfinished)*. ColorOS-inspired app open and close for Pixel Launcher: the app
  flies out of its icon and fills the screen, and swiping home throws the card back into its icon
  with your finger's momentum. See [App animations](#app-animations).
- **Photo Signatures** *(unfinished)*. Film and Leica-style looks (Leica Vibrant, DirtyArse Leica,
  Kodachrome Fuji, Sony T200) and an optional date stamp, chosen in Pixel Camera's own settings and
  applied after HDR+. See [Photo Signatures](#photo-signatures).
- **System font.** Optionally, Google Sans Flex as the system font, through the root module.

See [docs/HOOKS.md](docs/HOOKS.md) for exactly what is hooked.

## Dynamic island

**Live activities** (stay while happening, priority is reorderable): calls (incoming calls
auto-expand with Answer/Decline), screen recording (replaces the status bar chip, with Stop), timers & stopwatch, Live Updates & progress (Maps, Play Store,
Telegram…), media, flashlight.

**Brief pop-ups**: Wi-Fi, hotspot, VPN, Bluetooth, headphones (with battery), airplane mode,
sound mode, adaptive brightness, dark theme, auto-rotate, USB devices, and charging started
(replacing the status bar battery animation).

No ordinary notifications, by design.

**Two styles** (Settings → HyperCapsule → Island style; switches live):

- **OPPO** (default), modelled on ColorOS 16's "Fluid Cloud": everything grows out of the camera
  (a black dot first, then a stretch ~16 % past its width that relaxes) and shrinks back into it.
  Music shows the album art as a camera-sized circle and a six-bar waveform that freezes on
  pause; paused music leaves after 5 s. Content changes blur-cross-fade with a small "breath".
  Only the newest activity sits in the pill, thin "( )" brackets hint at the others.
  Tap: the cards drip out of the pill one per activity (they stay until you tap outside or swipe
  them up; tap a card to open its app) · hold: open the app · swipe sideways: dismiss until its
  next update, or switch when several are running · swipe down: notification shade.
  The music card takes its colours from the album art (gradient background, accent seek bar and
  play button), flips the art on a track change, has a wavy seek bar you can drag, the app icon,
  output device and the app's own actions (like, shuffle…); its parts come in one after another.
  Every animation can be interrupted mid-way and continues from where it is; status-bar room and
  the shade hide animate on the RenderThread so they stay smooth while SystemUI is busy.
  Charging shows a green "Charging NN%" capsule (wider "Fast charging" with a ring of light that
  pushes the clock aside) while the status-bar battery icon steps out; the torch shows a glowing
  disc and "On".
- **Classic**: the original HyperCapsule. Tap to expand · hold to open the app · swipe up to
  collapse · swipe down to expand · up to three activities at once: tap a bubble to expand it,
  drag it onto the pill to make it the main one; the expanded island collapses on its own.

## Lock screen

OmniPixel → Lock screen. Every part has its own switch.

- **Clock:** a custom clock with glass digits, the date and a live weather icon (rain falls, clouds
  drift, the sun breathes). Your next alarm joins the date line.
- **Bottom bar ("Now Bar"):** the top activity sits in a capsule at the bottom. Tap it to inflate the
  cards for all activities. Swipe sideways to hand over to the next one with a liquid "goo" bud. It
  shows a plug-in charging animation with live wattage and the time to full.
- **Music:** touch and hold the bar for the full player, coloured by the album art. Songs Pixel's
  Now Playing recognises show in the bar too, also dimmed on the always-on display. On lock, the
  album art flies from the island into the always-on display's player circle.
- **Notifications:** lock screen notifications sit on one blurred sheet as borderless rows. A new
  notification springs in from slightly smaller and higher with a soft overshoot. On the always-on
  display, its icon pops in.
- **Unlock:** Oppo-style. The lock screen content fades and blurs away, and the home screen icons fly
  in from around the centre, blurred at first and staggered by their distance from it (Pixel Launcher).
- **Also:** blurred torch and camera buttons, a hidden fingerprint icon (the sensor still works),
  double-tap to sleep, and light haptic ticks.

## Install

1. Download `OmniPixel-x.y-root.zip` from the latest release and flash it in your root manager
   (KernelSU / Magisk / APatch). It installs the OmniPixel app too. (Or install
   `OmniPixel-x.y.apk` on its own, without the root module's safety net.)
2. In LSPosed, enable **OmniPixel** with **System UI**, **Pixel Launcher**, **Clock** and (for
   Photo Signatures) **Pixel Camera** in scope.
3. Open OmniPixel and tap **Restart SystemUI** (needs root), or reboot.
4. The status card should list every hook as `ok`. Use the preview buttons to fine-tune the
   fit around the camera.

Safety nets:
- If SystemUI crash-loops, OmniPixel drops into safe mode automatically after three quick restarts.
- The root module counts boots that don't finish; after two in a row it switches every OmniPixel
  hook off (`omnipixel.safe=1`). Its **Action** button in the root manager turns all hooks off or
  back on by hand.

System font (Settings → System font → "System font: Google Sans Flex", root module needed): the
root module mounts Google Sans Flex (SIL OFL 1.1, from google/fonts) as the system's sans-serif,
with font configs rebuilt on every boot from the running build's own files (Roboto stays as the
fallback for glyphs Google Sans Flex lacks). Applies after a reboot. If system_server can't come up
with it (two restarts before the boot finishes, no boot within 8 minutes, or a restart within 2
minutes after it), the module turns it off and reboots with the stock font; the app says so. It
replaces separate font modules (remove those).

Upgrading from the old HyperCapsule app (`com.hypercapsule`): OmniPixel imports its island
settings on first launch (with root); then uninstall HyperCapsule.

## Photo Signatures

> **Very much unfinished.** The looks and the grading pipeline are still changing. Motion Photos and
> Portrait shots are not graded yet.

Pixel Camera (`com.google.android.GoogleCamera`) must be ticked in OmniPixel's LSPosed/Vector scope.
Settings → Photo Signatures switches the feature (the app writes the global setting
`omnipixel_photo_signatures` with root, because Pixel Camera can't see OmniPixel's provider).

- **Where you choose:** a "Photo signature" row (swatches: Off, Leica Vibrant, DirtyArse Leica, Kodachrome
  Fuji, Sony T200) and a "Date stamp" row (Off / Digicam / Modern) at the top of Pixel Camera's own Photo
  settings sheet (bottom-left button). A dot on that button shows a signature is on; the viewfinder shows the
  name when switching.
- **What it does to the photo:** Google's processing (HDR+, Night Sight, Super Res Zoom) is untouched. When
  Pixel Camera publishes the finished photo (MediaStore `IS_PENDING` 1 → 0), the publish is held while the
  photo is graded on the GPU, written into the still-pending item, then published. Ultra HDR: the HDR
  rendition is rebuilt from Google's gainmap, graded with the same LUT, and a new gainmap is encoded with
  Google's metadata. EXIF (orientation, GPS, time, camera data, a graded thumbnail) and Google's extended XMP
  are copied over. Any failure, or more than 8 s, publishes Google's original untouched.
- **Never applied:** Motion Photos and Portrait/depth shots (v1), and signatures above 30x zoom (or when the zoom
  is unknown). The date stamp still applies above 30x.
- **Viewfinder:** Pixel Camera's viewfinder is a zero-copy native layer, so the live preview is a SurfaceFlinger
  colour transform fitted to the signature's LUT plus its vignette (no copy, no added latency). Video mode: off.
- **Custom signatures:** `<id>.cube` (65³) / `<id>.json` in `/sdcard/OmniPixel/PhotoSignatures/`, then switch the
  feature off and on in OmniPixel (copied into Pixel Camera's own files dir). Tools: `tools/photo-signatures/`.

## App animations

> **Very much unfinished.** The motion is being retuned several times a day, so the feel changes
> between releases. Turn it off under OmniPixel → App animations if it bothers you.

Pixel Launcher must be in OmniPixel's LSPosed/Vector scope. The animation runs on a SurfaceControl
layer over the app's own window, so the app's rendering is untouched.

- **Open:** the app flies out of its icon and grows into a full-screen panel, with the home screen
  blurring in gradually behind it.
- **Close:** the card follows your finger. On release it's thrown with your flick's momentum,
  shrinks as it flies, and sinks into its icon with a small landing bounce. Neighbouring icons ripple.
- **Recents:** holding mid-swipe keeps the card shrinking gently, with the background blurred.
- **Swiping into the island:** swiping home from an app that has an island activity (music, a call)
  shrinks the app into the camera, and the island grows back out.

Tuned on a Pixel 7a against ColorOS 16 recordings.

## Building

CI builds a release APK and the root-module zip (`root-module/`, with the APK inside) on every push (`.github/workflows/build.yml`) and publishes it as a GitHub release: 1.0 first, then 1.1, 1.2, … (1.9 is followed by 2.0). Push a `vX.Y` tag to release a specific version. For updates to install
over each other, set these repository secrets once:

- `SIGNING_KEYSTORE_BASE64`: base64 of a release keystore
- `SIGNING_STORE_PASSWORD`, `SIGNING_KEY_ALIAS`, `SIGNING_KEY_PASSWORD`

Locally: `gradle :app:assembleRelease` (Gradle 8.13, JDK 17, Android SDK 36).
