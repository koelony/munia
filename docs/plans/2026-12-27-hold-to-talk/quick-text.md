# Quick text

How a hold turns speech into text while the finger is down. Part of [hold to talk](index.md).

## What is sent

```
open chunk   ──► quick request ──► draft   (replaced by every later answer)
     │ pause of 2 s, pause after 20 s, or 28 s
     ▼
finished chunk ──► normal request ──► final words of that chunk
     │ release
     ▼
all chunks ──► one polish request, if that is on ──► final text
```

On a paired device, a quick request holds all the audio of the chunk being recorded. The answer
replaces the last draft of that chunk. A chunk ends by the normal rules, and its own transcript
outranks every draft, including one that arrives later. Drafts lose their last full stop or comma,
because the next draft usually takes it back.

Quick requests are copies in memory. They are not written to storage, do not affect the connection
card when they fail, and give up after 6 seconds. Three failures in a row stop them for that hold.
The finished chunks are sent as usual.

## When

The first request needs 0.7 s of audio with 0.3 s of voice, and a finger at rest, so a hold that
turns into a drag usually sends nothing. After that the next request starts when all of these allow it:

| Limit | Reason |
| --- | --- |
| 0.5 s after the last one started | Faster changes are hard to read |
| Twice the last answer's time | Recognition gets at most half of the host |
| Audio length ÷ 16, or ÷ 3 when saving | Bounds the data sent. Saving applies to a metered network, a relayed connection, and after 60 s |
| 0.2 s of new voice | Silence changes nothing |
| No finished chunk waiting | Final words come first |

When answers take over 0.6 s, or when saving, a chunk also ends at the first pause after 8 s. The next
quick requests are short again, for a small loss of accuracy. This is for paired devices only: [Koelony Cloud](cloud.md)
gets the audio once, so an early end would save nothing.

## Settling at pauses

When the person stops for two seconds, the open chunk ends there. Its own transcript replaces its drafts
once, and from then on that text stays as it is for the rest of the hold. The next chunk starts empty, so
only new speech is sent and repeated. On release the whole text is polished once, if that is on.

- **A pause is two seconds under the voice level.** People stop for a second or more to think, and a cut inside
  a sentence costs accuracy. In 354 takes, one second cut 218 times inside a sentence with 6.9% character
  errors, and two seconds 90 times with 6.5%. Waiting costs little, because the words already show as a draft.
- **At least 1.5 s of voice comes first.** Fewer words stay open and are settled with the ones that follow.
- **The voice level follows the room.** It is 8 dB over the noise floor in a loud room, and up to two short
  sounds such as a click don't count. With noise 15 dB under the voice, 43 of 48 pauses settled, and 30 at 10 dB.
  A pause that isn't found costs nothing: the text settles at the next one, or at the old limits of 20 and 28 s.
- **Silence after a settled part belongs to no chunk.** It isn't sent, stored or transcribed, however long it
  lasts. Recording goes on in memory, and the next chunk starts 300 ms before the voice returns.
- **At most 90 parts settle in a hold.** The service takes the receipts of 128 chunks for a polish, and ten
  minutes of speech can add 30 long ones.
- **Joins get punctuation, never changes.** Recognition often leaves it out at the end of a part. The quick text
  then gets "，" next to Chinese text. Between English parts it gets a full stop before a capital and a comma before
  a small letter. What is added belongs to the later part, so the settled text stays the same. Polish gets the parts
  exactly as they were heard. Without polish, or when it fails, the text keeps this punctuation.
- **A missing last full stop is added.** Heard alone, the last part often comes back without one: 57 of 102 takes
  ended with a stop after settling, and 88 in one piece. So a hold with more than one part gets it on release, unless
  its last phrase looks like a question. A comma left at the very end becomes one. A hold in one piece stays as
  recognition wrote it.
- **It applies to every hold on a paired device, and on Koelony Cloud while its live connection is open.** Tap
  recording, Translate and the keyboard don't use it.

### What a cut costs

1.7B model on an M1 Pro. Character error rate, with the average number of parts in brackets. "Sentences" are 36
takes of three FLEURS sentences, about 19 s. "Thinking" is 40 single sentences whose own short breaks were stretched
to a pause, the hardest case. "Messages" are 26 short everyday messages by a synthetic voice in Cantonese, mixed and
English, 0.4 to 2.4 s between pauses. Room noise alone moved a result by up to 1.5 points between runs.

| | Sentences | Thinking | Cantonese | Mixed | English |
| --- | --- | --- | --- | --- | --- |
| Whole take in one piece | 7.1–8.0% | 6.4–7.9% | 0.7% | 3.9–5.4% | 0–2.0% |
| **Cut, at least 1.5 s of voice** | 6.6% (3.0) | 9.0% (2.3) | 0.7% (1.9) | 6.8% (2.0) | 1.1% (2.0) |
| Cut, at least 1.0 s | 6.6% (3.0) | 10.2% (2.6) | 1.5% (2.5) | 10.2% (2.8) | 0.3% (2.7) |
| Cut, at least 0.4 s | 6.6% (3.0) | 10.2% (3.0) | 1.5% (2.9) | 10.2% (3.0) | 0.3% (3.0) |
| Cut, at least 2.5 s | 6.6% (2.9) | 8.4% (2.0) | 1.1% (1.3) | 7.3% (1.7) | 1.1% (1.3) |
| Cut, at least 4 s | 6.8% (2.5) | 7.5% (1.5) | 1.1% (1.1) | 5.9% (1.0) | 2.0% (1.0) |

