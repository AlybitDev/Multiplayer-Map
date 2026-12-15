#!/usr/bin/env python3
"""Generates the mod icon and HUD player marker (dev-only helper, needs Pillow)."""
from pathlib import Path

from PIL import Image, ImageDraw, ImageFilter

ROOT = Path(__file__).resolve().parent.parent
ASSETS = ROOT / "mod" / "src" / "main" / "resources" / "assets" / "multiplayermap"


def make_arrow() -> Image.Image:
    scale = 16
    size = 16 * scale
    mask = Image.new("L", (size, size), 0)

    def inside(px: float, py: float, grow: float = 0.0) -> bool:
        # Coordinates in 16x16 space. Arrow points down (south).
        shaft_half = 2.6 + grow
        if 1.4 - grow <= py <= 7.2 and abs(px - 8.0) <= shaft_half:
            return True
        # Head: widest around y=5.8, tip at y=14.6.
        top = 5.6 - grow
        tip = 14.8 + grow * 1.8
        if top <= py <= tip:
            t = (py - top) / (tip - top)
            half = (6.2 + grow * 1.3) * (1.0 - t)
            if abs(px - 8.0) <= half:
                return True
        return False

    px = mask.load()
    for y in range(size):
        for x in range(size):
            sx = (x + 0.5) / scale
            sy = (y + 0.5) / scale
            if inside(sx, sy):
                px[x, y] = 255

    outline = mask.filter(ImageFilter.MaxFilter(scale * 2 + 1))
    img = Image.new("RGBA", (size, size), (0, 0, 0, 0))
    dark = Image.new("RGBA", (size, size), (10, 15, 22, 255))
    img.paste(dark, (0, 0), outline)

    # Soft shadow inside the fill: slightly darker lower edge handled by a gradient overlay.
    fill = Image.new("RGBA", (size, size), (0, 0, 0, 0))
    top_color = (255, 255, 255, 255)
    bottom_color = (214, 226, 238, 255)
    grad = Image.new("RGBA", (size, size))
    gpx = grad.load()
    for y in range(size):
        t = y / max(1, size - 1)
        color = tuple(int(top_color[i] * (1 - t) + bottom_color[i] * t) for i in range(3)) + (255,)
        for x in range(size):
            gpx[x, y] = color
    fill.paste(grad, (0, 0), mask)
    img = Image.alpha_composite(img, fill)
    return img.resize((16, 16), Image.Resampling.LANCZOS)


