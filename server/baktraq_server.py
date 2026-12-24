#!/usr/bin/env python3
"""baktraq receiver: a small server you run yourself. The gadget streams a recording to it; it writes an
Ogg Opus file, has it turned into text by any standard /audio/transcriptions address, saves the transcript
as Markdown and can email it.

The gadget's connection:  ws(s)://<this server>/record/     header  Authorization: Bearer <gadget key>
    text   {"type":"start","id":"<8-32 hex>","sample_rate":16000,"frame_ms":60}   first, and again after a reconnect
    binary one Opus packet per message
    text   {"type":"mark"}       bookmark "now"
    text   {"type":"stop"}       finish; the server answers {"type":"saved","seconds":N}
The server answers "start" with {"type":"recording","id":...,"seconds":<already held>}, so a gadget that lost
its connection carries on with the same id and nothing is lost or doubled.

Commands:  run [--config config.toml]   start the server
           check [--config ...]         read the config and say what is switched on (no keys shown)
           newkey                       print a fresh random key

Nothing that was said is ever written to the log, and neither are keys.
"""
import argparse
import asyncio
import json
import os
import re
import secrets
import smtplib
import struct
import sys
import time
import tomllib
from email.message import EmailMessage
from pathlib import Path

from aiohttp import ClientSession, ClientTimeout, FormData, WSMsgType, web

ID_RE = re.compile(r"^[0-9a-f]{8,32}$")
MIN_SECONDS = 2
MAX_LIVE_PER_GADGET = 4
MIN_KEY_LENGTH = 24
RATES = (8000, 12000, 16000, 24000, 48000)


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
               "keep_audio_days": 0},
    "app": {"key": ""},
    "transcribe": {"url": "", "model": "whisper-1", "key_env": "BAKTRAQ_TRANSCRIBE_KEY", "language": "",
                   "timeout_seconds": 1800, "retry_seconds": 60, "max_tries": 20},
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
    lines = ["# Recording %s" % when, "", "- Length: %s" % clock(meta["seconds"]), "- Gadget: %s" % meta["gadget"]]
    if meta.get("marks"):
        lines.append("- Bookmarks: " + ", ".join(clock(m) for m in meta["marks"]))
    lines += ["", "## Transcript", "", text.strip() if text and text.strip() else "_No speech was found in this recording._", ""]
    return "\n".join(lines)


