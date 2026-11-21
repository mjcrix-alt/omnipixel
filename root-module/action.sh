#!/system/bin/sh
# Action button in the root manager: kill switch for all OmniPixel hooks.
DATA=/data/adb/omnipixel
mkdir -p "$DATA"
if [ -f "$DATA/disabled" ]; then
  rm -f "$DATA/disabled"
  resetprop -n omnipixel.safe 0
  echo "OmniPixel hooks: ON"
  echo "Restart SystemUI from the OmniPixel app, or reboot, to load them."
else
  touch "$DATA/disabled"
  resetprop -n omnipixel.safe 1
  resetprop -n omnipixel.safe_reason user
  echo "OmniPixel hooks: OFF"
  echo "They stay off (also after reboots) until you press Action again."
  echo "Reboot, or restart SystemUI, for this to take effect."
fi
