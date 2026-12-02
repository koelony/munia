# Android keyboard typing

Munia becomes a manual keyboard for Hong Kong Cantonese and English, with the
existing Dictate and Translate panel one tap away in eligible fields. Users
can type, switch languages within a sentence, and edit dictated text in the
same field. Manual input works offline, without microphone permission.

Status: building (2026-12-02)

## Goals

- English QWERTY with standard editing keys, numbers and symbols.
- Traditional Chinese for Hong Kong through Jyutping (粵拼), Cangjie (倉頡)
  and Quick (速成), with a candidate strip, expanded grid and full-width punctuation.
- Fast movement between typing and voice, including a return to the last-used manual layout.
- Predictable mixed Chinese and English commits, field-specific controls and local learning
  with an explicit opt-in.

## Non-goals

- Handwriting and stroke input are deferred. Use Android’s keyboard picker to
  reach another enabled IME that supports them, then switch back to Munia.
- Glide and LLM prediction are deferred. English autocorrect, emoji
  skin-tone variants and simultaneous Chinese engines are outside this scope.
- Speech inference, Dictate/Translate behavior, Relay chunking and pairing stay
  in the existing voice path. The typing path uses local data and has zero telemetry.

## Key decisions

| Decision | Reason |
| --- | --- |
| Remember the last manual layout and its Chinese method | The next field opens ready for typing or corrections. |
| Keep a visible mic in eligible typing layouts | Voice remains available during corrections and on symbol pages. |
| Give Space and candidate taps distinct meanings | English stays literal and Chinese requires a deliberate selection. |
| Let the IME own editor writes and engines own composition | Android connection lifecycle and field rules apply uniformly. |
| Use a hand-written development seed | Engine design and testing can proceed while production data is reviewed. |
| Store only opt-in counts for selected dictionary candidates | Ranking can improve without collecting typed text or field history. |

## Parts

| File | Covers |
| --- | --- |
| [Modes and keyboard state](modes.md) | Voice integration, layout switching, transient state and preferences |
| [Composition and candidates](composition.md) | Engine interface, composition lifecycle, candidate strip and grid |
| [Associated phrases and code lookup](phrases-and-lookup.md) | Seed-based follow-ups and reverse table lookup |
| [Letter gestures](gestures.md) | Secondary characters, touch decisions and the reserved glide path |
| [Editing and fields](editing.md) | QWERTY, mixed input, punctuation, field policies and Enter |
| [Dictionary data](data.md) | Development seed, importer, table versions and source licences |
| [Dictionary scale](dictionary-scale.md) | Offline synthetic workload, import costs and lookup speed |
| [Typing settings](settings.md) | Enabled layouts, defaults, feedback and dictionary status |
| [Local learning](learning.md) | Opt-in frequency ranking, storage and sensitive editor boundaries |
| [Keyboard accessibility](accessibility.md) | Spoken key meanings, touch targets, motion and contrast |
| [Verification](verification.md) | JVM fixtures, editor and accessibility checks, and offline coverage |
| [Wireframes](wireframes.html) | Phone-width states and interaction annotations |

## Feature summary

The local lab includes English QWERTY, numbers and symbols, emoji, and
Jyutping, Cangjie and Quick. It supports mixed literal and Chinese input,
candidate expansion, code lookup, associated phrases, learning controls and
editing gestures. Dictate and Translate remain available in eligible fields.
The app includes original development seeds, and local imports can expand
the dictionaries after source review. Associated phrases still come from
the seed. Connected editor tests and synthetic scale results are in
[verification](verification.md) and [dictionary scale](dictionary-scale.md).

## Deferred / to-do

- [English glide typing](glide.md#recognition) is designed. Shipping depends on
  approving an English word list and meeting the accuracy and latency gates.
  The standalone demo is on the local `demo/m20-glide` branch at `glide-demo.html`.
- [Jyutping glide](glide.md#jyutping) is designed. It needs an approved lexicon
  and a separate test of syllable and Han candidate accuracy.
- [LLM prediction](llm-prediction.md) is designed. The
  [interactive mock](llm-prediction-demo.html) demonstrates the interactions
  with canned output and timing.

## Open questions for the product owner

- Which dictionary files and revisions may be used locally or distributed?
  See the source and licence options in [Dictionary data](data.md).
- Which Android device should we use to verify spoken Cantonese TalkBack
  output, selection announcements and one-handed reach?
- Who should try the Hong Kong alpha, and which setup, typing and voice
  tasks should the pilot cover? The pilot can confirm the control-row mic
  and generation 5 default.
