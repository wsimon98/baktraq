# The gadget firmware

The software that runs on the gadget itself. Nothing private is compiled into it: no Wi-Fi name, no server address, no key. You give it those when you set it up.

**State:** it builds, it has been flashed to one real gadget with the [flasher](../flasher/), and that gadget recorded and looped to both the [self-hosted server](../server/) and the [phone app](../app/), with and without a receiver in reach. See "What has been tried" below for exactly what that covers. What is new in version 0.3 (loop, keep, playback, status, chimes) has only been run from the test console: nobody has pressed those buttons or heard those chimes yet.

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
| No receiver in reach: the recording is kept on the gadget (about 70 minutes fit) and sent when one answers | works: no Wi-Fi at all, receiver switched off, receiver lost part-way, and a restart in the middle of a recording |
| Finding the phone by itself: set the receiver to `auto` | works on a home Wi-Fi; on the phone's own hotspot it is written, not tried |
| Receiver address and gadget key kept in the settings area, set over USB or on the set-up page | USB works; the set-up page fields are written, not tried |
| No assistant server needed: the gadget starts as a recorder only and contacts nobody | works |
| Set-up hotspot is named `baktraq-XXXX` | written; not tried |
| The set-up page the gadget shows a phone is in the app's colours, light and dark, with the logo | looked at in a browser with made-up data (`tools/preview_setup_page.py`); not yet opened from a gadget |
| Loop: recording with no end, so that what was just said can still be kept. Double tap on, double tap off | works from the test console, live and with the receiver away |
| In a loop, a tap keeps the last minutes, and a hold makes a recording that includes the minutes before it | works: the marks arrive at the right second; the phone app turns them into recordings |
| A loop away from its receiver keeps the newest 70 minutes or so on the gadget and gives up the oldest | works; tried with the storage filled up beforehand. Erasing while recording took 21 ms at most and lost no audio |
| A loop comes back by itself: when the receiver answers, it gets what was kept, then the loop goes on live | works |
| Chimes, no speech: recording on and off, loop on and off, kept | played at the lowest volume only: nobody has heard them yet |
| Triple tap plays the last half minute on the speaker | the audio goes to the player; nobody has listened yet |
| A tap with nothing running shows battery, Wi-Fi, phone, what is waiting and how much room is left | works from the test console; not yet looked at on the glass |
| The phone sets how loud the gadget is | works: the setting arrives and is stored |
| Sending to the phone over Bluetooth, with no Wi-Fi anywhere | planned |

Recording and talking to a voice assistant share one microphone, so the gadget does one at a time. With no assistant set, the talk button only shows a hint.

## The screen

| Idle | Recording | A bookmark |
|---|---|---|
| ![idle](img/screen-idle.png) | ![recording](img/screen-recording.png) | ![bookmark](img/screen-bookmark.png) |

- **Idle:** black, the icon, the battery in the corner. A quiet line at the bottom appears only when there is something to say: `2 waiting` (recordings kept on the gadget), `Sending...`, `No Wi-Fi`.
- **Recording:** a red frame that slowly breathes, and the running time. The bottom line says where the audio is going: `REC` in red (to the receiver, live), `REC  on gadget` in amber (being kept on the gadget), `REC  connecting` in grey (still looking for the receiver).
- **After a recording:** `Saved 1:23`, `Kept on gadget 1:23`, or `Storage full. Kept 44:10`.
- **Wi-Fi set-up:** the icon, `Wi-Fi set-up`, and the name of the gadget's own network to join from a phone (`baktraq-XXXX`), with the address of the set-up page under it. Written, not yet seen on a gadget.
- The voice assistant keeps the base firmware's own screens.

The pictures are what the firmware draws, read back over USB from a real gadget with [tools/screen_shot.py](tools/screen_shot.py).

## The Wi-Fi set-up page

Four quick taps make the gadget open its own network, `baktraq-XXXX`. Join it from a phone and this page opens (or go to `192.168.4.1`). It follows the phone's light or dark mode.

<img src="img/setup-page.jpg" width="240" alt="The set-up page: saved Wi-Fi, a new Wi-Fi with its password, and the networks in range">

