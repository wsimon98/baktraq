# Roadmap

Nothing here is promised by a date. It is the order things are being built in.

## Now: private testing

- [x] Recorder app with loop recording, live transcript, bookmarks and a library
- [x] On-phone transcription and custom transcription addresses
- [x] Server side: receive a recording from the gadget, transcribe it, write a title and summary
- [x] Transcript delivered as a PDF to an e-ink notebook
- [x] Gadget firmware: record button, bookmarks, bridging a dropped connection. Runs on a real gadget; the buttons are not yet tried by hand
- [x] App: gadget status, Wi-Fi set-up, the gadget's recordings. In [app/](../app/); runs on a phone, screens not yet checked by eye
- [x] App: send phone recordings to your own server. Same state
- [ ] App: trust-this-network for a server reached from away

## Next: make it work for anyone

- [x] The app as a receiver, so the gadget works with only a phone. Works with a real gadget on the same Wi-Fi
- [x] The gadget finding the phone by itself. Works on a home Wi-Fi; on the phone's hotspot it is written, not tried
- [x] Recording to the gadget's own storage when no receiver is in reach, with later sync. Works on a real gadget, about 45 minutes fit
- [x] Nothing lost when a receiver disappears part-way: the gadget keeps what was not confirmed ([protocol](protocol.md), version 2). Works with the server and the app
- [x] The gadget's own screen: black with the icon, a red frame while recording. Drawn as designed; not yet looked at on the glass
- [ ] Sending to the phone over Bluetooth, with no Wi-Fi at all (a live microphone link without a network)
- [ ] The whole set-up from the app, tried by hand: hotspot page, Wi-Fi, "this phone" as the receiver
- [x] Firmware with no private settings baked in: [firmware/](../firmware/). Flashed and recording on a real gadget; settings go in over USB today, from the app next (written, not tried)
- [x] A flashing tool for Windows and Linux: [flasher/](../flasher/). Used on a real gadget from Windows, including Wi-Fi and receiver settings over USB and a full backup; Linux not yet
- [ ] Ready-made firmware files to flash with it
- [x] A small self-hosted server: [server/](../server/). Received a recording from a real gadget; not yet tried with a real speech-to-text service
- [x] The app's source in this repository, in the logo's colours with light and dark mode: [app/](../app/). Runs on a phone; screens not yet checked by eye
- [x] Server: let the phone do the transcribing, with a switch. Tested with a pretend phone
- [x] App: the phone-or-server switch, and picking up the gadget's recordings to transcribe on the phone. Written with tests; not tried against a real server
- [ ] First public release of the app (a signed build to install)

## Later

- [ ] A custom wake word chosen in the app
- [ ] Ask questions about a recording by voice, on the gadget
- [ ] Live captions of the gadget's recording in the app (the app already shows that the gadget is recording, and for how long)
- [ ] Sharing a transcript with one tap
- [ ] More notebook and note-app destinations
- [ ] A second gadget: the AIPI Lite EVO. Not started; nobody here has one yet

## Not decided yet

- The licence for the app and firmware
- Which gadgets beyond the first one will be supported
