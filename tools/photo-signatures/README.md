# Photo Signatures tools

| Script | What it does |
|---|---|
| `looks.py` | The four signatures as colour transforms → `cubes/<id>.cube` (65³, not committed) and the module's `app/src/main/assets/signatures/<id>.lut` (float16) + `<id>.json` (grain, softening, sharpening, vignette, noise, downscale, JPEG quality). Uses `cubes/<id>_fit.cube` when present (fitted LUT), `--builtin` to ignore it. |
| `fit_leica.sh` | Re-fits Leica Vibrant from the local calibration set (`reference/camera-looks-sources`, private) and bakes it. |
| `fit_lut.py` | Fits a LUT from ColorChecker pairs, any roughly aligned pairs (SIFT + homography, overlap crop, blur, robust Huber regression, smoothness regularisation) and unpaired samples (tone/chroma/hue statistics prior). Grey-patch normalisation per pair; Display P3 / sRGB handled. `--shadow`, `--sat`, `--strength`, `--eval-checker` (held-out check). |
| `calibrate_pair.py` | Refines the Sony T200 parameters from side-by-side T200 / Pixel shots (or unpaired statistics). |
| `verify_uhdr.py` | Checks outputs: Ultra HDR gainmap + metadata, HDR headroom, EXIF kept vs the original. |
| `colorlib.py` | Shared colour maths (OKLab, transfer curves, .cube I/O, trilinear LUT). |

The colour of a signature lives in the LUT; everything spatial lives in its JSON and runs in the module's
shader, scaled by the image's short side / 1080 so it matches at 12.5, 16 and 50 MP. The swatch sample
(`assets/signatures/swatch.jpg`) is Château Frontenac, Québec (Wikimedia Commons, CC0).
