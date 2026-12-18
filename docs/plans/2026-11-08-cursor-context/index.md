# Text before the cursor as polish context

Polish sees only the transcript, so a dictation that continues a sentence ("…this morning, |")
comes out as a new one: a capital letter, sometimes the wrong language or tone. With "Use text
before the cursor" on, Dictate reads the last few hundred characters before the caret in the
field it goes into and gives them to polish as context, so the dictation continues what is there.

Status: building - 2026-11-08; Chromium/Electron reads and text after the cursor added 2026-12-18

## Goals and non-goals

- A dictation into the middle of a sentence starts in lower case and ends the sentence; after a
  finished sentence, a greeting or a new line it starts a new one.
- One space where the dictation meets the field's last word, none doubled.
- The field's text is never repeated, changed, continued on its own, answered or obeyed.
- Off by default; the setting says what it sends. Password fields are never read.
- Not a goal: Ask, Translate, hands-free and selected-text edits. They have their own input.
- A dictation into the middle of a line ends without a full stop when the rest of the line
  carries the sentence on, and with one space before a following word.
- Not a goal: the whole document, or lines after the caret's own.

## Key decisions

- **Opt-in, in Settings → AI → Advanced** (shown when polish is on), next to "Use selected text
  when dictating". Reason: it sends what the user already wrote in another app to the AI on every
  dictation, which may be a cloud service they chose.
- **Read at recording start, off the async thread, and awaited by polish for at most 500 ms.**
  Reason: the field has focus then, and the user is speaking anyway; each Accessibility message
  is capped at 150 ms, so a hung app cannot hold up the run.
- **At most 300 UTF-16 units, through `AXSelectedTextRange` and `AXStringForRange`**, falling back
  to a substring of `AXValue` (`output/focus.rs`). With `AXStringForRange` only that part is
  copied from the app; with `AXValue` the field's text is copied and only that part kept. A read that
  filled the cap drops its first, probably cut, word (`cursor_context.rs`).
- **Never read `AXSecureTextField`** (role or subrole). Reason: a password must never leave its
  field, whatever an app reports for it.
- **Its own user message before the transcript**, with a short instruction, not a system prompt
  rule. Reason: the built-in AI keeps the system prompt read per language (plan
  `warm-builtin-ai`); text that changes every run there would make every dictation read it again.
- **Only for a plain dictation**: Dictate, insert at the cursor, no translation, no selection.
  Reason: the other modes do not continue the field's text.
- **The answer is fitted in code** (`fit`), not left to the model: a copy of the field's text at
  the start or end is dropped, the first letter's case follows how the field's text ends, and one
  space goes where a spaced language's word or sentence meets a dictation starting with a letter
  or digit. Reason: both measured models copied the context and got the case wrong without it,
  and models drop leading spaces, so the paste would glue "today,and".
- **Chromium browsers and Electron apps are asked to turn their accessibility on** when they show
  no focused element or no caret (`AXManualAccessibility`, else `AXEnhancedUserInterface`, on the
  app element), then read again for up to 250 ms. Only an app whose bundle carries Chromium's
  `… Helper (Renderer).app` is touched, once per process. Reason: a field test on 2026-12-18 found
  95% of 3,858 reads empty and 86% of focus checks with no focused element at all, on a Mac
  running Discord, Slack, T3 Code, Docker Desktop, Brave and Comet; these apps build their
  accessibility tree only when an assistive app asks. Native apps are left alone because
  `AXEnhancedUserInterface` changes how some of them animate windows.
- **The rest of the caret's line, at most 80 UTF-16 units, is read after the selection** and goes
  in the same message as `<text_after_cursor>`. In code, a copy of it at the end of the answer is
  dropped, a final full stop goes when it carries the sentence on (a lower-case word, a comma or
  other mid-sentence mark, or Chinese or Japanese after an unfinished sentence), and one space goes
  before a following word.
- **A capital in the middle of the field's sentence goes when the word never starts a name**
  (pronouns, articles, auxiliaries, conjunctions, common adverbs) or the field's own text has it in
  lower case. "I", acronyms, German's polite "Sie" and other words stay as the model wrote them.
- **Logs lengths and a reason, never the text** ("Text before cursor: N chars, after: M chars in
  T ms (read | NoFocusedElement | NoCaret | EmptyField | SecureField | Unreadable, app NotNeeded |
  NotChromium | Woken | AlreadyAwake | Refused)").

## Parts

| File | Covers |
|---|---|
| `src-tauri/src/cursor_context.rs` | Capture, tidy, the polish message and the join. |
| `src-tauri/src/output/focus.rs` | The Accessibility read on each side of the caret and waking Chromium and Electron apps. |
| [evals/README.md](../../../evals/README.md) | `before_cursor` and `after_cursor` on polish cases, the `continuation` and `ending` checks, `--cursor-context off`. |

## Considered

- **Sending the text in the system prompt.** Simpler, but breaks the built-in AI's warm cache.
- **Reading at the end of the recording**, with the selection. The caret is the same, but the
  read would then add its time to every stop.

## Open questions

- Canvas editors (for example Google Docs) expose no caret even with accessibility on.
- Whether every Chromium browser follows the switches is measured only through the field log's
  `app` outcome; the agent shells used for the 2026-12-18 check had no Accessibility permission.
- With streaming typing on, the answer is typed as it arrives, so `fit` does not run.
