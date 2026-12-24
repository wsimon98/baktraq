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
| [app/](app/) | The Android app | builds; not yet tried on a phone |
| [flasher/](flasher/) | Puts firmware on the gadget, on Windows or Linux | written; not yet tried on a real gadget |
| [server/](server/) | The self-hosted receiver | built; tested with a pretend gadget and a pretend phone |
| [firmware/](firmware/) | The gadget firmware | plan only; source comes later |
| [branding/](branding/) | Icon and logo | |

## Status

Early. The app and the gadget firmware are being built and tested in private first. The flasher and the server are here to read and try, but there is no firmware or app to install yet, and the pages under `docs/` describe the plan, not a finished product.
