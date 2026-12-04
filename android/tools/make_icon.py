"""Draws the Dual Speaker icon (two speakers on a blue tile) at all sizes."""
import os, sys
from PIL import Image, ImageDraw

def draw(size):
    s = size * 4                      # supersample for smooth edges
    img = Image.new("RGBA", (s, s), (0, 0, 0, 0))
    d = ImageDraw.Draw(img)
    r = int(s * 0.22)
    # background tile with vertical gradient
    top, bot = (66, 133, 244), (26, 82, 190)
    grad = Image.new("RGBA", (s, s))
    gd = ImageDraw.Draw(grad)
    for y in range(s):
        t = y / (s - 1)
        gd.line([(0, y), (s, y)], fill=tuple(int(top[i] + (bot[i] - top[i]) * t) for i in range(3)) + (255,))
    mask = Image.new("L", (s, s), 0)
    ImageDraw.Draw(mask).rounded_rectangle([0, 0, s - 1, s - 1], radius=r, fill=255)
    img.paste(grad, (0, 0), mask)
    # two speakers
    def speaker(cx, cy, w, h):
        d.rounded_rectangle([cx - w / 2, cy - h / 2, cx + w / 2, cy + h / 2], radius=w * 0.18, fill=(255, 255, 255, 255))
        cone = w * 0.32
        d.ellipse([cx - cone, cy + h * 0.12 - cone, cx + cone, cy + h * 0.12 + cone], fill=(26, 82, 190, 255))
        dot = w * 0.11
        d.ellipse([cx - dot, cy - h * 0.28 - dot, cx + dot, cy - h * 0.28 + dot], fill=(26, 82, 190, 255))
    w, h = s * 0.27, s * 0.46
    speaker(s * 0.33, s * 0.53, w, h)
    speaker(s * 0.67, s * 0.47, w, h)
    return img.resize((size, size), Image.LANCZOS)

if __name__ == "__main__":
    here = os.path.dirname(os.path.abspath(__file__))
    android = os.path.dirname(here)
    for name, px in [("mdpi", 48), ("hdpi", 72), ("xhdpi", 96), ("xxhdpi", 144), ("xxxhdpi", 192)]:
        out = os.path.join(android, "res", "mipmap-" + name)
        os.makedirs(out, exist_ok=True)
        draw(px).save(os.path.join(out, "ic_launcher.png"), optimize=True)
    repo = os.path.dirname(android)
    draw(180).save(os.path.join(repo, "apple-touch-icon.png"), optimize=True)
    draw(64).save(os.path.join(repo, "favicon.png"), optimize=True)
    print("icons written")