Ways to win accuracy back after a cut, against a plain cut in the same run:

| | Sentences | Thinking | Cantonese | Mixed | English |
| --- | --- | --- | --- | --- | --- |
| **Plain cut** | 7.6% | 8.6% | 0.7% | 4.9% | 0% |
| Settled text as context | 13.3% | 29.1% | 9.4% | 17.1% | 9.8% |
| The last 30 characters as context | 11.7% | 25.2% | 9.4% | 17.1% | 0% |
| 1 s of speech repeated | 8.1% | 9.7% | 0.4% | 12.2% | 0% |
| 2 s of speech repeated | 8.5% | 11.6% | 0.4% | 11.2% | 19.7% |

- **Between sentences a cut costs nothing.** Inside one it costs one or two points.
- **Context makes it worse.** The model leaves out or repeats what the context already says.
- **Repeated speech makes it worse.** The two transcripts of the same words differ, and joining them drops or doubles some.
- **How much silence stays around the cut makes no difference** between 0.3 and 0.8 s before it and 0 and 0.6 s after it.
- **A last transcription of the whole hold isn't worth its wait.** It would only win back those one or two
  points in thinking pauses. On a laptop, over 18 holds with a median of 16 s in three parts, the text
  after release took 344 ms for the last part and 797 ms for the whole hold, and polish would wait for it.
  Koelony Cloud would also need a way to transcribe a hold whose parts are already charged without
  counting its words again.
- **Settling costs less than an open chunk.** The same holds took 6.5 s of model time when they settled and
  8.5 s when they didn't, because a settled part is never transcribed again. The audio sent was the same,
  and a long silence isn't sent at all.

### Without polish

The transcript is then the end result, so a pass over the whole hold on release was measured again, against the
settled text with its joins. 102 takes with pauses of 1.2 s, 99 of which settled:

| | Sentences | Thinking | Cantonese | Mixed | English |
| --- | --- | --- | --- | --- | --- |
| Error, settled text | 7.5% | 7.9% | 0.4% | 2.9% | 0% |
| Error, whole pass | 8.2% | 6.8% | 0.7% | 2.9% | 0.8% |
| Takes where it changes settled words | 24 of 36 | 20 of 39 | 0 of 12 | 0 of 6 | 2 of 6 |
| Settled characters it changes | 7.3% | 12.9% | 0% | 0% | 3.4% |

It would rewrite settled words in 46 of 99 holds, and punctuation alone in 32 more, for a gain of one point in
thinking pauses and none elsewhere. So the settled text stays as it is, with or without polish.

## Koelony Cloud

An ordinary transcription counts its words against the weekly allowance and counts as a request.
Repeating the open chunk that way would count the same words many times. So a hold on Koelony Cloud makes no quick
requests: its drafts come over the live connection, as [cloud.md](cloud.md) describes. A short ending is never joined
to the part before it, which would count that part twice. Polish of transcribed text is not counted again.

## Measurements

Accuracy: a local Qwen3-ASR Cantonese model on an M1 Pro, with pairs of FLEURS `yue_hant_hk` sentences
(CC BY 4.0) joined by a 0.5 s pause. Character error rate, lower is better.

| Strategy | 0.6B, 16 takes | 1.7B, 8 takes |
| --- | --- | --- |
| Whole take, as the open chunk is sent | 10.0% | 8.3% |
| New chunk every 2 s | 36.1% | 26.7% |
| New chunk every 4 s | 19.4% | 19.2% |
| Cut at a pause after 2 s | 32.0% | 17.2% |
| Cut at a pause after 4 s | 15.6% | 16.2% |
| Cut at a pause after 8 s | 11.6% | 12.3% |

Time to transcribe the open chunk on the same machine, without a network:

| Audio | 1 s | 2 s | 4 s | 8 s | 16 s | 20 s |
| --- | --- | --- | --- | --- | --- | --- |
| 0.6B | 35 ms | 52 ms | 72 ms | 135 ms | 220 ms | 296 ms |
| 1.7B | 89 ms | 113 ms | 206 ms | 353 ms | 584 ms | 670 ms |

Repeating is cheap enough because recognition is many times faster than speech.

End to end, ten holds of 3 to 45 s on an Android emulator with a direct connection to a host on the same
computer (0.6B speech model, 4B polish model, speech played from files instead of a microphone):

| | Range | Median |
| --- | --- | --- |
| Microphone open to first text | 0.8–1.2 s | 1.1 s |
| Between quick requests | 0.5 s, up to 1.3 s near 20 s of audio | 0.5 s |
| Release to final transcript | 0.2–0.4 s | 0.3 s |
| Release to polished text | 0.6–3.1 s, longest after 45 s of speech | 0.9 s |

A real network and a larger model add to these. The pace then slows by itself.

## Considered

- **Short new chunks only.** Cheapest, but it cuts words and loses the context that gives punctuation.
- **Repeating the whole hold.** Cost grows with the square of its length, and a request holds 30 s at most.
- **Repeating on Koelony Cloud at a slower pace.** Every repeat is still counted.
- **Using the last draft as the final text.** Faster, but it can miss the last word.
