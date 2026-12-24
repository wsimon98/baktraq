# Roadmap

Nothing here is promised by a date. It is the order things are being built in.

## Now: private testing

- [x] Recorder app with loop recording, live transcript, bookmarks and a library
- [x] On-phone transcription and custom transcription addresses
- [x] Server side: receive a recording from the gadget, transcribe it, write a title and summary
- [x] Transcript delivered as a PDF to an e-ink notebook
- [ ] Gadget firmware: record button, bookmarks, bridging a dropped connection
- [ ] App: gadget status, Wi-Fi set-up, trust-this-network, the gadget's recordings
- [ ] App: send phone recordings to your own server

## Next: make it work for anyone

- [ ] The app as a receiver, so the gadget works with only a phone
- [ ] Recording to the gadget's own storage when there is no Wi-Fi, with later sync
- [ ] Firmware with no private settings baked in: everything set from the app ([the plan](../firmware/))
- [x] A flashing tool for Windows and Linux: [flasher/](../flasher/). Written and its checks tested; not yet tried on a real gadget
- [ ] Ready-made firmware files to flash with it
- [x] A small self-hosted server: [server/](../server/). Built and tested with a pretend gadget; not yet with a real one or a real speech-to-text service
- [ ] First public release of the app

## Later

- [ ] A custom wake word chosen in the app
- [ ] Ask questions about a recording by voice, on the gadget
- [ ] Live captions of the gadget's recording in the app
- [ ] Sharing a transcript with one tap
- [ ] More notebook and note-app destinations

## Not decided yet

- The licence for the app and firmware
- Which gadgets beyond the first one will be supported
