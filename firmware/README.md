# The gadget firmware

The software that runs on the gadget itself. **Its source is not in this repository yet.** It is being tested in private first and will be published here once it has been flashed and used on a real gadget.

This page says what it will be.

## What it is built on

- **Hardware:** a pocket device with an ESP32-S3, 16 MB of flash, extra memory (PSRAM), a microphone, a speaker, a small screen, a battery and two buttons.
- **Base:** the open-source [xiaozhi-esp32](https://github.com/78/xiaozhi-esp32) voice firmware (MIT licence). baktraq adds the recorder and changes how the gadget is set up.

## What baktraq adds

| Feature | State |
|---|---|
| Record button: hold to start, hold again to stop, `REC` and a running time on the screen | being built in the private test build; not flashed yet |
| Bookmarks: tap while recording | being built in the private test build; not flashed yet |
| Bridging a dropped connection: audio waits in memory (about 10 minutes) and is sent after the reconnect | being built in the private test build; not flashed yet |
| Several remembered Wi-Fi networks, with one preferred | working in the private build |
| Recording to the gadget's spare flash with no Wi-Fi at all (about 45 minutes), sent later | planned |
| A wake word you choose | planned |

Recording and talking to a voice assistant share one microphone, so the gadget does one at a time.

## Buttons (may still change)

| Button | Press | Does |
|---|---|---|
| Side | tap | talk to the assistant; while recording, drop a bookmark |
| Side | double tap | volume |
| Side | hold | start or stop a recording |
| Side | four quick taps | open Wi-Fi set-up |
| Power | tap | wake the screen |
| Power | hold | switch off |

## How the public firmware differs from the private test build

The private build has its owner's settings compiled into it. The public one will have **nothing baked in**:

| | Private test build | Public firmware |
|---|---|---|
| Wi-Fi | a preferred network compiled in | none; first start opens the set-up hotspot |
| Where recordings go | one fixed server | whatever receiver the app sets: the app itself or [your own server](../server/) |
| Gadget key | fixed at build time | made by the app or the server, stored on the gadget, replaceable |
| Voice assistant | one fixed home assistant, with a button to switch between two | optional; any compatible service, set from the app; off until set |
| Changing a setting | rebuild and reflash | from the app, no reflash |

Everything the gadget needs to know (Wi-Fi, receiver address, key, assistant address) is stored in its settings area, which a firmware update leaves alone.

## Installing it

With the [flasher](../flasher/): one bundle file, one command, on Windows or Linux. No developer tools needed.

A bundle is made from a build that has no private settings in it. The flasher's `make-bundle` step is where that is checked before anything is shared.

## Not decided yet

- The licence for baktraq's own additions.
- Which other gadgets will be supported after the first one.
