#!/usr/bin/env python3
"""
Safelight film check (1.3.9). Needs numpy and Pillow.

  compare  — renders test charts through film LUTs side by side and prints a grey-ramp table:
             python3 filmcheck.py compare OUT.png STOCK[,STOCK…] NAME=DIR [NAME=DIR …]
             DIR is either a 1.3.8-style folder of sRGB-input .cube files (luts/) or a 1.3.9 folder of .lut files
             (app/src/main/assets/film/<finish>/srgb). Rows per stock: grey ramp −7…+6 stops, a ColorChecker at
             0 EV and +2 EV, and a lamp that the phone clipped (how its edge rolls off).
  scans    — measures real film scans, to set targets for the looks:
             python3 filmcheck.py scans FILE [FILE …]
             black point (0.5 %), white point (99.5 %), median luminance, median chroma, grain RMS in flat areas.
"""
import sys, os, struct, numpy as np
from PIL import Image

LO, HI = -7.0, 6.0
TOE_LIN = 0.18 * 2 ** (LO + 1)
HL_T, HL_WHITE, HL_DESAT = 0.6, 2.0, 0.85
CC = [[0.1737, 0.0788, 0.0529], [0.5598, 0.2774, 0.2109], [0.1042, 0.1889, 0.3289], [0.1057, 0.1508, 0.0508], [0.2274, 0.2124, 0.4264],
      [0.1153, 0.5074, 0.4111], [0.7459, 0.2021, 0.0299], [0.0587, 0.1012, 0.3877], [0.5601, 0.0802, 0.1146], [0.1092, 0.042, 0.1381],
      [0.3328, 0.4974, 0.0426], [0.771, 0.3579, 0.0204], [0.021, 0.0475, 0.2841], [0.0461, 0.292, 0.0615], [0.4462, 0.0364, 0.0406],
      [0.8417, 0.5744, 0.0047], [0.5223, 0.0778, 0.2893], [0.0, 0.2337, 0.3772], [0.8795, 0.885, 0.8342], [0.5845, 0.5922, 0.5845],
      [0.3577, 0.3671, 0.3653], [0.1901, 0.1909, 0.1898], [0.0859, 0.0887, 0.0898], [0.0314, 0.0315, 0.0323]]  # linear sRGB, D65

def enc(l): l = np.clip(l, 0, 1); return np.where(l <= 0.0031308, l * 12.92, 1.055 * l ** (1 / 2.4) - 0.055)
def dec(c): c = np.asarray(c, float); return np.where(c <= 0.04045, c / 12.92, ((c + 0.055) / 1.055) ** 2.4)
def enc_in(l):  # Lut.encodeIn
    l = np.asarray(l, float)
    lg = np.clip((np.log2(np.maximum(l, TOE_LIN) / 0.18) - LO) / (HI - LO), 0, 1)
    return np.where(l < TOE_LIN, np.maximum(l, 0) / TOE_LIN / (HI - LO), lg)

def highlights(x):  # Developer.highlights, x (..., 3) linear phone light
    m = x.max(-1, keepdims=True)
    t = np.clip((m - HL_DESAT) / (1 - HL_DESAT), 0, 1); w = t * t * (3 - 2 * t); k = w * w
    a = (HL_WHITE - 1) / (1 - HL_T) ** 2; d = np.maximum(m - HL_T, 0)
    s = (m + a * d * d) / np.maximum(m, 1e-9)
    y = (x + (m - x) * k) * s
    return np.where(m > HL_T, y, x)

class Film:
    def __init__(self, path):
        if path.endswith('.lut'):
            b = open(path, 'rb').read(); n, lo, hi = struct.unpack('<iff', b[4:16])
            self.t = (np.frombuffer(b[16:], '<u2').astype(float) / 65535).reshape(n, n, n, 3); self.log = True
        else:
            rows = [l.split() for l in open(path) if l[:1] in '0123456789' and len(l.split()) == 3]
            a = np.array(rows, float); n = round(len(a) ** (1 / 3)); self.t = a.reshape(n, n, n, 3); self.log = False
        self.n = n
    def sample(self, c):  # trilinear like the GPU; c (..., 3) in [0,1]; table [b][g][r]
        sh = c.shape; c = c.reshape(-1, 3); n = self.n
        f = np.clip(c, 0, 1) * (n - 1); i = np.minimum(f.astype(int), n - 2); t = f - i; out = np.zeros(c.shape)
        for db in (0, 1):
            for dg in (0, 1):
                for dr in (0, 1):
                    w = (t[:, 0] if dr else 1 - t[:, 0]) * (t[:, 1] if dg else 1 - t[:, 1]) * (t[:, 2] if db else 1 - t[:, 2])
                    out += w[:, None] * self.t[i[:, 2] + db, i[:, 1] + dg, i[:, 0] + dr]
        return out.reshape(sh)
    def scene(self, lin):  # scene light (film frame, mid-grey 0.18) → display code
        return self.sample(enc_in(lin) if self.log else enc(lin / 2.88))
    def phone(self, lin):  # phone light clipped at 1.0 (preview / JPEG path), 1.3.9 extends it for film stocks
        lin = np.clip(lin, 0, 1)
        return self.scene(highlights(lin)) if self.log else self.scene(lin)

