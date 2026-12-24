#!/usr/bin/env python3
"""Pretend to be the gadget: plays an Ogg Opus file into a baktraq receiver, to test a set-up without the gadget.

  python tools/pretend_gadget.py ws://localhost:8750/record/ speech.ogg
  (the gadget key is read from the environment variable BAKTRAQ_GADGET_KEY, so it never lands in shell history)

Options: --drop  hang up half-way and reconnect, as a gadget on weak Wi-Fi would
         --fast  send as fast as possible instead of at speaking speed
"""
import argparse
import asyncio
import os
import secrets
import sys

import aiohttp


def ogg_packets(path):
    data, i, out, current = open(path, "rb").read(), 0, [], b""
    while i + 27 <= len(data) and data[i:i + 4] == b"OggS":
        nseg = data[i + 26]
        lacing = data[i + 27:i + 27 + nseg]
        j = i + 27 + nseg
        for size in lacing:
            current += data[j:j + size]
            j += size
            if size < 255:
                out.append(current)
                current = b""
        i = j
    return [p for p in out if not p.startswith((b"OpusHead", b"OpusTags"))]


def packet_seconds(packet):
    toc = packet[0]
    config, code = toc >> 3, toc & 3
    size = (480, 960, 1920, 2880)[config & 3] if config < 12 else (480, 960)[config & 1] if config < 16 else (120, 240, 480, 960)[config & 3]
    frames = 1 if code == 0 else 2 if code in (1, 2) else (packet[1] & 0x3F if len(packet) > 1 else 0)
    return size * frames / 48000


async def main():
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    p.add_argument("url", help="for example ws://localhost:8750/record/")
    p.add_argument("file", help="an Ogg Opus file with speech in it")
    p.add_argument("--drop", action="store_true")
    p.add_argument("--fast", action="store_true")
    a = p.parse_args()
    key = os.environ.get("BAKTRAQ_GADGET_KEY", "")
    if not key:
        sys.exit("Set BAKTRAQ_GADGET_KEY to the gadget's key first.")
    packets = [x for x in ogg_packets(a.file) if x]
    if not packets:
        sys.exit("No Opus audio found in %s. It needs to be an Ogg Opus file (.ogg or .opus)." % a.file)
    rid = secrets.token_hex(6)
    half = len(packets) // 2
    parts = (packets[:half], packets[half:]) if a.drop else (packets,)
    print("%d packets, about %d seconds" % (len(packets), sum(packet_seconds(x) for x in packets)))
    async with aiohttp.ClientSession() as session:
        for number, part in enumerate(parts):
            try:
                ws = await session.ws_connect(a.url, headers={"Authorization": "Bearer " + key})
            except aiohttp.WSServerHandshakeError as e:
                sys.exit("The server said no (%d). Check the key and the address." % e.status)
            except aiohttp.ClientError as e:
                sys.exit("Could not reach the server: %s" % type(e).__name__)
            async with ws:
                await ws.send_json({"type": "start", "id": rid, "sample_rate": 16000, "frame_ms": 60})
                print("server:", (await ws.receive(timeout=10)).data)
                for packet in part:
                    await ws.send_bytes(packet)
                    await asyncio.sleep(0.001 if a.fast else packet_seconds(packet))
                if number == 0 and a.drop:
                    await ws.send_json({"type": "mark"})
                    print("hanging up half-way, with a bookmark ...")
                else:
                    await ws.send_json({"type": "stop"})
                    print("server:", (await ws.receive(timeout=10)).data)


if __name__ == "__main__":
    asyncio.run(main())
