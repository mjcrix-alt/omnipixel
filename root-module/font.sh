#!/system/bin/sh
# System font: Google Sans Flex (sourced by post-fs-data.sh / service.sh, or run as
# `sh font.sh status` by the app).
#
# The overlay is rebuilt on every boot from THIS build's own /system/etc font configs (post-fs-data
# runs before the metamodule mounts anything, so they are still stock), so an OTA can never leave an
# old config mounted over a new system. Only the families built on Roboto-Regular.ttf change (to
# Google Sans Flex), plus the Google Sans families of /product/etc/fonts_customization.xml that
# Google's apps ask for by name (google-sans, google-sans-text, ...: Gboard, Settings, Clock...);
# every other family and fallback stays the build's own.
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

# Prints the variation axis tags of a TrueType font (from its fvar table), e.g. "opsz wdth wght".
font_axes() { # $1 = font file
  local f="$1" n i rec tag off="" axoff cnt size j out=""
  _u() { od -An -tu1 -j"$1" -N"$2" "$f" | awk '{ v = 0; for (k = 1; k <= NF; k++) v = v * 256 + $k; print v }'; }
  n=$(_u 4 2); [ -n "$n" ] || return 1
  i=0
  while [ "$i" -lt "$n" ]; do
    rec=$((12 + 16 * i))
    tag=$(dd if="$f" bs=1 skip="$rec" count=4 2>/dev/null)
    if [ "$tag" = fvar ]; then off=$(_u $((rec + 8)) 4); break; fi
    i=$((i + 1))
  done
  [ -n "$off" ] || return 1
  axoff=$(_u $((off + 4)) 2); cnt=$(_u $((off + 8)) 2); size=$(_u $((off + 10)) 2)
  j=0
  while [ "$j" -lt "$cnt" ]; do
    out="$out $(dd if="$f" bs=1 skip=$((off + axoff + j * size)) count=4 2>/dev/null)"
    j=$((j + 1))
  done
  echo $out
}

# Rewrites the Google Sans families of fonts_customization.xml (google-sans, google-sans-text,
# -medium, -bold and the -text-*italic ones) from GoogleSans-Regular/Italic.ttf to Google Sans Flex.
# Italic becomes the slnt axis at -10 (Flex has no separate italic file or ital axis). Axes the Flex
# font doesn't have are dropped ($3 = its axis tags; GRAD is missing from some builds of it).
# Everything else (google-sans-flex, the variable-* families, clocks, other fonts) is left as is.
font_patch_custom() { # $1 = stock xml, $2 = output, $3 = axis tags of the Flex font
  awk -v axes="$3" '
    BEGIN { n = split(axes, a, " "); for (k = 1; k <= n; k++) has[a[k]] = 1 }
    /<family [^>]*name="google-sans(-text|-medium|-bold|-text-italic|-text-medium-italic|-text-bold-italic)?"/ { inf = 1 }
    inf && /GoogleSans-(Regular|Italic)\.ttf/ {
      ital = ($0 ~ /GoogleSans-Italic\.ttf/)
      gsub(/GoogleSans-(Regular|Italic)\.ttf/, "GoogleSansFlex-Regular.ttf")
    }
    inf && /<axis / {
      t = $0; sub(/.*tag="/, "", t); sub(/".*/, "", t)
      if (!(t in has) || t == "slnt") next
    }
    inf && /<\/font>/ {
      if (ital && ("slnt" in has)) { x = $0; sub(/<.*/, "", x); print x "  <axis tag=\"slnt\" stylevalue=\"-10\"/>" }
      ital = 0
    }
    inf && /<\/family>/ { inf = 0 }
    { print }
  ' "$1" > "$2"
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
  # Google Sans families (/product/etc/fonts_customization.xml; its font files resolve in
  # /product/fonts). Uses the build's own GoogleSansFlex-Regular.ttf there, else ours is added.
  local cust=/product/etc/fonts_customization.xml flex=/product/fonts/$FONT_FILE axes
  if [ "$ok" = 1 ] && [ -f "$cust" ] && grep -q "GoogleSans-Regular.ttf" "$cust"; then
    [ -s "$flex" ] || flex="$m/fonts/$FONT_FILE"
    axes=$(font_axes "$flex")
    case " $axes " in
      *" wght "*)
        mkdir -p "$m/system/product/etc" || ok=0
        if [ "$flex" != "/product/fonts/$FONT_FILE" ]; then
          mkdir -p "$m/system/product/fonts" && cp "$flex" "$m/system/product/fonts/$FONT_FILE" || ok=0
        fi
        font_patch_custom "$cust" "$m/system/product/etc/fonts_customization.xml" "$axes" || ok=0
        # The patch must have taken: no GoogleSans-*.ttf left in google-sans / google-sans-text.
        [ "$(awk '/<family [^>]*name="google-sans(-text)?"/ { f = 1 } f && /GoogleSans-(Regular|Italic)\.ttf/ { c++ }
                  f && /<\/family>/ { f = 0 } END { print c + 0 }' "$m/system/product/etc/fonts_customization.xml")" = 0 ] || ok=0
        grep -q 'name="google-sans-text"' "$m/system/product/etc/fonts_customization.xml" || ok=0
        ;;
    esac
  fi
  if [ "$ok" != 1 ]; then font_clear_overlay "$m"; return 1; fi
  # The metamodule mounts these files with THEIR labels: anything but system_file is unreadable to
  # system_server, which makes FontManagerService hang the boot (watchdog every ~90 s).
  chown -R 0:0 "$m/system"
  find "$m/system" -type d -exec chmod 755 {} +
  find "$m/system" -type f -exec chmod 644 {} +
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
  echo "mounted_gs=$(grep -A2 'name="google-sans-text"' /product/etc/fonts_customization.xml 2>/dev/null | grep -q GoogleSansFlex && echo 1 || echo 0)"
  echo "autooff=$(cat "$FONT_DATA/font_autooff" 2>/dev/null)"
fi
