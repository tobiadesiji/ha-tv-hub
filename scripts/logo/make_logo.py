"""Builds the HA TV Hub logo assets (Signal mark) from one set of shapes.

Writes Android vector drawables, the admin page icon, README logo SVGs and preview PNGs.
Text is converted to outlines from the app's own Outfit fonts, so nothing depends on fonts
being installed where the images are shown.
"""
import os
import sys

from fontTools.pens.svgPathPen import SVGPathPen
from fontTools.pens.transformPen import TransformPen
from fontTools.ttLib import TTFont

REPO = sys.argv[1]
OUT = sys.argv[2]
RES = f"{REPO}/app/src/main/res"
os.makedirs(OUT, exist_ok=True)

NIGHT, SCREEN, SKY, AMBER = "#0F1D33", "#172A47", "#5BB8F5", "#F7B23B"
MUTED = "#8FA3BF"

# The mark, in a 120 x 120 box. Each part: (path, fill, stroke, stroke width, opacity).
SCREEN_PATH = "M27,20 H93 A13,13 0 0 1 106,33 V73 A13,13 0 0 1 93,86 H27 A13,13 0 0 1 14,73 V33 A13,13 0 0 1 27,20 Z"
INNER_L = "M47,43 A15,15 0 0 0 47,63"
INNER_R = "M73,43 A15,15 0 0 1 73,63"
OUTER_L = "M37,35 A28,28 0 0 0 37,71"
OUTER_R = "M83,35 A28,28 0 0 1 83,71"
DOT = "M52,53 A8,8 0 1 0 68,53 A8,8 0 1 0 52,53 Z"
STAND = "M43.5,96 H76.5 A3.5,3.5 0 0 1 76.5,103 H43.5 A3.5,3.5 0 0 1 43.5,96 Z"


def mark_parts(sky=SKY, screen=SCREEN, amber=AMBER, outer=True, stroke=7.0):
    arc = stroke * 0.75
    parts = [(SCREEN_PATH, screen, sky, stroke, 1.0)]
    parts += [(INNER_L, None, sky, arc, 1.0), (INNER_R, None, sky, arc, 1.0)]
    if outer:
        parts += [(OUTER_L, None, sky, arc, 0.6), (OUTER_R, None, sky, arc, 0.6)]
    parts += [(DOT, amber, None, 0, 1.0), (STAND, sky, None, 0, 1.0)]
    return parts


def text_path(font_file, text, size, x, baseline):
    """Outlines of `text` at `size` px, starting at x on the given baseline, as SVG path data."""
    font = TTFont(font_file)
    gs = font.getGlyphSet()
    cmap = font.getBestCmap()
    hmtx = font["hmtx"]
    scale = size / font["head"].unitsPerEm
    pen = SVGPathPen(gs)
    cursor = 0.0
    for ch in text:
        name = cmap.get(ord(ch))
        if name is None:
            continue
        # Flip y (font units go up) and place the glyph.
        t = TransformPen(pen, (scale, 0, 0, -scale, x + cursor * scale, baseline))
        gs[name].draw(t)
        cursor += hmtx[name][0]
    return pen.getCommands(), cursor * scale


def text_width(font_file, text, size):
    return text_path(font_file, text, size, 0, 0)[1]


SEMIBOLD = f"{RES}/font/outfit_semibold.ttf"
LIGHT = f"{RES}/font/outfit_light.ttf"

# ------------------------------------------------------------------ SVG


def svg_mark(parts, tx=0.0, ty=0.0, s=1.0):
    out = [f'<g transform="translate({tx:g} {ty:g}) scale({s:g})">']
    for d, fill, stroke, sw, op in parts:
        a = [f'd="{d}"', f'fill="{fill or "none"}"']
        if stroke:
            a += [f'stroke="{stroke}"', f'stroke-width="{sw:g}"', 'stroke-linecap="round"', 'stroke-linejoin="round"']
        if op < 1:
            a.append(f'opacity="{op:g}"')
        out.append(f"<path {' '.join(a)}/>")
    out.append("</g>")
    return "".join(out)


def write(path, text):
    os.makedirs(os.path.dirname(path), exist_ok=True)
    with open(path, "w") as f:
        f.write(text)


# App icon (rounded square), 512.
icon_svg = (
    '<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 512 512" width="512" height="512" role="img" aria-label="HA TV Hub">'
    f'<rect width="512" height="512" rx="116" fill="{NIGHT}"/>'
    + svg_mark(mark_parts(), tx=256 - 60 * 3.2, ty=256 - 61 * 3.2, s=3.2)
    + "</svg>"
)
write(f"{OUT}/icon.svg", icon_svg)

# Banner / README logo, 640 x 180 for README; TV banner 320 x 180.
def banner_svg(w, h, mark_size, name_size, tag_size, pad, radius):
    s = mark_size / 120
    mx = pad
    my = (h - mark_size) / 2
    tx = pad + mark_size + pad * 0.7
    name_d, name_w = text_path(SEMIBOLD, "HA TV Hub", name_size, tx, h / 2 + name_size * 0.18)
    tag_d, _ = text_path(LIGHT, "for Home Assistant", tag_size, tx + 1, h / 2 + name_size * 0.18 + tag_size * 1.55)
    return (
        f'<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 {w} {h}" width="{w}" height="{h}" role="img" aria-label="HA TV Hub for Home Assistant">'
        f'<rect width="{w}" height="{h}" rx="{radius}" fill="{NIGHT}"/>'
        + svg_mark(mark_parts(), tx=mx, ty=my, s=s)
        + f'<path d="{name_d}" fill="#FFFFFF"/><path d="{tag_d}" fill="{MUTED}"/></svg>'
    ), name_w


