# The baktraq app

An Android app: a recorder in its own right, and the companion for the gadget. Android 10 or newer.

**State: it builds, installs and starts on a real phone (Android 16), and it has received a recording from a real gadget.** Nobody has looked at its screens on a phone yet, so treat the look, the permission prompts and everything marked "written" below as not proven.

## What is in it

| Part | State |
|---|---|
| Loop recording, live transcript, bookmarks, library, widget and quick-settings tile | carried over from a private app where it was in daily use; not re-tested since the move here |
| On-phone transcription, or a transcription address and key of your own | same |
| Light and dark mode, labeled navigation, permission screens | written, not tried on a phone |
| Sending phone recordings to [your own server](../server/) | written against the server's tests; not tried against a real server from a phone |
| Gadget screen: status, Wi-Fi set-up, the gadget's recordings | written, not tried with a gadget |
| Receiving straight from the gadget, with no server ("Receive on this phone") | works with a real gadget: one short recording arrived whole, with its bookmark, and landed in the library. Its own tests pass. The switch was turned on through the settings file, not by tapping |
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

`./gradlew testDebugUnitTest` runs 27 tests of the receiver, the Ogg writer, the pickup bookkeeping and the resampler. They need no phone.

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

On the Gadget screen, turn on **Receive on this phone**. The app shows an address (one per network the phone is on) and a key. Give both to the gadget, either with the [flasher](../flasher/#wi-fi-and-receiver-settings-over-usb) or on the gadget's set-up page. From then on, whatever the gadget records goes straight into the app's library while both are on the same Wi-Fi.

- The phone keeps a notification up while it is listening. That is what keeps Android from stopping it.
- The address is the phone's address on your Wi-Fi. If your router gives the phone a new one, the gadget needs the new address. Finding the phone automatically is planned.
- The connection is not encrypted. Use it on a network you trust, such as your home Wi-Fi or your phone's own hotspot.

## Using it with your own server

In Settings, under "Your server", enter the server's address and its app key (see the [server's README](../server/README.md)). The app can then send recordings there, by hand or automatically, and show the gadget's recordings and status. If the phone already made a transcript, it is sent along and the server keeps it instead of transcribing again.

## Where the code came from

The recorder was written for private use first and moved here as plain files. Third-party parts: sherpa-onnx (Apache-2.0) for on-phone speech-to-text, and the AndroidX and Kotlin libraries listed in `app/build.gradle.kts`.