def find(d, stock):
    for ext in ('.lut', '.cube'):
        p = os.path.join(d, stock + ext)
        if os.path.exists(p): return p
    raise FileNotFoundError(f'{stock} in {d}')

def chart(film, w=780):
    rows = []
    st = np.linspace(-7, 6, w); g = 0.18 * 2 ** st
    rows.append(np.repeat(film.scene(np.repeat(g[:, None], 3, 1))[None], 40, 0))
    cw = w // 24
    for ev in (0, 2):
        cc = np.array(CC) * 2 ** ev
        row = np.repeat(np.repeat(film.scene(cc)[None], cw, 1).reshape(1, -1, 3), 40, 0)
        rows.append(np.pad(row, ((0, 0), (0, w - row.shape[1]), (0, 0)), mode='edge'))
    # A warm lamp: scene light rising to +6 stops at its centre; the phone clipped it at 1.0.
    x = np.linspace(-1, 1, w)[None, :]; y = np.linspace(-1, 1, 60)[:, None] * 0.25
    r = np.sqrt(x ** 2 + y ** 2); lum = 0.18 * 2 ** (6 - 9 * np.clip(r, 0, 1))
    lamp = lum[..., None] * np.array([1.0, 0.75, 0.45])
    rows.append(film.phone(lamp))
    return np.concatenate([np.pad(r, ((0, 4), (0, 0), (0, 0)), constant_values=0.12) for r in rows], 0)

def compare(out, stocks, sets):
    tiles = []
    print('Grey ramp, sRGB code of G (0–255) per stop over mid-grey')
    stops = [-6, -4, -3, -2, -1, 0, 1, 2, 3, 4, 6]
    print('%-26s' % 'stock / set' + ''.join('%6s' % f'{s:+d}' for s in stops))
    for s in stocks:
        col = []
        for name, d in sets:
            f = Film(find(d, s))
            g = f.scene(np.repeat((0.18 * 2.0 ** np.array(stops))[:, None], 3, 1))
            print('%-26s' % f'{s} / {name}' + ''.join('%6d' % round(v * 255) for v in g[:, 1]))
            col.append(chart(f))
        tiles.append(np.concatenate(col, 0))
        tiles.append(np.full((tiles[-1].shape[0], 12, 3), 1.0))
    img = np.concatenate(tiles[:-1], 1)
    Image.fromarray((np.clip(img, 0, 1) * 255 + 0.5).astype(np.uint8)).save(out)
    print('wrote', out, '— columns:', ', '.join(stocks), '— rows per column:', ', '.join(n for n, _ in sets))

def scans(files):
    print('%-40s %7s %7s %7s %7s %8s' % ('file', 'black', 'white', 'median', 'chroma', 'grainRMS'))
    for p in files:
        im = Image.open(p).convert('RGB'); im.thumbnail((3000, 3000))
        a = np.asarray(im, float) / 255; l = dec(a); y = l @ [0.2126, 0.7152, 0.0722]
        ye = enc(y)
        chroma = np.median(a.max(-1) - a.min(-1))
        # grain: high-pass std of the encoded luma, in the flattest 10 % of 16×16 blocks
        h, w = ye.shape; b = 16; ye2 = ye[:h // b * b, :w // b * b]
        blocks = ye2.reshape(h // b, b, w // b, b).transpose(0, 2, 1, 3).reshape(-1, b, b)
        hp = blocks - blocks.mean((1, 2), keepdims=True)
        sd = hp.std((1, 2)); grad = np.abs(np.diff(blocks.mean(2), axis=1)).mean(1)
        sel = np.argsort(grad)[: max(1, len(grad) // 10)]
        print('%-40s %7.3f %7.3f %7.3f %7.3f %8.4f' % (os.path.basename(p)[:40], np.percentile(ye, 0.5), np.percentile(ye, 99.5),
              np.median(ye), chroma, np.median(sd[sel])))

if __name__ == '__main__':
    if len(sys.argv) > 3 and sys.argv[1] == 'compare':
        compare(sys.argv[2], sys.argv[3].split(','), [a.split('=', 1) for a in sys.argv[4:]])
    elif len(sys.argv) > 2 and sys.argv[1] == 'scans':
        scans(sys.argv[2:])
    else:
        print(__doc__)
