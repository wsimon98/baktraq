<p align="center">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="branding/baktraq-icon-dark.svg">
    <img src="branding/baktraq-icon-light.svg" alt="baktraq" width="150">
  </picture>
</p>

# baktraq

A pocket recorder and voice gadget, with a phone app that runs it.

Press a button on the gadget and it records the meeting or conversation you are in. The recording is turned into text, and the transcript goes where you want it: your phone, your own server, or an e-ink notebook. The same gadget can also talk to a voice assistant you choose.

The phone app is also called **baktraq**. It sets the gadget up, keeps it connected when you are away from home, and is a full recorder on its own, so you do not need the gadget to start.

## The pieces

| Piece | What it does |
|---|---|
| **The gadget** | A small ESP32-S3 device with a microphone, speaker, screen and two buttons. Records and streams audio, and can hold a voice conversation. |
| **The baktraq app** (Android) | Recorder with on-phone transcription. Puts the gadget on Wi-Fi, shows its status, collects its recordings. |
| **Your own server** (optional) | For people who run one at home: stores recordings, transcribes them, and sends transcripts on. |

## Read more

- [What it is going to be](docs/what-it-is.md)
- [How it works](docs/how-it-works.md)
- [The baktraq app](docs/the-app.md)
- [Roadmap](docs/roadmap.md)

## In this repository

| Folder | What | State |
|---|---|---|
| [app/](app/) | The Android app | runs on a phone and has received a recording from a real gadget; its screens are not checked by eye yet |
| [flasher/](flasher/) | Puts firmware and your settings on the gadget, on Windows or Linux | used on a real gadget from Windows; Linux not yet |
| [server/](server/) | The self-hosted receiver | received a recording from a real gadget; the rest tested with a pretend gadget and phone |
| [firmware/](firmware/) | The gadget firmware | source is here; flashed and recording on one real gadget |
| [branding/](branding/) | Icon and logo | |

## Status

Early, but real: on 24 December 2026 one gadget was flashed with this firmware and recorded to both the server and the phone app. A lot is still untried (each folder's README says exactly what), there are no ready-made downloads yet, so today you build the firmware and the app yourself, and some pages under `docs/` still describe the plan.
