#!/system/bin/sh
# Boot-loop guard. Counts boots that don't finish; after 2 in a row (or when switched off with
# the Action button), sets omnipixel.safe=1, which makes every OmniPixel hook stand down.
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
