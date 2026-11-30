#!/system/bin/sh
# Boot-loop guard. Counts boots that don't finish; after 2 in a row (or when switched off with
# the Action button), sets omnipixel.safe=1, which makes every OmniPixel hook stand down.
MODDIR="${0%/*}"
DATA=/data/adb/omnipixel
mkdir -p "$DATA"
count=$(cat "$DATA/boot_count" 2>/dev/null || echo 0)
case "$count" in ''|*[!0-9]*) count=0 ;; esac
count=$((count + 1))
echo "$count" > "$DATA/boot_count"

if [ -f "$DATA/disabled" ]; then
  resetprop -n omnipixel.safe 1
  resetprop -n omnipixel.safe_reason user
elif [ "$count" -gt 2 ]; then
  touch "$DATA/disabled"
  resetprop -n omnipixel.safe 1
  resetprop -n omnipixel.safe_reason bootloop
else
  resetprop -n omnipixel.safe 0
fi

# System font (Google Sans Flex): rebuilt from this build's configs before the metamodule mounts.
. "$MODDIR/font.sh"
rm -f "$DATA/font_active" "$DATA/font_selftest_ran"
if font_wanted; then
  if [ -f "$DATA/font_pending" ]; then
    # The last boot with the font never finished: stock fonts from now on.
    font_autooff "$MODDIR" "the system did not finish booting with it"
  elif font_build_overlay "$MODDIR"; then
    touch "$DATA/font_pending" "$DATA/font_active"
  else
    font_clear_overlay "$MODDIR"
    echo "$(date '+%Y-%m-%d %H:%M') couldn't build the font files for this system" > "$DATA/font_autooff"
    echo 0 > "$DATA/font_flex"
  fi
else
  font_clear_overlay "$MODDIR"
  rm -f "$DATA/font_pending"
fi
