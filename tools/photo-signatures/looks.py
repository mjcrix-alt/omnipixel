#!/usr/bin/env python3
"""Photo Signatures: the four v1 signatures as colour transforms -> 65^3 .cube + module binaries + effects JSON.

    python3 tools/photo-signatures/looks.py            # writes cubes/ and app assets
    python3 tools/photo-signatures/looks.py --only sony --cube-in my_sony_fit.cube   # bake an external cube

Outputs
  tools/photo-signatures/cubes/<id>.cube              (text, for editing in Resolve etc.; not committed)
  app/src/main/assets/signatures/<id>.lut           (binary float16 65^3 the module loads)
  app/src/main/assets/signatures/<id>.json          (spatial effects: grain, softening, vignette, ...)
  app/src/main/assets/signatures/index.json         (order + names)

The colour part of a look lives in the LUT. Everything spatial (grain, blur, sharpening, vignette,
noise, downscale, JPEG quality, date stamp) lives in the JSON and runs in the module's shader,
scaled by image width / 1080 so it looks the same at 12.5, 16 and 50 MP.
Override any look on the phone by dropping <id>.cube and/or <id>.json in /sdcard/OmniPixel/PhotoSignatures/.
"""
import argparse, json, os, sys
import numpy as np
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from colorlib import *  # noqa

N = 65
HERE = os.path.dirname(os.path.abspath(__file__))
REPO = os.path.abspath(os.path.join(HERE, '..', '..'))
ASSETS = os.path.join(REPO, 'app', 'src', 'main', 'assets', 'signatures')
CUBES = os.path.join(HERE, 'cubes')

# Looks above this total zoom (x, relative to the main camera) are never applied (Pro Res Zoom is
# generative on the 10 Pro). The module reads it from index.json.
MAX_ZOOM = 30.0
# 35 mm-equivalent focal length counted as 1x when the module estimates zoom from EXIF
# (DigitalZoomRatio x FocalLengthIn35mmFilm / this).
MAIN_FOCAL35 = 24.0


def tone(L, contrast=0.0, pivot=0.5, black=0.0, white=1.0, shadows=0.0, highlights=0.0):
    """Tone on OKLab L (0..1). contrast in [-1,1] (sigmoid strength), shadows/highlights in [-1,1]
    lift/recover, black/white = output end points."""
    x = np.clip(L, 0, 1.2)
    if contrast:
        k = 1 + 1.6 * contrast if contrast > 0 else 1 + 0.9 * contrast
        # power-based S-curve around pivot, exact end points
        lo = x < pivot
        y = np.empty_like(x)
        y[lo] = pivot * (x[lo] / pivot) ** k
        hi = ~lo
        y[hi] = 1 - (1 - pivot) * (np.clip(1 - x[hi], 0, None) / (1 - pivot)) ** k
        x = np.where(L > 1, L, y)
    if shadows:
        w = (1 - smoothstep(0.0, 0.55, x)) ** 1.5
        x = x + shadows * 0.18 * w * (1 - x)
    if highlights:
        w = smoothstep(0.45, 1.0, x)
        x = x + highlights * 0.16 * w * x * (1 - 0.5 * x)
    return black + (white - black) * x


def wb(enc, r=1.0, g=1.0, b=1.0):
    lin = eotf(enc) * np.array([r, g, b])
    return oetf(lin)


# ---------------------------------------------------------------------------------------------
# Looks. Each takes encoded RGB Nx3 in [0,1] and returns encoded RGB.

def max_chroma(L, h, iters=22):
    """Largest OKLCh chroma at (L, h) that stays inside Display P3 (bisection)."""
    lo = np.zeros_like(L); hi = np.full_like(L, 0.5)
    hr = np.radians(h)
    for _ in range(iters):
        mid = (lo + hi) / 2
        lin = oklab_to_lin(np.stack([L, mid * np.cos(hr), mid * np.sin(hr)], -1))
        ok = (lin.min(-1) >= 0) & (lin.max(-1) <= 1)
        lo = np.where(ok, mid, lo); hi = np.where(ok, hi, mid)
    return lo


