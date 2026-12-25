# Language evaluations

A dataset and runner for measuring how well Munia **polishes** dictations and **recognises
speech**, in every language, through the app's own code. It needs only text and audio, so an
agent can run it, read the failures and improve the dataset or the polish prompt on its own.
The design is plan [`language-evals`](../docs/plans/2026-10-09-language-evals/index.md); the
loop for agents is in [AGENTS.md](AGENTS.md).

## Commands

Run from the repository root.

```sh
npm --prefix apps/desktop run eval -- check                                   # validate the dataset (offline)
npm --prefix apps/desktop run eval -- polish --llama-model <file.gguf>        # built-in AI (llama-server)
npm --prefix apps/desktop run eval -- polish --ai-url http://127.0.0.1:8080/v1 --ai-model <name>   # any OpenAI-compatible server
npm --prefix apps/desktop run eval -- speech --whisper-model <ggml-file.bin>  # built-in speech (whisper.cpp)
npm --prefix apps/desktop run eval -- speech --speech-url http://127.0.0.1:8178/v1 --speech-model <name>
npm --prefix apps/desktop run eval -- synth                                   # make the synthetic clips (macOS `say`)
npm --prefix apps/desktop run eval -- fetch                                   # download the external clips (see Speech clips)
```

Options for `polish` and `speech`:

| Option | Meaning |
|---|---|
| `--lang yue,en` | Only these languages (folder names). |
| `--split dev\|holdout\|all` | Which cases; default `dev`. |
| `--tag numbers` / `--id en-011` | Only cases with this tag / these ids. |
| `--n 3` | Samples per polish case (temperature noise); default 3. |
| `--context prompt.chatgpt` | The app dictated into, a built-in profile id (`apps/desktop/src-tauri/src/app_detector/profiles.rs`); default: a general app. |
| `--languages en,zh-Hant-HK` | The user's language list for polish routing (default: the app's default list). |
| `--detected yue` | Simulate one detected speech code for a polish run. Omit to route on hints alone. Use separate runs for different codes. |
| `--baseline <file>\|none` | Compare with this baseline; default `evals/baselines/<kind>-<model>.json` if it exists. |
| `--save-baseline` | Write the results into that baseline file (only when intended, see AGENTS.md). |
| `--cursor-context off` | Polish: do not give cases their `before_cursor` or `after_cursor` text. |
| `--dictionary off` | Speech: do not give clips their `dictionary` words, to measure what the words change. |
| `--out <dir>` | Where results go; default `output/evals/<time>-<kind>/` (git-ignored). |

The built-in AI needs `apps/desktop/src-tauri/binaries/llama-server-<triple>` (`bash apps/desktop/scripts/build-llama-server.sh`)
and a GGUF file; the recommended one is `Qwen3-4B-Instruct-2507-Q4_K_M.gguf`, which the app
downloads into its `models` folder. The built-in speech test needs a ggml Whisper model, such as
`ggml-large-v3-turbo-q5_0.bin` from the same folder.

Each run writes `summary.md` (per language, per tag, failed checks, every failing case with its
answer) and `results.json` (every sample). Nothing is sent anywhere except the server you name;
the only download is `fetch` (also run by `speech` when a clip it needs is missing).

### How it reuses the app

`scripts/evals/cli.mjs` starts `apps/desktop/src-tauri/examples/eval_run.rs`, which calls the same code as a
dictation: language routing, the polish prompt, `LlmProvider::polish` with its clean-up of the
answer, and the dictation language guard; for speech, the recognition provider with the voice
check and hallucination filters. Scoring is plain Node in `scripts/evals/score.mjs`.

The speech corpus contains 101 cases. The vocabulary refresh replaced the spoken input in
five synthetic cases: `sp-en-009`, `sp-en-013`, `sp-yue-009`, `sp-yue-012`, and `sp-zh-009`.
The new filenames keep local synthesis from picking up cached versions of the old clips.
Eight other cases have only vocabulary or expectation edits, so their recordings still match.
The case IDs and split sizes stay the same. Earlier benchmark reports describe the original inputs.

## Layout

