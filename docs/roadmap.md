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
- [x] Recording to the gadget's own storage when no receiver is in reach, with later sync. Works on a real gadget, about 70 minutes fit
- [x] Nothing lost when a receiver disappears part-way: the gadget keeps what was not confirmed ([protocol](protocol.md), version 2). Works with the server and the app
- [x] The gadget's own screen: black with the icon, a red frame while recording. Drawn as designed; not yet looked at on the glass
- [x] Loop on the gadget: double tap, and it listens until you switch it off; a tap keeps the last minutes, a hold records with the minutes before. Works from the test console with the server and the app; the buttons are not yet tried by hand
- [x] The loop on the phone: a rolling window (4 hours unless changed), "Keep last 5 / 15 / 30 min", wipe. Pieces and keeps work with a real gadget; the screens are not yet checked by eye
- [x] Live captions of the gadget's audio in the app. The decoder and the recogniser run with a real gadget; nobody has read the captions on the screen yet
- [x] Chimes on the gadget, and the phone setting how loud it is. The setting arrives; nobody has heard the chimes yet
- [x] Playing the last half minute on the gadget's speaker. Not yet listened to
- [x] One line about consent when the app is first opened
- [x] The gadget's Wi-Fi set-up in the app's look: the page a phone gets, and the gadget's own screen. The page was looked at in a browser; neither has been seen from a real gadget yet
- [ ] Loop battery life, measured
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
- [ ] Bookmarks made inside a loop recording shown in the kept recording (they are sent, the app does not use them yet)
- [ ] Kept recordings cut out of a loop on the self-hosted server (today only the phone app does that)
- [ ] Sharing a transcript with one tap
- [ ] More notebook and note-app destinations
- [ ] A second gadget: the AIPI Lite EVO. Not started; nobody here has one yet

## Not decided yet

- The licence for the app and firmware
- Which gadgets beyond the first one will be supported