def soft_gamut(L, C, h, knee=0.8):
    """Chroma above knee x (gamut edge) rolls off smoothly toward the edge instead of clipping:
    saturated leaves, flowers and skies keep their texture rather than flattening to a channel at 0/1."""
    cm = np.maximum(max_chroma(np.clip(L, 0, 1), h % 360), 1e-6)
    u = C / cm
    over = np.maximum(u - knee, 0)
    u2 = np.where(u > knee, knee + (1 - knee) * over / (over + (1 - knee)), u)
    return cm * u2


def look_leica(x):
    """Leica Vibrant (Xiaomi 15), hand-built: shadows anchored deeper than HDR+, rich reds/oranges,
    lush yellow-greens, deep cobalt blues. v2 (owner: "more vibrancy and colours"): vibrance that
    lifts muted colours most, a little more saturation and hue-specific punch, with skin tones and
    near-white highlights protected and a soft roll-off at the gamut edge (no clipped channels)."""
    L, C, h = enc_to_lch(x)
    L2 = tone(L, contrast=0.24, pivot=0.52, shadows=-0.45, highlights=-0.12)
    red = hue_weight(h, 40, 38)          # reds/oranges
    yg = hue_weight(h, 125, 35)          # yellow-greens
    blue = hue_weight(h, 255, 35)        # blues
    C2 = C * 1.16 * (1 + 0.26 * red + 0.24 * yg + 0.32 * blue)      # v1
    # v2 extra colour: saturation 1.16 -> 1.24, vibrance (muted colours gain most), more per hue
    low = 1 - smoothstep(0.03, 0.17, C)
    extra = (1.24 / 1.16 - 1) + 0.35 * low + 0.02 * red + 0.08 * yg + 0.06 * blue
    skin = hue_weight(h, 50, 32) * smoothstep(0.30, 0.45, L)          # skin keeps v1's colour
    extra = extra * (1 - smoothstep(0.78, 0.98, L)) * (1 - 0.85 * skin)  # and so does near-white
    C2 = C2 * (1 + extra)
    # cyan-blues toward cobalt (v1 had a 5 degree step at h = 255: now a smooth ramp, no sky contour)
    h2 = h + 4 * yg - 5 * blue * smoothstep(243, 267, h) - 6 * hue_weight(h, 225, 25)
    L2 = L2 - 0.035 * blue * smoothstep(0.2, 0.7, L) - 0.015 * red * smoothstep(0.3, 0.8, L)
    # keep near-neutrals neutral
    C2 = np.where(C < 0.012, C * (1 + (C2 / np.maximum(C, 1e-6) - 1) * C / 0.012), C2)
    C2 = soft_gamut(L2, C2, h2, knee=0.8)
    return gamut_compress(lch_to_enc(L2, C2, h2))


def look_dirty(x):
    """DirtyArse Leica (Samuel Nam, Xiaomi Leica custom style): Saturation 0, Tone -50,
    Soft light 0, Cold/Warm +16, Cyan/Magenta 0 on the Leica Authentic base (natural colour,
    deep blacks); Noise 60 / Sharpness -2 / Vignette 0 are spatial (JSON)."""
    y = wb(x, 1.035, 1.0, 0.94)          # warm +16
    L, C, h = enc_to_lch(y)
    # Tone -50: flatter mid contrast, but Leica's anchored blacks stay
    L2 = tone(L, contrast=-0.30, pivot=0.5, shadows=-0.05, highlights=-0.1)
    L2 = L2 - 0.02 * (1 - smoothstep(0.0, 0.25, L2))
    # Deep Leica blacks: pull the toe back down so Tone -50 flattens the mids, not the blacks (the
    # Pixel's lifted HDR+ shadows otherwise read as a faded phone photo): grey 0.1 -> L 0.243, was 0.268
    L2 = L2 - 0.04 * (1 - smoothstep(0.05, 0.45, L)) * smoothstep(0.0, 0.08, L)
    # Leica Authentic base: slightly muted greens and cyans, warm skin kept
    C2 = C * (1 - 0.10 * hue_weight(h, 140, 45) - 0.08 * hue_weight(h, 205, 30))
    return gamut_compress(lch_to_enc(np.clip(L2, 0, 1), C2, h))


