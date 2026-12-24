#!/usr/bin/env python3
"""Turns the baktraq icon into the pictures the gadget's screen shows (src/main/baktraq_logo.c).

Needs Pillow. Run from the firmware folder:   python tools/make_logo.py
"""
from pathlib import Path

from PIL import Image

HERE = Path(__file__).resolve().parent.parent
SOURCE = HERE.parent / "branding" / "png" / "baktraq-icon-dark-1024.png"
OUT = HERE / "src" / "main" / "baktraq_logo.c"
SIZES = (("baktraq_logo_big", 84), ("baktraq_logo_small", 40))


def picture(size):
    icon = Image.open(SOURCE).convert("RGBA")
    icon = icon.crop(icon.getchannel("A").getbbox())
    side = max(icon.size)
    square = Image.new("RGBA", (side, side), (0, 0, 0, 0))
    square.paste(icon, ((side - icon.width) // 2, (side - icon.height) // 2))
    return square.resize((size, size), Image.LANCZOS)


def main():
    out = ["// Made by tools/make_logo.py from branding/png/baktraq-icon-dark-1024.png. Do not edit by hand.",
           "// The baktraq icon for the gadget's screen: white b, red dot, see-through background.",
           '#include "lvgl.h"', ""]
    for name, size in SIZES:
        pixels = picture(size).getdata()
        out.append("static const uint8_t %s_map[] = {" % name)
        row = []
        for r, g, b, a in pixels:
            if a == 0:
                r = g = b = 0
            row.append("0x%02x,0x%02x,0x%02x,0x%02x" % (b, g, r, a))      # LVGL's ARGB8888 is stored blue first
            if len(row) == 8:
                out.append("    " + ",".join(row) + ",")
                row = []
        if row:
            out.append("    " + ",".join(row) + ",")
        out += ["};", "",
                "const lv_image_dsc_t %s = {" % name,
                "    .header = {.magic = LV_IMAGE_HEADER_MAGIC, .cf = LV_COLOR_FORMAT_ARGB8888, .flags = 0,",
                "               .w = %d, .h = %d, .stride = %d}," % (size, size, size * 4),
                "    .data_size = sizeof(%s_map)," % name,
                "    .data = %s_map," % name,
                "};", ""]
    OUT.write_text("\n".join(out), encoding="utf-8", newline="\n")
    print("wrote %s (%d bytes)" % (OUT.name, OUT.stat().st_size))


if __name__ == "__main__":
    main()
