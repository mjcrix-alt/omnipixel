#!/system/bin/sh
# System font: Google Sans Flex (sourced by post-fs-data.sh / service.sh, or run as
# `sh font.sh status` by the app).
#
# The overlay is rebuilt on every boot from THIS build's own /system/etc font configs (post-fs-data
# runs before the metamodule mounts anything, so they are still stock), so an OTA can never leave an
# old config mounted over a new system. Only the families built on Roboto-Regular.ttf change (to
# Google Sans Flex); every other family and fallback stays the build's own.
#
# State in /data/adb/omnipixel:
#   font_flex      "1" = the user turned it on (written by the app)
#   font_pending   a font boot started and has not been confirmed good yet
#   font_autooff   why the boot guard turned it off (shown in the app; cleared when turned on again)
#   font_selftest  debug: build the next overlay unreadable to system_server (mislabelled, like the
#                  Beta 4 font hang) to prove the boot guard; one-shot
#
# Boot guard (never boot-loop the phone through us):
#   - service.sh: with the overlay mounted, if system_server restarts twice before boot_completed,
#     boot_completed doesn't come within 8 min, or system_server restarts within 2 min after it,
#     the font is switched off, the overlay deleted and the phone rebooted (stock fonts).
#   - post-fs-data.sh: a font boot that was never confirmed (font_pending still there) also turns
#     it off before anything is mounted.
FONT_DATA=/data/adb/omnipixel
FONT_FILE=GoogleSansFlex-Regular.ttf

font_wanted() { [ "$(cat "$FONT_DATA/font_flex" 2>/dev/null)" = "1" ]; }

font_clear_overlay() { # $1 = module dir
  rm -rf "$1/system"
}

font_autooff() { # $1 = module dir, $2 = reason
  echo 0 > "$FONT_DATA/font_flex"
  echo "$(date '+%Y-%m-%d %H:%M') $2" > "$FONT_DATA/font_autooff"
  rm -f "$FONT_DATA/font_pending"
  font_clear_overlay "$1"
}

# Rewrites the Roboto families of a font config (sans-serif, sans-serif-condensed and roboto: the
# system default, condensed, and what apps get for "Roboto" / Typeface.DEFAULT) to Google Sans Flex.
# fonts.xml lists ital 0/1 per weight: mapped to the font's slnt axis (0 / -10). font_fallback.xml
# declares supportedAxes="wght,ital": Google Sans Flex has no ital axis, so only wght is declared
# (italic then falls back to a synthetic slant instead of silently rendering upright).
font_patch_xml() { # $1 = stock xml, $2 = output, $3 = 1: add the Roboto fallback family
  awk '
    /<family name="(sans-serif|sans-serif-condensed|roboto)"/ { inf = 1; fam++ }
    inf {
      gsub(/Roboto-Regular\.ttf/, "GoogleSansFlex-Regular.ttf")
      gsub(/supportedAxes="wght,ital"/, "supportedAxes=\"wght\"")
      gsub(/<axis tag="ital" stylevalue="0"\/>/, "<axis tag=\"slnt\" stylevalue=\"0\"/>")
      gsub(/<axis tag="ital" stylevalue="1"\/>/, "<axis tag=\"slnt\" stylevalue=\"-10\"/>")
    }
    inf && /<\/family>/ {
      inf = 0; print
      # Roboto stays as the first fallback: Google Sans Flex lacks some glyphs Roboto had (e.g.
      # U+2010 / U+2011 hyphens: the Wi-Fi label in Settings showed a gap). Only the font_fallback.xml
      # supportedAxes syntax is read by SystemFonts on A15+, so only that file gets it.
      if (fallback && fam == 1) {
        print "  <family>"
        print "    <font supportedAxes=\"wght,ital\">"
        print "      Roboto-Regular.ttf"
        print "      <axis tag=\"wdth\" stylevalue=\"100.0\"/>"
        print "    </font>"
        print "  </family>"
      }
      next
    }
    { print }
  ' fallback="$3" "$1" > "$2"
}

# Builds $1/system/{fonts,etc} from the bundled font and this build's configs. Returns non-zero
# (and leaves no overlay) if anything is missing or the patch didn't take.
font_build_overlay() { # $1 = module dir
  local m="$1" ok=1
  font_clear_overlay "$m"
  [ -s "$m/fonts/$FONT_FILE" ] || return 1
  mkdir -p "$m/system/fonts" "$m/system/etc" || return 1
  cp "$m/fonts/$FONT_FILE" "$m/system/fonts/$FONT_FILE" || ok=0
  for x in font_fallback.xml fonts.xml; do
    [ -f "/system/etc/$x" ] || continue
    font_patch_xml "/system/etc/$x" "$m/system/etc/$x" "$([ $x = font_fallback.xml ] && echo 1 || echo 0)" || ok=0
    grep -q "GoogleSansFlex-Regular.ttf" "$m/system/etc/$x" || ok=0
  done
  [ -f "$m/system/etc/font_fallback.xml" ] || [ -f "$m/system/etc/fonts.xml" ] || ok=0
  if [ "$ok" != 1 ]; then font_clear_overlay "$m"; return 1; fi
  # The metamodule mounts these files with THEIR labels: anything but system_file is unreadable to
  # system_server, which makes FontManagerService hang the boot (watchdog every ~90 s).
  chown -R 0:0 "$m/system"
  chmod 755 "$m/system" "$m/system/fonts" "$m/system/etc"
  chmod 644 "$m/system/fonts/$FONT_FILE" "$m/system/etc/"*.xml
  chcon -R u:object_r:system_file:s0 "$m/system"
  if [ -f "$FONT_DATA/font_selftest" ]; then
    rm -f "$FONT_DATA/font_selftest"
    chcon -R u:object_r:adb_data_file:s0 "$m/system"
    echo "selftest" > "$FONT_DATA/font_selftest_ran"
  fi
  return 0
}

if [ "$1" = status ]; then
  echo "wanted=$(font_wanted && echo 1 || echo 0)"
  echo "mounted=$(grep -q GoogleSansFlex-Regular.ttf /system/etc/font_fallback.xml 2>/dev/null && echo 1 || echo 0)"
  echo "autooff=$(cat "$FONT_DATA/font_autooff" 2>/dev/null)"
fi
