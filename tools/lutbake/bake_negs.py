"""Safelight 1.5.189: films from the Negs app's profile set (github.com/noahhaasis/negs, data/profiles; CC BY-SA 4.0),
each baked from its own data instead of being imitated on another stock.

Run on spektrafilm's experimental branch (commit 28bf883, the format those profiles are written in) with the profiles,
filters/neutral_print_filters.json and presets/couplers.toml from the Negs repository copied over its data folder:

    PYTHONPATH=<spektrafilm experimental>/src python bake_negs.py OUTDIR <scan|print> <srgb|p3> job...
    job = kind:film:paper:id[:minutes]     kind = neg | slide | bw   (paper '-' for a slide)

Same tables, targets and finishes as bake2.py (negatives), bake_slide.py (slides) and bake_bw.py (black and white): SFL4,
33 points. 'minutes' picks the development time of a film whose profile holds several. For negatives the print tables on
the other papers (bake_paper.py's SFP1, 25 points) are written too, to OUTDIR/paper/<paper id>/<id>.lut.
"""
import sys, os, dataclasses, time, struct, numpy as np
from spektrafilm_lut_creator.bundles import BundleSpec
from spektrafilm_lut_creator import bake
from spektrafilm_lut_creator.color_spaces import encode_cctf
from spektrafilm.runtime.pipeline import SimulationPipeline
LO, HI = -7.0, 6.0
N, NP = 33, 25
out, FIN, CS = sys.argv[1:4]; jobs = sys.argv[4:]
OUTCS = {"p3": "Display P3", "srgb": "sRGB"}[CS]
L = {"srgb": np.array([0.2126, 0.7152, 0.0722]), "p3": np.array([0.2290, 0.6917, 0.0793])}[CS]
S_CLIP, MID, BLACK, WHITE = 3.0, 0.50, 0.085, 0.90
TOE = 1.0 / (HI - LO); XB = 0.18 * 2.0 ** (LO + 1.0)
PAPERS = dict(portraendura="kodak_portra_endura", supra="kodak_supra_endura", ultra="kodak_ultra_endura", premier="kodak_endura_premier",
              edge="kodak_ektacolor_edge", crystal="fujifilm_crystal_archive_typeii", p2383="kodak_2383", p2393="kodak_2393")
def dec_in(c): return np.where(c < TOE, c / TOE * XB, 0.18 * 2.0 ** (LO + c * (HI - LO)))
def dec_s(c): return np.where(c <= 0.04045, c / 12.92, ((c + 0.055) / 1.055) ** 2.4)
def knee(x, t=0.88): return np.where(x > t, t + (1 - t) * np.tanh((x - t) / (1 - t)), x)
def grid(n):
    c = np.linspace(0, 1, n); b, g, r = np.meshgrid(c, c, c, indexing="ij"); return np.stack([r, g, b], -1).reshape(-1, 3)
def u16(a): return (np.clip(a, 0, 1) * 65535 + 0.5).astype("<u2").tobytes()
def enc(o, hi): return np.clip(encode_cctf(np.clip(o, 0, hi), OUTCS), 0, 1)
# Colour couplers as on spektrafilm main (3bb2c2d), which every shipped colour stock is baked with. The experimental branch's
# own presets are about 1.5x stronger (all its films come out more saturated, shadows above all), so the new films would not
# match the others.
COUPLERS = {
    "neg": dict(gamma_samelayer_rgb=(0.336, 0.319, 0.273), gamma_interlayer_r_to_gb=(0.353, 0.302), gamma_interlayer_g_to_rb=(0.154, 0.353), gamma_interlayer_b_to_rg=(0.168, 0.226)),
    "slide": dict(gamma_samelayer_rgb=(0.12, 0.08, 0.06), gamma_interlayer_r_to_gb=(0.12, 0.06), gamma_interlayer_g_to_rb=(0.08, 0.06), gamma_interlayer_b_to_rg=(0.06, 0.06)),
}
def pipe(film, prt, kind, minutes):
    spec = BundleSpec(film_profile=film, print_profiles=(prt,), input_color_space="sRGB", output_color_space=OUTCS, resolution=N)
    params, _ = bake.bake_params(spec, prt)
    if kind == "slide": params.workflow.route = "input > film > scan"
    if minutes: params.film_render.chemistry = dataclasses.replace(params.film_render.chemistry, development_time=minutes)
    for key, v in COUPLERS.get(kind, {}).items(): setattr(params.film_render.dir_couplers, key, v)
    p = SimulationPipeline(params)
    def run(img, **kw):
        a = np.asarray(p.process(img.reshape(-1, 1, img.shape[-1]).astype(np.float32), **kw), float)
        return a.reshape(img.shape[0], -1)
    return run
