# Polish: numbers as digits, and spoken signs

"三十五歲" was typed as 三十五歲 and "ninety percent" often stayed in words. Signs that people say by
name, such as "underscore", "hyphen", "minus", 底線, 減 and 百分之, were typed as words or not, much
at random. Now numbers become the digits 0-9 in every language, and a spoken sign becomes `-`, `_`
or `%` where the sentence calls for the sign.

## Change

- **Prompt, numbers:** counts, ages, prices, dates, times, measurements, phone numbers and codes
  are written with digits. Set words (一樣), vague amounts (幾十個), names and weekdays keep their
  characters.
- **Prompt, signs:** the model judges from the whole transcription, and from the text around the
  cursor when it is given, whether the word stands for the sign. "The hyphen looks too long" and
  減慢 stay words.
- **Output check:** `output_guard.rs` compares languages by shared words. It rejected correct
  answers whose words had become digits, such as "We sold 2,400 units in 2026" and 電池淨返20%.
  It now leaves number and sign words out of that comparison.
- **Eval:** a `symbols` tag and check, and 94 new cases: 66 dev and 28 holdout, in Cantonese,
  English and Mandarin. 41 dev cases have signs and 21 are sentences where a number or sign word
  must stay a word. Five older references that only allowed 四點 or 三樣 now also allow digits.

The prompt grew from 13,700 to 15,500 characters.

## Method

Two models, each with the old prompt and output check (`main` at `07d5612e`) and the new ones:

- **Local:** Qwen3-4B-Instruct-2507 Q4_K_M in llama.cpp on an M2 Pro MacBook Pro, with the app's
  requests through `examples/eval_run`. All cases, three samples each.
- **Hosted:** the model behind Koelony Cloud, in its development environment. It doesn't get the
  text around the cursor, so the seven dev and two holdout cases that need it are left out. Three samples each
  for the new prompt, and one for the old prompt on the dev cases.

The prompt was tuned on dev cases only. No case text is in the prompt.

## Results

New cases passed:

| Cases | Local, before | Local, after | Hosted, before | Hosted, after |
| --- | ---: | ---: | ---: | ---: |
| Dev, all | 54.5% | 83.8% | 63% | 97.2% |
| Dev, numbers | 45.5% | 84.1% | 46% | 95.9% |
| Dev, signs | 51.2% | 81.3% | 65% | 95.1% |
| Dev, must stay words | 100% | 90.5% | 100% | 100% |
| Holdout, all | 56.0% | 75.0% | not measured | 88% |
| Holdout, numbers | 45.6% | 73.7% | not measured | 86% |
| Holdout, signs | 52.6% | 73.7% | not measured | 82% |
| Holdout, must stay words | 100% | 100% | not measured | 100% |

Older cases passed, local model:

| Language | Dev, before | Dev, after | Holdout, before | Holdout, after |
| --- | ---: | ---: | ---: | ---: |
| All | 91.2% | 93.6% | 83.1% | 85.5% |
| en | 96.2% | 100% | 87.5% | 90.3% |
| yue | 93.3% | 96.7% | 78.3% | 85.5% |
| zh-Hans | 91.5% | 90.7% | 74.5% | 72.5% |
| ja | 75.0% | 75.0% | 71.4% | 71.4% |
| es | 80.0% | 80.0% | 100% | 100% |
| fr | 86.7% | 93.3% | 100% | 100% |

## Regressions and limits

- ja-014, about too many commas, went from passing to failing on the local model. Mandarin lost one
  sample of 129 on dev and one of 51 on holdout.
- The local model sometimes types the sign when the speaker talks about it ("an underscore" alone
  becomes `_`). The hosted model kept the word in every sample.
- A spoken minus is the least reliable sign on both models. 負五度 can become "負5度", and
  "twenty minus eight" can become "20 minus 8".
- The local model still leaves some small English counts in words ("twelve people").
- Self-corrections on the hosted model stay at 24 of 30 samples, but not the same ones: yue-004 now
  passes, and zh-041 keeps a stray 不好意思 it used to remove.
- Not tested with real speech in the running app.
