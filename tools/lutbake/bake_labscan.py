"""Safelight 1.5.190: lab scanner looks (Frontier and Noritsu style) for the colour negatives.

A minilab scanner doesn't print the negative on paper: it reads the film's density through three narrow bands, balances
them on grey and applies its own tone curve and colour. This does the same from the density codes of the shipped stock
files, and writes the result as another print table (SFP1, 25 points), so the app uses it exactly like another paper.

    python -I bake_labscan.py ASSETS_FILM PROFILES_DIR[,PROFILES_DIR...]      # writes ASSETS_FILM/<finish>/<cs>/paper/<scanner>/<id>.lut

1. density code -> dye densities -> spectral density with the stock's own dyes and base (spektrafilm profile, CC BY-SA 4.0)
   -> density above base in three bands (Gaussian, 460 / 550 / 650 nm)
2. grey balance: red and blue density are mapped onto the green one along the stock's own grey scale, so greys stay grey
3. density -> exposure above mid-grey with the film's mid-tone slope; toe and shoulder of the film stay in the picture
4. the scanner's tone curve per channel, tints in the shadows and highlights, saturation and hue leanings (Oklab)

The two characters are tuned by us from how film labs describe the machines (not from any maker's or other program's
tables). Frontier SP-3000: contrasty, deep blacks that lean blue-cyan, golden skin, bluer greens, vivid, highlights held.
Noritsu HS-1800: flatter, open neutral shadows, warm mid-tones, peach-pink skin, softer colour, gentle roll-off.
"""
import sys, os, json, struct, numpy as np

NP = 25
FILMS = dict(portra160="kodak_portra_160", portra400="kodak_portra_400", portra800="kodak_portra_800", portra800p1="kodak_portra_800_push1",
             portra800p2="kodak_portra_800_push2", ektar100="kodak_ektar_100", gold200="kodak_gold_200", ultramax400="kodak_ultramax_400",
             c200="fujifilm_c200", pro400h="fujifilm_pro_400h", xtra400="fujifilm_xtra_400", vision50d="kodak_vision3_50d",
             vision250d="kodak_vision3_250d", vision200t="kodak_vision3_200t", vision500t="kodak_vision3_500t", verita200d="kodak_verita_200d",
             pro160s="fujifilm_pro_160s", superia1600="fujifilm_superia_1600", portra400vc="kodak_portra_400vc")
X = np.array([-8, -6, -5, -4, -3, -2, -1, 0, 1, 2, 3, 4, 5, 8], float)
SCANNERS = {
    # curve: output code (0-255) at X stops; shadow / high: RGB tint in codes; hue: (centre °, width °, turn °, chroma) in Oklab
    "frontier": dict(curve=[7, 8, 10, 14, 23, 41, 77, 128, 184, 224, 243, 250, 253, 255], shadow=(-5, 0, 5), high=(2, 0, -4), sat=1.03,
                     hue=[(45, 24, 9, 1.05), (135, 26, 7, 1.0), (250, 40, 0, 1.05)]),
    "noritsu": dict(curve=[14, 17, 22, 31, 46, 67, 96, 130, 169, 205, 231, 246, 252, 255], shadow=(1, 0, -1), high=(3, 0, -3), sat=0.98,
                    hue=[(45, 24, -2, 1.05), (135, 26, -3, 0.97), (250, 40, 0, 0.97)]),
}
# The scanner's colour correction: rows R, G, B out, on the exposures (stops), each row sums to 1 so greys don't move. Three clean
# bands see the dyes far purer than paper does. Fitted (least squares, Oklab, 54 ColorChecker patches at -1 / 0 / +0.7 stops, 19 stocks) so
# that colours come out on average as on each stock's own paper; the leanings above come on top.
CORR = np.array([[0.913, 0.116, -0.029], [0.158, 0.702, 0.140], [0.129, 0.164, 0.707]])
M1 = np.array([[0.4122214708, 0.5363325363, 0.0514459929], [0.2119034982, 0.6806995451, 0.1073969566], [0.0883024619, 0.2817188376, 0.6299787005]])
M2 = np.array([[0.2104542553, 0.7936177850, -0.0040720468], [1.9779984951, -2.4285922050, 0.4505937099], [0.0259040371, 0.7827717662, -0.8086757660]])
P3 = np.array([[0.8224621, 0.1775380, 0.0], [0.0331941, 0.9668058, 0.0], [0.0170827, 0.0723974, 0.9105199]])   # linear sRGB -> linear Display P3
def dec(c): return np.where(c <= 0.04045, c / 12.92, (np.maximum(c + 0.055, 0) / 1.055) ** 2.4)
def enc(v): v = np.clip(v, 0, 1); return np.where(v <= 0.0031308, v * 12.92, 1.055 * v ** (1 / 2.4) - 0.055)

def pchip(x, y, q):
    """Monotone cubic through (x, y) (Fritsch-Carlson)."""
    h = np.diff(x); d = np.diff(y) / h; m = np.zeros_like(y)
    w1 = 2 * h[1:] + h[:-1]; w2 = h[1:] + 2 * h[:-1]; ok = d[:-1] * d[1:] > 0
    m[1:-1][ok] = (w1 + w2)[ok] / (w1 / np.where(d[:-1] == 0, 1, d[:-1]) + w2 / np.where(d[1:] == 0, 1, d[1:]))[ok]
    m[0], m[-1] = d[0], d[-1]
    q = np.clip(q, x[0], x[-1]); i = np.clip(np.searchsorted(x, q, "right") - 1, 0, len(x) - 2); t = (q - x[i]) / h[i]
    return (2*t**3 - 3*t**2 + 1) * y[i] + (t**3 - 2*t**2 + t) * h[i] * m[i] + (-2*t**3 + 3*t**2) * y[i+1] + (t**3 - t**2) * h[i] * m[i+1]

