# Text around the cursor: Chromium and Electron apps

"Use text before the cursor" lets polish continue the field's sentence instead of starting a new
one with a capital letter. A field test on 2026-12-18 showed it almost never ran. The test used
Munia 1.3.1 on a MacBook Pro with the setting on. Of 3,858 reads logged from 24 November to
18 December, 3,676 (95.3%) found no text.

The focus check at paste time explains most of it. In 85.7% of the 3,038 checks, macOS reported
no focused element at all, and every read paired with such a check came back empty. In the 11
days to 4 December the figure was 99.6%. The Mac was running Discord, Slack, T3 Code, Docker
Desktop, Brave and Comet. Chromium browsers and Electron apps build their accessibility tree
only once an assistive app asks for it, so until then they report no text field.

## Change

- **Chromium and Electron apps are asked to turn their accessibility on**
  (`output/focus.rs`). This happens when a read finds no focused element or no caret. Munia sets
  `AXManualAccessibility`, or failing that `AXEnhancedUserInterface`, on the app, then reads
  again for up to 250 ms. It does this once per process, and only for an app whose bundle
  carries Chromium's `… Helper (Renderer).app`. That covers Chrome, Brave, Edge, Arc and every
  Electron app. Native apps are not touched.
- **The rest of the caret's line is read too**, up to 80 UTF-16 units. It goes to polish as
  `<text_after_cursor>` in the same message. In code, the answer then:
  - loses its final full stop when the line carries the sentence on;
  - gets one back when it is a whole sentence between two;
  - gets one space before a following word;
  - loses a copy of the line if the model added one.
- **More capitals in the middle of a sentence are lowered.** This covers pronouns, auxiliaries,
  conjunctions, common adverbs, and words the field's own text has in lower case. "I", names,
  acronyms and German's polite "Sie" stay.
- **The log says why a read found nothing**, without any text:
  "Text before cursor: N chars, after: M chars in T ms (NoFocusedElement, app Woken)".

## Method

The setup matches the [self-correction report](../2026-12-18-polish-self-corrections/README.md):
- llama.cpp b11205 on an M2 Pro MacBook Pro, with the app's requests sent through
  `examples/eval_run`.
- Built-in model: Qwen3.5 4B Q4_0. Server model: Huihui-Qwen3.5-4B-abliterated Q4_K_M.
- Every `cursor-context` case, dev and holdout, three samples each.
- "Before" is `main` at #210, which does not read or send the text after the cursor.

Seven dev cases are new (`en-067` to `en-071`, `yue-060`, `zh-043`). Four give `after_cursor`, and
the new `ending` check fails an output whose final full stop does not match the reference's. The
holdout cases were not looked at while changing the code.

## Results

Passing samples:

| Cases | Model | Before | After |
| --- | --- | --- | --- |
| 18 existing `cursor-context` cases | Built-in | 54 / 54 | 53 / 54 |
| | Server | 48 / 54 | 49 / 54 |
| 7 new cases | Built-in | 18 / 21 | 21 / 21 |
| | Server | 13 / 21 | 21 / 21 |

The existing cases get the same request as before, since none has text after the cursor. The
two changes there are both in `yue-h22`, where a sample was written as a numbered list: one fewer
with the built-in model and one more with the server model. That is model variation; `fit` does
not make lists. `en-051` still fails with the server model. "The three options are" is followed
by "Faster builds", and "faster" is neither a word that never starts a name nor one the field
has in lower case.

On the new cases the server model gains most. It no longer starts "It looks like…" with a capital
after "I checked the logs and", or ends a half sentence with a full stop. The built-in model
had dropped the full stop of a whole sentence between two.

## Limits

- The accessibility switch could not be tested from an agent: neither agent shell had
  Accessibility permission. The field log's new `app` and reason fields will show whether
  each app answers. The tests check the bundle detection, not the switch itself.
- Canvas editors such as Google Docs expose no caret even with accessibility on.
- With streaming typing on, the answer is typed as it arrives, and none of the fitting runs.
- Windows still reads nothing around the cursor.
