#!/usr/bin/env python3
"""baktraq receiver: a small server you run yourself. The gadget streams a recording to it; it writes an
Ogg Opus file, has it turned into text by any standard /audio/transcriptions address, saves the transcript
as Markdown and can email it.

The gadget's connection:  ws(s)://<this server>/record/     header  Authorization: Bearer <gadget key>
    text   {"type":"start","id":"<8-32 hex>","sample_rate":16000,"frame_ms":60}   first, and again after a reconnect
           optional: "from": number of the first packet that follows; "ended_ago": seconds since the recording ended
    binary one Opus packet per message
    text   {"type":"mark"}       bookmark "now"
A "start" with "loop": true begins a loop: audio without a planned end. It is cut into pieces of 5 minutes in
data/loop/, kept for [server] loop_hours, and never transcribed or mailed. Marks in a loop (keep, begin,
end, bookmark) are noted with each piece. Making recordings out of a loop is the phone app's job.
    text   {"type":"stop"}       finish; the server answers {"type":"saved","seconds":N}
The server answers "start" with {"type":"recording","id":...,"seconds":<in this file>,"packets":<held for this id>}
and says {"type":"have","packets":N} every second or two while audio comes in: it holds every packet below N.
Packets are numbered from 0 by the gadget. The server skips the ones it already holds, so sending again is always
safe; a recording it has already finished is continued as a new piece. docs/protocol.md has the whole contract.

Commands:  run [--config config.toml]   start the server
           check [--config ...]         read the config and say what is switched on (no keys shown)
           newkey                       print a fresh random key

Nothing that was said is ever written to the log, and neither are keys.
"""
import argparse
import asyncio
import hashlib
import json
import mimetypes
import os
import re
import secrets
import smtplib
import struct
import sys
import time
import tomllib
from datetime import datetime
from email.message import EmailMessage
from pathlib import Path

from aiohttp import ClientSession, ClientTimeout, FormData, WSCloseCode, WSMsgType, web

ID_RE = re.compile(r"^[0-9a-f]{8,32}$")
MIN_SECONDS = 2
MAX_LIVE_PER_GADGET = 4
HAVE_EVERY = 25             # packets between two "have" messages (1.5 seconds of audio)
LOOP_PIECE_SECONDS = 300    # a loop is cut into pieces of this length
MIN_KEY_LENGTH = 24
RATES = (8000, 12000, 16000, 24000, 48000)
UPLOAD_TYPES = (".m4a", ".mp3", ".wav", ".ogg", ".opus", ".webm", ".flac", ".mp4")


def log(message):
    print("baktraq: " + message, file=sys.stderr, flush=True)


class ConfigError(Exception):
    pass


# ---- Ogg Opus --------------------------------------------------------------------------------------------------
def _crc_table():
    table = []
    for i in range(256):
        r = i << 24
        for _ in range(8):
            r = ((r << 1) ^ 0x04C11DB7) & 0xFFFFFFFF if r & 0x80000000 else (r << 1) & 0xFFFFFFFF
        table.append(r)
    return table


_CRC = _crc_table()


def ogg_crc(data):
    crc = 0
    for b in data:
        crc = ((crc << 8) & 0xFFFFFFFF) ^ _CRC[((crc >> 24) & 0xFF) ^ b]
    return crc


def opus_samples_48k(packet):
    """Length of one Opus packet in 48 kHz samples, from its first byte(s) (RFC 6716, section 3.1)."""
    if not packet:
        return 0
    toc = packet[0]
    config, code = toc >> 3, toc & 3
    if config < 12:
        size = (480, 960, 1920, 2880)[config & 3]
    elif config < 16:
        size = (480, 960)[config & 1]
    else:
        size = (120, 240, 480, 960)[config & 3]
    frames = 1 if code == 0 else 2 if code in (1, 2) else (packet[1] & 0x3F if len(packet) > 1 else 0)
    return size * frames


