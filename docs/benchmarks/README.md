# Performance benchmarks

This is the record of Munia's application performance: recording UI updates, streaming
responses and transcript processing. Start with the [current baseline](BASELINE.md) to see the
latest measured numbers. [Speech and model benchmarks](../guides/benchmarks/README.md) cover
setup-specific inference services separately. Research that evaluates replacing a runtime,
engine or model (MLX, pure-Rust inference …) lives in [docs/research/](../research/README.md),
with its decision; it does not change the application-overhead baseline.

| Document | Purpose |
|---|---|
| [Current baseline](BASELINE.md) | Readable reference for the latest optimized snapshot and its environment. |
| [Baseline data](baseline.json) | Raw samples and provenance, usable with the benchmark runner's `--compare`. |
| [Methodology](methodology.md) | Workloads, timing boundaries, statistics and limitations. |
| [Report template](REPORT_TEMPLATE.md) | Standard report for each performance PR. |
| [Text around the cursor: Chromium and Electron apps](reports/2026-12-18-cursor-context-electron/README.md) | 95% of field reads found no text because Chromium and Electron apps hide their text fields until asked; Munia now asks them, and also reads the rest of the line after the cursor: new cases 18 to 21 of 21 samples (built-in Qwen3.5-4B) and 13 to 21 (server model), existing cursor cases unchanged within noise. |
| [Polish: numbers and signs](reports/2026-12-25-polish-numbers-symbols/README.md) | Numbers are typed as 0-9 and spoken signs as `-`, `_` and `%` where the sentence calls for them: new holdout cases 56% to 75% on Qwen3-4B, and 88% on the hosted model; older dev cases 91.2% to 93.6%. |
| [Polish: self-corrections](reports/2026-12-18-polish-self-corrections/README.md) | "At six, sorry, I mean at four" is typed as "at four" in seven languages: existing self-correction cases 33 to 57 of 63 samples (built-in Qwen3.5-4B) and 18 to 57 (server model); all 270 older cases 86.7% to 90.1% built-in. |
| [Polish: spelled words and replies](reports/2026-12-18-polish-spelling-and-replies/README.md) | A word spelled letter by letter is written once as spelled (6 to 84 of 84 samples), and replies to dictated requests no longer reach the app (6 to 0 of 120, server 4B model); existing cases 87.4% to 86.7% built-in, within noise. |
| [Qwen3-ASR-0.6B-HK-Cantonese](reports/2026-11-14-hk-cantonese-0.6b/README.md) | The 0.6B Hong Kong Cantonese fine-tune against the shipped 1.7B on an M1 Pro: its Q6_K passes as many of 41 speech clips (34), one Cantonese clip fewer, at about half the time, 1 GB less memory and 0.71 GB to download; workable as a second, small-Mac built-in model, not as a replacement. |
| [Qwen3-ASR-1.7B-HK-Cantonese](reports/2026-11-10-hk-cantonese-asr/README.md) | The Munia team's Hong Kong Cantonese fine-tune of Qwen3-ASR 1.7B against the stock model on an M1 Pro: version 2 Q6_K passes as many of 41 speech clips (34) with one more Cantonese clip right and writes Hong Kong characters itself, about 25% slower; its Q4_K_M wrote English clips in Chinese. |
| [Text before the cursor](reports/2026-11-08-cursor-context/README.md) | Opt-in polish context from the field: on 17 new cases, samples passed went from 39 to 51 of 51 (built-in Qwen3.5-4B) and 32 to 44 (server model); context alone was not enough, code drops copied context and fixes the first letter's case. |
| [Dictionary words to the recognizer](reports/2026-11-08-dictionary-to-speech/README.md) | The dictionary now reaches speech recognition too: dictionary terms spelled right went from 3 to 16 of 24 (Qwen3-ASR 1.7B) and 6 to 15 of 24 (Whisper large-v3-turbo), none forced into clips that do not say them, other clips unchanged. |
| [Pill: endless animations piled up](reports/2026-11-07-pill-endless-animations/README.md) | After a week the pill's page held over 1 GB and grew ~20 MB/s while showing: framer-motion's `repeat: Infinity` dot kept animating after it unmounted, one more loop per dictation; the dots are CSS now and framer does no work while recording. |
| [Polish copies the recognizer's pause commas](reports/2026-11-06-polish-pause-commas/README.md) | Polish kept the comma Qwen3-ASR and Whisper write at every Chinese and Japanese pause; removing ， and 、 from the text sent to polish raised the 18 new `over-punctuation` cases from 41 to 54 of 54 samples (built-in) and 30 to 38 (server). |
| [Polish completes unfinished sentences](reports/2026-11-04-polish-unfinished-sentences/README.md) | Dictating "The message should include" pasted an invented list in 1.2.1; on 15 new `unfinished` cases the server 4B model adds one in 25 of 45 samples, all now caught by the answer check (extended to bulleted lists); a prompt rule was tried and dropped because it cost the built-in model. |
| [Polish answers dictated questions](reports/2026-11-03-polish-answers-questions/README.md) | Dictation pasted answers to dictated questions and requests; a stricter rule 10 and a code check cut them from 39 to 1 of 162 samples (server 4B model) and 3 to 0 (built-in), measured on 54 new `no-answer` cases in six languages. |
| [Keeping Built-in AI warm](reports/2026-10-29-warm-builtin-ai/README.md) | A 30-dictation session per model: the first dictation and language switches re-read ~4,000 tokens; a warm-up and a slot per language cut Qwen 3.5 4B's session from 171 s to 64 s. |
| [Cantonese model sizes](reports/2026-10-20-cantonese-model-sizes/README.md) | Built-in Cantonese setup on an M1 Pro: Qwen 3.5 4B Q4_0 writes 36% faster than Q4_K_M at the same quality; Qwen3-ASR Q4_K_M (mradermacher's published file measured the same) is 21–28% faster than Q8_0 with the same transcripts but one punctuation mark; a polish slot per language removes a 10–15 s prompt re-read on every language change. |
| [Polish hesitation sounds](reports/2026-10-09-polish-hesitation-sounds/README.md) | PR #81 measured with `evals/`: dev 70% to 78%, holdout 53% to 55%; lists kept. |
| [Polish fillers and dashes](reports/2026-10-09-polish-dashes-and-fillers/README.md) | PR #81 with the built-in 4B model: English fillers and final dashes gone; Chinese fillers unchanged. |
| [Language evaluations](reports/2026-10-09-language-evals/README.md) | First polish and speech quality baseline per language (`evals/`). |
| [Built-in Chinese variants](reports/2026-10-09-builtin-chinese-variants/README.md) | Cantonese output comes from the Hong Kong language's instructions, not the models. |
| [Whisper encoder window](reports/2026-10-05-whisper-audio-ctx/README.md) | Built-in speech about twice as fast on short dictations. |
| [Chosen microphone](reports/2026-10-06-mic-device-cache/README.md) | Recording starts about 0.28 s sooner with a mic chosen in Settings. |
| [Native target check](reports/2026-10-05-native-target-check/README.md) | Paste's target-app check without AppleScript, about 0.5 s per dictation. |
| [Dictionary work](reports/2026-10-03-dictionary-work/README.md) | Isolated Add drafts, reused INSERTs and borrowed JSON export. |
| [Speech-check memory](reports/2026-10-03-voice-check-memory/README.md) | Direct PCM analysis and one window-level buffer. |
| [Waveform frame work](reports/2026-10-03-waveform-work/README.md) | Fewer repeated style writes and bounded resume work. |
| [First improvement](reports/2026-10-03-local-overhead/README.md) | Recording subscriptions, stream buffering and Cantonese conversion. |

## Structure

```text
docs/benchmarks/
  README.md
  BASELINE.md                 # generated readable baseline
  baseline.json               # current after snapshot, with a report backlink
  methodology.md
  REPORT_TEMPLATE.md
  reports/
    YYYY-MM-DD-short-slug/
      README.md               # completed report template
      before.json             # fresh measurement of the PR base
      after.json              # measurement of the proposed change
      ...                     # optional intermediate / alternating measurements
```

Report directories are append-only evidence. Keep both raw snapshots and any confirming runs;
never replace old measurements when the baseline advances. Add a dated correction if a report
needs an interpretation fixed. Executable fixtures live in `apps/desktop/benchmarks/` and
`apps/desktop/src-tauri/benches/`; the runner is `scripts/benchmark-local.mjs`.

## Decisions, including no change

Before repeating an optimization proposal, search [docs/research/](../research/README.md) and
the reports here for the component or runtime name. A performance experiment that does not
result in a shipping change still gets a dated record: in its report here when it tunes
Munia's own code, or as a research entry when it evaluates a different runtime, engine or
model. A new runtime release or hardware target can justify new evidence; the same hypothesis
alone does not.

Keep rejected and deferred candidates in their reports. Do not promote an experimental
runtime into `baseline.json` merely because one workload is faster. Use a new dated report
when the inputs, acceptance criteria or implementation change.

## Performance PR workflow

1. Identify a user-visible cost or measured hot path and read the current baseline. Define the
   workloads and expected outputs before changing production code. If a workload is missing,
   add it first and use that same harness on both versions.
2. Create `reports/YYYY-MM-DD-short-slug/README.md` from the report template. On the PR base,
   capture a **fresh before run** on the machine that will measure the candidate. Record the
   revision, source hash and any uncommitted instrumentation. The committed baseline is a
   reference, not a substitute for this fresh measurement.
3. Make one focused improvement at a time. Capture the candidate with the same harness,
   dependencies, build settings, hardware and toolchain. Keep intermediate results when they
   explain which change helped. Run benchmarks without concurrent builds or tests.
4. Report all workloads, including controls and regressions. Include median, p10/p90, units,
   deterministic counts where relevant, absolute savings and the user-facing implication.
   Label changes within noise as inconclusive; use alternating runs to confirm small gains.
   Run correctness checks and explain any accepted tradeoffs.
5. Promote the completed report in the same PR. Reviewers see both the proposed baseline
   update and its before/after evidence. The shared baseline advances when that PR merges;
   unmerged experiments do not change the baseline on the default branch.
6. If another change lands in the same performance path before merge, rebase and repeat the
   affected measurements before updating the proposed baseline.

For example, from the repository root (substitute the report directory):

```sh
mkdir -p docs/benchmarks/reports/2026-10-04-example
cp docs/benchmarks/REPORT_TEMPLATE.md docs/benchmarks/reports/2026-10-04-example/README.md

# On the PR base, before changing production code:
npm --prefix apps/desktop run bench:local -- --out docs/benchmarks/reports/2026-10-04-example/before.json

# On the candidate, using the same harness:
npm --prefix apps/desktop run bench:local -- --out docs/benchmarks/reports/2026-10-04-example/after.json --compare docs/benchmarks/reports/2026-10-04-example/before.json

# After completing the report and correctness checks, propose the new baseline:
node scripts/benchmark-baseline.mjs docs/benchmarks/reports/2026-10-04-example
node scripts/benchmark-baseline.mjs --check
```

The promotion command verifies matching before/after metadata and workloads, requires at least
three process runs with fifteen measured samples each, and generates `BASELINE.md` and
`baseline.json` from the archived `after.json`. It does
not decide whether an optimization is worthwhile; that judgment belongs in the report and PR.
The [PR template](../../.github/pull_request_template.md) points reviewers to this evidence.

## Changing the benchmark

Keep workload IDs stable while their meaning stays the same. New input sizes, timing boundaries,
fixtures or units need a new workload ID or a documented suite revision. Record why a workload
was added or retired; dropping a slow workload is not an improvement.

When the harness, dependencies, build settings, machine or toolchain changes, the old baseline
may no longer be comparable. Measure the PR base and candidate under the **same new setup**,
and mark the report as a baseline reset. Archive the old reference and start a new comparison
series; never present differences between incompatible environments as a code speedup. If the
change itself modifies the toolchain/dependencies/build profile, isolate and describe that
experiment separately rather than bypassing the local runner's compatibility checks.

## Reading the numbers

The default is three process runs with fifteen measured samples each, after warmup. Use the
median of process medians and the sample p10/p90 range, as described in
[methodology](methodology.md). A smoke run with `--runs 1` cannot become a baseline.

For time, allocation and render counts, lower is better. Report signed percentage change as
`(after / before - 1) × 100`; a negative value means a reduction. When the before value is zero,
use an absolute difference instead of a percentage. Higher-is-better metrics such as throughput
must say so explicitly. Separate confirmed gains from noisy results.

CI checks the baseline's consistency, not machine-dependent timing thresholds. Correctness and
deterministic behavior remain normal tests. These local measurements do not measure model
inference, microphone latency, native-window rendering or battery usage.
