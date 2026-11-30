#!/usr/bin/env python3
"""Check Photo Signatures output files: Ultra HDR structure and metadata, HDR headroom, EXIF kept.

    python3 tools/photo-signatures/verify_uhdr.py ORIGINAL.jpg GRADED.jpg [GRADED2.jpg ...]

Prints, per file: size, gainmap present (MPF + hdrgm XMP), GainMapMin/Max (log2), HDRCapacityMax,
the measured peak boost of the reconstructed HDR rendition (stops above SDR white), and which
EXIF tags differ from the original (Make, Model, Orientation, DateTimeOriginal, GPS, exposure...).
"""
import io, re, struct, subprocess, sys
import numpy as np
from PIL import Image

KEYS = ['Exif.Image.Make', 'Exif.Image.Model', 'Exif.Image.Orientation', 'Exif.Photo.DateTimeOriginal',
        'Exif.Photo.SubSecTimeOriginal', 'Exif.Photo.ExposureTime', 'Exif.Photo.FNumber', 'Exif.Photo.ISOSpeedRatings',
        'Exif.Photo.FocalLength', 'Exif.Photo.FocalLengthIn35mmFilm', 'Exif.Photo.DigitalZoomRatio',
        'Exif.GPSInfo.GPSLatitude', 'Exif.GPSInfo.GPSLongitude', 'Exif.GPSInfo.GPSAltitude', 'Exif.Image.Software',
        'Exif.Photo.LensModel']


def segments(d, off=0):
    i = off + 2
    out = []
    while i + 4 <= len(d) and d[i] == 0xFF:
        m = d[i + 1]
        if m in (0xDA, 0xD9):
            break
        L = struct.unpack('>H', d[i + 2:i + 4])[0]
        out.append((m, i, i + 2 + L))
        i += 2 + L
    return out


def gainmap(d):
    for m, a, b in segments(d):
        if m == 0xE2 and d[a + 4:a + 8] == b'MPF\x00':
            t = a + 8
            le = d[t:t + 2] == b'II'
            e = '<' if le else '>'
            ifd = t + struct.unpack(e + 'I', d[t + 4:t + 8])[0]
            n = struct.unpack(e + 'H', d[ifd:ifd + 2])[0]
            for k in range(n):
                en = ifd + 2 + 12 * k
                tag = struct.unpack(e + 'H', d[en:en + 2])[0]
                if tag == 0xB002:
                    cnt = struct.unpack(e + 'I', d[en + 4:en + 8])[0] // 16
                    ent = t + struct.unpack(e + 'I', d[en + 8:en + 12])[0]
                    if cnt < 2:
                        return None
                    size, off = struct.unpack(e + 'II', d[ent + 16 + 4:ent + 16 + 12])
                    return d[t + off:t + off + size]
    return None


def hdrgm(xmp_bytes):
    x = xmp_bytes.decode('latin1')
    def get(k):
        m = re.search(r'hdrgm:%s="([^"]+)"' % k, x)
        if m:
            return [float(m.group(1))] * 3
        m = re.search(r'<hdrgm:%s>\s*<rdf:Seq>(.*?)</rdf:Seq>' % k, x, re.S)
        return [float(v) for v in re.findall(r'<rdf:li>([^<]+)</rdf:li>', m.group(1))] if m else None
    return {k: get(k) for k in ['GainMapMin', 'GainMapMax', 'Gamma', 'OffsetSDR', 'OffsetHDR', 'HDRCapacityMin', 'HDRCapacityMax']}


def eotf(v):
    return np.where(v <= 0.04045, v / 12.92, ((v + 0.055) / 1.055) ** 2.4)


def exif(path):
    out = subprocess.run(['exiv2', '-pa', path], capture_output=True, text=True).stdout
    return {l.split()[0]: ' '.join(l.split()[3:]) for l in out.splitlines() if l.split() and l.split()[0] in KEYS}


def report(path, ref_exif=None):
    d = open(path, 'rb').read()
    g = gainmap(d)
    base = Image.open(io.BytesIO(d))
    line = f'{path.split("/")[-1]}: {base.size[0]}x{base.size[1]} {len(d)//1024} KB'
    if g is None:
        print(line + ' | no gainmap (SDR)')
    else:
        md = hdrgm(g)
        gm = np.asarray(Image.open(io.BytesIO(g)).convert('L' if Image.open(io.BytesIO(g)).mode == 'L' else 'RGB')).astype(np.float64) / 255
        lo, hi, gam = md['GainMapMin'][0], md['GainMapMax'][0], (md['Gamma'] or [1.0])[0]
        boost = lo + (hi - lo) * gm ** (1 / gam)  # log2
        print(line + f' | Ultra HDR: gainmap {Image.open(io.BytesIO(g)).size} min={lo:.2f} max={hi:.2f} cap={(md["HDRCapacityMax"] or [None])[0]} '
              f'| peak boost {boost.max():.2f} stops, 99.9th pct {np.percentile(boost, 99.9):.2f}')
    if ref_exif is not None:
        e = exif(path)
        diff = [k for k in KEYS if k in ref_exif and ref_exif.get(k) != e.get(k)]
        print('   EXIF kept' if not diff else '   EXIF differs: ' + ', '.join(f'{k}: {ref_exif.get(k)} -> {e.get(k)}' for k in diff))


if __name__ == '__main__':
    orig = sys.argv[1]
    ref = exif(orig)
    report(orig)
    for p in sys.argv[2:]:
        report(p, ref)
