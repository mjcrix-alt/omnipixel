#!/usr/bin/env python3
"""Fit a 65^3 signature LUT (Pixel -> target camera style) from image pairs and/or unpaired samples.

Data it can use, all optional, combined in one regularised robust solve:
  --checker PIXEL.jpg:TARGET.jpg[:WEIGHT]    ColorChecker-24 crops (6x4 grid filling the frame). Patches are
                                            found by projection; strongest data.
  --pair PIXEL.jpg:TARGET.jpg[:WEIGHT]       Any two shots of the same scene: different photographers,
                                            resolutions, framing, minutes or days apart. SIFT + RANSAC
                                            homography, crop to the overlap, blur away misregistration, drop
                                            edges/motion, then Huber-robust regression.
  --target-dir DIR / --pixel-dir DIR        Unpaired samples: colour-statistics prior (tone quantiles, chroma
                                            and hue per hue sector) of the target vs the Pixel.
Every pair is normalised on neutral colours (grey patches or low-chroma pixels): exposure and white balance
of the target are matched to the Pixel's before fitting, so the LUT learns the style, not the session.
Images are compared in one space: Display P3 (sRGB transfer). sRGB files are converted; Ultra HDR files are
read as their SDR base.

Controls: --shadow (anchor shadows deeper: >0 darker), --sat (global chroma), --strength (0..1 blend with
identity), --prior-strength, --smooth.

    python3 tools/photo-signatures/fit_lut.py --checker a7.jpg:x15.jpg:2 --pair p.jpg:x.jpg \\
        --target-dir owner-xiaomi15 --pixel-dir unpaired/pixel_10pro --mask-bottom 0.12 -o leica_fit.cube
then bake it:  python3 tools/photo-signatures/looks.py --only leica --cube-in leica_fit.cube
"""
import argparse, glob, os, sys
import numpy as np
from PIL import Image
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from colorlib import (eotf, oetf, lin_to_oklab, enc_to_lch, lch_to_enc, lattice, write_cube, apply_cube,
                      smoothstep, gamut_compress)

SRGB_TO_P3 = np.array([[0.8224621, 0.1775380, 0.0000000],
                       [0.0331941, 0.9668058, 0.0000000],
                       [0.0170827, 0.0723974, 0.9105199]])

# ---------------------------------------------------------------------------------------- loading

def load(path, max_side=None, crop_bottom=0.0):
    """-> encoded Display P3 float32 HxWx3 in [0,1] (SDR base for Ultra HDR)."""
    im = Image.open(path)
    icc = im.info.get('icc_profile') or b''
    p3 = (b'P3' in icc) or (b'Display P3' in icc) or (b'DCI-P3' in icc)
    im = im.convert('RGB')
    if crop_bottom > 0:
        w, h = im.size
        im = im.crop((0, 0, w, int(h * (1 - crop_bottom))))
    if max_side and max(im.size) > max_side:
        s = max_side / max(im.size)
        im = im.resize((max(1, int(im.size[0] * s)), max(1, int(im.size[1] * s))), Image.LANCZOS)
    a = np.asarray(im).astype(np.float32) / 255
    if not p3:
        a = oetf(np.clip(eotf(a) @ SRGB_TO_P3.T, 0, 1)).astype(np.float32)
    return a

# ---------------------------------------------------------------------------------------- data sources

