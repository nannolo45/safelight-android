"""Bake Safelight log-input film LUTs from spektrafilm (run with /tmp/sfenv python -I)."""
import sys, time, numpy as np
from spektrafilm_lut_creator.bundles import BundleSpec
from spektrafilm_lut_creator.builders import BundleBuilder
from spektrafilm_lut_creator.color_spaces import get as get_cs, encode_cctf

LO, HI = float(sys.argv[1]), float(sys.argv[2])   # stops vs 0.18
N = int(sys.argv[3]); out = sys.argv[4]; SCAN = sys.argv[5] == "scan"; jobs = sys.argv[6:]  # film:print:id:outspace

def grid(n):
    c = np.linspace(0, 1, n)
    b, g, r = np.meshgrid(c, c, c, indexing="ij")   # red fastest
    return np.stack([r, g, b], -1).reshape(-1, 3)

TOE = 1.0 / (HI - LO)            # code of the toe's top: LO + 1 stop
XB = 0.18 * 2.0 ** (LO + 1.0)    # linear light there
def dec(code): return np.where(code < TOE, code / TOE * XB, 0.18 * 2.0 ** (LO + code * (HI - LO)))

for job in jobs:
    film, prt, sid, outcs = job.split(":")
    outcs = {"p3": "Display P3", "srgb": "sRGB"}.get(outcs, outcs)
    t = time.time()
    spec = BundleSpec(film_profile=film, print_profiles=(prt,), input_color_space="sRGB", output_color_space=outcs, resolution=N)
    bb = BundleBuilder(spec)
    if SCAN:
        from spektrafilm.runtime.params_builder import digest_params, init_params
        from spektrafilm.runtime.pipeline import SimulationPipeline
        params = init_params(film_profile=film, print_profile=prt)
        params.debug.lut_mode = True
        params.io.input_color_space = get_cs("sRGB").primaries
        params.io.output_color_space = get_cs(outcs).primaries
        params.io.input_cctf_decoding = False
        params.io.output_cctf_encoding = False
        params.io.input_gamut_compress = spec.input_gamut_compress
        params.io.output_gamut_compress = spec.output_gamut_compress
        params = digest_params(params)
        params.scanner.white_correction = True
        params.scanner.black_correction = True
        pipe = SimulationPipeline(params)
    else:
        pipe = bb._make_pipeline(spec, get_cs("sRGB"), get_cs(outcs), prt)
    code = grid(N)
    lin = dec(code)
    img = lin.reshape(N * N, N, 3).astype(np.float32)
    o = np.asarray(pipe.process(img), dtype=float).reshape(-1, 3)
    e = np.clip(encode_cctf(np.clip(o, 0, None), outcs), 0, 1)
    with open(f"{out}/{sid}.cube", "w") as f:
        f.write(f"# Safelight log-input bake from spektrafilm (GPLv3 code, CC BY-SA 4.0 data, see SPEKTRAFILM_LICENSE.txt)\n")
        f.write(f"# Finish: {'scan (paper black/white corrected)' if SCAN else 'print'}\n")
        f.write(f"# Film: {film}  Print: {prt}  Output: {outcs}\n")
        f.write(f"# Input: linear sRGB primaries, code = (log2(x/0.18) - ({LO})) / ({HI - LO}) above x = 0.18*2^({LO}+1), linear to 0 below\n")
        f.write(f'TITLE "{sid}"\nLUT_3D_SIZE {N}\n')
        for v in e: f.write("%.6f %.6f %.6f\n" % tuple(v))
    print(sid, outcs, f"{time.time()-t:.1f}s", flush=True)
