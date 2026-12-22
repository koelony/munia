# Live dictation to a paired device

An Android recording sent to a paired device is transcribed phrase by phrase while the person is
still speaking, so little is left to do when they stop.

Status: building 2026-12-22

## Goals and non-goals

- Shorten the wait between stopping and seeing text, mostly for recordings of 10 to 30 seconds.
- Work with every paired host already released. The request format does not change.
- Leave recordings exactly as they are while the setting is off, and always for Koelony Cloud.
- Not a goal here: showing draft text while speaking. That needs partial results from the host
  ([issue 137](https://github.com/koelony/munia/issues/137)) and a new streaming request.

## Decisions

| Decision | Reason |
|---|---|
| Cut the recording at pauses, reusing the existing chunk upload | Any paired host can already transcribe chunks in order while recording continues. |
| Insert text once, after the recording ends | Text typed into another app can't be taken back, and Polish needs the whole dictation. |
| An experimental setting, off by default | Shorter chunks give speech recognition less context, which can cost some accuracy. |
| Paired devices only | Koelony Cloud limits how often it accepts requests, and each chunk is one request. |
| Cut early only while no chunk is waiting | A slow host gets longer chunks instead of a growing queue. |
| Keep the simple loudness threshold | On real Cantonese recordings a threshold that follows the speaker cut barely more often. |

## Parts

| File | Scope |
|---|---|
| [Chunking](chunking.md) | When a live chunk ends and what the next one repeats |

## Open questions

- Accuracy and delay on real phones and with other speech models.
- Whether steady background noise, which hides pauses, is common enough to need a speech detection
  model. Recording then falls back to the normal long chunks.
