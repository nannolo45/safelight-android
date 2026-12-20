"""1.5.110: the intro's film-strip and views pictures.

strip.jpg = the stockified shoot screen (assets/intro/shoot.jpg, a Kodak test image, no personal photo) with Tom's
1.5.109 tray header (no photo in it) and the strip rendered by RenderStrip15110Test (build/filmstrip/intro-strip.png)
pasted where the tray is on his phone. views.jpg = Settings › Swipe views as RenderViews15108Test draws it.
Usage: strip.py <Tom's 1.5.109 screenshot> <w96 dir>
"""
import sys, os
from PIL import Image
SHOT, W = sys.argv[1], sys.argv[2]
A = os.path.join(W, 'app/src/main/assets/intro'); B = os.path.join(W, 'app/build/filmstrip')
tom = Image.open(SHOT).convert('RGB')
base = Image.new('RGB', (1080, 2400), (0, 0, 0))
base.paste(Image.open(os.path.join(A, 'shoot.jpg')).convert('RGB').resize((1080, 2236), Image.LANCZOS), (0, 105))
base.paste(tom.crop((0, 105, 1080, 298)), (0, 105))                  # title bar: "Ektachrome E100"
base.paste(tom.crop((0, 1054, 1080, 1210)), (0, 1054))               # tray top + "Looks · Search · ⋯ · ×"
base.paste(Image.new('RGB', (1080, 1738 - 1210), (13, 12, 10)), (0, 1210))
base.paste(Image.open(os.path.join(B, 'intro-strip.png')).convert('RGB'), (54, 1210))
base.crop((0, 105, 1080, 2340)).resize((540, 1118), Image.LANCZOS).save(os.path.join(A, 'strip.jpg'), quality=86)
card = Image.open(os.path.join(B, 'settings-views.png')).convert('RGB')
v = Image.new('RGB', (540, 1118), (24, 13, 11)); c = card.resize((540, round(card.height * 540 / card.width)), Image.LANCZOS)
v.paste(c, (0, (1118 - c.height) // 2)); v.save(os.path.join(A, 'views.jpg'), quality=86)
