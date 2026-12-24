# The gadget firmware

The software that runs on the gadget itself. Nothing private is compiled into it: no Wi-Fi name, no server address, no key. You give it those when you set it up.

**State:** it builds, it has been flashed to one real gadget with the [flasher](../flasher/), and that gadget recorded to both the [self-hosted server](../server/) and the [phone app](../app/), with and without Wi-Fi. See "What has been tried" below for exactly what that covers. Nobody has pressed the buttons or looked at the screen by hand yet.

## What it is built on

- **Hardware:** the AIPI-Lite, a pocket device with an ESP32-S3, 16 MB of flash, 8 MB of extra memory, a microphone, a speaker, a small screen, a battery and two buttons.
- **Base:** the open-source [xiaozhi-esp32](https://github.com/78/xiaozhi-esp32) voice firmware (MIT licence), at commit `c435f99`. baktraq is a patch on top of it plus a few files of its own.

## What baktraq changes

| Change | State |
|---|---|
| Recorder: hold the side button to start, hold again to stop | works on a real gadget; started from the test console, not yet by hand |
| Bookmarks: tap while recording | same |
| Its own screen: black with the icon when idle, a red frame and the running time while recording | drawn as shown below (read back from the gadget over USB); not yet looked at on the glass |
| Audio goes out as it is recorded (Opus, about 2.7 KB a second) to the receiver you set | works to the server and to the phone app |
| Nothing is forgotten until the receiver says it holds it; after a drop the gadget sends that part again | works; tried by stopping the receiver in the middle of a recording |
| No receiver in reach: the recording is kept on the gadget (about 45 minutes fit) and sent when one answers | works: no Wi-Fi at all, receiver switched off, receiver lost part-way, and a restart in the middle of a recording |
| Finding the phone by itself: set the receiver to `auto` | works on a home Wi-Fi; on the phone's own hotspot it is written, not tried |
| Receiver address and gadget key kept in the settings area, set over USB or on the set-up page | USB works; the set-up page fields are written, not tried |
| No assistant server needed: the gadget starts as a recorder only and contacts nobody | works |
| Set-up hotspot is named `baktraq-XXXX` | written; not tried |
| Sending to the phone over Bluetooth, with no Wi-Fi anywhere | planned |

Recording and talking to a voice assistant share one microphone, so the gadget does one at a time. With no assistant set, the talk button only shows a hint.

## The screen

| Idle | Recording | A bookmark |
|---|---|---|
| ![idle](img/screen-idle.png) | ![recording](img/screen-recording.png) | ![bookmark](img/screen-bookmark.png) |

- **Idle:** black, the icon, the battery in the corner. A quiet line at the bottom appears only when there is something to say: `2 waiting` (recordings kept on the gadget), `Sending...`, `No Wi-Fi`.
- **Recording:** a red frame that slowly breathes, and the running time. The bottom line says where the audio is going: `REC` in red (to the receiver, live), `REC  on gadget` in amber (being kept on the gadget), `REC  connecting` in grey (still looking for the receiver).
- **After a recording:** `Saved 1:23`, `Kept on gadget 1:23`, or `Storage full. Kept 44:10`.
- Wi-Fi set-up and the voice assistant keep the base firmware's own screens.

The pictures are what the firmware draws, read back over USB from a real gadget with [tools/screen_shot.py](tools/screen_shot.py).

## When the receiver is out of reach

1. A new recording waits 8 seconds for the receiver (3 if there is no Wi-Fi at all). A running one that loses its receiver waits 20 seconds.
2. Then the recording moves to the gadget's own storage, and everything after that is written straight to it. Recording never stops for this.
3. Whenever a receiver answers again, the gadget sends what it kept, oldest first, and deletes each recording only after the receiver said `saved`. It tries when Wi-Fi comes back, after every recording, and otherwise every 30 seconds, slowing down to every 5 minutes.
4. The receiver gets the real time of the recording, because the gadget says how long ago it ended. If the gadget lost power in between it cannot know, and the receiver uses the time of arrival instead.
5. A recording that the receiver got only part of arrives as a second piece that continues the first. See [docs/protocol.md](../docs/protocol.md).

Kept recordings survive a restart and a firmware update. When the storage is full the recording stops and says so.

## Buttons

| Button | Press | Does |
|---|---|---|
| Side | hold | start or stop a recording |
| Side | tap | while recording: drop a bookmark. Otherwise: talk to the assistant, if one is set |
| Side | double tap | volume |
| Side | four quick taps | open Wi-Fi set-up |
| Power | tap | wake the screen |
| Power | hold | switch off |

## Installing it

Use the [flasher](../flasher/): one bundle, one command, on Windows or Linux. It can write your Wi-Fi and receiver settings in the same go, so the gadget works as soon as it restarts.

The first install must be a full one (`--full`): baktraq uses its own layout of the gadget's flash, with room for kept recordings.

There is no ready-made bundle to download yet. Until there is, build one (next section).

## Building it

You need git, Docker and about 6 GB of disk.

```
cd firmware
./build.sh
python ../flasher/baktraq_flash.py make-bundle work/build-baktraq baktraq-firmware.zip --version 0.2.0
```

`build.sh` fetches xiaozhi-esp32 at the right commit, applies [patches/upstream.patch](patches/upstream.patch), adds the files in [src/](src/) and [components/](components/), and compiles in Espressif's own Docker image.

`./build.sh test` also builds in a small console on the USB serial port, for testing without pressing buttons: `r` start or stop, `m` bookmark, `s` state, `u` send what is kept now, `d` delete what is kept, `p` print the screen (turn it into a picture with [tools/screen_shot.py](tools/screen_shot.py)).

What is in this folder:

| Path | What |
|---|---|
| `patches/upstream.patch` | our changes to xiaozhi-esp32's own files |
| `src/main/baktraq_recorder.*` | the recorder: sending live, sending again, handing over to storage |
| `src/main/baktraq_store.*` | recordings kept on the gadget's flash |
| `src/main/baktraq_find.*` | finding the phone on the local network |
| `src/main/baktraq_screen.*`, `baktraq_logo.c` | the screen; the icon is generated by `tools/make_logo.py` |
| `src/main/baktraq_test_console.cc` | the test console (only in the test build) |
| `src/partitions/v2/16m_baktraq.csv` | the flash layout: a smaller assets area and 7 MB for kept recordings |
| `src/sdkconfig.defaults.baktraq*` | build settings: this board, English, no update server |
| `components/esp-wifi-connect/` | a copy of the [esp-wifi-connect](https://github.com/78/esp-wifi-connect) component (MIT, version 3.3.1) with two more fields on its set-up page: receiver address and gadget key |
| `tools/` | `make_logo.py` (icon to C file), `screen_shot.py` (test console output to picture) |

## Settings the gadget keeps

All in its settings area, which a firmware update leaves alone:

| Setting | Stored as |
|---|---|
| Wi-Fi networks (up to 10) | `wifi` / `ssid`, `password`, `ssid1`, `password1`, ... |
| Receiver: an address (`ws://` or `wss://`), or `auto` to find the phone app | `wifi` / `rec_url` |
| With `auto`: the address that worked last | `wifi` / `rec_last` |
| This gadget's key | `wifi` / `rec_key` |
| Volume | `audio` / `output_volume` |

The key and the Wi-Fi password are stored as plain text on the gadget, as on most small devices. Anyone holding the gadget and a USB cable can read them.

## What has been tried (24 December 2026, one gadget)

All recordings were started from the test console over USB, 10 to 40 seconds long.

- Flashed with the flasher: first install with settings in the same go, then updates that kept the settings and the kept recordings.
- Started, joined Wi-Fi, came up as a recorder with no assistant server and no update check.
- Live to the self-hosted server and to the phone app: arrived whole, the right length, bookmark at the right second.
- Receiver switched off before recording: kept on the gadget, sent by itself when the receiver came back, right length, right bookmark, right start time.
- Receiver stopped in the middle of a recording: the gadget noticed, kept the rest, and later delivered it as a second piece. The two pieces together were exactly the recording: nothing missing, nothing twice.
- No Wi-Fi at all: recorded to the gadget, delivered to the phone after Wi-Fi was back.
- Gadget restarted in the middle of a recording kept on the gadget: what was recorded up to the restart was delivered afterwards.
- `auto`: the gadget found the phone on a home Wi-Fi, both while recording and while idle.
- The screen as drawn by the firmware, read back over USB (pictures above).

Not tried yet: the buttons by hand, the screen on the glass, the set-up hotspot page, `auto` on the phone's own hotspot, a phone walking out of Wi-Fi range (as opposed to its app stopping), recordings longer than a minute, a full storage, battery life.

## Not decided yet

- The licence for baktraq's own additions. xiaozhi-esp32 and esp-wifi-connect keep their MIT licences.
- Which other gadgets will be supported after the first one.
