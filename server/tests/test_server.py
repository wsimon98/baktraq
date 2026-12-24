"""End-to-end tests for the receiver with a pretend gadget, a pretend transcription service and a pretend mail server.
Everything runs on this computer on throwaway ports.

Run from the server folder:  python -m unittest discover -s tests -v
"""
import asyncio
import json
import os
import struct
import sys
import tempfile
import time
import unittest
from unittest import mock
from pathlib import Path

from aiohttp import ClientSession, FormData, WSServerHandshakeError, web
from aiohttp.test_utils import TestServer

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import baktraq_server as bs  # noqa: E402

GADGET_KEY = "test-gadget-key-0123456789abcdef"
OTHER_KEY = "test-second-key-fedcba9876543210"
APP_KEY = "test-app-key-00112233445566778899"
PACKET = bytes([0x58]) + b"\x00" * 20     # Opus: wideband speech, one 60 ms frame
PACKET_SECONDS = 0.06


def read_ogg(path):
    """Check every page's checksum; return (packets, last granule position, last page's flags)."""
    data, i, packets, current, granule, flags, seq = Path(path).read_bytes(), 0, [], b"", 0, 0, 0
    while i < len(data):
        assert data[i:i + 4] == b"OggS", "bad page start at %d" % i
        _, flags, granule, _, page_seq, crc, nseg = struct.unpack("<BBqIIIB", data[i + 4:i + 27])
        assert page_seq == seq, "pages out of order"
        seq += 1
        lacing = data[i + 27:i + 27 + nseg]
        end = i + 27 + nseg + sum(lacing)
        page = data[i:end]
        assert bs.ogg_crc(page[:22] + b"\0\0\0\0" + page[26:]) == crc, "bad checksum on page %d" % page_seq
        j = i + 27 + nseg
        for size in lacing:
            current += data[j:j + size]
            j += size
            if size < 255:
                packets.append(current)
                current = b""
        i = end
    return packets, granule, flags


class FakeMail:
    """Just enough SMTP to accept one message."""

    def __init__(self):
        self.messages = []

    async def handle(self, reader, writer):
        writer.write(b"220 test\r\n")
        data_mode, body = False, []
        while True:
            line = await reader.readline()
            if not line:
                break
            if data_mode:
                if line == b".\r\n":
                    self.messages.append(b"".join(body).decode("utf-8", "replace"))
                    data_mode, body = False, []
                    writer.write(b"250 ok\r\n")
                else:
                    body.append(line)
                continue
            word = line[:4].upper()
            if word == b"DATA":
                data_mode = True
                writer.write(b"354 go\r\n")
            elif word == b"QUIT":
                writer.write(b"221 bye\r\n")
                await writer.drain()
                break
            elif word in (b"EHLO", b"HELO"):
                writer.write(b"250 test\r\n")
            else:
                writer.write(b"250 ok\r\n")
            await writer.drain()
        writer.close()


async def reply(ws, haves=None):
    """The next answer that is not a "have"; those go into `haves`."""
    while True:
        msg = await ws.receive_json(timeout=5)
        if msg.get("type") != "have":
            return msg
        if haves is not None:
            haves.append(msg["packets"])