tv_banner, _ = banner_svg(320, 180, 76, 32, 13, 26, 0)
write(f"{OUT}/banner.svg", tv_banner)
readme_logo, _ = banner_svg(640, 200, 136, 58, 22, 44, 28)
write(f"{OUT}/logo.svg", readme_logo)

# Admin page icon (favicon), simplified for small sizes.
fav = (
    '<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 120 120">'
    f'<rect width="120" height="120" rx="27" fill="{NIGHT}"/>'
    + svg_mark(mark_parts(outer=False, stroke=10), tx=12, ty=10, s=0.8)
    + "</svg>"
)
write(f"{REPO}/app/src/main/assets/admin/icon.svg", fav)

# ------------------------------------------------------------------ Android vector drawables


def hexa(c, alpha=1.0):
    return "#%02X%s" % (round(alpha * 255), c.lstrip("#").upper())


def vd_paths(parts, mono=None):
    out = []
    for d, fill, stroke, sw, op in parts:
        a = [f'android:pathData="{d}"']
        if fill:
            a.append(f'android:fillColor="{hexa(mono or fill)}"')
        if stroke:
            a += [
                f'android:strokeColor="{hexa(mono or stroke)}"',
                f'android:strokeWidth="{sw:g}"',
                'android:strokeLineCap="round"',
                'android:strokeLineJoin="round"',
            ]
            if op < 1:
                a.append(f'android:strokeAlpha="{op:g}"')
        elif op < 1:
            a.append(f'android:fillAlpha="{op:g}"')
        out.append("        <path\n            " + "\n            ".join(a) + " />")
    return "\n".join(out)


def vector(w, h, vw, vh, body):
    return (
        '<?xml version="1.0" encoding="utf-8"?>\n'
        '<vector xmlns:android="http://schemas.android.com/apk/res/android"\n'
        f'    android:width="{w}dp"\n    android:height="{h}dp"\n'
        f'    android:viewportWidth="{vw}"\n    android:viewportHeight="{vh}">\n'
        f"{body}\n</vector>\n"
    )


def group(tx, ty, s, inner):
    return (
        f'    <group android:translateX="{tx:g}" android:translateY="{ty:g}" android:scaleX="{s:g}" android:scaleY="{s:g}">\n'
        f"{inner}\n    </group>"
    )


GEN = "<!-- Generated by scripts/logo/make_logo.py: the Signal mark. Edit the script, not this file. -->\n"

# Adaptive icon: the mark fits the 66dp safe zone of the 108dp canvas.
S = 0.6
fg = vector(108, 108, 108, 108, GEN + group(54 - 60 * S, 54 - 61 * S, S, vd_paths(mark_parts())))
write(f"{RES}/drawable/ic_launcher_foreground.xml", fg)
mono = vector(108, 108, 108, 108, GEN + group(54 - 60 * S, 54 - 61 * S, S, vd_paths(mark_parts(screen=None, outer=False, stroke=8), mono="#FFFFFF")))
write(f"{RES}/drawable/ic_launcher_monochrome.xml", mono)
write(
    f"{RES}/drawable/ic_launcher_background.xml",
    vector(108, 108, 108, 108, f'    <path android:fillColor="{hexa(NIGHT)}" android:pathData="M0,0h108v108h-108z" />'),
)
write(
    f"{RES}/mipmap-anydpi-v26/ic_launcher.xml",
    '<?xml version="1.0" encoding="utf-8"?>\n'
    '<adaptive-icon xmlns:android="http://schemas.android.com/apk/res/android">\n'
    '    <background android:drawable="@drawable/ic_launcher_background" />\n'
    '    <foreground android:drawable="@drawable/ic_launcher_foreground" />\n'
    '    <monochrome android:drawable="@drawable/ic_launcher_monochrome" />\n'
    "</adaptive-icon>\n",
)
# Flat icon (used where an adaptive icon can't be, e.g. the setup screen): the mark on its tile.
flat = vector(
    108, 108, 120, 120,
    GEN + f'    <path android:fillColor="{hexa(NIGHT)}" android:pathData="M27,0 H93 A27,27 0 0 1 120,27 V93 A27,27 0 0 1 93,120 H27 A27,27 0 0 1 0,93 V27 A27,27 0 0 1 27,0 Z" />\n'
    + group(12, 10, 0.8, vd_paths(mark_parts())),
)
write(f"{RES}/drawable/ic_launcher.xml", flat)
# Notification icon: white silhouette.
write(
    f"{RES}/drawable/ic_notification.xml",
    vector(24, 24, 120, 120, GEN + vd_paths(mark_parts(screen=None, outer=False, stroke=10), mono="#FFFFFF")),
)

# TV banner: 320 x 180 dp, wordmark as outlines.
name_d, _ = text_path(SEMIBOLD, "HA TV Hub", 32, 26 + 76 + 18, 90 + 32 * 0.18)
tag_d, _ = text_path(LIGHT, "for Home Assistant", 13, 26 + 76 + 18 + 1, 90 + 32 * 0.18 + 13 * 1.55)
banner = vector(
    320, 180, 320, 180,
    GEN + f'    <path android:fillColor="{hexa(NIGHT)}" android:pathData="M0,0h320v180h-320z" />\n'
    + group(26, (180 - 76) / 2, 76 / 120, vd_paths(mark_parts()))
    + f'\n    <path android:fillColor="#FFFFFFFF" android:pathData="{name_d}" />'
    + f'\n    <path android:fillColor="{hexa(MUTED)}" android:pathData="{tag_d}" />',
)
write(f"{RES}/drawable/banner.xml", banner)
print("ok", text_width(SEMIBOLD, "HA TV Hub", 32))
