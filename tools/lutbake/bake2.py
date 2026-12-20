"""Safelight 1.3.11 two-stage bake: film LUT (log scene light -> cmy_film density code) + print LUT (density code -> output RGB).
Same finishes as before: 'print' = spektrafilm print; 'scan' = the 1.3.10 lab-scan mapping (exposure k, neutral black, +S stops white).
Writes SFL4: magic, size, lo, hi, dmin[3], dmax[3], film LUT (uint16), print LUT (uint16)."""
import sys, time, struct, numpy as np
from spektrafilm_lut_creator.bundles import BundleSpec
from spektrafilm_lut_creator.builders import BundleBuilder
from spektrafilm_lut_creator.color_spaces import get as get_cs, encode_cctf
LO, HI = -7.0, 6.0
N = int(sys.argv[1]); out = sys.argv[2]; FIN = sys.argv[3]; S_CLIP, MID, BLACK = 3.0, 0.50, 0.085; jobs = sys.argv[4:]
TOE = 1.0 / (HI - LO); XB = 0.18 * 2.0 ** (LO + 1.0)
def dec_in(code): return np.where(code < TOE, code / TOE * XB, 0.18 * 2.0 ** (LO + code * (HI - LO)))
def dec_s(c): return np.where(c <= 0.04045, c / 12.92, ((c + 0.055) / 1.055) ** 2.4)
LUMW = {"sRGB": np.array([0.2126, 0.7152, 0.0722]), "Display P3": np.array([0.2290, 0.6917, 0.0793])}
def knee(x, t=0.88): return np.where(x > t, t + (1 - t) * np.tanh((x - t) / (1 - t)), x)
def grid(n):
    c = np.linspace(0, 1, n); b, g, r = np.meshgrid(c, c, c, indexing="ij"); return np.stack([r, g, b], -1).reshape(-1, 3)
def u16(a): return (np.clip(a, 0, 1) * 65535 + 0.5).astype("<u2").tobytes()
for job in jobs:
    film, prt, sid, outcs = job.split(":"); outcs = {"p3": "Display P3", "srgb": "sRGB"}[outcs]
    t0 = time.time()
    spec = BundleSpec(film_profile=film, print_profiles=(prt,), input_color_space="sRGB", output_color_space=outcs, resolution=N)
    pipe = BundleBuilder(spec)._make_pipeline(spec, get_cs("sRGB"), get_cs(outcs), prt)
    run = lambda lin, **kw: np.asarray(pipe.process(lin.reshape(-1, 1, 3).astype(np.float32), **kw), float).reshape(-1, 3)
    k, Ob, Yw, Yb = 1.0, None, None, None
    if FIN == "scan":
        L = LUMW[outcs]; ramp = 0.18 * 2.0 ** np.linspace(-12, 9, 2101)
        Yr = run(np.repeat(ramp[:, None], 3, 1)) @ L
        Ob = run(np.zeros((1, 3)))[0]; Yb = Ob @ L
        yfun = lambda s: np.interp(np.log2(s / 0.18), np.linspace(-12, 9, 2101), Yr)
        best = None
        for lk in np.linspace(-2, 1, 601):
            kk = 2.0 ** lk; yw = yfun(0.18 * 2 ** S_CLIP * kk); bl = dec_s(BLACK)
            err = abs((yfun(0.18 * kk) - Yb) / (yw - Yb) * (1 - bl) + bl - dec_s(MID))
            if best is None or err < best[0]: best = (err, kk, yw)
        _, k, Yw = best
    code = grid(N); lin = dec_in(code) * k
    dens = run(lin, collect="cmy_film")
    dmin = np.full(3, -0.2); dmax = np.ceil(dens.max(0) * 1.05 * 1e4) / 1e4
    fcode = np.clip((dens - dmin) / (dmax - dmin), 0, 1)
    dg = dmin + grid(N) * (dmax - dmin)
    o = run(dg, inject="cmy_film")
    if FIN == "scan":
        bl = dec_s(BLACK); o = knee((o - Ob) / (Yw - Yb) * (1 - bl) + bl)
    pe = np.clip(encode_cctf(np.clip(o, 0, 1 if FIN == "scan" else None), outcs), 0, 1)
    with open(f"{out}/{sid}.lut", "wb") as f:
        f.write(b"SFL4" + struct.pack("<iff", N, LO, HI) + struct.pack("<6f", *dmin, *dmax))
        f.write(u16(fcode)); f.write(u16(pe))
    np.savez(f"{out}/{sid}.npz", dmin=dmin, dmax=dmax, k=k)
    print(sid, outcs, FIN, f"k={k:.3f}", "dmax", np.round(dmax, 3), f"{time.time()-t0:.1f}s", flush=True)