def stock(path):
    b = open(path, "rb").read(); assert b[:4] == b"SFL4"
    n, lo, hi = struct.unpack("<iff", b[4:16]); r = struct.unpack("<6f", b[16:40])
    t = np.frombuffer(b[40:], "<u2").astype(float)[:n ** 3 * 3].reshape(n, n, n, 3) / 65535
    grey = t[np.arange(n), np.arange(n), np.arange(n)]                    # density codes along the grey axis
    return np.array(r[:3]), np.array(r[3:]), np.linspace(lo, hi, n), grey

def reader(profile):
    d = json.load(open(profile))["data"]; w = np.array(d["wavelengths"], float)
    dye = np.nan_to_num(np.array(d["channel_density"], float)); base = np.nan_to_num(np.array(d["base_density"], float)).reshape(-1)
    band = np.stack([np.exp(-0.5 * ((w - c) / 13.0) ** 2) for c in (650, 550, 460)], 1)
    ref = (10 ** -base) @ band
    return lambda cmy: -np.log10(((10 ** -(cmy @ dye.T + base)) @ band) / ref)

def look(x, s):
    """x: exposure above mid-grey per channel (stops, as the film shows it) -> linear sRGB."""
    x = x @ CORR.T
    code = np.stack([pchip(X, np.array(s["curve"], float), x[:, c]) for c in range(3)], 1)
    y = code @ np.array([0.2126, 0.7152, 0.0722]) / 255
    lowt = np.exp(-((y - 0.17) / 0.13) ** 2); hight = np.exp(-((y - 0.80) / 0.14) ** 2)
    code = code + lowt[:, None] * np.array(s["shadow"]) + hight[:, None] * np.array(s["high"])
    lab = np.cbrt(dec(np.clip(code, 0, 255) / 255) @ M1.T) @ M2.T
    ch = np.hypot(lab[:, 1], lab[:, 2]); h = np.degrees(np.arctan2(lab[:, 2], lab[:, 1]))
    turn = np.zeros(len(h)); gain = np.full(len(h), s["sat"])
    for c, wd, dt, g in s["hue"]:
        w = np.exp(-0.5 * (((h - c + 180) % 360 - 180) / wd) ** 2) * (1 - np.exp(-(ch / 0.04) ** 2)); turn += w * dt; gain *= 1 + w * (g - 1)
    ch = ch * gain; h = np.radians(h + turn)
    lms = np.stack([lab[:, 0], ch * np.cos(h), ch * np.sin(h)], 1) @ np.linalg.inv(M2).T
    return lms ** 3 @ np.linalg.inv(M1).T

if __name__ == "__main__":
    assets, dirs = sys.argv[1], sys.argv[2].split(",")
    c = np.linspace(0, 1, NP); b, g, r = np.meshgrid(c, c, c, indexing="ij"); G = np.stack([r, g, b], -1).reshape(-1, 3)
    for sid, film in FILMS.items():
        read = reader(next(p for p in (f"{d}/{film}.json" for d in dirs) if os.path.exists(p)))
        for fin in ("scan", "print"):
            for cs in ("srgb", "p3"):
                dmin, dmax, ev, grey = stock(f"{assets}/{fin}/{cs}/{sid}.lut")
                axis = np.maximum.accumulate(read(dmin + grey * (dmax - dmin)) + np.arange(len(ev))[:, None] * 1e-6)   # R, G, B density of the greys
                mid = np.interp(0.0, ev, axis[:, 1]); slope = (np.interp(1.5, ev, axis[:, 1]) - np.interp(-1.5, ev, axis[:, 1])) / 3
                def expo(cmy):
                    d = read(cmy); out = []
                    for k in range(3):
                        a = axis[:, k]; e = np.interp(d[:, k], a, axis[:, 1])
                        # Colours reach past the greys: go on at the mid-tone ratio of the two bands.
                        q = slope / ((np.interp(1.5, ev, a) - np.interp(-1.5, ev, a)) / 3)
                        e = e + np.minimum(d[:, k] - a[0], 0) * q + np.maximum(d[:, k] - a[-1], 0) * q
                        out.append((e - mid) / slope)
                    return np.stack(out, 1)
                for name, s in SCANNERS.items():
                    lin = look(expo(dmin + G * (dmax - dmin)), s)
                    o = enc(lin @ P3.T if cs == "p3" else lin)
                    p = f"{assets}/{fin}/{cs}/paper/{name}"; os.makedirs(p, exist_ok=True)
                    with open(f"{p}/{sid}.lut", "wb") as f: f.write(b"SFP1" + struct.pack("<i", NP) + (o * 65535 + 0.5).astype("<u2").tobytes())
                    if fin == "scan" and cs == "srgb":
                        rr = enc(look(expo(dmin + grey * (dmax - dmin)), s)); at = [np.argmin(abs(ev - q)) for q in range(-5, 6)]
                        print(f"{sid:12}{name:9}", " ".join("/".join(str(int(round(v * 255))) for v in rr[i]) for i in at), flush=True)