def checker_patches(a):
    """24 patch colours (encoded) of a ColorChecker filling the frame, by row/column projection."""
    lum = a.mean(-1)
    sat = a.max(-1) - a.min(-1)
    m = (lum > 0.18) | (sat > 0.12)
    def runs(profile, n):
        p = profile > (profile.max() * 0.45)
        idx = np.flatnonzero(np.diff(np.r_[0, p.astype(int), 0]))
        segs = [(s, e) for s, e in zip(idx[::2], idx[1::2]) if e - s > len(profile) / (n * 4)]
        if len(segs) != n:  # fall back to an even grid
            L = len(profile); return [(int(L * (i + 0.12) / n), int(L * (i + 0.88) / n)) for i in range(n)]
        return segs
    cols = runs(m[: m.shape[0] * 3 // 4].mean(0), 6)
    rows = runs(m.mean(1), 4)
    out = []
    for (r0, r1) in rows:
        for (c0, c1) in cols:
            h = r1 - r0; w = c1 - c0
            patch = a[r0 + h // 4: r1 - h // 4, c0 + w // 4: c1 - w // 4].reshape(-1, 3)
            out.append(np.median(patch, 0))
    return np.array(out)


def align(px, tg):
    """Warp target onto the Pixel image: SIFT + ratio test + RANSAC homography. -> warped, valid mask."""
    import cv2
    g1 = (px.mean(-1) * 255).astype(np.uint8); g2 = (tg.mean(-1) * 255).astype(np.uint8)
    sift = cv2.SIFT_create(4000)
    k1, d1 = sift.detectAndCompute(g1, None); k2, d2 = sift.detectAndCompute(g2, None)
    if d1 is None or d2 is None:
        return None, None
    m = cv2.BFMatcher().knnMatch(d2, d1, k=2)
    good = [a for a, b in (x for x in m if len(x) == 2) if a.distance < 0.75 * b.distance]
    if len(good) < 12:
        return None, None
    src = np.float32([k2[g.queryIdx].pt for g in good]); dst = np.float32([k1[g.trainIdx].pt for g in good])
    H, inl = cv2.findHomography(src, dst, cv2.RANSAC, 4.0)
    if H is None or inl.sum() < 10:
        return None, None
    h, w = px.shape[:2]
    warped = cv2.warpPerspective(tg, H, (w, h), flags=cv2.INTER_AREA)
    mask = cv2.warpPerspective(np.ones(tg.shape[:2], np.float32), H, (w, h)) > 0.99
    return warped, mask


def dense_pairs(px, tg, n=4000):
    """Pixel/target colour samples from an aligned pair, avoiding edges and local disagreement."""
    import cv2
    wt, mask = align(px, tg)
    if wt is None:
        return None
    k = max(3, int(min(px.shape[:2]) / 120) | 1)
    a = cv2.GaussianBlur(px, (k, k), 0); b = cv2.GaussianBlur(wt, (k, k), 0)
    grad = np.hypot(*np.gradient(cv2.GaussianBlur(px.mean(-1), (k, k), 0)))
    ok = mask & (grad < np.percentile(grad[mask], 60))
    ok = cv2.erode(ok.astype(np.uint8), np.ones((k, k), np.uint8)) > 0
    ys, xs = np.nonzero(ok)
    if len(ys) < 200:
        return None
    sel = np.random.default_rng(0).choice(len(ys), min(n, len(ys)), replace=False)
    return a[ys[sel], xs[sel]], b[ys[sel], xs[sel]]


def normalise_on_grey(x, y, grey_mask):
    """Per-channel linear gains so the target's neutrals match the Pixel's (exposure + WB of the session)."""
    xl, yl = eotf(x[grey_mask]), eotf(y[grey_mask])
    g = (xl * yl).sum(0) / np.maximum((yl * yl).sum(0), 1e-9)
    return np.clip(oetf(eotf(y) * g), 0, 1), g


def neutral_mask(x):
    _, C, _ = enc_to_lch(x)
    L = x.mean(-1)
    return (C < 0.025) & (L > 0.12) & (L < 0.92)

# ---------------------------------------------------------------------------------------- prior from statistics

def stats(paths, crop_bottom, max_side=384, per_img=6000):
    rng = np.random.default_rng(1)
    Ls, Cs, hs = [], [], []
    for p in paths:
        try:
            a = load(p, max_side, crop_bottom).reshape(-1, 3)
        except Exception as e:
            print('skip', p, e); continue
        a = a[rng.choice(len(a), min(per_img, len(a)), replace=False)]
        L, C, h = enc_to_lch(a)
        Ls.append(L); Cs.append(C); hs.append(h)
    return np.concatenate(Ls), np.concatenate(Cs), np.concatenate(hs)


def stats_prior(pixel, target, strength=0.6, bins=24):
    (Lp, Cp, hp), (Lt, Ct, ht) = pixel, target
    q = np.linspace(0.01, 0.99, 99)
    qp, qt = np.quantile(Lp, q), np.quantile(Lt, q)
    qt = np.maximum.accumulate(qt)
    def Lmap(L):
        return L + strength * (np.interp(L, qp, qt) - L)
    edges = np.linspace(0, 360, bins + 1)
    cs, hsft = np.ones(bins), np.zeros(bins)
    for i in range(bins):
        mp = (hp >= edges[i]) & (hp < edges[i + 1]) & (Cp > 0.02) & (Lp > 0.2) & (Lp < 0.9)
        mt = (ht >= edges[i]) & (ht < edges[i + 1]) & (Ct > 0.02) & (Lt > 0.2) & (Lt < 0.9)
        if mp.sum() > 300 and mt.sum() > 300:
            cs[i] = np.clip(np.quantile(Ct[mt], 0.75) / np.quantile(Cp[mp], 0.75), 0.8, 1.45)
            dh = (np.degrees(np.angle(np.exp(1j * np.radians(ht[mt])).mean())) - np.degrees(np.angle(np.exp(1j * np.radians(hp[mp])).mean())) + 180) % 360 - 180
            hsft[i] = np.clip(dh, -8, 8)
    k = np.array([0.25, 0.5, 0.25])  # circular smoothing
    for _ in range(2):
        cs = np.convolve(np.r_[cs[-1], cs, cs[0]], k, 'valid'); hsft = np.convolve(np.r_[hsft[-1], hsft, hsft[0]], k, 'valid')
    centres = (edges[:-1] + edges[1:]) / 2
    def table(x):
        L, C, h = enc_to_lch(x)
        cc = np.interp(h, np.r_[centres - 360, centres, centres + 360], np.r_[cs, cs, cs])
        hh = np.interp(h, np.r_[centres - 360, centres, centres + 360], np.r_[hsft, hsft, hsft])
        ramp = smoothstep(0.0, 0.03, C)       # neutrals stay neutral
        C2 = C * (1 + strength * (cc - 1) * ramp)
        return gamut_compress(lch_to_enc(Lmap(L), C2, h + strength * hh * ramp))
    print('prior: chroma x', np.round(cs, 2).tolist())
    print('prior: hue shift', np.round(hsft, 1).tolist())
    return table

# ---------------------------------------------------------------------------------------- solver

def solve(xs, ys, ws, prior, n=33, smooth=0.3, prior_w=0.02, iters=4):
    import scipy.sparse as sp
    import scipy.sparse.linalg as spla
    N = n ** 3
    P = prior(lattice(n))                        # prior table, r fastest
    f = np.clip(xs, 0, 1) * (n - 1)
    i0 = np.clip(np.floor(f).astype(int), 0, n - 2); d = f - i0
    rows, cols, vals = [], [], []
    m = len(xs)
    for db in (0, 1):
        for dg in (0, 1):
            for dr in (0, 1):
                w = (d[:, 0] if dr else 1 - d[:, 0]) * (d[:, 1] if dg else 1 - d[:, 1]) * (d[:, 2] if db else 1 - d[:, 2])
                idx = ((i0[:, 2] + db) * n + (i0[:, 1] + dg)) * n + (i0[:, 0] + dr)
                rows.append(np.arange(m)); cols.append(idx); vals.append(w)
    A = sp.csr_matrix((np.concatenate(vals), (np.concatenate(rows), np.concatenate(cols))), shape=(m, N))
    # second differences along r, g, b
    D = []
    ii = np.arange(N).reshape(n, n, n)  # [b][g][r]
    for ax in range(3):
        a0 = np.take(ii, range(0, n - 2), axis=ax).ravel(); a1 = np.take(ii, range(1, n - 1), axis=ax).ravel(); a2 = np.take(ii, range(2, n), axis=ax).ravel()
        k = len(a0)
        D.append(sp.csr_matrix((np.r_[np.ones(k), -2 * np.ones(k), np.ones(k)], (np.r_[np.arange(k), np.arange(k), np.arange(k)], np.r_[a0, a1, a2])), shape=(k, N)))
    D = sp.vstack(D)
    R = smooth * (D.T @ D) + prior_w * sp.identity(N)
    w = ws.copy()
    X = P.copy()
    for it in range(iters):
        W = sp.diags(w)
        M = (A.T @ W @ A + R).tocsc()
        lu = spla.splu(M)
        for c in range(3):
            X[:, c] = lu.solve(A.T @ (w * ys[:, c]) + R @ P[:, c])
        r = np.linalg.norm(A @ X - ys, axis=1)
        s = 1.4826 * np.median(r) + 1e-4
        w = ws * np.minimum(1, 1.5 * s / np.maximum(r, 1e-9))   # Huber
        print(f'  iter {it}: median residual {np.median(r)*255:.2f}/255, 90th {np.percentile(r,90)*255:.2f}/255')
    return np.clip(X, 0, 1), n


def upsample(table, n, N=65):
    x = lattice(N)
    return apply_cube(x.reshape(-1, 1, 3), table, n).reshape(-1, 3)


def de_ok(a, b):
    return np.linalg.norm(lin_to_oklab(eotf(np.clip(a, 0, 1))) - lin_to_oklab(eotf(np.clip(b, 0, 1))), axis=-1) * 100

# ---------------------------------------------------------------------------------------- main

def spec(s):
    p = s.split(':')
    return p[0], p[1], float(p[2]) if len(p) > 2 else 1.0


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument('--checker', action='append', default=[], type=spec)
    ap.add_argument('--pair', action='append', default=[], type=spec)
    ap.add_argument('--target-dir', action='append', default=[])
    ap.add_argument('--pixel-dir', action='append', default=[])
    ap.add_argument('--mask-bottom', type=float, default=0.0, help='crop this fraction off the bottom of target images (watermarks)')
    ap.add_argument('--prior-strength', type=float, default=0.6)
    ap.add_argument('--smooth', type=float, default=0.3)
    ap.add_argument('--shadow', type=float, default=0.0, help='>0 anchors shadows deeper (OKLab L units x10)')
    ap.add_argument('--sat', type=float, default=1.0)
    ap.add_argument('--strength', type=float, default=1.0)
    ap.add_argument('--eval-checker', action='append', default=[], type=spec, help='held-out ColorChecker pairs: report only')
    ap.add_argument('-o', '--out', required=True)
    a = ap.parse_args()

    prior = lambda x: x
    if a.target_dir and a.pixel_dir:
        tp = sum((sorted(glob.glob(os.path.join(d, '*.jp*g'))) for d in a.target_dir), [])
        pp = sum((sorted(glob.glob(os.path.join(d, '*.jp*g')) + glob.glob(os.path.join(d, '*.webp'))) for d in a.pixel_dir), [])
        print(f'stats: {len(tp)} target, {len(pp)} pixel images')
        prior = stats_prior(stats(pp, 0.0), stats(tp, a.mask_bottom), a.prior_strength)

    xs, ys, ws, report = [], [], [], []
    for px, tg, w in a.checker:
        x = checker_patches(load(px, 1600)); y = checker_patches(load(tg, 1600))
        grey = np.zeros(24, bool); grey[[19, 20, 21, 22]] = True
        y2, g = normalise_on_grey(x, y, grey)
        xs.append(x); ys.append(y2); ws.append(np.full(24, 40.0 * w))
        report.append((os.path.basename(os.path.dirname(px)) + '/' + os.path.basename(px), x, y2))
        print(f'checker {px}: grey gains {np.round(g, 3)}')
    for px, tg, w in a.pair:
        x, y = load(px, 1400), load(tg, 1400)
        dp = dense_pairs(x, y)
        if dp is None:
            print('pair: alignment failed, skipped', px, tg); continue
        dx, dy = dp
        dy2, g = normalise_on_grey(dx, dy, neutral_mask(dx))
        xs.append(dx); ys.append(dy2); ws.append(np.full(len(dx), w))
        print(f'pair {px}: {len(dx)} samples, grey gains {np.round(g, 3)}')
    if xs:
        X, Y, Wt = np.concatenate(xs), np.concatenate(ys), np.concatenate(ws)
        table, n = solve(X, Y, Wt, prior, smooth=a.smooth)
        full = upsample(table, n)
    else:
        print('no pairs: statistics prior only')
        full = prior(lattice(65))
    # user controls
    if a.shadow or a.sat != 1.0:
        L, C, h = enc_to_lch(full)
        L = L - a.shadow * 0.01 * (1 - smoothstep(0.0, 0.45, L)) * smoothstep(0.0, 0.08, L) * 4
        full = gamut_compress(lch_to_enc(np.clip(L, 0, 1), C * a.sat, h))
    ident = lattice(65)
    full = np.clip(ident + a.strength * (full - ident), 0, 1)
    write_cube(a.out, full, 65, 'fit_lut ' + os.path.basename(a.out))
    for name, x, y in report:
        before = de_ok(x, y); after = de_ok(apply_cube(x[None], full, 65)[0], y)
        print(f'{name}: patch dE(OKLab x100) mean {before.mean():.2f} -> {after.mean():.2f}, max {before.max():.2f} -> {after.max():.2f}')
    for px, tg, _ in a.eval_checker:
        x = checker_patches(load(px, 1600)); y = checker_patches(load(tg, 1600))
        grey = np.zeros(24, bool); grey[[19, 20, 21, 22]] = True
        y2, _ = normalise_on_grey(x, y, grey)
        before = de_ok(x, y2); after = de_ok(apply_cube(x[None], full, 65)[0], y2)
        print(f'HELD-OUT {px}: patch dE mean {before.mean():.2f} -> {after.mean():.2f}, max {before.max():.2f} -> {after.max():.2f}')
    print('wrote', a.out)


if __name__ == '__main__':
    main()
