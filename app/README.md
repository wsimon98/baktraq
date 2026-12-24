# The baktraq app

An Android app: a recorder in its own right, and the companion for the gadget. Android 10 or newer.

**State: it builds. It has not been tried on a phone yet.** Treat everything below as written, not proven.

## What is in it

| Part | State |
|---|---|
| Loop recording, live transcript, bookmarks, library, widget and quick-settings tile | carried over from a private app where it was in daily use; not re-tested since the move here |
| On-phone transcription, or a transcription address and key of your own | same |
| Light and dark mode, labeled navigation, permission screens | written, not tried on a phone |
| Sending phone recordings to [your own server](../server/) | written against the server's tests; not tried against a real server from a phone |
| Gadget screen: status, Wi-Fi set-up, the gadget's recordings | written, not tried with a gadget |
| Receiving straight from the gadget, with no server | being written; not in this copy yet |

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

There is no signed release build yet.

## Permissions it asks for

| Permission | When | Why |
|---|---|---|
| Microphone | on the Record screen, before the first recording | to record |
| Notifications | the first time you record | to show that recording is on and let you stop it |
| Nearby Wi-Fi devices (location on Android 12 and older) | only when you start the gadget's Wi-Fi set-up | to find the gadget's set-up network; the app does not use your location |

Network access is used only for what you set up: downloading speech models, a transcription service you chose, your own server, and the gadget.

## Using it with your own server

In Settings, under "Your server", enter the server's address and its app key (see the [server's README](../server/README.md)). The app can then send recordings there, by hand or automatically, and show the gadget's recordings and status. If the phone already made a transcript, it is sent along and the server keeps it instead of transcribing again.

## Where the code came from

The recorder was written for private use first and moved here as plain files. Third-party parts: sherpa-onnx (Apache-2.0) for on-phone speech-to-text, and the AndroidX and Kotlin libraries listed in `app/build.gradle.kts`.
