"""Safelight 1.4.0: reversal (slide) stocks, two-stage like bake2.py: scene -> cmy_film density, density -> the slide
itself, scanned (spektrafilm io.scan_film, no print). Same output for both finishes (a slide is never printed on RA-4)."""
import sys, time, struct, numpy as np
from spektrafilm_lut_creator.color_spaces import get as get_cs, encode_cctf
from spektrafilm.runtime.params_builder import digest_params, init_params
from spektrafilm.runtime.pipeline import SimulationPipeline
LO, HI = -7.0, 6.0
WHITE = 0.90
N = int(sys.argv[1]); out = sys.argv[2]; jobs = sys.argv[3:]
TOE = 1.0 / (HI - LO); XB = 0.18 * 2.0 ** (LO + 1.0)
def dec_in(code): return np.where(code < TOE, code / TOE * XB, 0.18 * 2.0 ** (LO + code * (HI - LO)))
def grid(n):
    c = np.linspace(0, 1, n); b, g, r = np.meshgrid(c, c, c, indexing="ij"); return np.stack([r, g, b], -1).reshape(-1, 3)
def u16(a): return (np.clip(a, 0, 1) * 65535 + 0.5).astype("<u2").tobytes()
for job in jobs:
    film, sid, outcs = job.split(":"); outcs = {"p3": "Display P3", "srgb": "sRGB"}[outcs]
    t0 = time.time()
    params = init_params(film_profile=film, print_profile="kodak_portra_endura")
    params.debug.lut_mode = True
    params.io.input_color_space = get_cs("sRGB").primaries
    params.io.output_color_space = get_cs(outcs).primaries
    params.io.input_cctf_decoding = False; params.io.output_cctf_encoding = False
    params.io.scan_film = True
    params = digest_params(params)
    pipe = SimulationPipeline(params)
    run = lambda lin, **kw: np.asarray(pipe.process(lin.reshape(-1, 1, 3).astype(np.float32), **kw), float).reshape(-1, 3)
    code = grid(N); lin = dec_in(code)
    dens = run(lin, collect="cmy_film")
    dmin = np.full(3, -0.2); dmax = np.ceil(dens.max(0) * 1.05 * 1e4) / 1e4
    fcode = np.clip((dens - dmin) / (dmax - dmin), 0, 1)
    dg = dmin + grid(N) * (dmax - dmin)
    o = run(dg, inject="cmy_film")
    # The scanner sets its white on the clear slide (as a lab scans a transparency): the slide's brightest neutral → WHITE.
    L = {"sRGB": np.array([0.2126, 0.7152, 0.0722]), "Display P3": np.array([0.2290, 0.6917, 0.0793])}[outcs]
    yw = run(np.full((1, 3), 0.18 * 2.0 ** 6))[0] @ L
    o = o * (WHITE / yw)
    pe = np.clip(encode_cctf(np.clip(o, 0, 1), outcs), 0, 1)
    ramp = np.repeat((0.18 * 2.0 ** np.arange(-6, 7))[:, None], 3, 1)
    rr = encode_cctf(np.clip(run(ramp) * (WHITE / yw), 0, 1), outcs)
    with open(f"{out}/{sid}.lut", "wb") as f:
        f.write(b"SFL4" + struct.pack("<iff", N, LO, HI) + struct.pack("<6f", *dmin, *dmax))
        f.write(u16(fcode)); f.write(u16(pe))
    print(sid, outcs, "dmax", np.round(dmax, 3), "ramp -6..+6:", np.round(rr[:, 1] * 255).astype(int).tolist(), f"{time.time()-t0:.1f}s", flush=True)