def look_koda(x):
    """Kodachrome Fuji (Samuel Nam, vivo OriginOS): Base Negative, Tone -49, Colour -9,
    Warmth +100 (strong amber / golden brown), Hue -5, Highlights -36, Shadows +30 (milky).
    Grain Low, Sharpness -35, Vignette +10 are spatial (JSON)."""
    # Negative base: soft shoulder, lifted toe, a touch of orange-mask warmth in the shadows
    L0, C0, h0 = enc_to_lch(x)
    y = wb(x, 1.13, 1.035, 0.78)          # Warmth +100
    L, C, h = enc_to_lch(y)
    L2 = tone(L, contrast=-0.38, pivot=0.48, shadows=0.30, highlights=-0.36)
    L2 = 0.045 + (0.965 - 0.045) * L2     # milky blacks, no paper white
    # Kodachrome keeps its deep blue skies: blues of the original (that had colour) are spared the
    # amber cast and turned back from the cyan the warm WB pushes them to (before: sky chroma x0.45,
    # hue -44 degrees, i.e. a grey-teal sky; now x0.98, -8)
    sky = hue_weight(h0, 250, 55) * smoothstep(0.02, 0.08, C0)
    C2 = C * 0.86 * (1 + 0.7 * sky)       # Colour -9 + negative base
    h2 = h - 5 + 25 * sky                 # Hue -5
    # golden-brown cast in the low mids, amber highlights
    cast_a, cast_b = 0.012, 0.030
    w = 1 - smoothstep(0.15, 0.85, L2)
    k = 1 - 0.85 * sky
    lab_a = C2 * np.cos(np.radians(h2)) + cast_a * (0.5 + 0.5 * w) * k
    lab_b = C2 * np.sin(np.radians(h2)) + cast_b * (0.6 + 0.4 * w) * k
    C3 = np.hypot(lab_a, lab_b); h3 = np.degrees(np.arctan2(lab_b, lab_a)) % 360
    return gamut_compress(lch_to_enc(L2, C3, h3))


SONY_PARAMS = {
    # Tuned against Sony DSC-T200 sample photos (calibration only, never redistributed); refine with
    # calibrate_pair.py from side-by-side T200 / Pixel shots. Values are applied in order below.
    'wb': [0.965, 1.0, 1.055],      # cooler / neutral auto WB than HDR+
    'exposure': 0.18,               # EV: the CCD JPEGs sit brighter in the mids
    'contrast': 0.30,
    'black': 0.012,
    'clip': 0.86,                   # OKLab L where highlights start to clip hard (no HDR)
    'sat': 1.16,
    'red_boost': 0.22, 'blue_boost': 0.20, 'green_cut': 0.06,
    'red_hue': -4.0,                # reds toward pure red
    'blue_hue': 6.0,                # blues toward ultramarine
}


def look_sony(x, p=None):
    """Sony Cyber-shot DSC-T200 (2007, 1/2.5" 8.1 MP Super HAD CCD + BIONZ): cooler neutral WB,
    punchy primary reds and blues, early highlight clipping, no gainmap. Noise, halo, 8 MP and
    JPEG ~84 % are spatial (JSON)."""
    p = p or SONY_PARAMS
    y = wb(x, *p['wb'])
    lin = eotf(y) * (2 ** p['exposure'])
    y = oetf(lin)
    L, C, h = enc_to_lch(np.clip(y, 0, 4))
    L2 = tone(np.clip(L, 0, 1.0), contrast=p['contrast'], pivot=0.5)
    # early, hard-ish clip: compress the top end into white
    c = p['clip']
    L2 = np.where(L2 > c, c + (1 - c) * np.clip((L2 - c) / (1 - c) * 1.8, 0, 1) ** 0.6, L2)
    L2 = np.where(L > 1.0, 1.0, L2)
    L2 = p['black'] + (1 - p['black']) * L2
    red = hue_weight(h, 30, 35); blue = hue_weight(h, 262, 35); green = hue_weight(h, 140, 40)
    C2 = C * p['sat'] * (1 + p['red_boost'] * red + p['blue_boost'] * blue - p['green_cut'] * green)
    h2 = h + p['red_hue'] * red + p['blue_hue'] * blue
    # clipped highlights desaturate to white like the CCD's
    C2 = C2 * (1 - smoothstep(c, 1.0, L2))
    return gamut_compress(lch_to_enc(L2, C2, h2))


