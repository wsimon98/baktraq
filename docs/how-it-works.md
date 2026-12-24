# How it works

This page describes the plan. Details will change as it is built.

## The gadget

- **Hardware:** an ESP32-S3 pocket device with a microphone, a speaker, a small screen, a battery and two buttons.
- **Firmware:** built on the open-source [xiaozhi-esp32](https://github.com/78/xiaozhi-esp32) voice firmware, with a recorder added.
- **Audio:** speech is compressed on the gadget (Opus), so an hour of talking is only about 10 MB.

### Recording

1. Hold the side button. The screen gets a red frame and shows the running time.
2. The gadget streams the audio over Wi-Fi as it records.
3. It forgets nothing until the receiver has said it holds it. If the connection drops, it sends that part again when the connection is back, so a weak signal does not put a hole in the recording.
4. If no receiver is in reach, or there is no Wi-Fi at all, the recording is kept on the gadget's own storage (about 70 minutes fit) and handed over by itself later, with its real time.
5. Tap the button for a bookmark. Hold it again to stop.

### Loop

Double tap, and the gadget listens until you double tap again. Nothing piles up: the phone keeps a rolling window of the last hours and forgets the rest. When something was worth keeping, tap the gadget (or the button in the app) and the last minutes become a recording. Hold the button for a recording that also includes the minutes before you pressed. Away from the phone the gadget keeps the newest 70 minutes or so by itself and hands them over when the phone is back. While the gadget listens, the app shows what is being said.

The gadget can find the phone app by itself on your Wi-Fi or on the phone's own hotspot, so there is no address to type. The details are in the [firmware's README](../firmware/README.md) and in [the protocol](protocol.md).

### Getting on Wi-Fi

The gadget remembers several networks. To add one, it opens its own small set-up hotspot, and the baktraq app joins it and hands over the network name and password. A typical day away from home: turn on the phone's hotspot, and the gadget uses that.

## Where a recording goes

The gadget sends audio to a **receiver**. There are two kinds.

| Receiver | Good for | What happens |
|---|---|---|
| **The baktraq app** | Most people | The phone receives the audio and transcribes it on the phone. |
| **Your own server** | People who self-host | The server stores the audio, has it transcribed, and passes the transcript on. (Titles and summaries from the server are planned; the app can already write them.) |

## Turning speech into text

- **On the phone:** an on-device speech model, so nothing leaves the phone.
- **On your own server:** whichever speech model you run there.
- **On the phone, for the server:** a switch in the app. The server then holds each gadget recording for the phone to transcribe, and only does it itself if the phone does not turn up.
- **A service you pick:** any provider with a standard `/audio/transcriptions` address, using your own key.

If the phone has already made a transcript, it sends that along with the audio, and the server keeps it instead of doing the work twice.

## Where the transcript ends up

- In the app, with search, speakers, bookmarks and a summary.
- On your own server, which can forward it by email or as a PDF to an e-ink notebook.

## Away from home, safely

A self-hosted server should not accept audio from just anywhere. The plan:

- Every gadget has its own secret key.
- The server only listens to the gadget from networks it trusts.
- When you are somewhere new, the app proves which network the phone is on and asks the server to trust it for a couple of hours. The gadget, on the same network, is then let in.

## Flashing the gadget

The firmware will be offered as ready-made files with a simple flashing tool for Windows and Linux, plus the source for people who want to build it themselves. You will not need a developer set-up to install it.
