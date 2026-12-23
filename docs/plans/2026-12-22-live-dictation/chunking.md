# Chunking

When a live chunk ends, what the next one repeats, and what happens to a short ending. Part of
[live dictation](index.md).

A live chunk ends at the first pause where all of these hold:

- the chunk is at least 8 seconds long;
- the pause has lasted 300 ms, the same as for normal chunks;
- the voice check finds at least 1.5 seconds of voice in the chunk;
- no earlier chunk is waiting or being transcribed.

Otherwise the normal rules apply: a pause after 20 seconds, or 28 seconds at the latest.

## One rule for voice

The phone and the host both run a voice check before recognition. It takes the quietest tenth of
a chunk as the noise floor and counts audio well above it as voice. Live chunks are judged by the
same code on the same 20 ms levels, so the phone never cuts a chunk that the check would then
discard. Counting loudness in a second, simpler way did not agree with it: quiet phrases in a noisy
room were cut, then dropped.

Audio is a pause only if it is too quiet for the voice check as well as for a normal cut, so a softly
spoken word does not end a chunk.

Each live chunk starts with the last 300 ms of the pause before it, because the check needs some
quiet audio to find the noise floor. A cut without a pause repeats nothing.

## Why 8 seconds and 1.5 seconds

Speech recognition loses punctuation on short audio. With chunks from 2 seconds, one set of 27
recordings lost 16% of its punctuation marks and some lost all of them. With 8 seconds it lost 5%,
and 100 other recordings lost 2%.

Below 1.5 seconds of voice, the desktop host discards phrases such as "Thank you." or "謝謝", because
speech models invent them for near-silent audio.

## Short endings

What remains when the recording stops can be a single word, too short for both rules above. If it holds
any sound but less than 1.5 seconds of voice, the phone sends it together with the chunk before
it, and that text replaces the earlier one. If the request fails, the earlier text stays and only
the ending is reported as missing. An ending without sound is not sent.

The two must fit one 28-second request. Otherwise the ending is sent alone, as it is with the setting off.

## Known limits

- The gain depends on where the last pause falls. Dictations under about 10 seconds rarely have one.
- A short ending costs a longer last request, and waits for the previous chunk if that is still being
  transcribed.
- A few recordings still lose much of their punctuation.

## Considered

- **A longer pause (400 ms):** fewer cuts inside a phrase, but too many recordings had no early cut at all.
- **A minimum of 6 or 10 seconds:** 6 seconds lost more punctuation, 10 seconds left more recordings
  without an early cut for little benefit.
- **Sending an ending alone first, and again only if the answer is empty:** two requests in the worst case, and
  recognition of a word without context is poor.
- **A speech detection model on the phone:** better in noise, at the cost of a new dependency and
  constant work while recording. Worth another look if noisy recordings turn out to matter.
