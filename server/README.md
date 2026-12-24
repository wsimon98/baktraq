# The baktraq receiver

A small server you run yourself. The gadget streams a recording to it. The server saves the audio, has it turned into text, keeps the transcript as a Markdown file and can email it to you.

It is one Python file with one dependency.

> **Status:** built and tested with a pretend gadget, and it has received recordings from a real gadget running the [firmware](../firmware/): live, kept on the gadget and sent later, and one where the server was stopped part-way (it arrived as two pieces that together were the whole recording). It has not been tried with a real speech-to-text service or real mail. See [what is tested](#what-is-tested).

## What it does

1. The gadget connects with its own key and sends audio as it records.
2. If the gadget loses its connection, it carries on with the same recording when it is back. Nothing is lost or doubled.
3. When the recording stops, the server writes an `.ogg` file (Opus audio, about 10 MB an hour).
4. It sends the file to the speech-to-text address you chose and saves the answer as a `.md` file next to the audio.
5. If you switched email on, it sends you the transcript.

A gadget that disappears mid-recording has its recording closed and processed after 10 minutes. A recording cut off by a server restart is recovered from what reached the disk.

## Set it up

You need Python 3.11 or newer.

```sh
pip install -r requirements.txt
cp config.example.toml config.toml
python baktraq_server.py newkey          # prints a key: paste it into config.toml as the gadget's key
python baktraq_server.py check           # reads config.toml and says what is switched on
python baktraq_server.py run
```

Recordings and transcripts go in `data/recordings/`.

### Turning speech into text

Set `[transcribe] url` in `config.toml` to any address that accepts the standard `/audio/transcriptions` form: a speech model running on your own machine, or a service you have an account with. If the address needs a key, put it in the environment variable `BAKTRAQ_TRANSCRIBE_KEY`, not in the file.

Leave the address empty and the server only saves the audio.

If the address is down, the server tries again every minute, 20 times, and keeps the audio either way.

### Email

Fill in `[email]` and set `enabled = true`. The mail password is read from the environment variable `BAKTRAQ_SMTP_PASSWORD`.

### With Docker

```sh
docker build -t baktraq-server .
docker run -d --name baktraq -p 8750:8750 -v /path/to/your/folder:/data baktraq-server
```

Put `config.toml` in that folder. In it, leave `data_dir = "data"`.

## Try it without the gadget

`tools/pretend_gadget.py` plays any Ogg Opus file into the server the way the gadget would.

```sh
export BAKTRAQ_GADGET_KEY=the-key-from-your-config
python tools/pretend_gadget.py ws://localhost:8750/record/ speech.ogg --drop
```

`--drop` hangs up half-way and reconnects, to show that a weak connection does not break a recording.

## Keeping it safe

- **Every gadget has its own key.** A wrong key is turned away before anything is stored. The server refuses to start with the example key or a short one.
- **Keys and transcripts are never written to the log.** The log holds recording ids, lengths and states only.
- **`config.toml` holds your keys.** Keep it private and out of any repository.
- **On your home network** plain `ws://` is fine.
- **Reachable from the internet?** Put it behind a reverse proxy that adds HTTPS (so the gadget uses `wss://`), and set `host = "127.0.0.1"`. Do not open the port to the internet directly.
- Limiting which networks a gadget may connect from ("trust this network" in the app) is planned, not built.

## For the phone app

Set `[app] key` and the app can read from the server and send it recordings made on the phone:

| Address | Gives |
|---|---|
| `GET /api/status` | each gadget: when it was last seen and whether it is recording now |
| `GET /api/recordings` | the list, newest first (`?source=gadget` or `?source=phone` to narrow it) |
| `GET /api/recordings/<id>` | one recording's details and its transcript |
| `GET /api/recordings/<id>/audio` | the audio file |
| `POST /api/upload` | takes a recording from the phone |
| `POST /api/transcriber` | chooses who transcribes the gadget's recordings: `{"mode": "phone"}` or `{"mode": "server"}` |
| `POST /api/recordings/<id>/transcript` | the phone hands in the text it made: `{"transcript": "..."}` |

All need the header `Authorization: Bearer <app key>`. A gadget key does not work here, and the app key cannot record as a gadget. With no app key set, these addresses are off. Errors come back as JSON with a plain sentence and a short code.

`POST /api/upload` is a form with the file as `audio` (m4a, mp3, wav, ogg, opus, webm, flac or mp4) and the fields `started_at` (like `2026-01-31T17:30:00Z`), `duration_sec`, and optionally `client_id`, `title`, `bookmarks` (seconds, comma separated) and `transcript`.

- If the phone sends its own `transcript`, the server keeps it and does not transcribe the audio again.
- Sending the same `client_id` twice does not make a second copy, so a retry after a lost connection is safe.

## Letting the phone do the transcribing

Set `by = "phone"` under `[transcribe]`, or flip the switch in the app. A finished gadget recording then waits (`waiting_for_phone`) for the app to fetch the audio, transcribe it on the phone and hand the text back. If the phone has not done so within `hold_minutes` (30), the server transcribes it itself, or just saves it if it has no speech-to-text address. Recordings the phone uploads are never held.

## How the gadget talks to it

The gadget opens a websocket to `/record/` with the header `Authorization: Bearer <gadget key>`.

| Gadget sends | Meaning |
|---|---|
| text `{"type":"start","id":"<8 to 32 hex characters>","sample_rate":16000,"frame_ms":60}` | first message, and again after every reconnect, with the same `id` |
| binary message | one Opus packet |
| text `{"type":"mark"}` | bookmark this moment |
| `"loop": true` in `start` | this is a loop, not a recording: see below |
| text `{"type":"stop"}` | finish |

| Server answers | Meaning |
|---|---|
| `{"type":"recording","id":"...","seconds":N}` | to `start`: N seconds are already held |
| `{"type":"saved","seconds":N}` | to `stop`: the recording is closed |

### Loops

The gadget can record without an end (a loop). This server stores a loop in pieces of 5 minutes under `data/loop/`, keeps them for `loop_hours` (4 unless you change it in `[server]`; 0 keeps everything), and never transcribes or mails them. The marks the gadget sends in a loop (keep, begin, end, bookmark) are written into each piece's notes. Turning those into recordings is the phone app's job today; this server does not do it yet.

## What is tested

`python -m unittest discover -s tests -v` runs 25 tests against a pretend gadget, a pretend phone app, a pretend speech-to-text service and a pretend mail server, all on the same computer:

- A recording with a dropped connection and a bookmark comes out as one valid Ogg Opus file of the right length, with a transcript and an email.
- A wrong or missing key is refused. One gadget cannot take over another's recording.
- A failing speech-to-text address is retried, and given up on after the limit, with the audio kept.
- With speech-to-text off, the audio is still saved.
- A gadget that never comes back, and a file left by a restart, are both finished and processed.
- Audio sent twice is stored once: a whole recording sent again, an overlap after a reconnect, and a recording that arrives in pieces. What the server holds is remembered over a restart.
- The server tells the gadget what it holds while audio comes in, and hangs up at once when it is stopped, so the gadget keeps what did not arrive.
- A recording made earlier gets its real start time.
- A loop is cut into pieces with its marks, never transcribed, carried on after a break, and trimmed to the loop window.
- A phone upload with its own transcript is kept as sent and not transcribed again; one without is transcribed; a repeat is not stored twice.
- Uploads with a wrong key, a wrong file type, missing fields or too large a file are refused and leave nothing behind.
- The status call shows each gadget and a recording in progress.
- In phone mode a gadget recording waits, the phone's text is kept and emailed, a phone that never comes is covered by the server, and the switch survives a restart.
- The example config is refused until its key is replaced; bad configs are refused with a reason.

Also done by hand: the real server was started, a 13-second spoken test file was played through it with `pretend_gadget.py --drop`, and `ffmpeg` decoded the result cleanly at 13.3 seconds.

**Not tested yet:** a real gadget, the real phone app, a real speech-to-text service, a real mail server, the Docker file, and long recordings (hours).
