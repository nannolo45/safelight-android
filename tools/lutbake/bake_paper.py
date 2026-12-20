"""Safelight 1.5.117: other print papers for the colour negatives (Tom: "add all 7 papers").

The negative stage (scene light -> density code, and the scan finish's exposure k) stays the stock's own, from its
default-paper SFL4 file in the app's assets, so the negative is the same film whatever it is printed on. Only the
print table (density code -> output) is baked again with another paper, like printing one negative on several
papers. The scan finish places that paper's black and +S stops white as bake2.py does, at the same k.

    python -I bake_paper.py N ASSETS_FILM OUTDIR finish cs job...
    job = spektrafilm_film:default_paper:alt_paper:stock_id:paper_id

Writes OUTDIR/<stock_id>.lut as SFP1: magic, size, print table (uint16, density code -> output, red index fastest).
"""
import sys, time, struct, numpy as np
from spektrafilm_lut_creator.bundles import BundleSpec
from spektrafilm_lut_creator.builders import BundleBuilder
from spektrafilm_lut_creator.color_spaces import get as get_cs, encode_cctf
N = int(sys.argv[1]); assets = sys.argv[2]; out = sys.argv[3]; FIN = sys.argv[4]; CS = sys.argv[5]; jobs = sys.argv[6:]
S_CLIP, MID, BLACK = 3.0, 0.50, 0.085
outcs = {"p3": "Display P3", "srgb": "sRGB"}[CS]
def dec_s(c): return np.where(c <= 0.04045, c / 12.92, ((c + 0.055) / 1.055) ** 2.4)
LUMW = {"sRGB": np.array([0.2126, 0.7152, 0.0722]), "Display P3": np.array([0.2290, 0.6917, 0.0793])}
def knee(x, t=0.88): return np.where(x > t, t + (1 - t) * np.tanh((x - t) / (1 - t)), x)
def grid(n):
    c = np.linspace(0, 1, n); b, g, r = np.meshgrid(c, c, c, indexing="ij"); return np.stack([r, g, b], -1).reshape(-1, 3)
def u16(a): return (np.clip(a, 0, 1) * 65535 + 0.5).astype("<u2").tobytes()
def pipe_for(film, prt):
    spec = BundleSpec(film_profile=film, print_profiles=(prt,), input_color_space="sRGB", output_color_space=outcs, resolution=N)
    p = BundleBuilder(spec)._make_pipeline(spec, get_cs("sRGB"), get_cs(outcs), prt)
    return lambda lin, **kw: np.asarray(p.process(lin.reshape(-1, 1, 3).astype(np.float32), **kw), float).reshape(-1, 3)
def scan_k(run):
    L = LUMW[outcs]; ramp = 0.18 * 2.0 ** np.linspace(-12, 9, 2101)
    Yr = run(np.repeat(ramp[:, None], 3, 1)) @ L
    Ob = run(np.zeros((1, 3)))[0]; Yb = Ob @ L
    yfun = lambda s: np.interp(np.log2(s / 0.18), np.linspace(-12, 9, 2101), Yr)
    best = None
    for lk in np.linspace(-2, 1, 601):
        kk = 2.0 ** lk; yw = yfun(0.18 * 2 ** S_CLIP * kk); bl = dec_s(BLACK)
        err = abs((yfun(0.18 * kk) - Yb) / (yw - Yb) * (1 - bl) + bl - dec_s(MID))
        if best is None or err < best[0]: best = (err, kk, yw)
    return best[1], yfun, Ob, Yb
for job in jobs:
    film, dflt, prt, sid, pid = job.split(":")
    t0 = time.time()
    with open(f"{assets}/{FIN}/{CS}/{sid}.lut", "rb") as f: head = f.read(4 + 12 + 24)
    assert head[:4] == b"SFL4"
    dmin = np.array(struct.unpack("<3f", head[16:28])); dmax = np.array(struct.unpack("<3f", head[28:40]))
    run = pipe_for(film, prt)
    dg = dmin + grid(N) * (dmax - dmin)
    o = run(dg, inject="cmy_film")
    if FIN == "scan":
        k0, _, _, _ = scan_k(pipe_for(film, dflt))      # the negative's own exposure (its default-paper bake)
        _, yfun, Ob, Yb = scan_k(run)
        Yw = yfun(0.18 * 2 ** S_CLIP * k0)
        bl = dec_s(BLACK); o = knee((o - Ob) / (Yw - Yb) * (1 - bl) + bl)
    pe = np.clip(encode_cctf(np.clip(o, 0, 1 if FIN == "scan" else None), outcs), 0, 1)
    with open(f"{out}/{sid}.lut", "wb") as f:
        f.write(b"SFP1" + struct.pack("<i", N)); f.write(u16(pe))
    print(pid, sid, CS, FIN, f"{time.time()-t0:.1f}s", flush=True)
