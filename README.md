# OmniPixel

A suite of mods for a rooted Pixel: an LSPosed/Vector module (the OmniPixel app) plus a
KernelSU-format root module. Features:

- **HyperCapsule** — a dynamic island for Pixel SystemUI in two styles: OPPO (ColorOS 16
  "Fluid Cloud" motion) or Classic (Hyper Island–style), with Material You colours. It runs inside SystemUI, so unlike an accessibility overlay the status
  bar actually makes room for it, and it can replace the stock charging animation.
- **Photo Signatures** — Leica Vibrant, DirtyArse Leica, Kodachrome Fuji and Sony T200 signatures,
  chosen in Pixel Camera's own Photo settings sheet, applied to the finished photo after HDR+ (Ultra HDR
  kept), plus an optional date stamp (Digicam / Modern). See [Photo Signatures](#photo-signatures).
- **App motion** — ColorOS-inspired app open and close animations for Pixel Launcher. The app flies
  out of its icon on a curved, spring-driven path before filling the screen. Swiping home follows your
  finger, and the card is thrown back to its icon with your release speed. It lands with a small
  bounce, and the neighbouring icons ripple. See [App motion](#app-motion).
- **Lock screen and always-on display** — a music player on the lock screen, with the album art
  travelling between the island, the media card and the always-on display.
- Coming next: unlock, shade and Quick Settings motion.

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

## App motion

Pixel Launcher must be ticked in OmniPixel's LSPosed/Vector scope. The animation runs on a SurfaceControl
"pill" laid over the app's own window, so the app's rendering is untouched.

- **Open:** the app's centre leads its size, so it visibly flies out of the icon and then fills the screen
  in one continuous arc. The home screen blurs in gradually behind it.
- **Close:** the card follows your finger. On release it's thrown home with your speed, compressed so even
  a hard flick stays relaxed. It slows steadily into its icon and lands with a bounce scaled to its momentum.
- **Recents:** holding mid-swipe keeps the card shrinking gently, with the background blurred.
- **Styles:** `lively` (default), `coloros` (the card turns into a solid icon tile early, in the icon's
  colour), `soft` and `bouncy`. Switch live, without a restart:
  `adb shell setprop debug.omnipixel.motion coloros` (clear the prop to go back to `lively`).

Developed and tuned on a Pixel 7a; tuning notes are in the commit history.

## Building

CI builds a release APK and the root-module zip (`root-module/`, with the APK inside) on every push (`.github/workflows/build.yml`) and publishes it as a GitHub release: 1.0 first, then 1.1, 1.2, … (1.9 is followed by 2.0). Push a `vX.Y` tag to release a specific version. For updates to install
over each other, set these repository secrets once:

- `SIGNING_KEYSTORE_BASE64`: base64 of a release keystore
- `SIGNING_STORE_PASSWORD`, `SIGNING_KEY_ALIAS`, `SIGNING_KEY_PASSWORD`

Locally: `gradle :app:assembleRelease` (Gradle 8.13, JDK 17, Android SDK 36).