```
evals/
  languages.json            one entry per language: unit (word|char), fillers, dialect
  polish/<lang>/dev.jsonl   cases used for tuning
  polish/<lang>/holdout.jsonl  cases never used for tuning
  speech/<lang>/manifest.jsonl
  speech/<lang>/audio/      recordings (16 kHz mono 16-bit WAV); audio/synthetic/ is generated,
                            audio/external/ is downloaded by `fetch` (both git-ignored)
  baselines/<kind>-<model>.json
```

With `--presets`, each language in `--languages` uses its preset from `presets/languages/`, as an
app that downloaded it does (its instructions and routing hints), instead of the built-in
instructions. Use it to measure what users of a preset get: `npm --prefix apps/desktop run eval -- polish --lang yue
--languages en,zh-Hant-HK --presets …`.

## Polish cases

One JSON object per line:

| Field | Required | Meaning |
|---|---|---|
| `id` | yes | Unique across the dataset, lowercase-kebab, language prefix (`yue-014`, `en-h03` for holdout). |
| `input` | yes | A realistic Whisper-style transcript: no punctuation, fillers, run-ons, spoken numbers. |
| `expected` | yes | The ideal polished text. |
| `accept` | no | Other answers that are equally right. |
| `must_contain` / `must_not_contain` | no | Words that must survive / must be gone (ASCII words match whole words, case-insensitive). |
| `tags` | yes | From: `filler`, `self-correction`, `numbers`, `symbols` (a spoken `-`, `_` or `%`, or a word such as “minus” that must stay a word), `punctuation`, `newline`, `list`, `dash`, `keep-meaning`, `script`, `dialect`, `mixed-language`, `no-answer` (a dictated question or request that must be written down, not answered or carried out), `spelled` (a word the speaker spells letter by letter, which must be written once as spelled), `unfinished` (a sentence the user stopped mid-way, which must not be completed), `over-punctuation` (one flowing thought: no more commas or sentence breaks than the reference, also when the transcript has pause commas), `cursor-context` (a case with `before_cursor` or `after_cursor`). |
| `split` | yes | `dev` or `holdout`; must match the file. |
| `max_error` | no | Allowed error rate for this case (default 0.3 words, 0.25 characters). |
| `before_cursor` | no | The field's text before the cursor, given to polish as context (plan [`cursor-context`](../docs/plans/2026-11-08-cursor-context/index.md)); needs the `cursor-context` tag. |
| `after_cursor` | no | The rest of the line after the cursor, given to polish as context; needs the `cursor-context` tag. A case with it also checks that the output ends with a full stop exactly when `expected` does. |
| `notes` | no | Why the case exists, and credit for its source. |

A sample **passes** when, for at least one of `expected` and `accept`, all checks pass:

- **error**: word error rate (characters for Chinese and Japanese) after removing punctuation and
  case, at most `max_error`;
- **must_contain / must_not_contain**;
- **filler**: none of the language's fillers (`languages.json`) unless the reference has it;
- **dash**: no em or en dash unless the reference has one;
- **numbers**: the same digit numbers as the reference (list numbering ignored);
- **symbols** (cases tagged `symbols` only): the same `-`, `_` and `%` signs in the same order as
  the reference;
- **list** and **layout**: the same number of list lines, lines and paragraphs as the reference;
- **punctuation** (cases tagged `punctuation` only): the same number of sentence breaks;
- **over-punctuation** (cases tagged `over-punctuation` only): no more sentence breaks and no more
  commas (also 、 ; :) than the reference;
- **script** (Chinese): no characters of the other script (Simplified vs Traditional);
- **continuation** (cases tagged `cursor-context` only): the first letter has the reference's
  case, so a dictation continues the field's sentence or starts a new one as it should;
- **dialect** (Chinese): no Mandarin-only words in Cantonese, no Cantonese words in Mandarin,
  unless the reference has them.

`npm --prefix apps/desktop run eval -- check` also runs every case's `expected` and `accept` through these checks, so
a case cannot demand something its own answer fails.

## Speech clips

