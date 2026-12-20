"""Safelight 1.4.7: black-and-white stocks from spektrafilm's experimental branch (commit 28bf883, July 2026), which adds a
single-channel B&W pipeline with real Kodak Double-X 5222 (negative, printed on 2302) and Tri-X 7266 (reversal).
Two-stage SFL4 like bake2.py / bake_slide.py. The film density is one channel; it is written to all three density codes,
and the print table reads their mean, so per-channel grain or filtration between the stages stays neutral grey.
Jobs: film:print:id:<srgb|p3>  (print = 'slide' for a reversal stock: the film itself, scanned).
Run with PYTHONPATH pointing at the experimental checkout's src (not -I)."""
import sys, time, struct, numpy as np
from spektrafilm_lut_creator.bundles import BundleSpec
from spektrafilm_lut_creator import bake
from spektrafilm_lut_creator.color_spaces import encode_cctf
from spektrafilm.runtime.pipeline import SimulationPipeline
LO, HI = -7.0, 6.0
N = int(sys.argv[1]); out = sys.argv[2]; FIN = sys.argv[3]; S_CLIP, MID, BLACK, WHITE = 3.0, 0.50, 0.085, 0.90; jobs = sys.argv[4:]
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
    slide = prt == "slide"
    t0 = time.time()
    spec = BundleSpec(film_profile=film, print_profiles=("kodak_2302",), input_color_space="sRGB", output_color_space=outcs, resolution=N)
    params, _ = bake.bake_params(spec, "kodak_2302")
    if slide: params.workflow.route = "input > film > scan"
    pipe = SimulationPipeline(params)
    def run(img, **kw):
        a = np.asarray(pipe.process(img.reshape(-1, 1, img.shape[-1]).astype(np.float32), **kw), float)
        return a.reshape(img.shape[0], -1)
    def dens(lin):   # one channel, as (n, 1)
        d = run(lin, collect="cmy_film"); return d[:, :1] if d.shape[1] > 1 else d
    def out_of_dens(d1): return run(d1, inject="cmy_film")[:, :3] if True else None
    L = LUMW[outcs]
    k, Ob, Yw, Yb = 1.0, None, None, None
    if not slide and FIN == "scan":
        ramp = 0.18 * 2.0 ** np.linspace(-12, 9, 2101)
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
    d = dens(lin)
    lo = -0.2; hi = float(np.ceil(d.max() * 1.05 * 1e4) / 1e4)
    fcode = np.repeat(np.clip((d - lo) / (hi - lo), 0, 1), 3, 1)
    dg = lo + grid(N).mean(1, keepdims=True) * (hi - lo)
    o = out_of_dens(dg)
    o = np.repeat((o @ L)[:, None], 3, 1)   # neutral by construction
    if slide:
        yw = run(np.full((1, 3), 0.18 * 2.0 ** 6))[0] @ L
        o = o * (WHITE / yw); o = np.clip(o, 0, 1)
    elif FIN == "scan":
        bl = dec_s(BLACK); o = knee((o - Yb) / (Yw - Yb) * (1 - bl) + bl)
    pe = np.clip(encode_cctf(np.clip(o, 0, 1 if (slide or FIN == "scan") else None), outcs), 0, 1)
    with open(f"{out}/{sid}.lut", "wb") as f:
        f.write(b"SFL4" + struct.pack("<iff", N, LO, HI) + struct.pack("<6f", lo, lo, lo, hi, hi, hi))
        f.write(u16(fcode)); f.write(u16(pe))
    ramp = np.repeat((0.18 * 2.0 ** np.arange(-6, 7))[:, None], 3, 1) * k
    rd = dens(ramp)
    ro = out_of_dens(rd) @ L
    if slide: ro = ro * (WHITE / yw)
    elif FIN == "scan": ro = knee((ro - Yb) / (Yw - Yb) * (1 - dec_s(BLACK)) + dec_s(BLACK))
    rr = encode_cctf(np.clip(np.repeat(ro[:, None], 3, 1), 0, 1), outcs)[:, 1]
    print(sid, outcs, FIN, f"k={k:.3f}", "dmax", round(hi, 3), "ramp -6..+6:", np.round(rr * 255).astype(int).tolist(), f"{time.time()-t0:.1f}s", flush=True)
