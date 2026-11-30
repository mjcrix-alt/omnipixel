#!/system/bin/sh
# Boot finished: clear the unfinished-boot counter. With the system font on, also watch this boot
# and turn the font off (and reboot to stock fonts) if system_server can't come up with it.
MODDIR="${0%/*}"
DATA=/data/adb/omnipixel
. "$MODDIR/font.sh"

if [ -f "$DATA/font_active" ]; then
  (
    log() { echo "$(date '+%H:%M:%S') $*" >> "$DATA/font_guard.log"; }
    : > "$DATA/font_guard.log"
    fail() {
      log "TRIP: $1"
      font_autooff "$MODDIR" "$1"
      sync
      sleep 2
      reboot
      exit 0
    }
    last=""; restarts=0; t=0
    # Up to 8 min to boot_completed; two system_server restarts before it = the font broke the boot.
    while [ "$(getprop sys.boot_completed)" != "1" ]; do
      p=$(pidof system_server)
      if [ -n "$p" ] && [ -n "$last" ] && [ "$p" != "$last" ]; then
        restarts=$((restarts + 1)); log "system_server restarted ($last -> $p)"
      fi
      [ -n "$p" ] && last=$p
      [ "$restarts" -ge 2 ] && fail "system_server restarted $restarts times before the boot finished"
      [ "$t" -ge 480 ] && fail "the boot did not finish within 8 minutes"
      sleep 2; t=$((t + 2))
    done
    log "boot_completed after ${t}s (system_server $(pidof system_server))"
    # Reached the end of the boot: a reboot from here on (e.g. by the user) is not a failed font
    # boot. A system_server restart in the next 2 min is still caught live below.
    rm -f "$DATA/font_pending"
    # And it must stay up for 2 minutes (a watchdog kill comes ~60-90 s after a hang).
    base=$(pidof system_server); s=0
    while [ "$s" -lt 120 ]; do
      sleep 5; s=$((s + 5))
      p=$(pidof system_server)
      [ -n "$p" ] && [ "$p" != "$base" ] && fail "system_server restarted after the boot finished"
    done
    log "ok: font confirmed"
  ) &
fi

until [ "$(getprop sys.boot_completed)" = "1" ]; do sleep 2; done
sleep 20
echo 0 > "$DATA/boot_count"