The picture is the page in a browser with made-up networks, not a photo of a phone on a gadget.

## When the receiver is out of reach

1. A new recording waits 8 seconds for the receiver (3 if there is no Wi-Fi at all). A running one that loses its receiver waits 20 seconds.
2. Then the recording moves to the gadget's own storage, and everything after that is written straight to it. Recording never stops for this.
3. Whenever a receiver answers again, the gadget sends what it kept, oldest first, and deletes each recording only after the receiver said `saved`. It tries when Wi-Fi comes back, after every recording, and otherwise every 30 seconds, slowing down to every 5 minutes.
4. The receiver gets the real time of the recording, because the gadget says how long ago it ended. If the gadget lost power in between it cannot know, and the receiver uses the time of arrival instead.
5. A recording that the receiver got only part of arrives as a second piece that continues the first. See [docs/protocol.md](../docs/protocol.md).

Kept recordings survive a restart and a firmware update. When the storage is full the recording stops and says so.

## Loop

A loop is a recording with no planned end. It is for the moment you did not know was coming: the gadget is already listening, and afterwards you decide what to keep.

- **Double tap** switches it on. The screen turns amber and says `LOOP`. After half a minute the screen goes dark to spare the battery; any press lights it again. Double tap again switches the loop off.
- With the receiver in reach the audio goes out as it is recorded, exactly like a recording. The receiver decides how far back the loop reaches (the phone app: 4 hours unless you change it) and forgets what is older.
- **Tap** means "keep what was just said". The receiver makes an ordinary recording out of the last minutes (the phone app: 5, or what you set).
- **Hold** starts a recording inside the loop: the screen turns red, and the recording includes the minutes before the hold. Hold again to end it; the loop carries on. A tap in between is a bookmark.
- Away from the receiver the loop is written to the gadget in stretches of 5 minutes. When the storage is full the oldest stretch makes room for the newest, except the stretches a tap or a hold asked to keep. So the gadget always holds the newest 70 minutes or so. If everything on it is to be kept, the loop stops and says `Storage full`.
- While looping on its own the gadget looks for the receiver after 30 seconds, then a minute, then every two. When it answers, the gadget sends what it kept, oldest first, and then goes on live.
- The loop runs until you switch it off or the battery is empty. What was written before the power went is still there and is sent after the next start. Battery life in a loop has not been measured yet.

A loop and a recording are the same stream to the receiver, with a few extras: see "Loop" in [docs/protocol.md](../docs/protocol.md).

## Buttons

| Button | Press | Does |
|---|---|---|
| Side | hold | start or stop a recording. In a loop: start or end a recording that includes the minutes before |
| Side | tap | nothing running: show the status (or talk to the assistant, if one is set). Recording: a bookmark. Loop: keep the last minutes |
| Side | double tap | loop on, loop off |
| Side | triple tap | play the last half minute that was recorded; a tap stops it |
| Side | four quick taps | open Wi-Fi set-up (not while recording or looping) |
| Power | tap | wake the screen |
| Power | hold | switch off |

How loud the gadget is, and whether it chimes at all, is set in the phone app ("Gadget sounds"). The gadget picks it up the next time it connects.

## Installing it

Use the [flasher](../flasher/): one bundle, one command, on Windows or Linux. It can write your Wi-Fi and receiver settings in the same go, so the gadget works as soon as it restarts.

The first install must be a full one (`--full`): baktraq uses its own layout of the gadget's flash, with room for kept recordings. The same goes for the update from 0.2 to 0.3, which changes that layout to make more room; the flasher notices and says so. Wi-Fi and settings are kept either way.

There is no ready-made bundle to download yet. Until there is, build one (next section).

## Building it

You need git, Docker and about 6 GB of disk.

```
cd firmware
./build.sh
python ../flasher/baktraq_flash.py make-bundle work/build-baktraq baktraq-firmware.zip --version 0.2.0
```

`build.sh` fetches xiaozhi-esp32 at the right commit, applies [patches/upstream.patch](patches/upstream.patch), adds the files in [src/](src/) and [components/](components/), and compiles in Espressif's own Docker image.