LOOKS = [
    dict(id='leica', name='Leica Vibrant', fn=look_leica, hdr=True,
         source='Xiaomi 15 · Leica Vibrant (hand-built; the data fit rang around bright lights)',
         grain=dict(amount=0.0, size=1.0, chroma=0.0),
         soften=dict(sigma=0.0, amount=0.0), sharpen=dict(sigma=0.0, amount=0.0),
         vignette=dict(amount=0.10, radius=0.78, softness=0.6)),
    dict(id='dirty', name='DirtyArse Leica', fn=look_dirty, hdr=False,   # film-like: an SDR print, no Pixel HDR gainmap
         source='Samuel Nam · Xiaomi Leica custom style',
         # Noise 60: heavy 35 mm luminance grain; Sharpness -2: a whisper of softening
         grain=dict(amount=0.060, size=1.35, chroma=0.0),
         soften=dict(sigma=0.9, amount=0.18), sharpen=dict(sigma=0.0, amount=0.0),
         vignette=dict(amount=0.0, radius=0.8, softness=0.6),
         indoor=dict(strength=0.45, evLow=6.5, evHigh=9.0)),
    dict(id='koda', name='Kodachrome Fuji', fn=look_koda, hdr=False,   # film: no Pixel HDR gainmap
         source='Samuel Nam · vivo OriginOS film style',
         # Grain Low, Sharpness -35 (noticeable micro-softening), Vignette +10
         grain=dict(amount=0.022, size=1.1, chroma=0.0),
         soften=dict(sigma=1.5, amount=0.55), sharpen=dict(sigma=0.0, amount=0.0),
         vignette=dict(amount=0.16, radius=0.72, softness=0.65),
         indoor=dict(strength=0.45, evLow=6.5, evHigh=9.0)),
    dict(id='sony', name='Sony T200', fn=look_sony, hdr=False,
         source='Sony Cyber-shot DSC-T200 · 2007 Super HAD CCD',
         grain=dict(amount=0.0, size=1.0, chroma=0.0),
         soften=dict(sigma=0.0, amount=0.0),
         # 2007 BIONZ unsharp mask: small radius, strong, visible halo on edges (at 8 MP)
         sharpen=dict(sigma=1.1, amount=0.85),
         vignette=dict(amount=0.06, radius=0.8, softness=0.6),
         shadowChroma=dict(amount=0.028, size=1.0, pivot=0.35),
         # small 2007 zoom lens: lateral CA, red/blue fringes toward the corners (~2.7 px at 8 MP)
         chromaticAberration=dict(px=1.2),
         downscaleLong=3264, jpegQuality=84),
]


def build_table(fn, n=N):
    return np.clip(fn(lattice(n)), 0, 1)


# ---------------------------------------------------------------------------------------------
# Viewfinder approximation. Pixel Camera's preview is zero-copy, so the live look is a SurfaceFlinger
# per-layer colour transform: out = M * in + o (3x3 + offset), which SurfaceFlinger applies either
# to the encoded signal or to linear light depending on the device's composition path. Both are
# fitted here, on the colour distribution of real Pixel photos (vf_content.npz: a 32^3 histogram of
# 61 Pixel 7a / 9 Pro / 10 Pro samples, colours only), minimising OKLab error rather than RGB error:
# an unweighted fit over the RGB cube is dominated by gamut-edge colours and came out desaturating.

VF_CONTENT = os.path.join(HERE, 'vf_content.npz')


