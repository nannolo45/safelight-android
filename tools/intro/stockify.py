import sys, os
from PIL import Image, ImageDraw, ImageFilter, ImageEnhance
import numpy as np
H, ST, OUT = sys.argv[1], sys.argv[2], sys.argv[3]
def src(n): return Image.open(os.path.join(H, n)).convert('RGB')
def stock(n): return Image.open(os.path.join(ST, n)).convert('RGB')
def fill(img, w, h, fx=0.5, fy=0.5):
    s = max(w / img.width, h / img.height); im = img.resize((round(img.width * s) + 1, round(img.height * s) + 1), Image.LANCZOS)
    x = int((im.width - w) * fx); y = int((im.height - h) * fy); return im.crop((x, y, x + w, y + h))
def rmask(w, h, r):
    m = Image.new('L', (w * 4, h * 4), 0); ImageDraw.Draw(m).rounded_rectangle((0, 0, w * 4 - 1, h * 4 - 1), r * 4, fill=255)
    return m.resize((w, h), Image.LANCZOS)
def paste(base, im, box, r=0):
    x0, y0, x1, y1 = box; t = fill(im, x1 - x0, y1 - y0) if im.size != (x1 - x0, y1 - y0) else im
    base.paste(t, (x0, y0), rmask(x1 - x0, y1 - y0, r) if r else None)
def focus(base, box):
    ImageDraw.Draw(base).rounded_rectangle(box, 12, outline=(245, 245, 245), width=4)
def grade(im, warm=0.0, sat=1.0, lift=0.0, con=1.0):
    a = np.asarray(im).astype(np.float32) / 255
    a = (a - 0.5) * con + 0.5
    a[..., 0] *= 1 + warm; a[..., 2] *= 1 - warm
    g = a.mean(2, keepdims=True); a = g + (a - g) * sat
    a = lift + a * (1 - lift)
    return Image.fromarray((np.clip(a, 0, 1) * 255).astype(np.uint8))
def thumb(base, im):
    paste(base, im, (58, 2055, 194, 2191), r=16)
def keep_overlay(base, orig, box, lo=50, hi=110):
    """Copy the original's bright overlay pixels (text, lines) in box back on top."""
    x0, y0, x1, y1 = box
    o = np.asarray(orig.crop(box)).astype(np.float32); b = np.asarray(base.crop(box)).astype(np.float32)
    a = np.clip((o.max(2, keepdims=True) - lo) / (hi - lo), 0, 1)
    base.paste(Image.fromarray((o * a + b * (1 - a)).astype(np.uint8)), (x0, y0))
def save(k, im):
    im.crop((0, 105, 1080, 2340)).resize((540, 1118), Image.LANCZOS).save(os.path.join(OUT, k + '.jpg'), quality=82)

par = stock('kodim23.png'); caps = stock('kodim03.png')
# Shoot screen: No look, so the plain picture.
o = src('f50ee15a-0162-4224-b915-a14123e32ded'); b = o.copy()
paste(b, stock('kodim19.png'), (0, 298, 1080, 1740)); focus(b, (445, 924, 634, 1113)); thumb(b, fill(par, 136, 136, 0.75))
save('shoot', b)
# Exposure panel open (Portra 400 look).
o = src('57ab0525-fa65-4e98-8e97-9db369ae95d4'); b = o.copy()
paste(b, grade(fill(stock('kodim07.png'), 443, 592, 0.62), warm=0.04, sat=0.92, lift=0.03), (318, 298, 761, 890)); focus(b, (445, 500, 634, 689)); thumb(b, fill(par, 136, 136, 0.75))
save('exposure', b)
# Looks tray: the picture plus 8 film-stock tiles (mild differences between stocks).
o = src('4a56c1ba-2df6-4163-b180-0a7a8965bb6c'); b = o.copy()
paste(b, grade(fill(stock('kodim08.png'), 482, 645, 0.6), warm=0.05, sat=0.95, lift=0.03), (298, 298, 780, 943)); focus(b, (445, 526, 634, 715))
tile = fill(stock('kodim16.png'), 132, 143, 0.55)
looks = [dict(warm=0.03, sat=0.85, lift=0.03), dict(warm=0.06, sat=1.0, lift=0.04, con=1.05), dict(warm=0.08, sat=1.05, lift=0.02, con=1.15), dict(warm=0.1, sat=1.1, lift=0.02),
         dict(warm=0.04, sat=0.92, lift=0.03), dict(warm=0.07, sat=1.02, lift=0.03, con=1.1), dict(warm=0.0, sat=1.2, lift=0.0, con=1.1), dict(warm=0.06, sat=1.1, lift=0.02, con=1.05)]
xs = [104, 354, 604, 854]; ys = [1213, 1455]
for i, g in enumerate(looks):
    x = xs[i % 4]; y = ys[i // 4]; paste(b, grade(tile, **g), (x, y, x + 132, y + 143), r=12)
ImageDraw.Draw(b).rounded_rectangle((348, 1208, 491, 1360), 14, outline=(196, 64, 47), width=5)  # Portra 800 selected
thumb(b, fill(caps, 136, 136, 0.4))
# save('looks', b)  # 1.5.111: the old tray, replaced by strip.jpg (tools/intro/strip.py)
# Lab: A (no look) | B (a look) split over a portrait.
o = src('7ac16129-40e2-4e11-8402-9926cbea87bb'); b = o.copy()
p = fill(stock('kodim04.png'), 752, 1002, 0.5, 0.35)
graded = grade(p, warm=0.08, sat=0.8, lift=0.06, con=0.95)
p.paste(graded.crop((464 - 163, 0, 752, 1002)), (464 - 163, 0))
sc = np.ones((1002, 1, 1), np.float32); 
p = Image.fromarray((np.asarray(p).astype(np.float32) * sc).astype(np.uint8))
b.paste(p, (163, 295))
ov = Image.new('RGBA', b.size, (0, 0, 0, 0)); od = ImageDraw.Draw(ov)
for bx in ((28, 322, 271, 395), (653, 322, 1051, 395)): od.rounded_rectangle(bx, 10, fill=(12, 11, 9, 225))
b = Image.alpha_composite(b.convert('RGBA'), ov).convert('RGB')
keep_overlay(b, o, (28, 330, 1051, 390), lo=45, hi=95)
d = ImageDraw.Draw(b); d.rectangle((462, 295, 466, 1297), fill=(240, 240, 240)); d.ellipse((464 - 25, 795 - 25, 464 + 25, 795 + 25), fill=(240, 240, 240))
save('lab', b)
# Multi exposure: two frames, the second as a 55 % ghost.
o = src('57b00fc9-2845-4111-8563-6928af620497'); b = o.copy()
m1 = fill(stock('kodim22.png'), 521, 692, 0.45); m2 = fill(stock('kodim21.png'), 521, 692, 0.55)
paste(b, grade(Image.blend(m1, m2, 0.45), warm=0.04, sat=0.95, lift=0.03), (278, 298, 799, 990)); focus(b, (445, 551, 634, 740))
ImageDraw.Draw(b).rounded_rectangle((331 - 16, 344 - 12, 421 + 16, 371 + 12), 21, fill=(24, 14, 12))
keep_overlay(b, o, (320, 338, 432, 378), lo=60, hi=120)
thumb(b, fill(stock('kodim20.png'), 136, 136, 0.45))
save('multi', b)