`./build.sh test` also builds in a small console on the USB serial port, for testing without pressing buttons: `r` hold, `k` tap, `l` double tap, `y` triple tap, `w` four taps, `s` state, `u` send what is kept now, `d` delete what is kept, `F` fill the storage with dummy loop data (to try a full storage without waiting an hour), `p` print the screen (turn it into a picture with [tools/screen_shot.py](tools/screen_shot.py)).

What is in this folder:

| Path | What |
|---|---|
| `patches/upstream.patch` | our changes to xiaozhi-esp32's own files |
| `src/main/baktraq_recorder.*` | the recorder: sending live, sending again, handing over to storage |
| `src/main/baktraq_store.*` | recordings kept on the gadget's flash |
| `src/main/baktraq_find.*` | finding the phone on the local network |
| `src/main/baktraq_screen.*`, `baktraq_logo.c` | the screen; the icon is generated by `tools/make_logo.py` |
| `src/main/baktraq_test_console.cc` | the test console (only in the test build) |
| `src/partitions/v2/16m_baktraq.csv` | the flash layout: one firmware slot, a small assets area and 11 MB for kept audio |
| `src/main/assets/common/baktraq_*.ogg` | the chimes: plain tones made by `tools/make_chimes.py` |
| `src/sdkconfig.defaults.baktraq*` | build settings: this board, English, no update server |
| `components/esp-wifi-connect/` | a copy of the [esp-wifi-connect](https://github.com/78/esp-wifi-connect) component (MIT, version 3.3.1) with two more fields on its set-up page (receiver address and gadget key) and the page restyled to look like the app |
| `tools/` | `make_logo.py` (icon to C file), `make_chimes.py` (the chimes), `screen_shot.py` (test console output to picture), `preview_setup_page.py` (the set-up page in a browser, no gadget needed) |

## Settings the gadget keeps

All in its settings area, which a firmware update leaves alone:

| Setting | Stored as |
|---|---|
| Wi-Fi networks (up to 10) | `wifi` / `ssid`, `password`, `ssid1`, `password1`, ... |
| Receiver: an address (`ws://` or `wss://`), or `auto` to find the phone app | `wifi` / `rec_url` |
| With `auto`: the address that worked last | `wifi` / `rec_last` |
| This gadget's key | `wifi` / `rec_key` |
| Volume | `audio` / `output_volume` |
| Sounds, as the receiver set them: 0 off, 1 low, 2 high | `wifi` / `sounds` |
| How many minutes "keep" reaches back, as the receiver said | `wifi` / `keep_min` |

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

Added with version 0.3, the same day, again from the test console and in clips under two minutes:

- The update from 0.2: the flasher refused a plain update because the layout changed, and the full install kept the settings.
- Loop live to the server: one stream, with a keep, a recording inside the loop, a bookmark in it and its end, each at the right second.
- Loop with the receiver switched off, then on again: the gadget kept the loop, the receiver got every packet once and in order, and the loop went on live. A keep made while the gadget was alone arrived with it.
- Loop on a storage filled up beforehand: the oldest stretch made room, the loop never stopped, the longest erase took 21 ms, and the length recorded matched the clock.
- Gadget restarted in the middle of a loop it was keeping: what was written arrived after the restart.
- Loop to the phone app: the pieces arrived, a tap on the gadget became a recording in the library at once, and the phone's "Gadget sounds" setting reached the gadget.
- Playback: the last recording went to the gadget's player (at the lowest volume).
- The loop screen and the recording-inside-a-loop screen, read back over USB.

Not tried yet: the new buttons by hand, the chimes and the playback by ear, the status on the glass, a loop of hours, battery life in a loop, the set-up hotspot page, `auto` on the phone's own hotspot, a phone walking out of Wi-Fi range (as opposed to its app stopping).

## Not decided yet

- The licence for baktraq's own additions. xiaozhi-esp32 and esp-wifi-connect keep their MIT licences.
- Which other gadgets will be supported after the first one.
