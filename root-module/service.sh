#!/system/bin/sh
# Boot finished: clear the unfinished-boot counter.
DATA=/data/adb/omnipixel
until [ "$(getprop sys.boot_completed)" = "1" ]; do sleep 2; done
sleep 20
echo 0 > "$DATA/boot_count"
