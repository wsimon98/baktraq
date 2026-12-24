# How the gadget talks to a receiver

A receiver is whatever the gadget sends its recordings to: the phone app ("Receive on this phone") or the [self-hosted server](../server/). Both speak the same small protocol, described here so that anyone can write another receiver or another gadget.

> **State:** both versions are built into the firmware, the server and the app, and have been used between one real gadget and each receiver (24 December 2026). Version 2 is new: expect small changes until more people have used it.

## The connection

- One websocket per recording, at `/record/`, on port 8750 unless you chose another.
- The gadget sends `Authorization: Bearer <its key>`. A receiver answers a wrong or missing key with `401` and nothing else.
- Plain `ws://` on a network you trust, or `wss://` behind a proxy that adds TLS.
- `GET /health` answers `{"ok":true}` without a key. It says nothing else.

## Version 1: a recording, live

Text messages are JSON. Binary messages are audio.

| From | Message | Meaning |
|---|---|---|
| gadget | `{"type":"start","id":"<8-32 hex>","sample_rate":16000,"frame_ms":60}` | first message; sent again after a reconnect |
| receiver | `{"type":"recording","id":"...","seconds":N}` | accepted; `N` is how much of this recording the receiver already holds |
| gadget | binary | one Opus packet (mono, 16 kHz, one frame of `frame_ms`) |
| gadget | `{"type":"mark"}` | a bookmark at this point in the audio |
| gadget | `{"type":"stop"}` | the recording is finished |
| receiver | `{"type":"saved","seconds":N}` | it is safely stored; the gadget may forget it |

If the connection drops, the gadget connects again and sends `start` with the same `id`. The receiver carries on in the same recording. A receiver that hears nothing for a long time (10 minutes by default) finishes the recording by itself.

## Version 2: nothing lost, nothing twice

Four additions. A version 1 gadget or receiver still works with a version 2 one; it only misses the new behaviour.

### Packet numbers

Every packet of a recording has a number, counted from 0 by the gadget.

- `start` gains `"from": <number>`: the number of the first packet that will follow on this connection.
- The receiver's answer gains `"packets": <number>`: how many packets of this recording it holds, counted from 0, over everything it has ever received for this `id`.
- **The receiver skips what it already has.** If it holds packets up to 500 and the gadget starts again `from` 470, the receiver drops the next 30 packets, and any bookmarks among them, and then carries on. If the gadget starts `from` 520, packets 500 to 519 are lost for good; the receiver just carries on.
- The gadget waits for this answer before it sends audio. An answer with `packets` in it tells the gadget that the receiver speaks version 2.

This makes sending again always safe. A gadget that never got its `saved` can send the whole thing once more and nothing is doubled.

### The receiver says what it holds

A connection can look fine while nothing arrives any more: the receiver is being shut down, or the phone has walked out of range. So the gadget does not trust "sent". It trusts what the receiver confirms.

- While audio comes in, the receiver sends `{"type":"have","packets":N}` about every 25 packets (1.5 seconds): it holds every packet below `N`, written to its file. The server and the app also send it while they are skipping packets they already have.
- The gadget keeps every packet in memory until a `have`, the answer to `start`, or `saved` covers it.
- If sent audio stays unconfirmed for 12 seconds, or `stop` gets no `saved` within 10 seconds, the gadget closes the connection and connects again, sending from the first unconfirmed packet. If it cannot connect, it keeps the recording in its own storage (see below).
- A receiver that is stopping must close its connections at once and must not read and drop what still arrives.
- With a version 1 receiver, which never confirms, the gadget falls back to keeping the last half minute it sent.

### A recording in more than one piece

If the receiver has already finished a recording (because the gadget stayed away too long) and the gadget comes back with the same `id`, the receiver does not reopen the finished file. It starts a **new piece**: a separate recording that remembers which one it continues. It still skips packets it already holds in earlier pieces. If nothing new arrives before `stop`, it stores no new piece and just answers `saved`.

### Recorded earlier, sent now

When the gadget could not reach a receiver, it keeps the audio in its own storage and sends it later, as fast as the connection takes it.

- `start` gains `"ended_ago": <seconds>`: how long ago this recording ended. The receiver works out the real start time from it. If the gadget does not know (it lost power in between), it leaves the field out and the receiver uses the time of arrival.
- Bookmarks are sent in their place between the packets, exactly as in a live recording.
- The gadget deletes its copy only after `saved`.

### Finding the phone

The phone's address on a home network can change. So the gadget may be told to find the receiver itself: its receiver setting is the word `auto` instead of an address.

1. The app announces itself on the local network as the service `_baktraq._tcp` (mDNS, also called Bonjour or NSD) on its receiver port.
2. The gadget asks the network for `_baktraq._tcp` and tries each answer with its key. The key is what makes sure it is the right phone.
3. If nobody answers, it tries the network's gateway on port 8750. That is the phone itself when the gadget is on the phone's own hotspot.
4. It remembers the last address that worked and tries that first next time.

`auto` is for the phone app on a network you trust. Anyone on the same network could announce the same service name; they would receive the gadget's key and then its audio. For a server, set its address.

## Loop: recording that never ends

> **State:** built into the firmware (0.3), the phone app and the server, and tried with one real gadget against both on 24 December 2026. The server only stores a loop; making recordings out of it is the phone app's job so far.

In loop mode the gadget records without a planned end, so that what was just said can still be kept afterwards. To the receiver a loop is one recording with a few extras.

- `start` gains `"loop": true`. Everything else is as in version 2: packet numbers, `have`, `saved`.
- **Pieces.** The receiver cuts a loop into finished pieces of about 5 minutes by itself, on the same connection, and keeps them only as long as its loop window says (the app: 4 hours unless you change it). The answer to a later `start` counts all pieces, as always.
- **Gaps are normal.** Away from the receiver the gadget keeps only its newest audio. What it had to overwrite never arrives; the next `from` is then higher than what the receiver holds.
- **Keep.** `{"type":"mark"}` in a loop means "keep what led up to this". The receiver decides how much (the app: the last 5 minutes) and turns it into an ordinary recording.
- **A recording inside the loop.** `{"type":"mark","kind":"begin"}` and later `{"type":"mark","kind":"end"}`: keep from a little before `begin` (the app: the same minutes as for a keep) until `end`, as one ordinary recording. If `end` never comes, it ends where the loop's audio ends.
- **A bookmark inside such a recording:** `{"type":"mark","kind":"bookmark"}`. A receiver that has no use for it ignores it (the app does today).
- `stop` ends the loop. A new loop gets a new `id`.
- **Audio kept on the gadget** arrives later like any stored recording: `start` with the same `id`, `loop`, `from` and `ended_ago`, one stored stretch per connection, each ending with `stop` and `saved`. Such a `start` carries `"more": true` when the loop goes on after this stretch (it is still running, or later stretches follow): its `stop` then ends the stretch only, not the loop. The gadget always sends older audio before newer, so packet numbers never go backwards.

### Settings from the receiver

The answer to `start` may carry `"settings"`, an object the gadget stores and uses from then on. Unknown names are ignored.

| Name | Values | Meaning |
|---|---|---|
| `sounds` | `"off"`, `"low"`, `"high"` | whether the gadget chimes, and how loud it is |
| `keep_minutes` | 1 to 60 | how far back the receiver's "keep" reaches. The gadget shows it ("Kept the last 5 min") and, while it is on its own, protects that much from being overwritten |

## Limits a receiver should keep

- At most a few live recordings per gadget (the server and the app allow 4).
- A longest recording (6 hours in both).
- A largest message (packets are a few hundred bytes; refuse anything over 64 KB).
