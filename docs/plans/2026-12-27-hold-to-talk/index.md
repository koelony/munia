# Hold to talk

Hold the floating bubble on Android, speak, and let go. While the finger is down, quick text from
speech recognition appears in the text field and keeps updating. On release the rest is transcribed and the
transcript stays. With **Hold-to-Talk with polishing** on, the whole hold is polished once as one text, which replaces it.
In the first second of recording, moving the finger away moves the bubble instead. After that it cancels the
speech and leaves the bubble in place.

Status: building 2026-12-29

## Goals

- Recording starts as soon as a still hold is recognised, after 300 ms.
- Text appears while the person speaks, without waiting for polish.
- One hold gives one text, polished as a whole or not at all, never piece by piece.
- A cancelled hold leaves nothing behind.
- Text the person already had, or types during the hold, is never changed.
- A tap, a swipe and a pull do what they did before.

## Non-goals

- Quick text for a tap, a swipe, Translate or the Munia keyboard. Those work as before.
- Streaming recognition on a paired device. It needs a different protocol on the host.

## Key decisions

- **Built in, without a switch.** A tap still starts and stops a normal recording. Holding the bubble used to lift it,
  and now pulling it does that. The one setting is Hold-to-Talk with polishing.
- **Koelony Cloud hears a hold over one live connection.** The audio goes out once, however many drafts come back. See
  [cloud.md](cloud.md).
- **Repeat the open chunk, and commit finished ones.** Short new chunks cut Cantonese words and gave
  two to four times the errors. See [quick-text.md](quick-text.md).
- **A pause of two seconds settles the text.** What was said before it is final: it is never sent again and never
  changes while the finger is down. Only the words after it keep updating. See
  [quick-text.md](quick-text.md#settling-at-pauses).
- **At most one quick request at a time**, paced by the host's own speed, so a slow host slows the
  updates down and never builds a queue.
- **Koelony Cloud counts a hold once.** Where the service offers live text, the audio goes there while the
  person speaks, drafts cost nothing, and only the finished transcript is counted. Without that offer, or when
  the connection fails, the recording is transcribed like any other and nothing is said about it. See [cloud.md](cloud.md).
- **Quick text goes into the text field.** This replaces "Insert text once" from the removed
  [Live dictation](../2026-12-22-live-dictation/index.md). It is safe because Munia deletes only characters it
  wrote itself, and checks first. See [field-and-gesture.md](field-and-gesture.md).
- **Polishing a hold is off by default.** It is in Settings with the other bubble settings.
  Off means no polish request, nothing charged for one, and a bubble that is ready as soon as the transcript is in
  the field. Tap dictation is polished as before, whatever this says.
- **The final transcript goes in before polish.** If polish fails or takes too long, the text is already there.
- **Words that can still change are underlined on the card, not in the field.** No style is safe in every app's
  text field. See [field-and-gesture.md](field-and-gesture.md#words-that-can-still-change).
- **Moving 48 dp away cancels.** That is about one bubble, well beyond a resting thumb's drift.
- **Moving away cancels only after one second of recording.** Before that it moves the bubble, because a pull
  that starts slowly would otherwise cancel instead. Changed 2027-01-01.
- **A new hold does not wait for polish.** The last hold keeps its transcript unpolished, because the
  words being spoken now cannot be repeated.

## Parts

| File | Covers |
| --- | --- |
| [quick-text.md](quick-text.md) | How and when audio is sent, what it costs, and the measurements |
| [cloud.md](cloud.md) | Live text from Koelony Cloud, and what happens when it fails |
| [field-and-gesture.md](field-and-gesture.md) | The finger, the text field, and what happens when something goes wrong |

## Open questions

- Is 48 dp right for large hands and for the smallest bubble? It needs time on real devices.
- Should a new hold keep the last one unpolished, or should polish finish in the background?
