# Chunking

When a live chunk ends and what the next one repeats. Part of [live dictation](index.md).

A live chunk ends at the first pause where all of these hold:

- the chunk is at least 2 seconds long, with at least 1 second above the pause threshold, so
  recognition has some context and silence never becomes a request;
- the pause has lasted 300 ms, the same as for normal chunks;
- about a tenth of the chunk is quiet;
- no earlier chunk is waiting or being transcribed.

Otherwise the normal rules apply: a pause after 20 seconds, or 28 seconds at the latest.

## Why quiet audio matters

The phone and the host both run a voice check before recognition. It takes the quietest tenth of
a chunk as the noise floor and looks for audio well above it. In a short chunk with no quiet part
the speech itself becomes the floor, and the check discards the phrase as noise. Hence the third
rule, and hence each live chunk starts with the last 300 ms of the pause before it. Only
silence is repeated, so no word is transcribed twice. A cut at 28 seconds without a pause repeats
nothing.

## Known limit

The voice check needs 200 ms of voice. A final word shorter than that, spoken right after a cut,
is discarded. In a longer chunk it would have been kept with the words before it.

## Considered

- **A longer pause (400 ms):** fewer cuts inside a phrase, but 21 of 60 test recordings then had no
  early cut at all, against 12 of 60 with 300 ms.
- **A threshold relative to the speaker's level:** more code, for almost the same number of cuts
  and no better accuracy.
- **A speech detection model on the phone:** better in noise, at the cost of a new dependency and
  constant work while recording. Worth another look if noisy recordings turn out to matter.