class ReceiverTests(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.heard = []                   # what the pretend transcription service was sent
        self.fail_first = 0

        async def transcriptions(request):
            form = await request.post()
            self.heard.append({"auth": request.headers.get("Authorization", ""), "model": form.get("model"),
                               "language": form.get("language"), "bytes": len(form["file"].file.read()),
                               "name": form["file"].filename})
            if self.fail_first > 0:
                self.fail_first -= 1
                return web.Response(status=503)
            return web.json_response({"text": "Hello from the test transcript."})

        fake = web.Application()
        fake.router.add_post("/v1/audio/transcriptions", transcriptions)
        self.fake = TestServer(fake)
        await self.fake.start_server()
        self.mail = FakeMail()
        self.mail_server = await asyncio.start_server(self.mail.handle, "127.0.0.1", 0)
        self.client = ClientSession()
        self.server = None

    async def asyncTearDown(self):
        await self.client.close()
        if self.server:
            await self.server.close()
        await self.fake.close()
        self.mail_server.close()
        await self.mail_server.wait_closed()
        self.tmp.cleanup()

    async def start(self, transcribe=True, email=False, app_key=APP_KEY, extra="", server_extra=""):
        cfg_path = Path(self.tmp.name) / "config.toml"
        cfg_path.write_text("""
[server]
data_dir = "data"
idle_finish_seconds = 1
%s
[[gadget]]
name = "pocket"
key = "%s"
[[gadget]]
name = "second"
key = "%s"
[app]
key = "%s"
[transcribe]
url = "%s"
model = "test-model"
language = "en"
retry_seconds = 0.3
%s
[email]
enabled = %s
host = "127.0.0.1"
port = %d
starttls = false
from = "recorder@example.com"
to = "me@example.com"
""" % (server_extra, GADGET_KEY, OTHER_KEY, app_key, str(self.fake.make_url("/v1/audio/transcriptions")) if transcribe else "", extra,
       "true" if email else "false", self.mail_server.sockets[0].getsockname()[1]), encoding="utf-8")
        self.cfg = bs.load_config(cfg_path)
        self.server = TestServer(bs.make_app(self.cfg))
        await self.server.start_server()
        self.folder = Path(self.cfg["server"]["data_dir"]) / "recordings"

    def ws(self, key=GADGET_KEY):
        return self.client.ws_connect(self.server.make_url("/record/"), headers={"Authorization": "Bearer " + key})

    async def wait_for(self, check, seconds=8):
        for _ in range(int(seconds / 0.05)):
            if check():
                return
            await asyncio.sleep(0.05)
        self.fail("timed out waiting")

    def metas(self):
        return [json.loads(p.read_text(encoding="utf-8")) for p in sorted(self.folder.glob("*.json"))]

    async def record(self, rid="aabbccdd0011", packets=100, key=GADGET_KEY):
        async with self.ws(key) as ws:
            await ws.send_json({"type": "start", "id": rid, "sample_rate": 16000, "frame_ms": 60})
            await reply(ws)
            for _ in range(packets):
                await ws.send_bytes(PACKET)
            await ws.send_json({"type": "stop"})
            return await reply(ws)

    async def test_whole_path_with_a_dropped_connection(self):
        os.environ["BAKTRAQ_TRANSCRIBE_KEY"] = "test-transcribe-key"
        self.addCleanup(os.environ.pop, "BAKTRAQ_TRANSCRIBE_KEY", None)
        await self.start(email=True)
        rid = "0123456789ab"
        async with self.ws() as ws:
            await ws.send_json({"type": "start", "id": rid, "sample_rate": 16000, "frame_ms": 60})
            self.assertEqual(await reply(ws), {"type": "recording", "id": rid, "seconds": 0, "packets": 0})
            for _ in range(100):
                await ws.send_bytes(PACKET)
            await ws.send_json({"type": "mark"})
            await asyncio.sleep(0.2)
        # the connection is gone; the gadget comes back with the same id
        async with self.ws() as ws:
            await ws.send_json({"type": "start", "id": rid, "sample_rate": 16000, "frame_ms": 60})
            self.assertEqual(await reply(ws), {"type": "recording", "id": rid, "seconds": 6, "packets": 100})
            for _ in range(100):
                await ws.send_bytes(PACKET)
            await ws.send_json({"type": "stop"})
            self.assertEqual(await reply(ws), {"type": "saved", "seconds": 12})

        audio = next(self.folder.glob("*_%s.ogg" % rid))
        packets, granule, flags = read_ogg(audio)
        self.assertTrue(packets[0].startswith(b"OpusHead"))
        self.assertEqual(struct.unpack("<I", packets[0][12:16])[0], 16000)
        self.assertEqual(packets[1], b"OpusTags" + struct.pack("<I", 7) + b"baktraq" + struct.pack("<I", 0))
        self.assertEqual(len(packets) - 2, 200)
        self.assertEqual(granule, 200 * 2880)
        self.assertEqual(flags & 4, 4, "the last page is marked as the end")

        await self.wait_for(lambda: self.metas() and self.metas()[0].get("emailed"))
        meta = self.metas()[0]
        self.assertEqual((meta["status"], meta["gadget"], meta["seconds"], meta["marks"]), ("transcribed", "pocket", 12, [6]))
        self.assertEqual(self.heard, [{"auth": "Bearer test-transcribe-key", "model": "test-model", "language": "en",
                                       "bytes": audio.stat().st_size, "name": audio.name}])
        text = audio.with_suffix(".md").read_text(encoding="utf-8")
        self.assertIn("Hello from the test transcript.", text)
        self.assertIn("- Length: 0:12", text)
        self.assertIn("- Bookmarks: 0:06", text)
        self.assertEqual(len(self.mail.messages), 1)
        self.assertIn("Hello from the test transcript.", self.mail.messages[0])
        self.assertIn("To: me@example.com", self.mail.messages[0])

        # the phone app's API
        url = self.server.make_url("/api/recordings")
        async with self.client.get(url) as r:
            self.assertEqual(r.status, 401)
        async with self.client.get(url, headers={"Authorization": "Bearer " + GADGET_KEY}) as r:
            self.assertEqual(r.status, 401, "a gadget key does not open the app API")
        app = {"Authorization": "Bearer " + APP_KEY}
        async with self.client.get(url, headers=app) as r:
            listing = await r.json()
        self.assertEqual(listing["recordings"][0]["id"], rid)
        self.assertEqual(listing["recordings"][0]["bookmarks"], [6])
        self.assertTrue(listing["recordings"][0]["has_transcript"])
        async with self.client.get(self.server.make_url("/api/recordings/" + rid), headers=app) as r:
            self.assertIn("Hello from the test transcript.", (await r.json())["transcript_markdown"])
        async with self.client.get(self.server.make_url("/api/recordings/" + rid + "/audio"), headers=app) as r:
            self.assertEqual(await r.read(), audio.read_bytes())
        async with self.client.get(self.server.make_url("/api/recordings/..%2f..%2fconfig"), headers=app) as r:
            self.assertEqual(r.status, 404)

    async def test_wrong_or_missing_key_is_turned_away(self):
        await self.start()
        for headers in ({}, {"Authorization": "Bearer nope"}, {"Authorization": "Bearer " + APP_KEY}):
            with self.assertRaises(WSServerHandshakeError) as caught:
                await self.client.ws_connect(self.server.make_url("/record/"), headers=headers)
            self.assertEqual(caught.exception.status, 401)
        self.assertEqual(list(self.folder.glob("*")), [])

    async def test_one_gadget_cannot_take_over_anothers_recording(self):
        await self.start()
        rid = "feedfacecafe"
        async with self.ws(GADGET_KEY) as first:
            await first.send_json({"type": "start", "id": rid})
            await reply(first)
            for _ in range(50):
                await first.send_bytes(PACKET)
            async with self.ws(OTHER_KEY) as second:
                await second.send_json({"type": "start", "id": rid})
                msg = await second.receive(timeout=5)
                self.assertNotEqual(getattr(msg, "data", None) and "recording" in str(msg.data), True)
            await first.send_json({"type": "stop"})
            self.assertEqual((await reply(first))["seconds"], 3)

    async def test_too_short_is_dropped_and_bad_id_refused(self):
        await self.start()
        self.assertEqual((await self.record(packets=10))["seconds"], 0)
        await asyncio.sleep(0.2)
        self.assertEqual(list(self.folder.glob("*")), [])
        async with self.ws() as ws:
            await ws.send_json({"type": "start", "id": "../../etc"})
            msg = await ws.receive(timeout=5)
            self.assertFalse(isinstance(msg.data, str) and "recording" in msg.data)
        self.assertEqual(list(self.folder.glob("*")), [])

    async def test_transcription_is_retried_until_it_works(self):
        self.fail_first = 2
        await self.start()
        await self.record(packets=50)
        await self.wait_for(lambda: self.metas() and self.metas()[0]["status"] == "transcribed")
        self.assertEqual(len(self.heard), 3)
        self.assertEqual(self.metas()[0]["tries"], 2)

    async def test_gives_up_after_max_tries(self):
        self.fail_first = 99
        await self.start(extra="max_tries = 2")
        await self.record(packets=50)
        await self.wait_for(lambda: self.metas() and self.metas()[0]["status"] == "failed")
        await asyncio.sleep(0.8)
        self.assertEqual(len(self.heard), 2)
        self.assertFalse(list(self.folder.glob("*.md")))
        self.assertTrue(list(self.folder.glob("*.ogg")), "the audio is kept")

    async def test_without_transcription_the_recording_is_still_saved(self):
        await self.start(transcribe=False, app_key="")
        await self.record(packets=50)
        await self.wait_for(lambda: self.metas() and self.metas()[0]["status"] == "saved")
        self.assertEqual(self.heard, [])
        async with self.client.get(self.server.make_url("/api/recordings")) as r:
            self.assertEqual(r.status, 404, "no app key set means the API is off")

    async def test_gadget_that_never_comes_back_is_finished_and_restart_leftovers_recovered(self):
        await self.start()
        async with self.ws() as ws:
            await ws.send_json({"type": "start", "id": "abcdef012345"})
            await reply(ws)
            for _ in range(100):
                await ws.send_bytes(PACKET)
            await asyncio.sleep(0.2)
        # a file a restart left behind: audio on disk, no notes
        orphan = self.folder / "2026-01-01_120000_0a0b0c0d0e0f.ogg"
        ogg = bs.OggOpus(orphan, 16000)
        for _ in range(100):
            ogg.write(PACKET)
        ogg.f.close()                     # cut off: the last few packets never reached the disk
        old = orphan.stat().st_mtime - 5
        os.utime(orphan, (old, old))
        self.assertAlmostEqual(bs.ogg_seconds(orphan), 5.76, places=2)
        await self.wait_for(lambda: len([m for m in self.metas() if m["status"] == "transcribed"]) == 2, seconds=12)
        by_id = {m["id"]: m for m in self.metas()}
        self.assertEqual(by_id["abcdef012345"]["seconds"], 6)
        self.assertEqual((by_id["0a0b0c0d0e0f"]["seconds"], by_id["0a0b0c0d0e0f"]["gadget"]), (5, "unknown"))

    # ---- the phone app -----------------------------------------------------------------------------------------
    APP = {"Authorization": "Bearer " + APP_KEY}

    # ---- version 2: packet numbers, pieces, recorded earlier ----------------------------------------------------------
    async def send(self, rid, first, count, stop=True, marks_at=(), tag=0, **extra):
        """Connect, say where we start, send `count` numbered packets; returns (answer to start, answer to stop)."""
        async with self.ws() as ws:
            await ws.send_json({"type": "start", "id": rid, "sample_rate": 16000, "frame_ms": 60, "from": first, **extra})
            hello = await reply(ws)
            for n in range(first, first + count):
                if n in marks_at:
                    await ws.send_json({"type": "mark"})
                await ws.send_bytes(bytes([0x58]) + struct.pack("<IB", n, tag) + b"\x00" * 15)
            if not stop:
                await asyncio.sleep(0.2)
                return hello, None
            await ws.send_json({"type": "stop"})
            return hello, await reply(ws)

    def numbers(self, audio):
        return [struct.unpack("<I", p[1:5])[0] for p in read_ogg(audio)[0][2:]]

    async def test_sending_the_whole_recording_again_doubles_nothing(self):
        await self.start(transcribe=False)
        rid = "00aa11bb22cc33dd"
        hello, saved = await self.send(rid, 0, 100, marks_at={50})
        self.assertEqual((hello["packets"], saved), (0, {"type": "saved", "seconds": 6}))
        hello, saved = await self.send(rid, 0, 100, marks_at={50})      # the gadget never saw "saved"
        self.assertEqual((hello["packets"], saved["type"]), (100, "saved"))
        self.assertEqual(len(list(self.folder.glob("*.ogg"))), 1)
        self.assertEqual(self.numbers(next(self.folder.glob("*.ogg"))), list(range(100)))
        meta = self.metas()[0]
        self.assertEqual((meta["marks"], meta["rid"], meta["from"], meta["packets"]), ([3], rid, 0, 100))

    async def test_reconnect_with_an_overlap_and_with_a_gap(self):
        await self.start(transcribe=False)
        rid = "00aa11bb22cc33ee"
        await self.send(rid, 0, 100, stop=False, marks_at={90})
        hello, _ = await self.send(rid, 70, 60, stop=False, marks_at={90, 120})   # 70..99 again, then 100..129
        self.assertEqual(hello["packets"], 100)
        hello, saved = await self.send(rid, 150, 50)                              # 130..149 never arrive
        self.assertEqual((hello["packets"], saved), (130, {"type": "saved", "seconds": 10}))
        self.assertEqual(self.numbers(next(self.folder.glob("*.ogg"))), list(range(130)) + list(range(150, 200)))
        self.assertEqual(self.metas()[0]["marks"], [5, 7], "the bookmark inside the repeated part is not doubled")

    async def test_a_finished_recording_is_continued_as_a_new_piece(self):
        await self.start(transcribe=False)
        rid = "00aa11bb22cc33ff"
        await self.send(rid, 0, 100, stop=False)
        await self.wait_for(lambda: len(self.metas()) == 1)          # the gadget stayed away: finished by itself
        # the rest was kept on the gadget and comes later, starting a little before where the connection broke
        hello, _ = await self.send(rid, 80, 70, stop=False, tag=1)   # ... and this upload breaks off half-way
        self.assertEqual(hello["packets"], 100)
        await self.wait_for(lambda: len(self.metas()) == 2)
        hello, saved = await self.send(rid, 80, 220, marks_at={200}, ended_ago=3600, tag=2)   # sent again from its beginning
        self.assertEqual((hello["packets"], saved), (150, {"type": "saved", "seconds": 9}))
        await self.wait_for(lambda: len(self.metas()) == 3)
        pieces = sorted(self.metas(), key=lambda m: m["from"])
        self.assertEqual([(m["from"], m["packets"], m.get("continues")) for m in pieces], [(0, 100, None), (100, 50, rid), (150, 150, rid)])
        self.assertEqual(len({m["id"] for m in pieces}), 3)
        got = []
        for m in pieces:
            got += self.numbers(self.folder / m["audio"])
        self.assertEqual(got, list(range(300)), "nothing lost, nothing twice, over three pieces")
        self.assertEqual(pieces[2]["marks"], [3])
        self.assertAlmostEqual(pieces[2]["started"], time.time() - 3600 - 9, delta=5)
        # everything once more: nothing new, so no fourth piece
        hello, saved = await self.send(rid, 80, 220)
        self.assertEqual((hello["packets"], saved["type"]), (300, "saved"))
        self.assertEqual(len(list(self.folder.glob("*.ogg"))), 3)

    async def test_what_is_held_is_remembered_over_a_restart(self):
        await self.start(transcribe=False)
        rid = "00aa11bb22cc3300"
        await self.send(rid, 0, 100)
        fresh = bs.Receiver(self.cfg)
        self.assertEqual(fresh.held, {rid: 100})

    async def test_a_loop_is_cut_into_pieces_and_never_processed(self):
        await self.start(server_extra="loop_hours = 1")
        loop_folder = self.folder.parent / "loop"
        with mock.patch.object(bs, "LOOP_PIECE_SECONDS", 3):        # 50 packets of 60 ms
            async with self.ws() as ws:
                await ws.send_json({"type": "start", "id": "aabbccdd00ee", "sample_rate": 16000, "frame_ms": 60, "from": 0, "loop": True})
                self.assertEqual((await reply(ws))["packets"], 0)
                for n in range(120):
                    if n == 10:
                        await ws.send_json({"type": "mark"})
                    if n == 60:
                        await ws.send_json({"type": "mark", "kind": "begin"})
                    await ws.send_bytes(bytes([0x58]) + struct.pack("<IB", n, 0) + b"\x00" * 15)
                await ws.send_json({"type": "stop"})
                self.assertEqual((await reply(ws))["type"], "saved")
        metas = sorted((json.loads(p.read_text()) for p in loop_folder.glob("*.json")), key=lambda m: m["from"])
        self.assertEqual([(m["from"], m["packets"]) for m in metas], [(0, 50), (50, 50), (100, 20)])
        self.assertEqual([m["loop_marks"] for m in metas], [[{"at": 0, "kind": "keep"}], [{"at": 0, "kind": "begin"}], []])
        self.assertTrue(all(m["status"] == "loop" for m in metas))
        self.assertEqual(list(self.folder.glob("*.ogg")), [])     # nothing became a recording
        await asyncio.sleep(0.5)
        self.assertEqual(self.heard, [])
        # a later stretch of the same loop carries on from what is held, and old pieces leave after loop_hours
        hello, _ = await self.send("aabbccdd00ee", 120, 10, loop=True)
        self.assertEqual(hello["packets"], 120)
        oldest = min(loop_folder.glob("*.ogg"), key=lambda p: p.stat().st_mtime)
        old = time.time() - 2 * 3600
        os.utime(oldest, (old, old))
        await self.server.app[bs.RECEIVER].tidy()
        self.assertFalse(oldest.exists())
        self.assertFalse(oldest.with_suffix(".json").exists())
        self.assertEqual(len(list(loop_folder.glob("*.ogg"))), 3)

    async def test_says_what_it_holds_while_audio_comes_in(self):
        await self.start(transcribe=False)
        rid = "00aa11bb22cc4400"
        async with self.ws() as ws:
            await ws.send_json({"type": "start", "id": rid, "sample_rate": 16000, "frame_ms": 60, "from": 0})
            haves = []
            await reply(ws, haves)
            for n in range(60):
                await ws.send_bytes(bytes([0x58]) + struct.pack("<IB", n, 0) + b"\x00" * 15)
            await ws.send_json({"type": "stop"})
            self.assertEqual((await reply(ws, haves))["type"], "saved")
            self.assertEqual(haves, [25, 50])
        # Sent again from the start with twenty more: nothing below 60 is taken twice, and it says so.
        async with self.ws() as ws:
            await ws.send_json({"type": "start", "id": rid, "sample_rate": 16000, "frame_ms": 60, "from": 0})
            haves = []
            self.assertEqual((await reply(ws, haves))["packets"], 60)
            for n in range(80):
                await ws.send_bytes(bytes([0x58]) + struct.pack("<IB", n, 0) + b"\x00" * 15)
            await ws.send_json({"type": "stop"})
            await reply(ws, haves)
            self.assertEqual(haves, [60, 60, 75])

    async def test_a_stopping_server_hangs_up_at_once(self):
        await self.start(transcribe=False)
        async with self.ws() as ws:
            await ws.send_json({"type": "start", "id": "00aa11bb22cc5500", "sample_rate": 16000, "frame_ms": 60, "from": 0})
            await reply(ws)
            await self.server.app.shutdown()
            msg = await ws.receive(timeout=5)
            self.assertIn(msg.type, (bs.WSMsgType.CLOSE, bs.WSMsgType.CLOSING, bs.WSMsgType.CLOSED))
            self.assertEqual(ws.close_code, 1001)


    async def upload(self, audio=b"A" * 5000, name="talk.m4a", headers=None, **fields):
        form = FormData()
        for key, value in fields.items():
            form.add_field(key, str(value))
        if audio is not None:
            form.add_field("audio", audio, filename=name, content_type="application/octet-stream")
        async with self.client.post(self.server.make_url("/api/upload"), data=form,
                                    headers=self.APP if headers is None else headers) as r:
            return r.status, await r.json()

    async def get(self, path, headers=None):
        async with self.client.get(self.server.make_url(path), headers=self.APP if headers is None else headers) as r:
            return r.status, await r.json()

    async def test_phone_upload_with_its_own_transcript(self):
        await self.start()
        code, got = await self.upload(client_id="phone-rec-1", started_at="2026-03-04T17:30:00Z", duration_sec=65,
                                      title="Team  sync", bookmarks="61, 5", transcript="Ann: hello\nBob: hi")
        self.assertEqual((code, got["status"]), (200, "transcribed"))
        rid = got["id"]
        await asyncio.sleep(0.8)
        self.assertEqual(self.heard, [], "the phone sent a transcript, so the audio is not transcribed again")
        audio = next(self.folder.glob("*_%s.m4a" % rid))
        self.assertEqual(audio.read_bytes(), b"A" * 5000)
        md = audio.with_suffix(".md").read_text(encoding="utf-8")
        for expected in ("# Team sync", "- Length: 1:05", "- Recorded on: the phone", "- Bookmarks: 0:05, 1:01", "Ann: hello"):
            self.assertIn(expected, md)
        # the same recording sent again (a retry) is not stored twice
        code, again = await self.upload(client_id="phone-rec-1", started_at="2026-03-04T17:30:00Z", duration_sec=65)
        self.assertEqual((code, again["id"], again.get("already_here")), (200, rid, True))
        self.assertEqual(len(list(self.folder.glob("*.json"))), 1)
        self.assertEqual(list(self.folder.glob("*.part")), [])
        code, one = await self.get("/api/recordings/" + rid)
        self.assertEqual((one["source"], one["title"], one["seconds"], one["bookmarks"], one["transcript"]),
                         ("phone", "Team sync", 65, [5, 61], "Ann: hello\nBob: hi"))
        self.assertEqual(one["started_at"], "2026-03-04T17:30:00Z")
        async with self.client.get(self.server.make_url("/api/recordings/%s/audio" % rid), headers=self.APP) as r:
            self.assertEqual(await r.read(), b"A" * 5000)

    async def test_phone_upload_without_transcript_is_transcribed_and_lists_filter(self):
        await self.start()
        code, got = await self.upload(name="walk.wav", started_at="2026-03-05T08:00:00Z", duration_sec=30)
        self.assertEqual((code, got["status"]), (200, "recorded"))
        await self.record(packets=50)
        await self.wait_for(lambda: len([m for m in self.metas() if m["status"] == "transcribed"]) == 2)
        self.assertEqual(sorted(h["name"].rsplit(".", 1)[1] for h in self.heard), ["ogg", "wav"])
        _, phone = await self.get("/api/recordings?source=phone")
        _, gadget = await self.get("/api/recordings?source=gadget")
        _, both = await self.get("/api/recordings")
        self.assertEqual([r["source"] for r in phone["recordings"]], ["phone"])
        self.assertEqual([(r["source"], r["gadget"]) for r in gadget["recordings"]], [("gadget", "pocket")])
        self.assertEqual(len(both["recordings"]), 2)
        self.assertTrue(all(r["has_transcript"] for r in both["recordings"]))
        _, one = await self.get("/api/recordings/" + got["id"])
        self.assertEqual(one["transcript"], "Hello from the test transcript.")

    async def test_phone_upload_refusals(self):
        await self.start(server_extra="max_upload_mb = 0.01")
        ok = {"started_at": "2026-03-05T08:00:00Z", "duration_sec": 30}
        self.assertEqual(await self.upload(headers={"Authorization": "Bearer nope"}, **ok),
                         (401, {"error": "That key is not this server's app key.", "code": "BAD_KEY"}))
        self.assertEqual((await self.upload(headers={"Authorization": "Bearer " + GADGET_KEY}, **ok))[0], 401)
        code, got = await self.upload(name="virus.exe", **ok)
        self.assertEqual((code, got["code"]), (400, "BAD_FILE"))
        code, got = await self.upload(duration_sec=30)
        self.assertEqual((code, got["code"]), (400, "MISSING_FIELD"))
        code, got = await self.upload(started_at="2026-03-05T08:00:00Z", duration_sec="long")
        self.assertEqual((code, got["code"]), (400, "MISSING_FIELD"))
        code, got = await self.upload(audio=None, **ok)
        self.assertEqual((code, got["code"]), (400, "MISSING_FIELD"))
        code, got = await self.upload(audio=b"B" * 50_000, **ok)
        self.assertEqual((code, got["code"]), (413, "TOO_LARGE"))
        code, got = await self.get("/api/recordings/0123456789ab")
        self.assertEqual((code, got["code"]), (404, "NOT_FOUND"))
        self.assertEqual(list(self.folder.glob("*")), [], "nothing is left behind by a refused upload")

    async def test_status_shows_gadgets_and_a_recording_in_progress(self):
        await self.start()
        code, status = await self.get("/api/status")
        self.assertEqual(code, 200)
        self.assertEqual((status["server"], status["api"], status["transcription"]), ("baktraq", 1, True))
        self.assertEqual(status["gadgets"], [{"name": "pocket", "seen_seconds_ago": None, "recording": None},
                                             {"name": "second", "seen_seconds_ago": None, "recording": None}])
        async with self.ws() as ws:
            await ws.send_json({"type": "start", "id": "c0ffee001122"})
            await reply(ws)
            for _ in range(60):
                await ws.send_bytes(PACKET)
            await asyncio.sleep(0.2)
            _, status = await self.get("/api/status")
            pocket = status["gadgets"][0]
            self.assertEqual(pocket["recording"], {"id": "c0ffee001122", "seconds": 3})
            self.assertLessEqual(pocket["seen_seconds_ago"], 2)
            self.assertIsNone(status["gadgets"][1]["seen_seconds_ago"])
            _, listing = await self.get("/api/recordings")
            self.assertEqual(listing["recording_now"], [{"id": "c0ffee001122", "gadget": "pocket", "seconds": 3}])
            await ws.send_json({"type": "stop"})
            await reply(ws)
        _, status = await self.get("/api/status")
        self.assertIsNone(status["gadgets"][0]["recording"])
        self.assertEqual((await self.get("/api/status", headers={}))[0], 401)


    # ---- the phone turns the gadget's recordings into text ---------------------------------------------------------
    async def post(self, path, body):
        async with self.client.post(self.server.make_url(path), json=body, headers=self.APP) as r:
            return r.status, await r.json()

    async def test_recording_waits_for_the_phone_which_hands_in_the_text(self):
        await self.start(email=True, extra='by = "phone"')
        await self.record(packets=100)
        await asyncio.sleep(1.0)
        self.assertEqual(self.heard, [], "in phone mode the server leaves the recording alone")
        self.assertEqual(self.mail.messages, [])
        _, status = await self.get("/api/status")
        self.assertEqual((status["transcriber"], status["waiting_for_phone"]), ("phone", 1))
        _, waiting = await self.get("/api/recordings?status=waiting_for_phone")
        (item,) = waiting["recordings"]
        self.assertEqual((item["status"], item["seconds"], item["has_transcript"]), ("waiting_for_phone", 6, False))
        self.assertTrue(1700 < item["expires_in"] <= 1800 and item["bytes"] > 2000)
        async with self.client.get(self.server.make_url("/api/recordings/%s/audio" % item["id"]), headers=self.APP) as r:
            self.assertEqual((await r.read())[:4], b"OggS")
        code, got = await self.post("/api/recordings/%s/transcript" % item["id"], {"transcript": "Said on the phone.", "title": "Walk"})
        self.assertEqual((code, got["status"]), (200, "transcribed"))
        await self.wait_for(lambda: self.mail.messages)
        self.assertEqual(self.heard, [])
        _, one = await self.get("/api/recordings/" + item["id"])
        self.assertEqual((one["status"], one["transcript"], one["title"]), ("transcribed", "Said on the phone.", "Walk"))
        self.assertNotIn("expires_in", one)
        # handing it in again (a retry) is fine; a missing text is not
        self.assertEqual((await self.post("/api/recordings/%s/transcript" % item["id"], {"transcript": "Said on the phone."}))[0], 200)
        code, got = await self.post("/api/recordings/%s/transcript" % item["id"], {"text": "x"})
        self.assertEqual((code, got["code"]), (400, "MISSING_FIELD"))
        _, status = await self.get("/api/status")
        self.assertEqual(status["waiting_for_phone"], 0)

    async def test_phone_never_comes_so_the_server_does_it_and_a_late_phone_is_told(self):
        await self.start(extra='by = "phone"\nhold_minutes = 0.03')
        rid = "aabbccdd0011"
        await self.record(packets=100)
        _, one = await self.get("/api/recordings/" + rid)
        self.assertEqual(one["status"], "waiting_for_phone")
        await self.wait_for(lambda: self.metas() and self.metas()[0]["status"] == "transcribed", seconds=8)
        self.assertEqual(len(self.heard), 1)
        code, got = await self.post("/api/recordings/%s/transcript" % rid, {"transcript": "Too late."})
        self.assertEqual((code, got["code"]), (409, "ALREADY_DONE"))
        _, one = await self.get("/api/recordings/" + rid)
        self.assertEqual(one["transcript"], "Hello from the test transcript.")

    async def test_switching_between_phone_and_server_from_the_app(self):
        await self.start()
        _, status = await self.get("/api/status")
        self.assertEqual(status["transcriber"], "server")
        self.assertEqual(await self.post("/api/transcriber", {"mode": "phone"}), (200, {"transcriber": "phone"}))
        code, got = await self.post("/api/transcriber", {"mode": "cloud"})
        self.assertEqual((code, got["code"]), (400, "MISSING_FIELD"))
        rid = "aabbccdd0011"
        await self.record(packets=100)
        await asyncio.sleep(0.8)
        self.assertEqual(self.heard, [])
        self.assertEqual(json.loads((self.folder.parent / "state.json").read_text())["transcriber"], "phone")
        self.assertEqual(bs.Receiver(self.cfg).transcriber(), "phone", "the choice survives a restart")
        # a phone upload is not held: it is the phone's own recording
        await self.upload(started_at="2026-03-05T08:00:00Z", duration_sec=30)
        await self.wait_for(lambda: len(self.heard) == 1)
        self.assertEqual(self.heard[0]["name"].rsplit(".", 1)[1], "m4a")
        # switching back releases what was waiting
        await self.post("/api/transcriber", {"mode": "server"})
        await self.wait_for(lambda: len(self.heard) == 2)
        _, one = await self.get("/api/recordings/" + rid)
        self.assertEqual(one["status"], "transcribed")

class ConfigTests(unittest.TestCase):
    def load(self, text):
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / "config.toml"
            path.write_text(text, encoding="utf-8")
            return bs.load_config(path)

    def test_example_config_is_refused_until_keys_are_set(self):
        example = (Path(__file__).resolve().parents[1] / "config.example.toml").read_text(encoding="utf-8")
        with self.assertRaises(bs.ConfigError):
            self.load(example)
        fixed = example.replace("CHANGE-ME-run-newkey-and-paste-it-here", GADGET_KEY)
        cfg = self.load(fixed)
        self.assertEqual(list(cfg["gadgets"]), ["pocket"])
        self.assertEqual(cfg["server"]["port"], 8750)
        self.assertFalse(cfg["email"]["enabled"])
        described = "\n".join(bs.describe(cfg))
        self.assertNotIn(GADGET_KEY, described)

    def test_bad_configs(self):
        for text in ("", '[[gadget]]\nname="a"\nkey="short"\n',
                     '[[gadget]]\nname="a"\nkey="%s"\n[[gadget]]\nname="b"\nkey="%s"\n' % (GADGET_KEY, GADGET_KEY),
                     '[[gadget]]\nname="a"\nkey="%s"\n[app]\nkey="%s"\n' % (GADGET_KEY, GADGET_KEY),
                     '[[gadget]]\nname="a"\nkey="%s"\n[email]\nenabled=true\n' % GADGET_KEY,
                     '[[gadget]]\nname="bad name!"\nkey="%s"\n' % GADGET_KEY):
            with self.assertRaises(bs.ConfigError, msg=text):
                self.load(text)

    def test_packet_lengths(self):
        self.assertEqual(bs.opus_samples_48k(bytes([0x58])), 2880)        # wideband speech, 60 ms
        self.assertEqual(bs.opus_samples_48k(bytes([0x48])), 960)         # wideband speech, 20 ms
        self.assertEqual(bs.opus_samples_48k(bytes([0x49, 0])), 1920)     # two 20 ms frames
        self.assertEqual(bs.opus_samples_48k(bytes([0xFB, 3])), 2880)     # three 20 ms frames
        self.assertEqual(bs.opus_samples_48k(b""), 0)
        self.assertEqual(bs.clock(3725), "1:02:05")


if __name__ == "__main__":
    unittest.main()
