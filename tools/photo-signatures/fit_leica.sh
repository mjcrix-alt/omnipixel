#!/bin/bash
# Reproduces the shipped Leica Vibrant LUT from the local (private, never committed) calibration set in
# ~/Projects/OmniPixel/reference/camera-looks-sources: Notebookcheck lab pairs (ColorChecker + test chart,
# Xiaomi 15 vs Pixel 10 Pro / 7a weighted 2x, 9 / 9 Pro / 8 Pro 1x) for the mapping, the owner's Xiaomi 15
# photos + GSMArena Xiaomi 15 originals vs GSMArena Pixel originals for the statistics prior.
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
SRC="${SRC:-$HOME/Projects/OmniPixel/reference/camera-looks-sources}"
P="$SRC/pairs"; C=nbc-lab-colorchecker
OUT="${OUT:-$HERE/cubes/leica_fit.cube}"
mkdir -p "$(dirname "$OUT")"
python3 -W ignore "$HERE/fit_lut.py" \
  --checker $P/$C/pixel_10pro.jpg:$P/$C/xiaomi15.jpg:2 --checker $P/$C/pixel_7a.jpg:$P/$C/xiaomi15.jpg:2 \
  --checker $P/$C/pixel_9.jpg:$P/$C/xiaomi15.jpg:1 --checker $P/$C/pixel_9pro.jpg:$P/$C/xiaomi15.jpg:1 \
  --checker $P/$C/pixel_8pro.jpg:$P/$C/xiaomi15.jpg:1 \
  --pair $P/nbc-lab-chart/pixel_10pro.jpg:$P/nbc-lab-chart/xiaomi15.jpg:2 --pair $P/nbc-lab-chart/pixel_7a.jpg:$P/nbc-lab-chart/xiaomi15.jpg:2 \
  --pair $P/nbc-lab-chart/pixel_9.jpg:$P/nbc-lab-chart/xiaomi15.jpg:1 --pair $P/nbc-lab-chart/pixel_9pro.jpg:$P/nbc-lab-chart/xiaomi15.jpg:1 \
  --target-dir "$SRC/owner-xiaomi15" --target-dir "$SRC/unpaired/xiaomi15" \
  --pixel-dir "$SRC/unpaired/pixel_10pro" --pixel-dir "$SRC/unpaired/pixel_7a" --pixel-dir "$SRC/unpaired/pixel_9pro" \
  --mask-bottom 0.12 --smooth "${SMOOTH:-0.3}" --shadow "${SHADOW:-0}" --sat "${SAT:-1.0}" -o "$OUT"
[ -n "${NO_BAKE:-}" ] || python3 "$HERE/looks.py" --only leica --cube-in "$OUT"
