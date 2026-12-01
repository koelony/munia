# Verification

Describe observable behavior for the IME and its offline engines.

[Plan index](index.md)

| Layer | Coverage |
| --- | --- |
| JVM | Table-driven tests for field policy, key/page/shift transitions, literal and candidate commits, tone and segmentation, Cangjie/Quick table separation, candidate ties and learning gates. Importer fixtures cover deterministic bytes, invalid rows and version rejection using original test data. |
| Editor boundary | Exercise text replacement and selection, Backspace repeat, surrogate pairs and graphemes, app-driven cursor jumps, focus changes during composition, repeated Enter, a rejected commit, and stale candidate callbacks. Verify custom and standard editor actions and multiline newline. |
| Android UI | Use Munia’s practice field and local fixture editors for passwords (including numeric), decimals, URL, email, no-learning and Send/Search. Connected tests cover English, Jyutping, Cangjie, a Voice-to-password transition and swipe deletion in a debug editor. Check both collapsed and expanded candidates, layout and process restart, narrow and landscape layouts, gesture and three-button insets, font scaling and TalkBack. |
| Voice regression | Verify voice panel entry, Translate target, permission denial, return to typing, and stale-result protection with local fakes. From Voice, focus password and number fields directly. Verify the entire manual layout is visible, including Backspace and Enter, and that Voice and Chinese are unavailable. Focus general text again and verify the saved layout returns. Preserve the existing chunking and pairing tests. |
| Product task | Type and correct a Hong Kong phrase, add a Latin name or number, choose an ambiguous Quick candidate, and use Android’s picker to enter a handwriting or stroke character when an enabled IME offers it. Check that text and cursor survive the round trip. |

Implementation milestones verify `assembleDebug`, `lintDebug` and
`testDebugUnitTest` from `apps/android`. The baseline is 34 JVM tests and
zero lint errors (six warnings). Run keyboard smoke checks with the dedicated
`Munia_Kbd_API36` AVD, using network-disabled, local fixtures and no physical
device, Relay host or PC Speech endpoint. Keep screenshots outside the repo.
Close screenshot automation before the connected test run. Android permits
only one UiAutomation connection at a time. See [Dictionary scale](dictionary-scale.md) for the optional large synthetic test assets.
