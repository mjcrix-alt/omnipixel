I've unzipped an Android project called HyperCapsule into this folder. It's an LSPosed module
(a Hyper Island–style dynamic island for Pixel SystemUI). Read CLAUDE.md, README.md and
docs/HOOKS.md first. I want you to get it building on GitHub and hand me an installable APK.

1. Create a new **private** GitHub repo called `hyper-capsule` on my account with `gh`, commit
   everything (check .gitignore — no keystores, no build output, and never add a SystemUI APK),
   and push to `main`.

2. Create a release signing key so updates install over each other:
   - `keytool -genkeypair -v -keystore release.jks -keyalg RSA -keysize 4096 -validity 10000 -alias hypercapsule`
     with a strong random password (same for store and key).
   - Set repo secrets with `gh secret set`: `SIGNING_KEYSTORE_BASE64` (base64 of release.jks, no line
     wraps), `SIGNING_STORE_PASSWORD`, `SIGNING_KEY_ALIAS` (= hypercapsule), `SIGNING_KEY_PASSWORD`.
   - Move release.jks and a text file with the passwords to ~/keys/hyper-capsule/ (outside the repo)
     and tell me where they are. Don't commit them.

3. Push/trigger `.github/workflows/build.yml` and watch it with `gh run watch`. The code has never
   been compiled (it was written without access to the Android SDK), so expect some build errors.
   Fix them and push again until the run is green. Rules while fixing:
   - Fix compile errors in the smallest way that keeps the intended behaviour. If a dependency
     version doesn't resolve, pick the nearest working version. If a Material icon name doesn't
     exist, swap in the closest existing one.
   - Do NOT change the SystemUI class/method/field names in `Hooks.kt`, `StatusBarBridge.kt` or
     `docs/HOOKS.md`. They're runtime strings mapped from my real decompiled SystemUI and don't
     affect compilation.
   - Code under `island/` runs inside SystemUI: keep every hook callback wrapped so nothing can
     throw into SystemUI, and don't introduce Material3 components there (see CLAUDE.md).
   - Optionally add the Gradle wrapper (`gradle wrapper --gradle-version 8.13`) if you have Gradle
     locally; then keep the workflow working either way.

4. When it's green, download the APK artifact with `gh run download` into ~/Downloads/HyperCapsule/
   and give me:
   - the APK path, plus `adb install -r <apk>` to install it on my phone
   - a short list of what you had to change to make it build.

Install steps for me afterwards (from the README): enable HyperCapsule in LSPosed with System UI
in scope, open the app, tap "Restart SystemUI", and check that every hook shows "ok" in the status card.
