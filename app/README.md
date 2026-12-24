# The baktraq app

An Android app: a recorder in its own right, and the companion for the gadget. Android 10 or newer.

**State: it builds, installs and starts on a real phone (Android 16), and it receives recordings from a real gadget that finds the phone by itself.** Nobody has looked at its screens on a phone yet, so treat the look, the permission prompts and everything marked "written" below as not proven.

## What is in it

| Part | State |
|---|---|
| Loop recording, live transcript, bookmarks, library, widget and quick-settings tile | carried over from a private app where it was in daily use; not re-tested since the move here |
| On-phone transcription, or a transcription address and key of your own | same |
| Light and dark mode, labeled navigation, permission screens | written, not tried on a phone |
| Sending phone recordings to [your own server](../server/) | written against the server's tests; not tried against a real server from a phone |
| Gadget screen: status, the gadget's recordings | written, not tried with a gadget |
| Wi-Fi set-up for the gadget, which also tells it where to send: this phone (found by itself), another receiver, or leave as it is | written, not tried with a gadget |
| A "gadget is recording" card with the running time while audio comes in | written, with a test; not looked at on a phone |
| The gadget's loop: a rolling window on the phone (30 minutes to 24 hours, or everything; 4 hours unless you change it), "Keep last 5 / 15 / 30 min" and "Wipe loop" | pieces arrive and a tap on the gadget becomes a recording in the library, with a real gadget. The card and its buttons are written, not looked at on a phone |
| Live captions of what the gadget hears, on that card (needs the on-phone model) | the decoder and the recogniser start and run with a real gadget; nobody has read the captions on the screen yet. They are for looking at and are not stored |
| "Gadget sounds" (off, low, high) and how many minutes a keep reaches back, in Settings | the gadget receives and stores both |
| One screen about consent the first time the app is opened | written, not looked at on a phone |
| Receiving straight from the gadget, with no server ("Receive on this phone") | works with a real gadget: recordings sent live, recordings the gadget had kept while the phone was out of reach, and one cut short by a gadget restart all arrived whole, with bookmarks and the right start time. Its own tests pass. The switch was turned on through the settings file, not by tapping |
| Announcing itself on the local network so the gadget needs no address | works: a real gadget found the phone on a home Wi-Fi. Not tried with the phone's screen off for a long time, or after a phone restart |
| Choosing who transcribes the gadget's recordings, this phone or your server, and picking them up from the server | written, with tests; not tried against a real server from a phone |

Everything to do with a server or the gadget is off and blank until you fill it in. The app records and transcribes without either.

## Building it

You need Android Studio, or the Android command-line tools with SDK 34, and JDK 17.

```
cd app
./gradlew assembleDebug        (Windows: gradlew.bat assembleDebug)
```

The debug build installs next to a release build as "baktraq debug".

- The first build downloads the speech library ([sherpa-onnx](https://github.com/k2-fsa/sherpa-onnx), Apache-2.0, about 52 MB) into `app/libs/` and checks its checksum. It is not kept in this repository.
- The speech models are downloaded by the app itself the first time you turn on-phone transcription on.
- The build is set to use 3 GB of memory (`gradle.properties`). With less it can run out and leave a large `.hprof` file behind: delete it.

`./gradlew testDebugUnitTest` runs 38 tests of the receiver, the Ogg writer, the pickup bookkeeping and the resampler. They need no phone.

There is no signed release build yet.

## Permissions it asks for

| Permission | When | Why |
|---|---|---|
| Microphone | on the Record screen, before the first recording | to record |
| Notifications | the first time you record | to show that recording is on and let you stop it |
| Notifications | also when you turn on "Receive on this phone" | to show that the phone is listening for the gadget |
| Nearby Wi-Fi devices (location on Android 12 and older) | only when you start the gadget's Wi-Fi set-up | to find the gadget's set-up network; the app does not use your location |

Network access is used only for what you set up: downloading speech models, a transcription service you chose, your own server, and the gadget.

## Using it with the gadget and no server

On the Gadget screen, turn on **Receive on this phone**. The app shows a key and, for those who want them, its addresses.

Then tell the gadget, one of two ways:

- **From the app:** run the gadget's Wi-Fi set-up on the Gadget screen and leave "This phone" chosen. The app gives the gadget its key and tells it to find the phone by itself.
- **Over USB:** in the [flasher's](../flasher/#wi-fi-and-receiver-settings-over-usb) settings file put `receiver = "auto"` and the key.

The "Set up gadget Wi-Fi" button only finds the gadget after four quick taps on its side button: that is what makes the gadget open its own set-up network. A gadget that is already on your Wi-Fi does not need it.

From then on, whatever the gadget records goes straight into the app's library while both are on the same Wi-Fi, or while the gadget is on the phone's own hotspot. When the phone is out of reach the gadget keeps the recording and hands it over later. See [how the gadget does that](../firmware/README.md#when-the-receiver-is-out-of-reach).

A loop from the gadget does not fill the library. It goes into a rolling window that forgets what is older than the loop length you set. What you keep, with a tap on the gadget or a button on the card, becomes an ordinary recording and is transcribed like one. A keep made on the card with no gadget looping takes what the window still holds.

- The phone keeps a notification up while it is listening. That is what keeps Android from stopping it.
- The gadget finds the phone through a small announcement the app makes on the local network (the service `_baktraq._tcp`). Some guest and office networks block that; then give the gadget one of the addresses the app shows instead.
- Anyone on the same network could pretend to be the phone and would be sent the gadget's key and audio. Use `auto` on a network you trust.
- The connection is not encrypted. Use it on a network you trust, such as your home Wi-Fi or your phone's own hotspot.

## Using it with your own server

In Settings, under "Your server", enter the server's address and its app key (see the [server's README](../server/README.md)). The app can then send recordings there, by hand or automatically, and show the gadget's recordings and status. If the phone already made a transcript, it is sent along and the server keeps it instead of transcribing again.

## Where the code came from

The recorder was written for private use first and moved here as plain files. Third-party parts: sherpa-onnx (Apache-2.0) for on-phone speech-to-text, and the AndroidX and Kotlin libraries listed in `app/build.gradle.kts`.