class OggOpus:
    """Append-only Ogg Opus writer: a few packets per page, flushed about twice a second."""

    def __init__(self, path, rate):
        self.f = open(path, "wb")
        self.serial = secrets.randbits(32)
        self.seq, self.granule, self.pending, self.pending_bytes = 0, 0, [], 0
        head = b"OpusHead" + struct.pack("<BBHIhB", 1, 1, 0, rate, 0, 0)
        self._page([head], 0, 2)
        self._page([b"OpusTags" + struct.pack("<I", 7) + b"baktraq" + struct.pack("<I", 0)], 0, 0)

    def _page(self, packets, granule, flags):
        lacing = b""
        for p in packets:
            n = len(p)
            lacing += b"\xff" * (n // 255) + bytes([n % 255])
        head = b"OggS" + struct.pack("<BBqIIIB", 0, flags, granule, self.serial, self.seq, 0, len(lacing)) + lacing
        body = b"".join(packets)
        crc = ogg_crc(head + body)
        self.f.write(head[:22] + struct.pack("<I", crc) + head[26:] + body)
        self.seq += 1

    def write(self, packet):
        n = opus_samples_48k(packet)
        if n <= 0 or len(packet) > 4000:
            return
        self.granule += n
        self.pending.append(packet)
        self.pending_bytes += len(packet) // 255 + 1
        if len(self.pending) >= 8 or self.pending_bytes >= 200:
            self.flush()

    def flush(self, last=False):
        if self.pending or last:
            self._page(self.pending, self.granule, 4 if last else 0)
            self.pending, self.pending_bytes = [], 0
            self.f.flush()

    def close(self):
        if not self.f.closed:
            self.flush(last=True)
            self.f.close()

    @property
    def seconds(self):
        return self.granule / 48000


def ogg_seconds(path):
    """Length of an Ogg Opus file from its last page, for a file whose recording was cut off by a restart."""
    with open(path, "rb") as fh:
        fh.seek(0, os.SEEK_END)
        size = fh.tell()
        fh.seek(max(0, size - 70000))
        tail = fh.read()
    at = tail.rfind(b"OggS")
    while at >= 0:
        if at + 14 <= len(tail):
            granule = struct.unpack("<q", tail[at + 6:at + 14])[0]
            if granule >= 0:
                return granule / 48000
        at = tail.rfind(b"OggS", 0, at)
    return 0.0


# ---- config ----------------------------------------------------------------------------------------------------
DEFAULTS = {
    "server": {"host": "0.0.0.0", "port": 8750, "data_dir": "data", "idle_finish_seconds": 600, "max_hours": 6,
               "keep_audio_days": 0, "max_upload_mb": 500, "loop_hours": 4},
    "app": {"key": ""},
    "transcribe": {"url": "", "model": "whisper-1", "key_env": "BAKTRAQ_TRANSCRIBE_KEY", "language": "",
                   "timeout_seconds": 1800, "retry_seconds": 60, "max_tries": 20, "by": "server", "hold_minutes": 30},
    "email": {"enabled": False, "host": "", "port": 587, "starttls": True, "user": "",
              "password_env": "BAKTRAQ_SMTP_PASSWORD", "from": "", "to": "", "attach_audio": False},
}


def load_config(path):
    path = Path(path)
    if not path.exists():
        raise ConfigError("No config file at %s. Copy config.example.toml to config.toml and edit it." % path)
    try:
        raw = tomllib.loads(path.read_text(encoding="utf-8"))
    except tomllib.TOMLDecodeError as e:
        raise ConfigError("config: %s" % e)
    cfg = {section: dict(values, **raw.get(section, {})) for section, values in DEFAULTS.items()}
    gadgets = {}
    for item in raw.get("gadget", []):
        name, key = str(item.get("name", "")).strip(), str(item.get("key", "")).strip()
        if not re.fullmatch(r"[A-Za-z0-9_-]{1,32}", name):
            raise ConfigError("config: a gadget needs a short name (letters, digits, - and _).")
        if name in gadgets:
            raise ConfigError("config: two gadgets are called %s." % name)
        check_key(key, "gadget %s" % name)
        gadgets[name] = key
    if not gadgets:
        raise ConfigError("config: add at least one [[gadget]] with a name and a key (make a key with: newkey).")
    if cfg["transcribe"]["by"] not in ("server", "phone"):
        raise ConfigError('config: [transcribe] by must be "server" or "phone".')
    if len(set(gadgets.values())) != len(gadgets):
        raise ConfigError("config: every gadget needs its own key.")
    cfg["gadgets"] = gadgets
    if cfg["app"]["key"]:
        check_key(cfg["app"]["key"], "the app")
        if cfg["app"]["key"] in gadgets.values():
            raise ConfigError("config: the app key must differ from the gadget keys.")
    if cfg["email"]["enabled"]:
        for field in ("host", "from", "to"):
            if not cfg["email"][field]:
                raise ConfigError("config: email is on but [email] %s is empty." % field)
    data = Path(cfg["server"]["data_dir"])
    cfg["server"]["data_dir"] = data if data.is_absolute() else path.resolve().parent / data
    return cfg


def check_key(key, whose):
    if len(key) < MIN_KEY_LENGTH or "CHANGE" in key.upper() or len(set(key)) < 8:
        raise ConfigError("config: the key for %s is missing, too short or still the example. Make one with: newkey" % whose)


# ---- recordings ------------------------------------------------------------------------------------------------
def clock(seconds):
    seconds = int(seconds)
    return "%d:%02d:%02d" % (seconds // 3600, seconds % 3600 // 60, seconds % 60) if seconds >= 3600 else "%d:%02d" % (seconds // 60, seconds % 60)


def transcript_markdown(meta, text):
    when = time.strftime("%Y-%m-%d %H:%M", time.localtime(meta["started"]))
    title = " ".join(str(meta.get("title", "")).split())
    lines = ["# " + (title if title else "Recording %s" % when), ""]
    if title:
        lines.append("- Recorded: %s" % when)
    lines.append("- Length: %s" % clock(meta["seconds"]))
    lines.append("- Recorded on: %s" % ("the phone" if meta.get("source") == "phone" else "gadget %s" % meta.get("gadget", "")))
    if meta.get("marks"):
        lines.append("- Bookmarks: " + ", ".join(clock(m) for m in meta["marks"]))
    lines += ["", "## Transcript", "", text.strip() if text and text.strip() else "_No speech was found in this recording._", ""]
    return "\n".join(lines)


class _TooLarge(web.HTTPClientError):
    status_code = 413


_FAILS = {400: web.HTTPBadRequest, 401: web.HTTPUnauthorized, 404: web.HTTPNotFound, 409: web.HTTPConflict, 413: _TooLarge}


def api_fail(status, code, sentence):
    """An error for the phone app: JSON with a plain sentence and a short code. Raise what this returns."""
    return _FAILS[status](text=json.dumps({"error": sentence, "code": code}), content_type="application/json")


def parse_when(text):
    """'2026-12-24T17:30:00Z' -> seconds since 1970, or None."""
    try:
        return int(datetime.fromisoformat(str(text).strip().replace("Z", "+00:00")).timestamp())
    except (ValueError, OverflowError, OSError):
        return None


def piece_id(rid, first):
    """The id of a recording's later piece: the gadget's id plus the number of the piece's first packet."""
    joined = "%s%08x" % (rid, first)
    return joined if len(joined) <= 32 else hashlib.sha256(joined.encode()).hexdigest()[:32]


class Session:
    """One piece of a gadget's recording being received. `first` is the number of its first packet."""

    def __init__(self, folder, rid, gadget, rate, first=0, loop=False):
        self.rid, self.gadget, self.started = rid, gadget, time.time()
        self.rate, self.loop, self.loop_marks = rate, loop, []
        self.id = rid if first == 0 else piece_id(rid, first)
        self.path = folder / ("%s_%s.ogg" % (time.strftime("%Y-%m-%d_%H%M%S", time.localtime(self.started)), self.id))
        self.ogg = OggOpus(self.path, rate)
        self.marks, self.last_seen, self.sockets = [], time.time(), 0
        self.first, self.next, self.skip, self.ended_ago = first, first, 0, None

    def take(self, packet):
        if self.skip > 0:          # the gadget is sending again what we already hold
            self.skip -= 1
            return
        self.ogg.write(packet)
        self.next += 1


class Receiver:
    def __init__(self, cfg):
        self.cfg = cfg
        self.folder = Path(cfg["server"]["data_dir"]) / "recordings"
        self.folder.mkdir(parents=True, exist_ok=True)
        try:
            os.chmod(self.folder, 0o700)
        except OSError:
            pass
        self.sessions = {}
        self.sockets = set()    # open gadget connections, closed at once when the server stops
        self.wake = asyncio.Event()
        self.next_try = {}
        self.seen = {}          # gadget name -> when it last talked to us (since this start)
        self.busy = set()       # recordings the worker is on right now
        self.held = {}          # gadget recording id -> number of packets held, over all its finished pieces
        self.loop_folder = Path(cfg["server"]["data_dir"]) / "loop"     # pieces of loops: a rolling window, not recordings
        self.loop_folder.mkdir(exist_ok=True)
        for meta_path in list(self.folder.glob("*.json")) + list(self.loop_folder.glob("*.json")):
            try:
                meta = json.loads(meta_path.read_text(encoding="utf-8"))
                rid, end = str(meta["rid"]), int(meta["from"]) + int(meta["packets"])
            except (OSError, ValueError, KeyError, TypeError):
                continue
            self.held[rid] = max(self.held.get(rid, 0), end)
        self.state_path = Path(cfg["server"]["data_dir"]) / "state.json"
        try:
            self.state = json.loads(self.state_path.read_text(encoding="utf-8"))
        except (OSError, ValueError):
            self.state = {}

    # ---- who turns a gadget's recording into text: this server, or the phone -----------------------------------
    def transcriber(self):
        mode = self.state.get("transcriber") or self.cfg["transcribe"]["by"]
        return "phone" if mode == "phone" else "server"

    def set_transcriber(self, mode):
        self.state["transcriber"] = mode
        tmp = self.state_path.with_suffix(".json.tmp")
        tmp.write_text(json.dumps(self.state), encoding="utf-8")
        os.replace(tmp, self.state_path)
        self.wake.set()

    def hold_left(self, meta):
        """Seconds a finished gadget recording still waits for the phone to transcribe it; 0 when it does not wait."""
        if self.transcriber() != "phone" or meta.get("status") != "recorded" or meta.get("source", "gadget") != "gadget":
            return 0
        until = float(meta.get("ready", 0)) + float(self.cfg["transcribe"]["hold_minutes"]) * 60
        return max(0, int(until - time.time() + 0.999))

    # ---- who is calling ---------------------------------------------------------------------------------------
    @staticmethod
    def bearer(request):
        value = request.headers.get("Authorization", "")
        return value[7:].strip() if value[:7].lower() == "bearer " else ""

    async def gadget_name(self, request):
        supplied = self.bearer(request)
        found = None
        for name, key in self.cfg["gadgets"].items():
            if supplied and secrets.compare_digest(supplied.encode(), key.encode()):
                found = name
        if found is None:
            await asyncio.sleep(1)
            raise web.HTTPUnauthorized(text="Unknown gadget key.")
        self.seen[found] = time.time()
        return found

    async def require_app(self, request):
        key, supplied = self.cfg["app"]["key"], self.bearer(request)
        if not key:
            raise api_fail(404, "NOT_FOUND", "The app's access is switched off on this server.")
        if not supplied or not secrets.compare_digest(supplied.encode(), key.encode()):
            await asyncio.sleep(1)
            raise api_fail(401, "BAD_KEY", "That key is not this server's app key.")

    # ---- the gadget's connection ------------------------------------------------------------------------------
    async def record(self, request):
        gadget = await self.gadget_name(request)
        ws = web.WebSocketResponse(heartbeat=30, max_msg_size=64 * 1024)
        await ws.prepare(request)
        max_seconds = float(self.cfg["server"]["max_hours"]) * 3600
        session = None
        got = 0
        self.sockets.add(ws)
        try:
            async for msg in ws:
                if msg.type == WSMsgType.BINARY:
                    if session and session.loop and session.ogg.seconds >= LOOP_PIECE_SECONDS:
                        session = self.next_loop_piece(session)
                    if session and session.ogg.seconds < max_seconds:
                        session.take(msg.data)
                        session.last_seen = self.seen[gadget] = time.time()
                        got += 1
                        if got % HAVE_EVERY == 0:      # tell the gadget what is safely here
                            session.ogg.flush()
                            await ws.send_json({"type": "have", "packets": session.next})
                elif msg.type == WSMsgType.TEXT:
                    try:
                        data = json.loads(msg.data)
                    except ValueError:
                        continue
                    kind = data.get("type") if isinstance(data, dict) else None
                    if kind == "start" and session is None:
                        rid = str(data.get("id", ""))
                        if not ID_RE.match(rid):
                            break
                        session = self.sessions.get(rid)
                        if session is not None and session.gadget != gadget:
                            session = None
                            break
                        first = data.get("from")
                        first = first if isinstance(first, int) and not isinstance(first, bool) and 0 <= first < 2 ** 31 else None
                        if session is None:
                            if sum(1 for s in self.sessions.values() if s.gadget == gadget) >= MAX_LIVE_PER_GADGET:
                                break
                            rate = data.get("sample_rate") if data.get("sample_rate") in RATES else 16000
                            held = self.held.get(rid, 0)       # from pieces of this recording finished earlier
                            loop = data.get("loop") is True
                            session = self.sessions[rid] = Session(self.loop_folder if loop else self.folder, rid, gadget, rate,
                                                                   max(held, first or 0), loop)
                            log("%s started %s%s%s" % (gadget, "loop " if loop else "", rid, " (a later piece)" if held else ""))
                        else:
                            held = session.next
                            log("%s resumed %s at %ds" % (gadget, rid, session.ogg.seconds))
                        if first is not None:
                            session.skip = max(0, held - first)
                            session.next = max(held, first)    # packets between `held` and `first` are lost for good
                        ago = data.get("ended_ago")
                        if isinstance(ago, (int, float)) and not isinstance(ago, bool) and 0 <= ago < 10 * 365 * 86400:
                            session.ended_ago = float(ago)
                        session.sockets += 1
                        session.last_seen = time.time()
                        await ws.send_json({"type": "recording", "id": rid, "seconds": int(session.ogg.seconds), "packets": held})
                    elif kind == "mark" and session and session.loop:
                        # In a loop a mark says what to keep. This server only notes it; the phone app acts on it.
                        what = data.get("kind") if data.get("kind") in ("begin", "end", "bookmark") else "keep"
                        if session.skip == 0:
                            session.loop_marks.append({"at": int(session.ogg.seconds), "kind": what})
                    elif kind == "mark" and session:
                        at = int(session.ogg.seconds)
                        if session.skip == 0 and at not in session.marks[-1:]:
                            session.marks.append(at)
                    elif kind == "stop" and session:
                        seconds = self.finish(session)
                        await ws.send_json({"type": "saved", "seconds": seconds})
                        session = None
                        break
                elif msg.type in (WSMsgType.CLOSE, WSMsgType.CLOSED, WSMsgType.ERROR):
                    break
        finally:
            if session:
                session.sockets -= 1
                session.last_seen = time.time()
                session.ogg.flush()
            self.sockets.discard(ws)
            await ws.close()
        return ws

    def next_loop_piece(self, session):
        """Close the piece a loop is being written to and carry on in a new one, on the same connection."""
        sockets = session.sockets
        self.finish(session)
        piece = self.sessions[session.rid] = Session(self.loop_folder, session.rid, session.gadget, session.rate, session.next, True)
        piece.sockets, piece.ended_ago = sockets, session.ended_ago
        return piece

    def finish(self, session):
        self.sessions.pop(session.rid, None)
        session.ogg.close()
        seconds = int(session.ogg.seconds)
        packets = session.next - session.first
        self.held[session.rid] = max(self.held.get(session.rid, 0), session.next)
        if packets == 0 or (seconds < MIN_SECONDS and session.first == 0):
            # nothing new (the gadget sent again what we hold), or a first piece too short to be a recording
            session.path.unlink(missing_ok=True)
            log("dropped %s: %s" % (session.id, "nothing new" if packets == 0 else "%ds is too short" % seconds))
            return seconds
        started = session.started if session.ended_ago is None else time.time() - session.ended_ago - session.ogg.seconds
        meta = {"id": session.id, "source": "gadget", "gadget": session.gadget, "seconds": seconds, "marks": session.marks,
                "started": int(started), "rid": session.rid, "from": session.first, "packets": packets}
        if session.first:
            meta["continues"] = session.rid
        if session.loop:
            # A piece of a loop: kept for [server] loop_hours, never transcribed or mailed.
            meta.update(status="loop", loop=True, loop_marks=session.loop_marks)
            self.write_meta(session.path, meta)
            return seconds
        self.write_meta(session.path, meta)
        log("finished %s: %s, %d bytes" % (session.id, clock(seconds), session.path.stat().st_size))
        self.wake.set()
        return seconds

    def write_meta(self, audio, meta):
        meta.setdefault("status", "recorded")
        meta.setdefault("ready", int(time.time()))
        meta["audio"] = audio.name
        meta["started_at"] = time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime(meta["started"]))
        tmp = audio.with_suffix(".json.tmp")
        tmp.write_text(json.dumps(meta), encoding="utf-8")
        os.replace(tmp, audio.with_suffix(".json"))

    # ---- after the recording: transcript, email ---------------------------------------------------------------
    async def transcribe(self, client, audio):
        t = self.cfg["transcribe"]
        headers = {}
        key = os.environ.get(t["key_env"], "") if t["key_env"] else ""
        if key:
            headers["Authorization"] = "Bearer " + key
        form = FormData()
        form.add_field("model", t["model"])
        form.add_field("response_format", "json")
        if t["language"]:
            form.add_field("language", t["language"])
        with open(audio, "rb") as fh:
            form.add_field("file", fh, filename=audio.name,
                           content_type=mimetypes.guess_type(audio.name)[0] or "application/octet-stream")
            async with client.post(t["url"], data=form, headers=headers,
                                   timeout=ClientTimeout(total=float(t["timeout_seconds"]))) as r:
                body = await r.text()
                if r.status != 200:
                    raise RuntimeError("the transcription address answered %d" % r.status)
        try:
            parsed = json.loads(body)
            return str(parsed.get("text", "")) if isinstance(parsed, dict) else body
        except ValueError:
            return body

    def send_email(self, meta, markdown, audio):
        e = self.cfg["email"]
        msg = EmailMessage()
        msg["From"], msg["To"] = e["from"], e["to"]
        msg["Subject"] = "Recording %s (%s)" % (time.strftime("%Y-%m-%d %H:%M", time.localtime(meta["started"])), clock(meta["seconds"]))
        msg.set_content(markdown)
        if e["attach_audio"] and audio.exists() and audio.stat().st_size < 20 * 1024 * 1024:
            kind = (mimetypes.guess_type(audio.name)[0] or "audio/ogg").split("/")
            msg.add_attachment(audio.read_bytes(), maintype=kind[0], subtype=kind[1], filename=audio.name)
        with smtplib.SMTP(e["host"], int(e["port"]), timeout=60) as smtp:
            if e["starttls"]:
                smtp.starttls()
            password = os.environ.get(e["password_env"], "") if e["password_env"] else ""
            if e["user"] and password:
                smtp.login(e["user"], password)
            smtp.send_message(msg)

    def save_transcript(self, meta_path, meta, text):
        for suffix, content in ((".txt", text.strip() + "\n"), (".md", transcript_markdown(meta, text))):
            tmp = meta_path.with_suffix(suffix + ".tmp")
            tmp.write_text(content, encoding="utf-8")
            os.replace(tmp, meta_path.with_suffix(suffix))

    async def process(self, client, meta_path):
        meta = json.loads(meta_path.read_text(encoding="utf-8"))
        audio = self.audio_of(meta_path, meta)
        if meta.get("status") == "recorded":
            if self.cfg["transcribe"]["url"]:
                text = await self.transcribe(client, audio)
                meta["status"] = "transcribed"
            else:
                text, meta["status"] = None, "saved"
            if text is not None:
                self.save_transcript(meta_path, meta, text)
            self.write_meta(audio, meta)
            log("%s: %s" % (meta["id"], meta["status"]))
        if self.cfg["email"]["enabled"] and not meta.get("emailed") and meta["status"] in ("transcribed", "saved"):
            md = meta_path.with_suffix(".md")
            body = md.read_text(encoding="utf-8") if md.exists() else transcript_markdown(meta, "(No transcript: transcription is switched off.)")
            await asyncio.to_thread(self.send_email, meta, body, audio)
            meta["emailed"] = True
            self.write_meta(audio, meta)
            log("%s: emailed" % meta["id"])

    def needs_work(self, meta):
        if meta.get("status") == "recorded":
            return self.hold_left(meta) == 0
        return bool(self.cfg["email"]["enabled"]) and not meta.get("emailed") and meta.get("status") in ("transcribed", "saved")

    async def tidy(self):
        now = time.time()
        idle = float(self.cfg["server"]["idle_finish_seconds"])
        for s in list(self.sessions.values()):
            if s.sockets <= 0 and now - s.last_seen > idle:
                self.finish(s)
        # a file left without its notes (the server restarted mid-recording): finish it from what is on disk
        live = {s.path for s in self.sessions.values()}
        for audio in self.folder.glob("*.ogg"):
            if audio in live or audio.with_suffix(".json").exists() or now - audio.stat().st_mtime < idle:
                continue
            seconds = int(ogg_seconds(audio))
            if seconds < MIN_SECONDS:
                audio.unlink(missing_ok=True)
                continue
            rid = audio.stem.rsplit("_", 1)[-1]
            self.write_meta(audio, {"id": rid if ID_RE.match(rid) else secrets.token_hex(6), "gadget": "unknown",
                                    "seconds": seconds, "marks": [], "started": int(audio.stat().st_mtime - seconds)})
            log("recovered a recording cut off by a restart: %s" % clock(seconds))
        loop_hours = float(self.cfg["server"]["loop_hours"])
        if loop_hours > 0:      # a loop only reaches back this far
            for audio in self.loop_folder.glob("*.ogg"):
                if audio not in live and now - audio.stat().st_mtime > loop_hours * 3600:
                    audio.unlink(missing_ok=True)
                    audio.with_suffix(".json").unlink(missing_ok=True)
        keep = float(self.cfg["server"]["keep_audio_days"])
        if keep > 0:
            for meta_path in self.folder.glob("*.json"):
                try:
                    audio = self.audio_of(meta_path, json.loads(meta_path.read_text(encoding="utf-8")))
                except (OSError, ValueError):
                    continue
                if audio.exists() and now - audio.stat().st_mtime > keep * 86400:
                    audio.unlink(missing_ok=True)

    async def worker(self, client):
        t = self.cfg["transcribe"]
        while True:
            try:
                await asyncio.wait_for(self.wake.wait(), timeout=min(30.0, float(t["retry_seconds"])))
            except asyncio.TimeoutError:
                pass
            self.wake.clear()
            try:
                await self.tidy()
                for meta_path in sorted(self.folder.glob("*.json")):
                    try:
                        meta = json.loads(meta_path.read_text(encoding="utf-8"))
                    except (OSError, ValueError):
                        continue
                    if not self.needs_work(meta) or time.time() < self.next_try.get(meta_path.name, 0):
                        continue
                    try:
                        self.busy.add(meta.get("id"))
                        await self.process(client, meta_path)
                        self.next_try.pop(meta_path.name, None)
                    except Exception as e:
                        try:    # read it again: a step before the failed one may already have been saved
                            meta = json.loads(meta_path.read_text(encoding="utf-8"))
                        except (OSError, ValueError):
                            continue
                        meta["tries"] = int(meta.get("tries", 0)) + 1
                        if meta["tries"] >= int(t["max_tries"]):
                            meta["status"] = "failed"
                        self.write_meta(self.audio_of(meta_path, meta), meta)
                        self.next_try[meta_path.name] = time.time() + float(t["retry_seconds"])
                        reason = str(e) if isinstance(e, RuntimeError) else type(e).__name__
                        log("%s: step failed (%s), try %d%s" % (meta.get("id"), reason, meta["tries"],
                                                               ", giving up" if meta["status"] == "failed" else ", will retry"))
                    finally:
                        self.busy.discard(meta.get("id"))
            except Exception as e:
                log("worker: %s" % type(e).__name__)

    # ---- the phone app's read-only API ------------------------------------------------------------------------
    def audio_of(self, meta_path, meta):
        name = str(meta.get("audio", ""))
        return self.folder / name if name and Path(name).name == name else meta_path.with_suffix(".ogg")

    def find(self, rid):
        if not ID_RE.match(rid):
            raise api_fail(404, "NOT_FOUND", "There is no such recording.")
        for meta_path in self.folder.glob("*_%s.json" % rid):
            return meta_path, json.loads(meta_path.read_text(encoding="utf-8"))
        raise api_fail(404, "NOT_FOUND", "There is no such recording.")

    def public(self, meta, meta_path):
        out = {"id": meta["id"], "source": meta.get("source", "gadget"), "gadget": meta.get("gadget", ""),
               "title": meta.get("title", ""), "started_at": meta.get("started_at", ""),
               "seconds": meta.get("seconds", 0), "bookmarks": meta.get("marks", []), "status": meta.get("status", ""),
               "has_transcript": meta_path.with_suffix(".txt").exists()}
        left = self.hold_left(meta)
        if left:
            audio = self.audio_of(meta_path, meta)
            out.update(status="waiting_for_phone", expires_in=left, bytes=audio.stat().st_size if audio.exists() else 0)
        return out

    def live(self):
        return [{"id": s.id, "gadget": s.gadget, "seconds": int(s.ogg.seconds)} for s in self.sessions.values()]

    async def api_status(self, request):
        await self.require_app(request)
        now, live = time.time(), self.live()
        gadgets = []
        for name in sorted(self.cfg["gadgets"]):
            recording = next(({"id": x["id"], "seconds": x["seconds"]} for x in live if x["gadget"] == name), None)
            seen = self.seen.get(name)
            gadgets.append({"name": name, "seen_seconds_ago": None if seen is None else max(0, int(now - seen)),
                            "recording": recording})
        waiting = 0
        for meta_path in self.folder.glob("*.json"):
            try:
                waiting += 1 if self.hold_left(json.loads(meta_path.read_text(encoding="utf-8"))) else 0
            except (OSError, ValueError):
                continue
        return web.json_response({"server": "baktraq", "api": 1, "transcription": bool(self.cfg["transcribe"]["url"]),
                                  "transcriber": self.transcriber(), "waiting_for_phone": waiting, "gadgets": gadgets})

    async def api_transcriber(self, request):
        """Choose who turns the gadget's recordings into text: {"mode": "phone"} or {"mode": "server"}."""
        await self.require_app(request)
        try:
            mode = (await request.json()).get("mode")
        except (ValueError, AttributeError):
            mode = None
        if mode not in ("phone", "server"):
            raise api_fail(400, "MISSING_FIELD", 'Send {"mode": "phone"} or {"mode": "server"}.')
        self.set_transcriber(mode)
        log("gadget recordings are now turned into text by the %s" % mode)
        return web.json_response({"transcriber": mode})

    async def api_transcript(self, request):
        """The phone hands in the text of a recording it transcribed itself."""
        await self.require_app(request)
        meta_path, meta = self.find(request.match_info["id"])
        try:
            body = await request.json()
            text = body["transcript"]
            if not isinstance(text, str):
                raise KeyError
        except (ValueError, KeyError, TypeError):
            raise api_fail(400, "MISSING_FIELD", 'Send {"transcript": "the text"}.')
        if meta.get("transcript_from") != "phone" and (meta["id"] in self.busy or meta_path.with_suffix(".txt").exists()):
            raise api_fail(409, "ALREADY_DONE", "The server has already turned this recording into text.")
        if isinstance(body.get("title"), str) and body["title"].strip():
            meta["title"] = " ".join(body["title"].split())[:200]
        meta.update(status="transcribed", transcript_from="phone")
        self.save_transcript(meta_path, meta, text)
        self.write_meta(self.audio_of(meta_path, meta), meta)
        self.next_try.pop(meta_path.name, None)
        log("%s: text handed in by the phone" % meta["id"])
        self.wake.set()
        return web.json_response({"id": meta["id"], "status": "transcribed"})

    async def api_list(self, request):
        await self.require_app(request)
        source, status = request.query.get("source", ""), request.query.get("status", "")
        try:
            limit = max(1, min(500, int(request.query.get("limit", "100"))))
        except ValueError:
            limit = 100
        items = []
        for meta_path in sorted(self.folder.glob("*.json"), reverse=True):
            try:
                meta = json.loads(meta_path.read_text(encoding="utf-8"))
            except (OSError, ValueError):
                continue
            if source in ("gadget", "phone") and meta.get("source", "gadget") != source:
                continue
            item = self.public(meta, meta_path)
            if status and item["status"] != status:
                continue
            items.append(item)
        items.sort(key=lambda item: item["started_at"], reverse=True)
        return web.json_response({"recordings": items[:limit], "recording_now": self.live()})

    async def api_one(self, request):
        await self.require_app(request)
        meta_path, meta = self.find(request.match_info["id"])
        txt, md = meta_path.with_suffix(".txt"), meta_path.with_suffix(".md")
        out = self.public(meta, meta_path)
        out["transcript"] = txt.read_text(encoding="utf-8").strip() if txt.exists() else ""
        out["transcript_markdown"] = md.read_text(encoding="utf-8") if md.exists() else ""
        return web.json_response(out)

    async def api_audio(self, request):
        await self.require_app(request)
        meta_path, meta = self.find(request.match_info["id"])
        audio = self.audio_of(meta_path, meta)
        if not audio.exists():
            raise api_fail(404, "NOT_FOUND", "The audio for this recording is no longer kept.")
        return web.FileResponse(audio, headers={"Content-Type": mimetypes.guess_type(audio.name)[0] or "application/octet-stream"})

    async def api_upload(self, request):
        """A recording made on the phone. Sending the same client_id again returns the one already here."""
        await self.require_app(request)
        if not request.content_type.startswith("multipart/"):
            raise api_fail(400, "MISSING_FIELD", "Send the recording as a form with an audio file.")
        limit = int(float(self.cfg["server"]["max_upload_mb"]) * 1024 * 1024)
        fields, part_path, suffix, size = {}, None, "", 0
        try:
            reader = await request.multipart()
            while True:
                part = await reader.next()
                if part is None:
                    break
                if part.name == "audio" and part_path is None:
                    suffix = Path(part.filename or "").suffix.lower()
                    if suffix not in UPLOAD_TYPES:
                        raise api_fail(400, "BAD_FILE", "That kind of file is not accepted. Use one of: %s."
                                       % ", ".join(t[1:] for t in UPLOAD_TYPES))
                    part_path = self.folder / ("upload-%s.part" % secrets.token_hex(8))
                    with open(part_path, "wb") as fh:
                        while True:
                            chunk = await part.read_chunk(1 << 16)
                            if not chunk:
                                break
                            size += len(chunk)
                            if size > limit:
                                raise api_fail(413, "TOO_LARGE", "That recording is larger than this server accepts (%d MB)."
                                               % (limit // (1024 * 1024)))
                            fh.write(chunk)
                elif part.name in ("client_id", "started_at", "duration_sec", "title", "bookmarks", "transcript"):
                    raw = await part.read_chunk(2 * 1024 * 1024)
                    if not part.at_eof():
                        raise api_fail(413, "TOO_LARGE", "One of the text fields is too long.")
                    fields[part.name] = raw.decode("utf-8", "replace").strip()
                else:
                    await part.release()
            if part_path is None or size == 0:
                raise api_fail(400, "MISSING_FIELD", "The audio file is missing.")
            started = parse_when(fields.get("started_at", ""))
            if started is None:
                raise api_fail(400, "MISSING_FIELD", "started_at is missing or not a time like 2026-01-31T17:30:00Z.")
            try:
                seconds = max(0, int(float(fields.get("duration_sec", ""))))
            except ValueError:
                raise api_fail(400, "MISSING_FIELD", "duration_sec is missing or not a number.")
            client_id = fields.get("client_id", "")[:64]
            rid = hashlib.sha256(client_id.encode()).hexdigest()[:16] if client_id else secrets.token_hex(8)
            for existing in self.folder.glob("*_%s.json" % rid):
                meta = json.loads(existing.read_text(encoding="utf-8"))
                return web.json_response({"id": rid, "status": meta.get("status", ""), "already_here": True})
            marks = sorted({int(m) for m in re.findall(r"\d+", fields.get("bookmarks", ""))})[:500]
            audio = self.folder / ("%s_%s%s" % (time.strftime("%Y-%m-%d_%H%M%S", time.localtime(started)), rid, suffix))
            os.replace(part_path, audio)
            part_path = None
            meta = {"id": rid, "source": "phone", "gadget": "", "seconds": seconds, "marks": marks, "started": started,
                    "title": " ".join(fields.get("title", "").split())[:200]}
            if fields.get("transcript"):
                meta["status"] = "transcribed"
                meta["transcript_from"] = "phone"
                self.save_transcript(audio.with_suffix(".json"), meta, fields["transcript"])
            self.write_meta(audio, meta)
            log("received %s from the phone: %s, %d bytes%s" % (rid, clock(seconds), size,
                                                               ", with its transcript" if fields.get("transcript") else ""))
            self.wake.set()
            return web.json_response({"id": rid, "status": meta["status"]})
        finally:
            if part_path is not None:
                part_path.unlink(missing_ok=True)


RECEIVER = web.AppKey("receiver", Receiver)


async def health(request):
    return web.json_response({"ok": True})


def make_app(cfg):
    app = web.Application(client_max_size=1024 * 1024)
    rec = Receiver(cfg)
    app[RECEIVER] = rec
    app.router.add_get("/health", health)
    app.router.add_get("/record/", rec.record)
    app.router.add_get("/api/status", rec.api_status)
    app.router.add_post("/api/transcriber", rec.api_transcriber)
    app.router.add_post("/api/recordings/{id}/transcript", rec.api_transcript)
    app.router.add_post("/api/upload", rec.api_upload)
    app.router.add_get("/api/recordings", rec.api_list)
    app.router.add_get("/api/recordings/{id}", rec.api_one)
    app.router.add_get("/api/recordings/{id}/audio", rec.api_audio)

    async def background(app):
        client = ClientSession()
        task = asyncio.create_task(rec.worker(client))
        rec.wake.set()
        yield
        task.cancel()
        for s in list(rec.sessions.values()):
            rec.finish(s)
        await client.close()

    async def hang_up(app):
        # Without this a stopping server would keep gadget connections open for a while and throw away what
        # arrives on them. Closed at once, the gadget keeps the audio and sends it again later.
        for ws in list(rec.sockets):
            await ws.close(code=WSCloseCode.GOING_AWAY)

    app.on_shutdown.append(hang_up)
    app.cleanup_ctx.append(background)
    return app


def describe(cfg):
    t, e = cfg["transcribe"], cfg["email"]
    return ["Listening on %s:%s" % (cfg["server"]["host"], cfg["server"]["port"]),
            "Recordings in %s" % (Path(cfg["server"]["data_dir"]) / "recordings"),
            "Gadgets: %s" % ", ".join(sorted(cfg["gadgets"])),
            "Phone app API: %s" % ("on" if cfg["app"]["key"] else "off (no app key set)"),
            "Transcription: %s" % ("on, model %s%s" % (t["model"], "" if os.environ.get(t["key_env"] or "", "") else ", no key set (fine for a local model)") if t["url"] else "off"),
            "Email: %s" % ("on" if e["enabled"] else "off")]


def main(argv=None):
    p = argparse.ArgumentParser(prog="baktraq-server", description="baktraq receiver")
    sub = p.add_subparsers(dest="command", required=True)
    for name in ("run", "check"):
        s = sub.add_parser(name)
        s.add_argument("--config", default=os.environ.get("BAKTRAQ_CONFIG", "config.toml"))
    sub.add_parser("newkey")
    a = p.parse_args(argv)
    if a.command == "newkey":
        print(secrets.token_urlsafe(32))
        return 0
    try:
        cfg = load_config(a.config)
    except ConfigError as e:
        print(str(e), file=sys.stderr)
        return 2
    for line in describe(cfg):
        print(line)
    if a.command == "check":
        return 0
    web.run_app(make_app(cfg), host=cfg["server"]["host"], port=int(cfg["server"]["port"]), print=None)
    return 0


if __name__ == "__main__":
    sys.exit(main())