def make_icon() -> Image.Image:
    S = 4
    W = 128 * S
    img = Image.new("RGBA", (W, W), (0, 0, 0, 0))
    d = ImageDraw.Draw(img)

    def P(x, y):
        return (int(x * S), int(y * S))

    def poly(points, fill):
        d.polygon([P(x, y) for x, y in points], fill=fill)

    # Rounded dark frame.
    d.rounded_rectangle([0, 0, W - 1, W - 1], radius=24 * S, fill=(11, 17, 25, 255))

    # Map layer clipped to the rounded frame.
    layer = Image.new("RGBA", (W, W), (0, 0, 0, 0))
    ld = ImageDraw.Draw(layer)

    def Lpoly(points, fill):
        ld.polygon([P(x, y) for x, y in points], fill=fill)

    # Ocean.
    ld.rectangle([0, 0, W, W], fill=(23, 62, 92, 255))
    # Land mass with an irregular coastline.
    Lpoly([(6, 16), (24, 8), (47, 10), (62, 4), (86, 9), (104, 22), (122, 30), (122, 78),
           (108, 92), (96, 118), (70, 122), (56, 108), (34, 114), (20, 100), (8, 86), (6, 54)], (76, 121, 62, 255))
    # Lighter plains and darker forests.
    Lpoly([(10, 20), (32, 13), (54, 18), (70, 12), (92, 19), (102, 34), (88, 50), (64, 46), (40, 50), (22, 40), (8, 34)], (98, 146, 74, 255))
    Lpoly([(62, 46), (88, 50), (104, 60), (112, 84), (98, 96), (80, 88), (66, 96), (54, 74)], (54, 102, 58, 255))
    Lpoly([(16, 62), (40, 56), (52, 76), (44, 96), (26, 92), (14, 82)], (88, 136, 66, 255))
    # Sand coast strips.
    Lpoly([(6, 86), (20, 100), (34, 114), (56, 108), (70, 122), (62, 123), (50, 112), (33, 118), (18, 103), (5, 90)], (202, 184, 122, 255))
    Lpoly([(108, 92), (122, 78), (122, 86), (109, 99), (96, 118), (88, 121), (99, 104)], (202, 184, 122, 255))
    # River.
    Lpoly([(48, 10), (54, 10), (60, 26), (52, 38), (60, 50), (52, 62), (62, 78), (72, 92), (84, 112), (76, 114), (64, 96), (54, 82), (44, 64), (51, 51), (44, 40), (53, 28)], (74, 154, 201, 255))
    Lpoly([(52, 30), (55, 32), (48, 40), (43, 40)], (98, 177, 218, 255))
    # Lake.
    ld.ellipse([P(84, 96), P(102, 112)], fill=(74, 154, 201, 255))
    # Heightmap-style hill highlights.
    Lpoly([(26, 28), (38, 22), (46, 30), (36, 40), (26, 36)], (120, 164, 82, 255))
    Lpoly([(80, 24), (92, 28), (90, 40), (78, 36)], (116, 158, 80, 255))

    # Subtle chunk grid (16-block cells -> 8 px on a 128 icon).
    for i in range(1, 16):
        pos = i * 8 * S
        ld.line([(pos, 0), (pos, W)], fill=(255, 255, 255, 16), width=S)
        ld.line([(0, pos), (W, pos)], fill=(255, 255, 255, 16), width=S)

    # Apply rounded mask to the map layer.
    mask = Image.new("L", (W, W), 0)
    ImageDraw.Draw(mask).rounded_rectangle([0, 0, W - 1, W - 1], radius=24 * S, fill=255)
    img.paste(layer, (0, 0), mask)

    # Border.
    d = ImageDraw.Draw(img)
    d.rounded_rectangle([S, S, W - 1 - S, W - 1 - S], radius=23 * S, outline=(58, 82, 108, 255), width=2 * S)

    # Shared-map markers: a yellow friend marker and the larger white player arrow.
    def marker(cx, cy, scale_size, color, outline_color):
        pts = [(cx, cy + 14 * scale_size), (cx - 10 * scale_size, cy - 2 * scale_size),
               (cx - 9 * scale_size, cy - 11 * scale_size), (cx, cy - 8 * scale_size),
               (cx + 9 * scale_size, cy - 11 * scale_size), (cx + 10 * scale_size, cy - 2 * scale_size)]
        shadow = [(x + 1.5, y + 2.5) for x, y in pts]
        d.polygon([P(x, y) for x, y in shadow], fill=(0, 0, 0, 110))
        d.polygon([P(x, y) for x, y in pts], fill=outline_color)
        inner = [(cx, cy + 9.5 * scale_size), (cx - 7 * scale_size, cy - 1.5 * scale_size),
                 (cx - 6.5 * scale_size, cy - 8 * scale_size), (cx, cy - 5.5 * scale_size),
                 (cx + 6.5 * scale_size, cy - 8 * scale_size), (cx + 7 * scale_size, cy - 1.5 * scale_size)]
        d.polygon([P(x, y) for x, y in inner], fill=color)

    marker(40, 42, 1.15, (255, 216, 102, 255), (28, 24, 12, 255))
    marker(76, 66, 1.8, (250, 252, 255, 255), (10, 15, 22, 255))
    # Small red dot marker for another point of interest.
    d.ellipse([P(94, 44), P(103, 53)], fill=(255, 110, 100, 255), outline=(20, 12, 12, 255), width=2 * S)

    return img.resize((128, 128), Image.Resampling.LANCZOS)


def main() -> None:
    gui = ASSETS / "textures" / "gui"
    gui.mkdir(parents=True, exist_ok=True)
    make_arrow().save(gui / "player_arrow.png")
    make_icon().save(ASSETS / "icon.png")
    print("Wrote", gui / "player_arrow.png")
    print("Wrote", ASSETS / "icon.png")


if __name__ == "__main__":
    main()
