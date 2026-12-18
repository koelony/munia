# Polish: spelled words and replies to dictated requests

Two faults in desktop dictation:

1. **Spelled words.** "There's a word called Bawlim, which spells B-I-O-M-E" kept the misheard word
   and the letters. The speaker wants one ordinary word: "There's a word called biome".
2. **Replies.** A long message meant for an AI assistant ("act as a game designer, discuss this with
   me and ask me questions") could come back as the polish model's own reply. The
   [earlier check](../2026-11-03-polish-answers-questions/README.md) caught answers that are much
   longer than the dictation, but not a reply of about the same length.

## Change

- `llm/spelled_words.rs` replaces the heard word, the cue and the letters with the spelled word
  before polish sees the transcript. It acts only when the two sound alike or the speaker says they
  are spelling. Initials and options ("the A P I", "plans A, B and C") stay.
- After a dictation that asks or requests something, one sentence reminds the model that the text is
  the user's. Other dictations send the same request as before.
- `output_guard` also rejects a result with at least 35% words that were never spoken, or one that
  opens like a reply. The transcript is used instead. Writing modes that may reword the dictation
  are exempt.
- The writing mode for AI and code apps no longer asks the model to make the request "explicit and
  usable". It says that the dictation is the user's message to the AI in that app.
- With "Write AI text as it generates" on, such a dictation is inserted after the check, not while
  it is being written.

## Method

llama.cpp b11205 on an M2 Pro MacBook Pro, the app's own requests through `examples/eval_run`,
three samples per case. The runner now adds the app's automatic writing mode, on both sides.

- **Built-in:** Qwen3.5 4B Q4_0, the model Munia ships.
- **Server:** Huihui-Qwen3.5-4B-abliterated Q4_K_M, which replies more readily.

"General" is a general app. "AI app" is a chat app for an AI assistant. The two fault sets were
written for this work and used while tuning it, so they show that the faults are gone, not how
often they occur. The eleven new evaluation cases were written with the change as well.

## The two faults

| Set | Model | Before | After |
| --- | --- | --- | --- |
| Spelled word right (14 sentences, both apps) | Built-in | 6 / 84 | 84 / 84 |
| Spelled word right | Server | 6 / 84 | 84 / 84 |
| Model replied (20 dictations, both apps) | Built-in | 0 / 120 | 0 / 120 |
| Model replied | Server | 17 / 120 | 2 / 120 |
| Reply pasted into the app | Server | 6 / 120 | 0 / 120 |

Eight sentences with letters that are not a spelling stayed right on both models. The built-in
model never replied in this set, so the reply fault was reproduced on the server model only.

## Repository evaluations

Share of samples passed. The 270 existing cases are the regression check.

| Run | Existing cases | New cases (11) |
| --- | --- | --- |
| Built-in, general | 87.4% → 86.7% | 55% → 100% |
| Server, general | 76.5% → 75.8% | 45% → 85% |
| Server, AI app (59 existing `no-answer` cases) | 88.7% → 88.1% | 48% → 100% |

Existing cases by language, general app:

| Language | Cases | Built-in | Server |
| --- | --- | --- | --- |
| en | 76 | 92% → 94% | 84% → 82% |
| es | 20 | 83% → 80% | 77% → 75% |
| fr | 20 | 85% → 85% | 83% → 80% |
| ja | 21 | 94% → 90% | 76% → 81% |
| yue | 77 | 84% → 82% | 80% → 79% |
| zh-Hans | 56 | 86% → 85% | 60% → 60% |

163 existing cases send an unchanged request. They moved too (built-in 86.1% → 84.0%, server
76.7% → 76.3%), which shows the noise at three samples and temperature 0.3. The 107 cases that get
the reminder went 89.4% → 90.7% built-in and 76.3% → 75.1% on the server.

Cases that got worse with the reminder:

- ja-h01 (built-in): "バージョン二点一にアップデートしてください" is reordered in some samples.
- es-011 and es-012 (server, AI app): keeps "Eh", and writes "Explica" for "Explícame". Spanish went
  94% → 72% there, on six cases.
- fr-010 (server).

The new check also caught an older fault: the server model replaced yue-h01 with an unrelated example
sentence from the prompt.

## Limits

- Not tested with real speech in the running app. The delayed insertion is covered by unit tests.
- A spelled word that sounds unlike the heard word is replaced only after a cue such as "spelled".
- Koel Cloud receives the resolved spelling, but its service has its own polish prompt without the
  reminder. The desktop still checks the result.
- Android's own polish is unchanged. A phone that uses a computer's models gets both fixes.
- The built-in baseline is not updated.
