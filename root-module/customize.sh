#!/system/bin/sh
# Runs when the zip is flashed from the root manager (live system).
SKIPUNZIP=0
DATA=/data/adb/omnipixel
mkdir -p "$DATA"
echo 0 > "$DATA/boot_count"

APK="$MODPATH/OmniPixel.apk"
if [ -f "$APK" ]; then
  ui_print "- Installing the OmniPixel app"
  cp "$APK" /data/local/tmp/omnipixel.apk
  chmod 644 /data/local/tmp/omnipixel.apk
  if pm install -r /data/local/tmp/omnipixel.apk >/dev/null 2>&1; then
    ui_print "  Installed. Enable OmniPixel in LSPosed with System UI,"
    ui_print "  Pixel Launcher and Clock in scope."
  else
    ui_print "! Couldn't install the app here; install OmniPixel.apk manually."
  fi
  rm -f /data/local/tmp/omnipixel.apk "$APK"
fi
set_perm_recursive "$MODPATH" 0 0 0755 0644
ui_print "- Boot-loop guard ready. Use the Action button to turn hooks off/on."
