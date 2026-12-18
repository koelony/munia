# Polish: self-corrections

"Let's get to a meeting at six. I'm sorry, I mean at four." should be typed as "Let's get to a
meeting at four". The prompt asks for this and the onboarding exercise teaches it, but the small
polish models often kept both versions. This was most common in Cantonese,
Mandarin, Japanese and Spanish. In the repository's 21 `self-correction` cases, the built-in
model passed 33 of 63 samples and the server model 18.

## Change

`llm/self_corrections.rs` applies the correction to the transcript before polish sees it, as
`llm/spelled_words.rs` does for spelled words. The output check compares against the same text.

A correction has three parts: the words given up, a cue and the replacement. The cues cover
English, Cantonese, Mandarin, Japanese, Spanish, French and German ("I mean", "no wait",
"make that", 唔係, 講錯, 不对, 我是说, いや, すみません, "perdón", "quiero decir", "pardon",
"ich meine", and others). A cue alone changes nothing. The two sides must line up in one of
these ways:

- The correction repeats the start of the words it replaces: "to Tom, sorry, to Jerry".
- In Chinese and Japanese, it repeats their end: 「月曜日に送ります、いや、火曜日に送ります」.
- It swaps a number, day, month, time of day or name for another of the same kind:
  "Friday, no, Monday", 「兩張飛，唔係唔係，三張飛」. 六點 does not match 六個.

A weak cue, such as an apology, a bare "no" or いや, needs the last kind of match. 唔係 and 不是
count as a cue only before a pause, when repeated, or before 係/是, because 「我要兩個唔係三個」
can mean "two, not three". Text after a colon or inside quotation marks stays, since it may be
an example. Anything that does not match is left to the model, as before.

When the correction repeats only part of the sentence, the rest stays:
「我哋六點喺樓下等，唔好意思，我意思係四點」 becomes 「我哋四點喺樓下等」.

## Method

The setup matches the [spelled-word report](../2026-12-18-polish-spelling-and-replies/README.md):
llama.cpp b11205 on an M2 Pro MacBook Pro and the app's requests through `examples/eval_run`. The
built-in model is Qwen3.5 4B Q4_0 and the server model is Huihui-Qwen3.5-4B-abliterated Q4_K_M.
Each case has three samples. "Before" is `main` at #209.

The reproduction set has 36 corrections and 20 sentences that only look like corrections, in
seven languages, tested in a general app and an AI chat app. It includes the onboarding sentence
in each language. It was written for this work and used while building it.

## Results

| Set | Model | Before | After |
| --- | --- | --- | --- |
| Reproduction set, corrections applied | Built-in | 173 / 216 | 216 / 216 |
| | Server | 135 / 216 | 216 / 216 |
| Reproduction set, other sentences kept | Built-in | 114 / 120 | 114 / 120 |
| | Server | 109 / 120 | 109 / 120 |
| 21 existing `self-correction` cases | Built-in | 33 / 63 | 57 / 63 |
| | Server | 18 / 63 | 57 / 63 |
| 13 new `self-correction` cases | Built-in | 31 / 39 | 38 / 39 |
| | Server | 17 / 39 | 39 / 39 |
| 4 new `keep-meaning` cases (look like corrections) | Both | 12 / 12 | 12 / 12 |

The code changes no other case in the dataset: a test checks that only `self-correction` cases
get a different transcript. The two "other sentences" that still fail are the model's own doing,
with the same input before and after. It drops "not four" from "at three, not four" and applies a
correction inside a quoted example.

The 270 cases that existed before this change:

| Language | Cases | Built-in | Server |
| --- | --- | --- | --- |
| All | 270 | 86.7% → 90.1% | 75.8% → 80.2% |
| en | 76 | 94% → 92% | 82% → 84% |
| es | 20 | 80% → 90% | 75% → 87% |
| fr | 20 | 85% → 88% | 80% → 87% |
| ja | 21 | 90% → 89% | 81% → 87% |
| yue | 77 | 82% → 90% | 79% → 83% |
| zh-Hans | 56 | 85% → 88% | 60% → 64% |

In the AI chat app, the server model's 59 `no-answer` and `spelled` cases went from 88.1% to 87.6%.
None of those transcripts changed, so this is sampling noise. The cases that dropped by two or more
samples (en-020, en-h10, ja-004, ja-009, yue-035, zh-021) also have unchanged transcripts.

A holdout case, ja-h02 「会議は月曜日いや火曜日にしましょう」, showed a fault in the first version:
the correction lost its 「にしましょう」. That fault is fixed and covered by a new unit test. The
case still counts in the holdout, but it is no longer independent of this change.

## Limits

- Not tested with real speech in the running app.
- A correction with nothing to line up ("check the file, sorry, the folder") is still up to the
  model.
- Japanese 「AじゃなくてB」 is left alone, since it can mean "B, not A".
- en-h08, "nineteen ninety nine no twenty four ninety nine", is corrected, but the model writes
  the price in words.
- Koel Cloud's own polish prompt is not changed. A phone that polishes through Koel Cloud
  directly does not get this fix. A phone that uses a computer's models does.
