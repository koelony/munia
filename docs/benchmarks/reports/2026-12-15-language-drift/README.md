# Desktop dictation language drift

This is an evaluation of plain Dictate in [v1.3.1](https://github.com/koelony/munia/releases/tag/v1.3.1).
The aim is to preserve each spoken language and register through recognition, cleanup and insertion.
The comparison uses the same audio and references on both sides. It isolates the language changes
from the newer, independent speech activity filter on main.

## Method

The two OpenAI-compatible llama.cpp services reported Qwen3-ASR HK 1.7B Q8_0 and an abliterated
Qwen3.5 4B Q4_K_M. Neither reported an exact model revision or runtime version. No server settings
were changed. The general desktop context used Clean, preserve script, translation off, the
English v3 and Hong Kong Cantonese v4 library presets, and automatic recognition without a dictionary.
The speech client omitted language, tried verbose JSON, then used ordinary JSON after HTTP 400.
The treatment requests temperature zero. It leaves the model and language choices intact.
Chat used the released system and user messages, temperature 0.3, 4,096 output tokens and streaming.

A private runner fed WAV or reference text into the tagged Rust providers and reproduced spoken-language
routing. The old evaluation runner put the language list in translation settings, so it could miss the
very prompts under test. The CLI now uses the spoken-language list and accepts `--detected`.
Text-only comparisons replay exactly the same model candidates through both Rust checks. The audio
comparison uses fresh model outputs after the request change and applies the final check to the saved
candidates. The two model stages were run separately, without driving a target app. A rejected answer
keeps the transcript, losing any useful polish. A cut-off answer also falls back to the transcript.

Rates below are automatic screening results. A flag is a shift from oral markers to written forms,
a language or script appearing or disappearing, or a changed opening within the first three lexical
units. One unit is a Han character or a Latin word. Japanese and Korean use kana and Hangul evidence.
The Mandarin comparison also flags the reverse register change and script flips. The checks count
each utterance once. A missing English word class in synthetic bilingual speech can reflect a reading
or spelling difference. These are neither word error rates nor verified translation rates. Brackets
give 95% Wilson intervals for the individual proportions. Shared speakers and generated patterns limit
how far they generalize. A reviewer-labelled, enriched set of 64 observed pairs gave 30 true positives,
30 true negatives and 4 false positives, including romanization and word order. A separate 64-pair
contrast set gave 29/29/3/3 (TP/TN/FP/FN). No tuning used the repository holdout.

## Recognition and final insertion candidates

Each row has 10,000 inputs. English is read speech from [LibriSpeech](https://www.openslr.org/12/).
The other two use one synthetic Hong Kong voice. The 93 English recordings with no transcript are
reported separately and stay in the denominator.

| Input | ASR before | ASR after | Final before | Final after |
| --- | --- | --- | --- | --- |
| Cantonese | 72 · 0.72% [0.572, 0.906] | 38 · 0.38% [0.277, 0.521] | 183 · 1.83% [1.585, 2.112] | 45 · 0.45% [0.337, 0.602] |
| English | 11 · 0.11% [0.061, 0.197] | 4 · 0.04% [0.016, 0.103] | 11 · 0.11% [0.061, 0.197] | 4 · 0.04% [0.016, 0.103] |
| Cantonese + English | 1,810 · 18.10% [17.358, 18.867] | 1,790 · 17.90% [17.161, 18.664] | 2,293 · 22.93% [22.117, 23.764] | 1,834 · 18.34% [17.594, 19.111] |

Of 128 final oral-to-written Cantonese flags, 121 appeared at polish and 7 were present in ASR.
All 11 English-to-Han flags were already present in recognition. For the bilingual set 1,803 of
2,293 final flags were already present in recognition. Only the same detector event can be traced this
way. The prompt and generator interact, so their individual causal shares are unidentified.

Repeating the same 10,000 English clips three times yielded 11, 12 and 16 flags at server defaults
versus 4, 4 and 4 with temperature zero. The paired change was −0.090 percentage points
(95% interval −0.143 to −0.037, 20,000 bootstrap draws over recordings, keeping repeats together).
An explicit English hint produced 6 flags in one pass. An English-only lock would be wrong for mixed
dictation. With the new main branch speech filter enabled on both sides, 14 Cantonese, 94 English
and 9 mixed recordings were gated out. Final flags were 183 → 45, 11 → 4 and 2,289 → 1,831.

In a separate check on [FLEURS](https://huggingface.co/datasets/google/fleurs) and
[HiKE](https://huggingface.co/datasets/thetaone-ai/HiKE), the Hong Kong speech model remained
weak outside its target languages. The Japanese-English examples concatenate two speakers.
A blank recording has no language event.

| Input | Clips | Before | After | Blank before → after |
| --- | --- | --- | --- | --- |
| Japanese | 122 | 16 · 13.11% [8.236, 20.245] | 15 · 12.30% [7.594, 19.298] | 8 → 8 |
| Japanese + English | 122 | 77 · 63.11% [54.275, 71.154] | 77 · 63.11% [54.275, 71.154] | 3 → 3 |
| Korean | 109 | 8 · 7.34% [3.766, 13.818] | 2 · 1.83% [0.505, 6.444] | 30 → 30 |
| Korean + English | 1121 | 542 · 48.35% [45.435, 51.276] | 444 · 39.61% [36.785, 42.501] | 0 → 0 |
| English | 150 | 2 · 1.33% [0.366, 4.731] | 0 · 0.00% [0.000, 2.497] | 92 → 92 |
| Mandarin | 127 | 4 · 3.15% [1.232, 7.819] | 1 · 0.79% [0.139, 4.325] | 0 → 0 |
| Hong Kong Chinese | 148 | 4 · 2.70% [1.056, 6.743] | 5 · 3.38% [1.452, 7.664] | 11 → 12 |

## Reference text only

The first three rows use Hong Kong conversational transcripts, spoken-style parallel data, forum
text and English reading references. A separate slice of 10,000 distinct HKCanCor references
(8,000 shared with the first row) went from 56 to 11 flags. The other languages use
[Tatoeba](https://tatoeba.org/en/terms_of_use) and HiKE. Of 10,000 mixed examples, 9,392 Japanese
and 8,794 Korean items have constructed English openings or endings. The two Mandarin scripts
represent the same sentences. Every row has 10,000 inputs. High fallback shares can cost punctuation
and formatting. The two deliberately mislabelled rows measure sensitivity to routing.

| Input | Before | After | After guard fallbacks |
| --- | --- | --- | --- |
| Cantonese | 120 · 1.20% [1.004, 1.433] | 12 · 0.12% [0.069, 0.210] | 138 |
| English | 0 · 0.00% [0.000, 0.038] | 0 · 0.00% [0.000, 0.038] | 7 |
| Cantonese + English | 603 · 6.03% [5.580, 6.514] | 71 · 0.71% [0.563, 0.894] | 696 |
| Japanese | 32 · 0.32% [0.227, 0.451] | 18 · 0.18% [0.114, 0.284] | 170 |
| Japanese + English | 2,615 · 26.15% [25.298, 27.020] | 26 · 0.26% [0.177, 0.381] | 5296 |
| Korean | 8 · 0.08% [0.041, 0.158] | 5 · 0.05% [0.021, 0.117] | 123 |
| Korean + English | 2,299 · 22.99% [22.176, 23.825] | 17 · 0.17% [0.106, 0.272] | 4696 |
| Mandarin, Simplified | 5,320 · 53.20% [52.221, 54.177] | 34 · 0.34% [0.243, 0.475] | 5364 |
| Mandarin, Traditional | 73 · 0.73% [0.581, 0.917] | 18 · 0.18% [0.114, 0.284] | 286 |
| Simplified labelled yue | 7,739 · 77.39% [76.560, 78.199] | 63 · 0.63% [0.493, 0.805] | 7815 |
| Traditional labelled yue | 856 · 8.56% [8.027, 9.124] | 32 · 0.32% [0.227, 0.451] | 875 |

For 21 deliberately difficult mixed utterances repeated three times, the raw model changed language
48/63 times with the released prompt, 45/63 without the four Cantonese examples, 56/63 with a short
neutral prompt and 53/63 without a speech label. The corresponding raw counts with the original
prompt were 18/63 on Qwen3.5 4B Q4_0, 51/63 on Huihui 4B Q4_K_M and 26/63 on Qwen3 8B Q4_K_M.
Removing examples or changing model size alone did not eliminate drift. No prompt or baseline changed.

The median new guard cost was 8.85 microseconds (p95 24.24) on 30,000 reference cases.
Alternating 3 × 60 single-client requests per condition gave median/p95 milliseconds of 217/715 →
197/700 for speech and 266/1,058 → 263/1,077 for polish. This does not measure the time of the
first visible character. Direct insertion waits for the check in multilingual configurations and
for non-Latin text. UI updates continue. Explicit Translate, Ask and selected-text edits stay separate.

## Repository evaluations

Counts are passing samples out of three per case. The same server candidates were scored on each
side using the repository scorer. These rows are separate from the screening rates. No previously
passing sample failed this comparison. The built-in development smoke run used Qwen3.5 4B Q4_0.
The two-clip Whisper smoke check failed both Cantonese cases and is too small to estimate prevalence.

| Language | Development | Holdout |
| --- | --- | --- |
| en | 133 → 133 / 168 | 54 → 54 / 60 |
| es | 32 → 32 / 42 | 13 → 13 / 18 |
| fr | 36 → 36 / 42 | 15 → 15 / 18 |
| ja | 29 → 32 / 45 | 15 → 15 / 18 |
| yue | 138 → 144 / 165 | 47 → 50 / 66 |
| zh-Hans | 33 → 66 / 120 | 17 → 32 / 48 |

| Tag | Development | Holdout |
| --- | --- | --- |
| cursor-context | 33 → 36 / 39 | 12 → 12 / 15 |
| dash | 2 → 2 / 3 | 3 → 3 / 3 |
| dialect | 91 → 103 / 117 | 35 → 38 / 48 |
| filler | 57 → 57 / 111 | 15 → 15 / 30 |
| keep-meaning | 78 → 87 / 96 | 21 → 27 / 27 |
| list | 20 → 20 / 33 | 3 → 3 / 9 |
| mixed-language | 45 → 55 / 69 | 12 → 18 / 21 |
| newline | 23 → 23 / 36 | 12 → 12 / 18 |
| no-answer | 107 → 109 / 123 | 48 → 54 / 54 |
| numbers | 24 → 24 / 60 | 11 → 11 / 21 |
| over-punctuation | 20 → 23 / 33 | 18 → 21 / 21 |
| punctuation | 92 → 117 / 129 | 30 → 30 / 36 |
| script | 0 → 6 / 6 | 0 → 3 / 3 |
| self-correction | 16 → 16 / 42 | 3 → 3 / 21 |
| unfinished | 24 → 24 / 27 | 15 → 15 / 18 |

Run `cargo test --test language_drift` in `apps/desktop/src-tauri` for 1,200 offline contrasts.
The cases are original and synthetic. Neither the large source corpora nor any model outputs are
part of the repository. Use the [evaluation guide](../../../../evals/README.md) for the model runs.