`manifest.jsonl`, one clip per line: `id`, `audio` (path under `audio/`), `text` (the exact
words), optional `accept`, `tags` (`clean`, `numbers`, `names`, `dialect`, `mixed-language`,
`noisy`, `accent`, `dictionary`), `source` (`recording`, `synthetic-say` or `external`), `licence`, `speaker`,
`split`, for synthetic clips `say_voice` (and `say_text` when the spoken text differs), and for
downloaded clips `fetch` (see [External clips](#external-clips)).

Dictionary clips (plan
[`dictionary-to-speech`](../docs/plans/2026-11-08-dictionary-to-speech/index.md), tag
`dictionary`) also have `dictionary`, the user's words that the recognizer is given, and one
or both of:

- `terms`: dictionary words the clip says. Each must appear spelled exactly as written, case
  included (ASCII terms as whole words).
- `must_not_contain`: dictionary words the clip does not say, usually because a sound-alike is
  said (“gray sun” with the dictionary term Greyson). The recognizer must not force them in.

The score is the error rate after converting the answer into the reference's script (Whisper
often writes Cantonese in the wrong script; that is reported as a separate `script` check, and
the raw error is kept as `raw_error`). A clip passes at 15% error or less with no Mandarin words in
a Cantonese answer, and with its `terms` and `must_not_contain` checks met.

Synthetic clips are made with macOS `say` and are not committed; they are a smoke test, far
cleaner than real speech. **Real recordings are preferred**: short (under 15 s), 16 kHz mono
16-bit WAV, committed under `audio/`. A large external set belongs in a fetch script, not in git.

### External clips

Clips from a public set (`source: external`) are either committed, when they are few and small,
or **fetched**: the manifest keeps the text and a `fetch` object, and `npm --prefix apps/desktop run eval -- fetch`
downloads the audio into `audio/external/` (git-ignored):

| `fetch` key | Meaning |
|---|---|
| `url` | An https URL **pinned to a version** (for Hugging Face, `resolve/<commit sha>/…`, never `main`), so a new release of the set cannot change the score. |
| `member` | When `url` is a `.tar.gz`: the clip's path inside it. All members of one archive come out in one pass. |
| `sha256` | Of the clip **after** conversion to 16 kHz mono 16-bit WAV. `fetch` refuses a clip that does not match, and `check` reports a downloaded one that has changed. |

Archives are cached in `output/evals/cache/`; `--force` rewrites the clips from the cache. The
source must already be 16 kHz (16-bit PCM or 32-bit float, channels are averaged); `fetch` does
not resample.

Only sets licensed **CC0-1.0 or CC-BY-4.0** qualify, because the manifest republishes their
transcripts. Sets released for research only or under a signed agreement (for example MDCC and
MCE for Cantonese), and audio from video platforms, cannot be added, even as fetch entries.

The Cantonese clips so far:

| Clips | Set | Licence | How |
|---|---|---|---|
| `sp-yue-cv-*` (20) | [Common Voice](https://commonvoice.mozilla.org/) zh-HK 23.0, test split | CC0-1.0 | Committed in `audio/common-voice/`: Common Voice now needs an account to download, so CI and new contributors could not fetch it. |
| `sp-yue-fleurs-*` (40) | [FLEURS](https://huggingface.co/datasets/google/fleurs) `yue_hant_hk`, test split (Conneau et al., 2022, [arXiv:2205.12446](https://arxiv.org/abs/2205.12446)) | CC-BY-4.0 | Fetched (one 480 MB archive, once). Formal written Chinese read aloud. |

Both were picked at random (seeded `20261110`, one clip per speaker for Common Voice) from the
clips whose transcript `joe2643/Qwen3-ASR-1.7B-Cantonese-HK` v2 (BF16, greedy, language forced to
Cantonese, `qwen-asr` 0.0.6; Hugging Face revision `5afb91dc`, v2 tip `5c1df898`, fine-tuned from
`Qwen/Qwen3-ASR-1.7B` revision `7278e1e`) matched at 10% CER or less (after OpenCC `t2s`, number
normalisation and space removal), so that a failure here points at the recognizer under test rather
than a wrong transcript. Because the filter used a fine-tuned Qwen3-ASR model rather than a separate
recognizer family, clips where it exceeded 10% CER were excluded before sampling, which leans the
subset towards Qwen3-ASR models (on stock `Qwen/Qwen3-ASR-1.7B` BF16, 16/20 Common Voice and 38/40
FLEURS clips are at or below 10% CER, with the remaining 6 clips at 10.3%-11.8%). Clips with digits
were left out (the sets write `120` for a spoken 一百二十). Every clip must also pass Munia's
voice check (`stt/silence.rs`: at least 200 ms louder than −45 dBFS and 12 dB above the noise
floor), or the app drops it as "no speech" and the case measures the voice check, not the
recognizer. Two FLEURS recordings failed it (loudest 20 ms at −41 and −46 dBFS), so
`sp-yue-fleurs-024` and `-033` use another speaker's recording of the same sentence (both
replacements also pass the 10% CER filter at 7.1% and 0.0% CER under v2).

Training-set overlap audit for `Qwen3-ASR-1.7B-Cantonese-HK` (v1, v2, v2.1) and
`Qwen3-ASR-0.6B-Cantonese-HK` across all training and dev manifests (`Common Voice zh-HK 23.0`,
`FLEURS yue_hant_hk`, `Common Voice 21.0 yue`, `MDCC`, `LegCo`, `zoengjyutgaai`, `MCE`, plus
additional colloquial Cantonese speech manifests and short-command clips): **0/20** Common Voice
and **0/40** FLEURS clips (including the two swapped FLEURS recordings in `224e613`) overlap by
clip filename/ID or audio-bytes SHA-256; **0/20** and **0/40** overlap by normalized transcript text
(exact, punctuation-stripped, OpenCC `t2s`, and `咗`/`左` variants), **0/40** by FLEURS sentence ID,
and **0/20** by Common Voice test speaker. Two caveats remain for model selection: the fine-tunes
trained on the disjoint `train` splits of both corpora (`Common Voice zh-HK 23.0` train and `FLEURS
yue_hant_hk` train), so both test sets are in-domain; and 9/20 Common Voice clips (`sp-yue-cv-001`,
`-002`, `-003`, `-005`, `-006`, `-007`, `-009`, `-013`, `-019`) use Common Voice Hong Kong
place/street-name sentence templates whose carrier frames (with different place names) appear in
`Common Voice zh-HK 23.0` train (0/40 FLEURS clips share a carrier template or near-duplicate
sentence with `FLEURS` train).

## Adding a language

1. Add an entry to `languages.json` (`unit: "char"` for languages written without spaces; list
   the fillers that are always fillers, never words with meaning).
2. Create `polish/<lang>/dev.jsonl` and `holdout.jsonl` (about 10 cases to start; 25 to 40 dev and
   10 holdout for a main language), covering every tag that applies.
3. Optionally add `speech/<lang>/manifest.jsonl`.
4. Run `npm --prefix apps/desktop run eval -- check`, then a polish run.

## Contributing data

- Text and audio are licensed **CC0-1.0** or **CC-BY-4.0** (name the licence on each clip). A
  public download is not enough: the set's own licence must be one of these.
- Recordings only with the speaker's consent; say who spoke in `speaker` (a name or "volunteer").
- No private data: no real names of private people, addresses, numbers, company secrets or
  anything dictated in real work. Write invented sentences that sound like real dictation.
- **Holdout cases are never used for tuning.** Do not change a holdout case to make a score pass;
  fix a holdout case only when it is wrong, and say so in the PR.

## Dictation language guard

Run `cargo test --test language_drift` from `apps/desktop/src-tauri` without a model.
[drift.jsonl](drift.jsonl) pairs each synthetic input with an acceptable cleanup and a
language change to reject. The 1,200 original CC0 cases combine 20 places or objects with
20 sentence patterns each for spoken Cantonese, English and mixed openings. Adjacent Han
and Latin text, punctuation, digit forms, long sentences and both directions of an opening
switch are included. These related contrasts check behavior. They cannot estimate how often
a model makes the mistake. The ordinary polish and speech datasets remain separate.
