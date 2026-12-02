# LLM-assisted prediction

Use context on both sides of the cursor to improve Hong Kong Cantonese and
mixed-language typing while the local engine continues to answer each key.

[Plan index](index.md) · [Interactive mock](llm-prediction-demo.html)

## Ranked features

| Rank | Feature | Value and feasibility |
| --- | --- | --- |
| 1 | Context-aware Jyutping and Cangjie re-ranking | High value and the smallest integration. Score the existing lexicon candidates with the prefix and suffix visible to the model. Prioritise groups such as 係／系／繫, 佢／渠 and 嘅／既. Preserve the literal and all original candidates. |
| 2 | Sentence-level Jyutping conversion | High value for longer messages. Build an n-best lattice from syllable splits and local word candidates, then rescore complete paths with the model. For `ngodeigammaanheoisikfaan`, the local lattice supplies paths including 我哋今晚去食飯. Keep the scored path aligned to its raw code for editing and undo. |
| 3 | Ghost-text phrase continuation | Useful when adding a phrase in the middle of a message. Generate a short fill-in-the-middle span with the suffix visible. Render the ghost as a preview and insert only on a candidate tap or a rightward swipe on Space. |
| 4 | Repair an already-committed word | Useful after a plausible homophone slips through. Tap a committed word and request alternatives for its exact span. The editor confirms the range before replacement and Backspace can revert it. |
| 5 | Mixed 中英 prediction | Valuable for HK messages such as 「聽日個 meeting cancel 咗」. Preserve explicit Latin input and Hong Kong spelling. Evaluate mixed-script insertion, casing and spacing before expanding generated suggestions. |
| 6 | Contextual glide disambiguation | Can resolve near-identical paths once the glide decoder exists. Restrict suggestions to the local glide shortlist and keep the gesture decoder's geometric confidence in the score. |

## Scheduling and editor ownership

The local engine publishes the literal, composing state and lexicon candidates
first, within 20 ms per key. The predictor runs asynchronously on a
non-UI executor after a 60–100 ms quiet window. A rank or generation request
has an end-to-end deadline of 150–300 ms from the triggering key or tap,
including debounce, transport and queue time. Screen updates, cancellations
and local edits use the same editor session and generation.

Capture the connection identity, absolute selection, composing or repair
range, raw code, visible prefix and suffix, and candidate revision as one
immutable request. Increment the generation on a key, cursor move, text
change, focus change or privacy change. Cancel the previous job and discard
any response with a mismatching session, generation, candidate revision or
range. Check the editor again before applying a write. If the editor cannot
supply a reliable window, keep local candidates. A backend that ignores
cancellation still cannot publish or edit through a stale token.

Use a small in-memory cache keyed on a per-session hash of both context
slices, selection/range, code, candidate IDs, request kind and backend/model
revision. Limit entries and lifetime, clear on field or privacy changes,
and keep hashes, inputs and outputs out of logs and persistent storage.
Reuse an exact hit only against the active generation. Cancel speculative
requests when the user opens another app or moves to an ineligible field.

```kotlin
interface Predictor {
    suspend fun predict(request: PredictionRequest): PredictionResult
}

data class PredictionRequest(
    val editorSession: Long,
    val generation: Long,
    val candidateRevision: Long,
    val deadlineNanos: Long,
    val before: String,
    val after: String,
    val target: TextRange,
    val rawCode: String?,
    val task: PredictionTask,
    val lattice: List<LocalCandidate>,
)

data class PredictionResult(
    val editorSession: Long,
    val generation: Long,
    val candidateRevision: Long,
    val rankedIds: List<String>,
    val insertions: List<String>,
)
```

The coordinator owns timeouts and validation. Ranked IDs must exist in the
request, appear at most once and be scoped to the relevant local paths.
Generated insertions are bounded plain text with the original suffix intact.
A model result never submits an editor action or triggers a new request.

## Candidate strip and acceptance

Reserve fixed-width slots and a label area when the local strip opens.
Re-ranking can update slot contents before the user starts interacting.
Pin the strip during a tap, press, accessibility focus, scroll, expanded-grid
interaction or Space drag. A result that arrives while it is pinned waits
for release and applies only if the generation still matches. Each touch
captures the candidate ID at pointer-down. Keep the raw literal in its own
slot, truncate long labels visually and expose full accessible labels.

A continuation occupies a reserved suggestion slot and may show a ghost
at the caret. Prefer an IME-owned visual overlay when a reliable caret
anchor exists. In other editors, show the phrase in the strip. A swipe right
on Space claims the gesture only while a valid continuation is offered.
Otherwise, Space retains its existing cursor trackpad behavior. A candidate
tap or the swipe inserts only the validated middle span and leaves following
text in place. Repair shows the target word and alternatives on demand.

## Backends and phasing

| Backend | Approach and trade-offs |
| --- | --- |
| On-device | Evaluate 0.5–1.5B-parameter multilingual models with 4-bit weights. Budget roughly 0.3–1 GB for packaged weights and measure additional runtime memory. Capped contexts, warmed workers and thermal checks matter for battery and latency. Test HK Cantonese and code-switching quality separately. All editor text stays on the phone. |
| Paired Mac or PC via Munia Relay | A user-approved paired machine can run a stronger model. Transport, wake-up, queueing and inference all count against the deadline. Use an authenticated, encrypted session and cancel at expiry. Paired-machine failure falls back immediately to the local strip. |
| Hosted opt-in | Consider the separately consented hosted polish route after a controlled pilot. Offer a clear per-feature choice, a processing indicator and retention terms. Measure tail latency and contextual quality before expanding to generated text. [Munia Mobile roadmap](../../../../research/munia-mobile/roadmap.md) |

First benchmark re-ranking offline against the existing lexicon and choose an
on-device candidate on quality, memory and latency. Pilot re-ranking and
explicit repair before sentence conversion and generated continuations.
Consider pairing as a separate opt-in experiment for quality the phone
cannot reach, with local fallback throughout. Consider hosted processing
only after the paired and on-device quality and privacy evidence is reviewed.
Backend changes require the user to select the destination.

## Privacy

Prediction starts off. Block it before reading context in password,
incognito, `IME_FLAG_NO_PERSONALIZED_LEARNING`, URL, number, phone and
date/time fields. Gate again before sending and applying. Start with at most
384 UTF-16 units before and 128 after the caret and clip at grapheme
boundaries. Include the target range, raw code and bounded candidate text
needed for the task. Omit app identities, clipboard data, gestures, audio
and unrelated selections. For remote backends, transmit only that eligible
window and task payload. Show a persistent source label such as On device,
Paired Mac or Hosted while prediction is enabled, with a way to disable it
from the keyboard. Losing eligibility cancels pending work and clears its cache.

## Offline evaluation

Build a licensed or consented offline corpus of HK Cantonese messages,
paired prefix/suffix cloze examples, mixed-language edits and explicit
homophone groups. Use held-out speakers and templates. Keep tuned examples
separate from test data. Compare the local engine alone, context that only
looks back, and bounded context on both sides. Measure keystroke savings at
equal final-text correctness, top-1 candidate accuracy, homophone accuracy,
sentence exact match, repair accuracy, and changes that alter intended
meaning. Report p50/p95/p99 for local work and predictor latency, plus
timeout, cancellation and stale-drop rates on each device/backend fixture.
Exercise field privacy and stale-result rejection with fake transports and
recorded timing distributions. This design and mock require no service
connection.
