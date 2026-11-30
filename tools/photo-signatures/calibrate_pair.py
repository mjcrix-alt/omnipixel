#!/usr/bin/env python3
"""Refine the Sony T200 signature from real camera shots.

Side by side (best): shoot the same scene with the DSC-T200 and the Pixel, same moment, similar framing.
    python3 tools/photo-signatures/calibrate_pair.py --pair pixel1.jpg:t200_1.jpg --pair pixel2.jpg:t200_2.jpg
Unpaired (weaker): T200 photos + Pixel photos of similar kinds of scenes; matches tone and colour statistics.
    python3 tools/photo-signatures/calibrate_pair.py --t200-dir T200/ --pixel-dir PIXEL/

It fits the parameters of looks.look_sony (white balance, exposure, contrast, clip point, saturation,
red/blue boost, hue nudges) by robust least squares, prints them as JSON and the fit error, and writes
cubes/sony_fit.cube; `python3 tools/photo-signatures/looks.py --only sony` then bakes it. Paste the JSON into
SONY_PARAMS in looks.py to make it the new default. Pairs are aligned with SIFT + homography (fit_lut.align),
so framing and resolution can differ; noise, halo and JPEG texture are spatial and stay in sony.json.
"""
import argparse, glob, json, os, sys
import numpy as np
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import looks
from colorlib import enc_to_lch, lattice, write_cube
from fit_lut import load, dense_pairs, stats

KEYS = ['wb', 'exposure', 'contrast', 'black', 'clip', 'sat', 'red_boost', 'blue_boost', 'green_cut', 'red_hue', 'blue_hue']


def pack(p):
    return np.array(p['wb'] + [p[k] for k in KEYS[1:]], float)


def unpack(v):
    p = {'wb': [float(v[0]), float(v[1]), float(v[2])]}
    for k, x in zip(KEYS[1:], v[3:]):
        p[k] = float(x)
    return p


LO = np.array([0.8, 0.8, 0.8, -1, -0.5, 0, 0.6, 0.8, -0.3, -0.3, -0.3, -15, -15])
HI = np.array([1.2, 1.2, 1.2, 1, 0.8, 0.05, 0.99, 1.6, 0.8, 0.8, 0.6, 15, 15])


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument('--pair', action='append', default=[])
    ap.add_argument('--t200-dir'); ap.add_argument('--pixel-dir')
    a = ap.parse_args()
    from scipy.optimize import least_squares
    v0 = pack(looks.SONY_PARAMS)
    if a.pair:
        X, Y = [], []
        for s in a.pair:
            px, tg = s.split(':')[:2]
            dp = dense_pairs(load(px, 1400), load(tg, 1400), n=6000)
            if dp is None:
                print('alignment failed:', s); continue
            X.append(dp[0]); Y.append(dp[1]); print('pair', s, len(dp[0]), 'samples')
        X, Y = np.concatenate(X), np.concatenate(Y)
        def res(v):
            return (looks.look_sony(X, unpack(v)) - Y).ravel()
        r = least_squares(res, v0, bounds=(LO, HI), loss='soft_l1', f_scale=0.03)
        err = np.abs(res(r.x)).reshape(-1, 3).mean() * 255
        print(f'mean abs error {np.abs(res(v0)).reshape(-1,3).mean()*255:.2f}/255 -> {err:.2f}/255')
    elif a.t200_dir and a.pixel_dir:
        P = stats(sorted(glob.glob(os.path.join(a.pixel_dir, '*.jp*g'))), 0.0)
        T = stats(sorted(glob.glob(os.path.join(a.t200_dir, '*.jp*g'))), 0.0)
        q = np.linspace(0.02, 0.98, 25)
        rng = np.random.default_rng(0)
        idx = rng.choice(len(P[0]), min(20000, len(P[0])), replace=False)
        Lp, Cp, hp = (x[idx] for x in P)
        from colorlib import lch_to_enc
        X = np.clip(lch_to_enc(Lp, Cp, hp), 0, 1)
        bins = np.linspace(0, 360, 13)
        def desc(L, C, h):
            d = list(np.quantile(L, q))
            for i in range(12):
                m = (h >= bins[i]) & (h < bins[i + 1]) & (C > 0.02)
                d.append(np.quantile(C[m], 0.75) * 3 if m.sum() > 50 else 0)
            return np.array(d)
        target = desc(*T)
        def res(v):
            L, C, h = enc_to_lch(looks.look_sony(X, unpack(v)))
            return desc(L, C, h) - target
        r = least_squares(res, v0, bounds=(LO, HI), loss='soft_l1', f_scale=0.02)
        print(f'statistics residual {np.abs(res(v0)).mean():.4f} -> {np.abs(res(r.x)).mean():.4f}')
    else:
        ap.error('give --pair ... or --t200-dir and --pixel-dir')
    p = unpack(r.x)
    print(json.dumps(p, indent=1))
    out = os.path.join(looks.CUBES, 'sony_fit.cube')
    os.makedirs(looks.CUBES, exist_ok=True)
    write_cube(out, np.clip(looks.look_sony(lattice(looks.N), p), 0, 1), looks.N, 'Sony T200 (calibrated)')
    print('wrote', out, '- bake with: python3 tools/photo-signatures/looks.py --only sony')


if __name__ == '__main__':
    main()
