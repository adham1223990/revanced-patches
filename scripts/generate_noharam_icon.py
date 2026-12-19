import os, math
from PIL import Image, ImageDraw

SIZES = {"mdpi": 48, "hdpi": 72, "xhdpi": 96, "xxhdpi": 144, "xxxhdpi": 192}
ADAPT_SIZES = {"mdpi": 108, "hdpi": 162, "xhdpi": 216, "xxhdpi": 324, "xxxhdpi": 432}

def draw_icon(size, adaptive_fg=False, round_mask=False):
    S = size * 4
    img = Image.new("RGBA", (S, S), (0, 0, 0, 0) if adaptive_fg else (255, 255, 255, 255))
    d = ImageDraw.Draw(img)

    if round_mask:
        img = Image.new("RGBA", (S, S), (0, 0, 0, 0))
        d = ImageDraw.Draw(img)
        d.ellipse([0, 0, S - 1, S - 1], fill=(255, 255, 255, 255))

    cx, cy = S * 0.5, S * 0.5
    scale = 0.58 if adaptive_fg else 0.78
    rw, rh = S * scale, S * scale * 0.70
    x0, y0, x1, y1 = cx - rw / 2, cy - rh / 2, cx + rw / 2, cy + rh / 2

    # Official YouTube Red Rounded Rectangle
    d.rounded_rectangle([x0, y0, x1, y1], radius=rh * 0.24, fill=(255, 0, 0, 255))

    # White Play Triangle (slightly left so big music note pops cleanly)
    px = cx - rw * 0.03
    tri = [
        (px - rw * 0.13, cy - rh * 0.24),
        (px - rw * 0.13, cy + rh * 0.24),
        (px + rw * 0.19, cy),
    ]
    d.polygon(tri, fill=(255, 255, 255, 255))

    # Big Music Note Badge (bottom-right / overlapping clearly)
    bx, by = cx + rw * 0.20, cy + rh * 0.12
    br = S * (0.20 if adaptive_fg else 0.25)
    d.ellipse([bx - br, by - br, bx + br, by + br], fill=(20, 20, 24, 245))

    # Double Beamed Music Note (white, large)
    sw = max(4, int(br * 0.16))
    nx1, ny1 = bx - br * 0.26, by + br * 0.28
    nx2, ny2 = bx + br * 0.26, by + br * 0.18
    nr = br * 0.17
    d.ellipse([nx1 - nr, ny1 - nr * 0.8, nx1 + nr, ny1 + nr * 0.8], fill=(255, 255, 255, 255))
    d.ellipse([nx2 - nr, ny2 - nr * 0.8, nx2 + nr, ny2 + nr * 0.8], fill=(255, 255, 255, 255))
    tx1, ty1 = nx1 + nr * 0.7, by - br * 0.34
    tx2, ty2 = nx2 + nr * 0.7, by - br * 0.44
    d.line([(nx1 + nr * 0.7, ny1), (tx1, ty1)], fill=(255, 255, 255, 255), width=sw)
    d.line([(nx2 + nr * 0.7, ny2), (tx2, ty2)], fill=(255, 255, 255, 255), width=sw)
    d.polygon([(tx1 - sw // 2, ty1), (tx2 + sw // 2, ty2),
               (tx2 + sw // 2, ty2 + int(br * 0.22)), (tx1 - sw // 2, ty1 + int(br * 0.22))],
              fill=(255, 255, 255, 255))

    # Bold Red Prohibition Ring + Diagonal Slash over the Music Note
    rw_ring = max(6, int(br * 0.20))
    d.ellipse([bx - br, by - br, bx + br, by + br], outline=(230, 25, 25, 255), width=rw_ring)
    off = br * 0.68
    d.line([(bx - off, by - off), (bx + off, by + off)], fill=(230, 25, 25, 255), width=rw_ring)

    return img.resize((size, size), Image.Resampling.LANCZOS)

base = "patches/src/main/resources/youtube/branding/noharam/launcher"
for dname, sz in SIZES.items():
    out = os.path.join(base, f"mipmap-{dname}")
    os.makedirs(out, exist_ok=True)
    draw_icon(sz, False, False).save(os.path.join(out, "ic_launcher.png"))
    draw_icon(sz, False, True).save(os.path.join(out, "ic_launcher_round.png"))
    asz = ADAPT_SIZES[dname]
    Image.new("RGBA", (asz, asz), (255, 255, 255, 255)).save(
        os.path.join(out, "adaptiveproduct_youtube_background_color_108.png"))
    draw_icon(asz, True, False).save(
        os.path.join(out, "adaptiveproduct_youtube_foreground_color_108.png"))
print("NoHaramYT icons generated OK")
