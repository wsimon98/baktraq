#!/usr/bin/env python3
"""Turn the text a test build prints for the letter "p" into a picture of the gadget's screen.

A test build of the firmware (./build.sh test) listens for one-letter commands on its USB serial port. "p" prints
what the baktraq layer of the screen shows, one line of hex per row of pixels. Save the serial output to a file
and run:

    python screen_shot.py serial-log.txt screen.png [--scale 4]

Needs Pillow (pip install pillow). Every screen found in the log is written: screen.png, screen-2.png, ...
"""
import argparse
import re
import sys
from pathlib import Path

from PIL import Image


def screens(text):
    lines = text.splitlines()
    for i, line in enumerate(lines):
        m = re.search(r"BAKTRAQ-SCREEN (\d+) (\d+)$", line.strip())
        if not m:
            continue
        width, height = int(m.group(1)), int(m.group(2))
        rows = [l.strip() for l in lines[i + 1:] if re.fullmatch(r"[0-9a-f]{%d}" % (width * 4), l.strip())][:height]
        if len(rows) == height:
            yield width, height, rows


def picture(width, height, rows):
    img = Image.new("RGB", (width, height))
    px = img.load()
    for y, row in enumerate(rows):
        data = bytes.fromhex(row)
        for x in range(width):
            v = data[2 * x] | (data[2 * x + 1] << 8)          # RGB565, low byte first
            px[x, y] = ((v >> 11) * 255 // 31, ((v >> 5) & 63) * 255 // 63, (v & 31) * 255 // 31)
    return img


def main():
    ap = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    ap.add_argument("log")
    ap.add_argument("out")
    ap.add_argument("--scale", type=int, default=4)
    args = ap.parse_args()
    found = list(screens(Path(args.log).read_text(encoding="utf-8", errors="replace")))
    if not found:
        sys.exit("No screen found in that file. Send the letter p to a test build first.")
    out = Path(args.out)
    for n, (width, height, rows) in enumerate(found, 1):
        img = picture(width, height, rows)
        if args.scale > 1:
            img = img.resize((width * args.scale, height * args.scale), Image.NEAREST)
        path = out if n == 1 else out.with_name("%s-%d%s" % (out.stem, n, out.suffix))
        img.save(path)
        print("wrote %s" % path)


if __name__ == "__main__":
    main()