class Session:
    def __init__(self, folder, rid, gadget, rate):
        self.id, self.gadget, self.started = rid, gadget, time.time()
        self.path = folder / ("%s_%s.ogg" % (time.strftime("%Y-%m-%d_%H%M%S", time.localtime(self.started)), rid))
        self.ogg = OggOpus(self.path, rate)
        self.marks, self.last_seen, self.sockets = [], time.time(), 0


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
        self.wake = asyncio.Event()
        self.next_try = {}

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
        return found

    async def require_app(self, request):
        key, supplied = self.cfg["app"]["key"], self.bearer(request)
        if not key:
            raise web.HTTPNotFound()
        if not supplied or not secrets.compare_digest(supplied.encode(), key.encode()):
            await asyncio.sleep(1)
            raise web.HTTPUnauthorized(text="Unknown app key.")

    # ---- the gadget's connection ------------------------------------------------------------------------------
    async def record(self, request):
        gadget = await self.gadget_name(request)
        ws = web.WebSocketResponse(heartbeat=30, max_msg_size=64 * 1024)
        await ws.prepare(request)
        max_seconds = float(self.cfg["server"]["max_hours"]) * 3600
        session = None
        try:
            async for msg in ws:
                if msg.type == WSMsgType.BINARY:
                    if session and session.ogg.seconds < max_seconds:
                        session.ogg.write(msg.data)
                        session.last_seen = time.time()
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
                        if session is None:
                            if sum(1 for s in self.sessions.values() if s.gadget == gadget) >= MAX_LIVE_PER_GADGET:
                                break
                            rate = data.get("sample_rate") if data.get("sample_rate") in RATES else 16000
                            session = self.sessions[rid] = Session(self.folder, rid, gadget, rate)
                            log("%s started %s" % (gadget, rid))
                        else:
                            log("%s resumed %s at %ds" % (gadget, rid, session.ogg.seconds))
                        session.sockets += 1
                        session.last_seen = time.time()
                        await ws.send_json({"type": "recording", "id": rid, "seconds": int(session.ogg.seconds)})
                    elif kind == "mark" and session:
                        session.marks.append(int(session.ogg.seconds))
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
            await ws.close()
        return ws

    def finish(self, session):
        self.sessions.pop(session.id, None)
        session.ogg.close()
        seconds = int(session.ogg.seconds)
        if seconds < MIN_SECONDS:
            session.path.unlink(missing_ok=True)
            log("dropped %s: %ds is too short" % (session.id, seconds))
            return seconds
        self.write_meta(session.path, {"id": session.id, "gadget": session.gadget, "seconds": seconds,
                                       "marks": session.marks, "started": int(session.started)})
        log("finished %s: %s, %d bytes" % (session.id, clock(seconds), session.path.stat().st_size))
        self.wake.set()
        return seconds

    def write_meta(self, audio, meta):
        meta.setdefault("status", "recorded")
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
            form.add_field("file", fh, filename=audio.name, content_type="audio/ogg")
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
            msg.add_attachment(audio.read_bytes(), maintype="audio", subtype="ogg", filename=audio.name)
        with smtplib.SMTP(e["host"], int(e["port"]), timeout=60) as smtp:
            if e["starttls"]:
                smtp.starttls()
            password = os.environ.get(e["password_env"], "") if e["password_env"] else ""
            if e["user"] and password:
                smtp.login(e["user"], password)
            smtp.send_message(msg)

    async def process(self, client, meta_path):
        audio = meta_path.with_suffix(".ogg")
        meta = json.loads(meta_path.read_text(encoding="utf-8"))
        if meta.get("status") == "recorded":
            if self.cfg["transcribe"]["url"]:
                text = await self.transcribe(client, audio)
                meta["status"] = "transcribed"
            else:
                text, meta["status"] = None, "saved"
            if text is not None:
                tmp = audio.with_suffix(".md.tmp")
                tmp.write_text(transcript_markdown(meta, text), encoding="utf-8")
                os.replace(tmp, audio.with_suffix(".md"))
            self.write_meta(audio, meta)
            log("%s: %s" % (meta["id"], meta["status"]))
        if self.cfg["email"]["enabled"] and not meta.get("emailed") and meta["status"] in ("transcribed", "saved"):
            md = audio.with_suffix(".md")
            body = md.read_text(encoding="utf-8") if md.exists() else transcript_markdown(meta, "(No transcript: transcription is switched off.)")
            await asyncio.to_thread(self.send_email, meta, body, audio)
            meta["emailed"] = True
            self.write_meta(audio, meta)
            log("%s: emailed" % meta["id"])

    def needs_work(self, meta):
        if meta.get("status") == "recorded":
            return True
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
        keep = float(self.cfg["server"]["keep_audio_days"])
        if keep > 0:
            for audio in self.folder.glob("*.ogg"):
                if audio not in live and audio.with_suffix(".json").exists() and now - audio.stat().st_mtime > keep * 86400:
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
                        self.write_meta(meta_path.with_suffix(".ogg"), meta)
                        self.next_try[meta_path.name] = time.time() + float(t["retry_seconds"])
                        reason = str(e) if isinstance(e, RuntimeError) else type(e).__name__
                        log("%s: step failed (%s), try %d%s" % (meta.get("id"), reason, meta["tries"],
                                                               ", giving up" if meta["status"] == "failed" else ", will retry"))
            except Exception as e:
                log("worker: %s" % type(e).__name__)

    # ---- the phone app's read-only API ------------------------------------------------------------------------
    def find(self, rid):
        if not ID_RE.match(rid):
            raise web.HTTPNotFound()
        for meta_path in self.folder.glob("*_%s.json" % rid):
            return meta_path, json.loads(meta_path.read_text(encoding="utf-8"))
        raise web.HTTPNotFound()

    @staticmethod
    def public(meta, has_transcript):
        return {"id": meta["id"], "gadget": meta.get("gadget", ""), "started_at": meta.get("started_at", ""),
                "seconds": meta.get("seconds", 0), "bookmarks": meta.get("marks", []), "status": meta.get("status", ""),
                "has_transcript": has_transcript}

    async def api_list(self, request):
        await self.require_app(request)
        items = []
        for meta_path in sorted(self.folder.glob("*.json"), reverse=True):
            try:
                meta = json.loads(meta_path.read_text(encoding="utf-8"))
            except (OSError, ValueError):
                continue
            items.append(self.public(meta, meta_path.with_suffix(".md").exists()))
        live = [{"id": s.id, "gadget": s.gadget, "seconds": int(s.ogg.seconds)} for s in self.sessions.values()]
        return web.json_response({"recordings": items[:500], "recording_now": live})

    async def api_one(self, request):
        await self.require_app(request)
        meta_path, meta = self.find(request.match_info["id"])
        md = meta_path.with_suffix(".md")
        out = self.public(meta, md.exists())
        out["transcript_markdown"] = md.read_text(encoding="utf-8") if md.exists() else ""
        return web.json_response(out)

    async def api_audio(self, request):
        await self.require_app(request)
        meta_path, _ = self.find(request.match_info["id"])
        audio = meta_path.with_suffix(".ogg")
        if not audio.exists():
            raise web.HTTPNotFound()
        return web.FileResponse(audio, headers={"Content-Type": "audio/ogg"})


RECEIVER = web.AppKey("receiver", Receiver)


async def health(request):
    return web.json_response({"ok": True})


def make_app(cfg):
    app = web.Application(client_max_size=1024 * 1024)
    rec = Receiver(cfg)
    app[RECEIVER] = rec
    app.router.add_get("/health", health)
    app.router.add_get("/record/", rec.record)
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
