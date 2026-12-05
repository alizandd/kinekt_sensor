"""Builds the app's logo images from tools/logo_source.png (the Miloo wordmark + cat, transparent PNG).

  res/drawable/banner.png      320x180  Android TV launcher banner
  res/drawable/icon.png        192x192  app icon (the cat + last 'o' of the wordmark)
  res/drawable-nodpi/logo.png           in-app header logo (trimmed, ~110 px tall)

Run:  python tools/make_logo.py
"""
import os
from PIL import Image, ImageDraw

HERE = os.path.dirname(os.path.abspath(__file__))
RES = os.path.join(HERE, "..", "res")
src = Image.open(os.path.join(HERE, "logo_source.png")).convert("RGBA")
src = src.crop(src.getbbox())                      # trim the transparent margin


def backdrop(w, h):
    """Same dark-navy vertical gradient as the old banner/icon."""
    bg = Image.new("RGBA", (w, h))
    d = ImageDraw.Draw(bg)
    top, bot = (30, 52, 80), (12, 22, 36)
    for y in range(h):
        t = y / max(1, h - 1)
        d.line([(0, y), (w, y)], fill=tuple(int(a + (b - a) * t) for a, b in zip(top, bot)) + (255,))
    return bg


def fit(img, w, h):
    k = min(w / img.width, h / img.height)
    return img.resize((max(1, round(img.width * k)), max(1, round(img.height * k))), Image.LANCZOS)


def paste_center(bg, img):
    bg.alpha_composite(img, ((bg.width - img.width) // 2, (bg.height - img.height) // 2))
    return bg


os.makedirs(os.path.join(RES, "drawable"), exist_ok=True)
os.makedirs(os.path.join(RES, "drawable-nodpi"), exist_ok=True)

# Banner: whole wordmark, centred with padding.
paste_center(backdrop(320, 180), fit(src, 288, 140)).save(os.path.join(RES, "drawable", "banner.png"))

# Icon: the right end of the wordmark (orange 'o' with the cat in front), squared.
w, h = src.size
icon_src = src.crop((round(w * 0.713), 0, w, h))     # 0.713 = the gap between the two 'o's
paste_center(backdrop(192, 192), fit(icon_src, 172, 172)).save(os.path.join(RES, "drawable", "icon.png"))

# Header logo for the in-game top bar.
fit(src, 10000, 110).save(os.path.join(RES, "drawable-nodpi", "logo.png"), optimize=True)
print("logo images written")