def curve(run):
    """Print luminance against exposure, and what the unexposed frame prints as."""
    ev = np.linspace(-12, 9, 2101)
    y = run(np.repeat(0.18 * 2.0 ** ev[:, None], 3, 1))[:, :3] @ L
    o0 = run(np.zeros((1, 3)))[0][:3]
    return (lambda s: np.interp(np.log2(s / 0.18), ev, y)), o0, o0 @ L
def scan_k(yfun, Yb):
    bl = dec_s(BLACK); ks = 2.0 ** np.linspace(-2, 1, 601)
    e = [abs((yfun(0.18 * k) - Yb) / (yfun(0.18 * 2 ** S_CLIP * k) - Yb) * (1 - bl) + bl - dec_s(MID)) for k in ks]
    return ks[int(np.argmin(e))]
def scanned(o, Ob, Yb, Yw): bl = dec_s(BLACK); return knee((o - Ob) / (Yw - Yb) * (1 - bl) + bl)
for job in jobs:
    kind, film, prt, sid, *rest = job.split(":"); minutes = float(rest[0]) if rest else None
    t0 = time.time(); bw = kind == "bw"; slide = kind == "slide"
    run = pipe(film, "kodak_portra_endura" if slide else prt, kind, minutes)
    k = 1.0
    if not slide and FIN == "scan":
        yfun, Ob, Yb = curve(run); k = scan_k(yfun, Yb); Yw = yfun(0.18 * 2 ** S_CLIP * k)
    def dens(lin): d = run(lin, collect="cmy_film"); return d[:, :1] if bw else d
    d = dens(dec_in(grid(N)) * k)
    dmin = np.full(3, -0.2); dmax = np.broadcast_to(np.ceil(d.max(0) * 1.05 * 1e4) / 1e4, 3)
    fcode = np.broadcast_to(np.clip((d - dmin[:d.shape[1]]) / (dmax - dmin)[:d.shape[1]], 0, 1), (N ** 3, 3))
    def finish(o, hi_print=None):
        if bw: o = np.repeat((o @ L)[:, None], 3, 1)      # neutral by construction
        if slide: return enc(o * (WHITE / Ys), 1)
        return enc(scanned(o, Yb if bw else Ob, Yb, Yw), 1) if FIN == "scan" else enc(o, None)
    if slide: Ys = run(np.full((1, 3), 0.18 * 2.0 ** 6))[0][:3] @ L
    def codes(n):
        g = grid(n)
        return dmin[:1] + g.mean(1, keepdims=True) * (dmax - dmin)[:1] if bw else dmin + g * (dmax - dmin)
    pe = finish(run(codes(N), inject="cmy_film")[:, :3])
    os.makedirs(out, exist_ok=True)
    with open(f"{out}/{sid}.lut", "wb") as f:
        f.write(b"SFL4" + struct.pack("<iff", N, LO, HI) + struct.pack("<6f", *dmin, *dmax)); f.write(u16(fcode)); f.write(u16(pe))
    ramp = np.repeat((0.18 * 2.0 ** np.arange(-6, 7))[:, None], 3, 1) * k
    rr = finish(run(dens(ramp), inject="cmy_film")[:, :3])
    print(sid, CS, FIN, f"k={k:.3f}", "dmax", np.round(dmax, 2), "R", (rr[:, 0] * 255).round().astype(int).tolist(), "G", (rr[:, 1] * 255).round().astype(int).tolist(), "B", (rr[:, 2] * 255).round().astype(int).tolist(), f"{time.time()-t0:.0f}s", flush=True)
    if kind != "neg": continue
    for pid, prof in PAPERS.items():
        if prof == prt: continue
        r2 = pipe(film, prof, kind, minutes)
        o = r2(codes(NP), inject="cmy_film")
        if FIN == "scan":
            y2, Ob2, Yb2 = curve(r2); o = scanned(o, Ob2, Yb2, y2(0.18 * 2 ** S_CLIP * k)); p = enc(o, 1)
        else: p = enc(o, None)
        os.makedirs(f"{out}/paper/{pid}", exist_ok=True)
        with open(f"{out}/paper/{pid}/{sid}.lut", "wb") as f: f.write(b"SFP1" + struct.pack("<i", NP)); f.write(u16(p))
    print("  papers", f"{time.time()-t0:.0f}s", flush=True)
