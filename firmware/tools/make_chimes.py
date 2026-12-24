#!/usr/bin/env python3
"""Makes the gadget's chimes: short runs of plain tones, no speech.

    python make_chimes.py <folder>

Needs ffmpeg with libopus. The files it writes are in src/main/assets/common/ already; run this only to change
how they sound. The base firmware plays Ogg Opus, so that is what comes out: 16 kHz, mono, 60 ms frames.
"""
import subprocess
import sys
from pathlib import Path

# name: [(frequency in Hz, seconds), ...]; frequency 0 is a pause
CHIMES = {
    "baktraq_start": [(660, 0.11), (990, 0.20)],                 # recording begins: up
    "baktraq_stop": [(990, 0.11), (660, 0.22)],                  # recording ends: down
    "baktraq_loop_on": [(523, 0.09), (659, 0.09), (784, 0.20)],  # loop on: three up
    "baktraq_loop_off": [(784, 0.09), (659, 0.09), (523, 0.22)], # loop off: three down
    "baktraq_keep": [(1319, 0.06), (0, 0.05), (1319, 0.12)],     # kept: two quick high ones
}


def make(name, notes, folder):
    inputs, labels = [], []
    for n, (hz, seconds) in enumerate(notes):
        tone = "0" if hz == 0 else "0.55*sin(2*PI*%d*t)*exp(-t*%.1f)*min(1\\,t*400)" % (hz, 0.9 / seconds)
        inputs += ["-f", "lavfi", "-i", "aevalsrc=%s:s=16000:d=%.3f" % (tone, seconds)]
        labels.append("[%d:a]" % n)
    out = Path(folder) / (name + ".ogg")
    cmd = ["ffmpeg", "-v", "error", "-y", *inputs, "-filter_complex", "%sconcat=n=%d:v=0:a=1,apad=pad_dur=0.12" % ("".join(labels), len(notes)),
           "-ar", "16000", "-ac", "1", "-c:a", "libopus", "-b:a", "24k", "-frame_duration", "60", "-application", "audio",
           "-map_metadata", "-1", "-fflags", "+bitexact", str(out)]
    subprocess.run(cmd, check=True)
    print("%-22s %5d bytes" % (out.name, out.stat().st_size))


if __name__ == "__main__":
    if len(sys.argv) != 2:
        sys.exit(__doc__)
    Path(sys.argv[1]).mkdir(parents=True, exist_ok=True)
    for name, notes in CHIMES.items():
        make(name, notes, sys.argv[1])
