"""Safelight 1.3.10 'Lab scan' finish: the print bake, exposed by k and mapped so paper black -> BLACK (neutral, per channel) and the
light S_CLIP stops over mid-grey -> white (soft knee), mid-grey -> MID. Targets from Tom's own film scans (8 Dec)."""
import sys, time, numpy as np
from spektrafilm_lut_creator.bundles import BundleSpec
from spektrafilm_lut_creator.builders import BundleBuilder
from spektrafilm_lut_creator.color_spaces import get as get_cs, encode_cctf
LO, HI = -7.0, 6.0
N = 33; out = sys.argv[1]; S_CLIP = float(sys.argv[2]); MID = float(sys.argv[3]); BLACK = float(sys.argv[4]); jobs = sys.argv[5:]
TOE = 1.0 / (HI - LO); XB = 0.18 * 2.0 ** (LO + 1.0)
def dec_in(code): return np.where(code < TOE, code / TOE * XB, 0.18 * 2.0 ** (LO + code * (HI - LO)))
def dec_s(c): return np.where(c <= 0.04045, c / 12.92, ((c + 0.055) / 1.055) ** 2.4)
LUMW = {"sRGB": np.array([0.2126, 0.7152, 0.0722]), "Display P3": np.array([0.2290, 0.6917, 0.0793])}
def knee(x, t=0.88):  # soft approach to 1 above t
    return np.where(x > t, t + (1 - t) * np.tanh((x - t) / (1 - t)), x)
def grid(n):
    c = np.linspace(0, 1, n); b, g, r = np.meshgrid(c, c, c, indexing="ij"); return np.stack([r, g, b], -1).reshape(-1, 3)
for job in jobs:
    film, prt, sid, outcs = job.split(":"); outcs = {"p3": "Display P3", "srgb": "sRGB"}[outcs]
    t0 = time.time()
    spec = BundleSpec(film_profile=film, print_profiles=(prt,), input_color_space="sRGB", output_color_space=outcs, resolution=N)
    pipe = BundleBuilder(spec)._make_pipeline(spec, get_cs("sRGB"), get_cs(outcs), prt)
    run = lambda lin: np.asarray(pipe.process(lin.reshape(-1, 1, 3).astype(np.float32)), float).reshape(-1, 3)
    L = LUMW[outcs]
    ramp = 0.18 * 2.0 ** np.linspace(-12, 9, 2101)
    Yr = run(np.repeat(ramp[:, None], 3, 1)) @ L
    Ob = run(np.zeros((1, 3)))[0]; Yb = Ob @ L
    yfun = lambda s: np.interp(np.log2(s / 0.18), np.linspace(-12, 9, 2101), Yr)
    best = None
    for lk in np.linspace(-2, 1, 601):
        k = 2.0 ** lk; Yw = yfun(0.18 * 2 ** S_CLIP * k)
        bl = dec_s(BLACK); m = (yfun(0.18 * k) - Yb) / (Yw - Yb) * (1 - bl) + bl
        err = abs(m - dec_s(MID))
        if best is None or err < best[0]: best = (err, k, Yw)
    _, k, Yw = best
    code = grid(N); lin = dec_in(code) * k
    o = run(lin)
    bl = dec_s(BLACK)
    o2 = knee((o - Ob) / (Yw - Yb) * (1 - bl) + bl)   # per-channel black point, like a scanner's: neutral black
    e = np.clip(encode_cctf(np.clip(o2, 0, 1), outcs), 0, 1)
    with open(f"{out}/{sid}.cube", "w") as f:
        f.write(f"# Safelight 1.3.10 lab-scan finish from spektrafilm 0.3.4 (GPLv3 code, CC BY-SA 4.0 data, see SPEKTRAFILM_LICENSE.txt)\n")
        f.write(f"# Film: {film}  Print: {prt}  Output: {outcs}; exposure x{k:.3f}, black {BLACK}, mid {MID}, white at +{S_CLIP} stops (soft knee)\n")
        f.write(f"# Input: linear sRGB primaries, code = (log2(x/0.18) - ({LO})) / ({HI - LO}) above x = 0.18*2^({LO}+1), linear to 0 below\n")
        f.write(f'TITLE "{sid}"\nLUT_3D_SIZE {N}\n')
        for v in e: f.write("%.6f %.6f %.6f\n" % tuple(v))
    print(sid, outcs, f"k={k:.3f}", f"{time.time()-t0:.1f}s", flush=True)
