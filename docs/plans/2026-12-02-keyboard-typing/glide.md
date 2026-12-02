# Glide typing

Define offline English and Jyutping glide for a future keyboard release.

[Plan index](index.md)

## Recognition

Use the shape and location channels described by SHARK² as a design reference.
Generate a template from M18 key centres for each spelling and resample the
template and observed path to 32 evenly spaced points. The shape channel
centres and uniformly scales each path, preserving aspect ratio and direction.
The location channel compares points in keyboard coordinates, preserving
absolute position. Index templates by first and last keys and search the
nearest endpoint buckets first. Allow adjacent endpoint keys with a distance
penalty to tolerate early release and imperfect starts. Apply a weak length
prior based on path distance and turning points. Treat repeated letters as
having little or no extra travel, and use a bounded frequency prior to break
ties. Use the gap between scores to measure confidence. [SHARK² paper](https://www.pokristensson.com/pubs/KristenssonZhaiUIST2004.pdf)

## Gesture and editor integration

Keep samples from pointer-down. The M19 classifier transfers the buffered
path to the decoder when it reaches the glide-reserved state. Tap, flick-down
and hold retain their existing priority. An established glide owns the
pointer until release or cancellation. Snapshot the editor, layout geometry
and Shift state at acquisition. Cancel on a field change, cursor move,
multitouch or layout change. The decoder runs off the UI thread and returns
against the same editor generation.

The trail draws in a non-touchable overlay clipped to the letter grid. One
frame callback coalesces samples into a rounded, high-contrast stroke. Clear
the trail on cancellation and release, with an optional short fade that
respects disabled animations. Discard raw paths after decoding.

Commit the top result when the score clears a confidence gate, and add an
automatic space where the surrounding text permits it. Show one-tap
alternates in fixed candidate slots. An alternate replaces only the exact
verified word and its automatic space on the same connection, with Backspace
offering a one-shot revert. A new edit or navigation expires that offer.
Uncertain results remain selectable in the strip until the next edit.
One-shot Shift or auto-capitalisation capitalises the first letter and Caps
Lock uppercases the result. Consume one-shot Shift only on a successful
write. An active tap composition keeps ownership of the editor, so glide
acquisition waits until it is resolved.

## Jyutping

Search a trie built from tone-insensitive spellings in the approved Jyutping
lexicon. Match path segments to syllable templates and run a bounded beam
over plausible key alignments and syllable boundaries. Rescore whole spellings
using lexicon entries, with a syllable fallback for unmatched phrases.
Jyutping glide initially puts Han candidates and the literal spelling in the
strip for explicit choice. Homophones need separate evidence, and committed
Han text requires no automatic ASCII space. A long press can still enter tone
digits through the existing keyboard path.

## Availability and data

Disable glide in password, URL, incognito, no-personalised-learning and
numeric fields, and while TalkBack touch exploration is active. Existing
manual input stays available. English release requires an approved word list,
frequency provenance, licence and distribution decision. Options are an
original, reviewed list, an approved import for local use, or an explicitly
approved redistributable source with a pinned revision. The hand-written
English and syllable sets serve the browser demo only. See [dictionary data](data.md)
for the existing Jyutping approval path. The demo lives at `glide-demo.html`
on `demo/m20-glide`.

## Evaluation

Target p95 under 30 ms for 50,000 English entries on the reference Android
device, measured from release through top-five ranking, with separate cold
index-load and rendering measurements. Record p50/p95/p99, survivor counts
after endpoint pruning, and memory. Use fixed-seed synthetic paths with
endpoint offsets, jitter, dropped samples, corner cutting and uneven speed.
Hold out words and perturbation seeds for the report, then validate with
consented real traces kept offline. Measure top-1 and top-3 accuracy,
abstention, out-of-vocabulary false commits, and accuracy for repeated
letters and near-identical shapes. For Jyutping report syllable, complete
spelling and Han candidate accuracy separately.
