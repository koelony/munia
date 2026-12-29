# Hold to talk on desktop

Two optional shortcuts let someone speak while holding a key, read the words in the capsule
and release to insert once. This extends [hold-to-talk](../2026-12-27-hold-to-talk/index.md)
to desktop keyboards.

Status: building 2026-12-29

## Goals and non-goals

Keep the first words, preserve ordinary typing and leave no draft in the editor. Existing
shortcuts keep their mode until a hold is assigned. A hold dictates, without editing a
selection by voice or starting Translate or Ask.

## Key decisions

- Each shortcut has its own Polish switch, initially off and on respectively. Either can
  share a shortcut with Dictate or Translate so a small keyboard needs no extra keys.
- A shared tap toggles on release before 300 ms. Local capture starts on key down so neither
  gesture waits for the other. A second tap stops the running toggle.
- Only the capsule shows drafts. One final insertion keeps Escape safe even in rich editors.
- An optional practice page opens only the hold role. Its result goes directly to the page
  so trying a shortcut cannot type into another app.

## Parts

| File | Covers |
| --- | --- |
| [capture.md](capture.md) | Keyboard, speech routes and delivery |

## Open questions

- None.