def _vf_model(p, rgb, space):
    M = p[:9].reshape(3, 3); o = p[9:]
    if space == 'enc':
        return np.clip(rgb @ M.T + o, 0, 1)
    return np.clip(oetf(np.clip(eotf(rgb) @ M.T + o, 0, 1)), 0, 1)


def viewfinder_fit(table, n=N):
    """{'enc': {'m': row-major 3x3, 'o': [3]}, 'lin': {...}} for SurfaceFlinger's colour transform."""
    from scipy.optimize import least_squares
    c = np.load(VF_CONTENT)
    rgb = c['rgb'].astype(np.float64); sw = np.sqrt(c['w'].astype(np.float64))[:, None]
    lab = lambda e: lin_to_oklab(eotf(np.clip(e, 0, 1)))
    tgt = lab(apply_cube(rgb[None], table, n)[0])
    out = {}
    for space in ('enc', 'lin'):
        r = least_squares(lambda p: ((lab(_vf_model(p, rgb, space)) - tgt) * sw).ravel(),
                          np.r_[np.eye(3).ravel(), 0, 0, 0], method='trf', x_scale=0.1)
        out[space] = dict(m=[round(float(v), 5) for v in r.x[:9]], o=[round(float(v), 5) for v in r.x[9:]])
    return out


def effects_json(lk):
    j = dict(id=lk['id'], name=lk['name'], source=lk['source'], lut=lk['id'] + '.lut', hdr=lk['hdr'],
             grain=lk['grain'], soften=lk['soften'], sharpen=lk['sharpen'], vignette=lk['vignette'],
             shadowChroma=lk.get('shadowChroma', dict(amount=0.0, size=1.0, pivot=0.35)),
             downscaleLong=lk.get('downscaleLong', 0), jpegQuality=lk.get('jpegQuality', 97))
    if 'indoor' in lk:
        j['indoor'] = lk['indoor']   # dim scenes (EXIF EV100) ease the look toward indoor.strength
    if 'chromaticAberration' in lk:
        j['chromaticAberration'] = lk['chromaticAberration']
    if 'viewfinder' in lk:
        j['viewfinder'] = lk['viewfinder']
    return j


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument('--only', help='look id')
    ap.add_argument('--cube-in', help='bake this .cube instead of the built-in transform (with --only)')
    ap.add_argument('--no-assets', action='store_true')
    ap.add_argument('--builtin', action='store_true', help="ignore cubes/<id>_fit.cube (fit_lut.py output) and use the built-in transform")
    a = ap.parse_args()
    os.makedirs(CUBES, exist_ok=True); os.makedirs(ASSETS, exist_ok=True)
    for lk in LOOKS:
        if a.only and lk['id'] != a.only:
            continue
        fitted = os.path.join(CUBES, lk['id'] + '_fit.cube')
        cube_in = a.cube_in or (fitted if os.path.exists(fitted) and not a.builtin else None)
        if cube_in:
            t, n = read_cube(cube_in)
            print(lk['id'], 'from', cube_in)
            if n != N:
                raise SystemExit(f'cube must be {N}^3 (got {n})')
        else:
            t = build_table(lk['fn'])
        if not cube_in:
            write_cube(os.path.join(CUBES, lk['id'] + '.cube'), t, N, lk['name'])
        lk['viewfinder'] = viewfinder_fit(np.clip(t, 0, 1))
        if not a.no_assets:
            write_bin(os.path.join(ASSETS, lk['id'] + '.lut'), t, N)
            with open(os.path.join(ASSETS, lk['id'] + '.json'), 'w', newline='\n') as f:
                json.dump(effects_json(lk), f, indent=1)
        print('wrote', lk['id'])
    if not a.no_assets:
        with open(os.path.join(ASSETS, 'index.json'), 'w', newline='\n') as f:
            json.dump(dict(version=1, maxZoom=MAX_ZOOM, mainFocal35=MAIN_FOCAL35, looks=[l['id'] for l in LOOKS]), f, indent=1)


if __name__ == '__main__':
    main()
