# The gadget firmware

The software that runs on the gadget itself. Nothing private is compiled into it: no Wi-Fi name, no server address, no key. You give it those when you set it up.

**State:** it builds, it has been flashed to one real gadget with the [flasher](../flasher/), and that gadget recorded to both the [self-hosted server](../server/) and the [phone app](../app/). See "What has been tried" below for exactly what that covers.

## What it is built on

- **Hardware:** the AIPI-Lite, a pocket device with an ESP32-S3, 16 MB of flash, 8 MB of extra memory, a microphone, a speaker, a small screen, a battery and two buttons.
- **Base:** the open-source [xiaozhi-esp32](https://github.com/78/xiaozhi-esp32) voice firmware (MIT licence), at commit `c435f99`. baktraq is a patch on top of it plus a few files of its own.

## What baktraq changes

| Change | State |
|---|---|
| Recorder: hold the side button to start, hold again to stop; `REC` and a running time on the screen | runs on a real gadget; started from the test console, not yet by hand |
| Bookmarks: tap while recording | same |
| Audio goes out as it is recorded (Opus, about 2.5 KB a second) to the receiver you set | works to the server and to the phone app |
| Bridging a short drop in the connection from memory | written; not tried on purpose yet |
| Receiver address and gadget key kept in the settings area, set over USB or on the set-up page | USB works; the set-up page fields are written, not tried |
| No assistant server needed: the gadget starts as a recorder only and contacts nobody | works |
| Set-up hotspot is named `baktraq-XXXX` | written; not tried |
| Recording to the gadget's spare flash with no Wi-Fi, sent later | planned |
| Finding the phone by itself, without typing an address | planned |

Recording and talking to a voice assistant share one microphone, so the gadget does one at a time. With no assistant set, the talk button only shows a hint.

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

There is no ready-made bundle to download yet. Until there is, build one (next section).

## Building it

You need git, Docker and about 6 GB of disk.

```
cd firmware
./build.sh
python ../flasher/baktraq_flash.py make-bundle work/build-baktraq baktraq-firmware.zip --version 0.1.0
```

`build.sh` fetches xiaozhi-esp32 at the right commit, applies [patches/upstream.patch](patches/upstream.patch), adds the files in [src/](src/) and [components/](components/), and compiles in Espressif's own Docker image. `./build.sh test` also builds in a small serial console (`r` start or stop, `m` bookmark, `s` state) for testing without pressing buttons.

What is in this folder:

| Path | What |
|---|---|
| `patches/upstream.patch` | our changes to xiaozhi-esp32's own files |
| `src/main/baktraq_recorder.*` | the recorder |
| `src/main/baktraq_test_console.cc` | the test console (only in the test build) |
| `src/sdkconfig.defaults.baktraq*` | build settings: this board, English, no update server |
| `components/esp-wifi-connect/` | a copy of the [esp-wifi-connect](https://github.com/78/esp-wifi-connect) component (MIT, version 3.3.1) with two more fields on its set-up page: receiver address and gadget key |

## Settings the gadget keeps

All in its settings area, which a firmware update leaves alone:

| Setting | Stored as |
|---|---|
| Wi-Fi networks (up to 10) | `wifi` / `ssid`, `password`, `ssid1`, `password1`, ... |
| Receiver address (`ws://` or `wss://`) | `wifi` / `rec_url` |
| This gadget's key | `wifi` / `rec_key` |
| Volume | `audio` / `output_volume` |

The key and the Wi-Fi password are stored as plain text on the gadget, as on most small devices. Anyone holding the gadget and a USB cable can read them.

## What has been tried (24 December 2026, one gadget)

- Flashed with the flasher's first-install mode, settings written in the same go. All parts verified.
- Started, joined Wi-Fi, came up as a recorder with no assistant server and no update check.
- Two short recordings with a bookmark, started from the test console: one to the self-hosted server, one to the phone app. Both arrived whole, the right length, with the bookmark at the right second.

Not tried yet: the buttons by hand, what the screen shows, the set-up hotspot page, a dropped connection, long recordings, battery life.

## Not decided yet

- The licence for baktraq's own additions. xiaozhi-esp32 and esp-wifi-connect keep their MIT licences.
- Which other gadgets will be supported after the first one.
