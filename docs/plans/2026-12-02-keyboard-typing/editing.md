# Editing and editor fields

Specify the keys, mixed-language commits and policy derived from Android’s editor metadata.

[Plan index](index.md)

## Keys and mixed typing

English QWERTY includes one-shot Shift, double-tap caps lock, editor-provided
auto-cap, long-press digits on the top row and vowel accents in ordinary text.
Letter presses show a key preview. Backspace keeps the existing repeat timing.
The voice panel hosts the existing cursor pad. In ordinary English prose, a
second Space can replace the first with period and space when it immediately
follows a word and the editor and cursor still match. The `?123` and secondary symbol pages retain the layout and Shift state.
`ABC` returns to letters. English uses ASCII punctuation. 中文 offers full-width
punctuation on `?123` and adds ASCII alternatives, `HK$`, `¥` and `°C` on the
second page.

| Action | Chinese composition pending | No composition |
| --- | --- | --- |
| Tap a Chinese candidate | Commit its displayed text with no automatic spaces. Keep any unconsumed suffix composing. | No candidate action. |
| Tap the literal candidate | Commit original characters and case exactly, with no extra space. | No candidate action. |
| Space | Commit the raw text and one ASCII space. | Insert a space. |
| Enter | Commit raw text only on this press. | Perform the editor’s Enter action. |
| Literal digit, symbol or punctuation | Commit the highest-ranked candidate that covers the entire buffer, or the raw text when none does. Then insert the chosen character. | Insert the chosen character. |
| Backspace | Edit the raw buffer. Hold repeats within the buffer and stops at its boundary. | Delete the selection or one grapheme per repeat. The voice panel retains its word-repeat control. |

For example, select `唔好` from Jyutping, type `send`, and press Space to
commit literal `send `. Use Space directly wherever the sentence needs a
separator. A dedicated literal item also allows an inline `48A` via the number
page and uppercase letter, without a trailing space. Use the number page
for literal digits. In Jyutping, long-press digits 1–6 on the letter page
supply tone digits when there is a syllable to qualify. The first design uses
one Space key. A capitalized Jyutping run stays literal until it is committed.
The pinned ABC button confirms the original input without a trailing space.
Explicit candidate selection and the literal action are also
reachable with TalkBack.

## Emoji

Open the emoji page from `?123` or by holding comma or Chinese full stop.
Six categories show 150 hand-selected system glyphs. The return key goes
back to the originating page. A selected emoji commits through the same
literal path as punctuation, including pending Chinese composition.

The recent row holds up to 12 glyphs in app-private preferences. Private
or no-learning fields show the categories without reading or updating
that row. Passwords, numeric pads and URL or email fields keep their
field-specific keys.

## Editing gestures

Drag Space on typing letter and symbol pages to move the cursor by one
editor step per 11dp of horizontal travel. A drag while composing consumes
the gesture without moving the cursor or confirming text. Hold Space to
open Munia’s layout chooser in fields that allow layout changes. Hold the
globe to open Android’s own keyboard picker. The voice panel keeps its
existing cursor pad.

Swipe left from Backspace to delete the selection or one unit to its left.
The unit includes trailing whitespace and the preceding word. In mixed
text, a run of Han, Kana or Hangul stops at punctuation, whitespace or a
different script group. For example, swiping after `send個file` deletes
`file`, then `個`. Punctuation and emoji count as one grapheme. During
composition one swipe clears the raw buffer and leaves committed text in place. Protected manual fields
keep ordinary key presses without surrounding-text reads or cursor gestures.

The next Backspace tap can undo an explicit candidate commit by restoring
the original raw code, including any unconsumed suffix. For an associated
phrase it removes the appended suffix, and for a double-space period it
restores the original single space. The undo is used once. A new key,
cursor or selection change, layout change, or editor switch ends its
window. Before reverting, the IME checks the original selection and the
committed text at that position.

## Policy

| Android field | Keyboard behavior |
| --- | --- |
| Password | Text, visible and web password variants use direct QWERTY with ASCII symbols and manual Shift. Numeric passwords use the numeric pad. Hide the mic and Chinese layouts. No composition, surrounding-text reads, suggestions, cursor/word gestures or learning. |
| Number | Use the manual digit pad. Include sign and decimal keys only when requested by the flags. No voice, composition, automatic transformations or learning. |
| Phone or datetime | Use a manual pad. Phone fields offer `+`, `*` and `#`. Date and time fields show their separators. |
| URL or email | Open on direct ASCII typing with easy access to `/`, `.` or `@`. Disable Chinese conversion, auto-cap, double-space period and learning. The mic remains an explicit option under the existing text-field voice rule. |
| General text | Restore the last manual layout. Honor editor caps and suggestion metadata. `IME_FLAG_NO_PERSONALIZED_LEARNING` disables personalized ranking and writes for this session. |
| Null or unsupported editor | Keep Android’s keyboard picker reachable and leave text operations unavailable where no editable connection exists. |

A field policy is derived on each editor start from the input class, variation
and flags. Enforce restrictions at action dispatch as well as in the view, so
a delayed press, language switch or candidate tap cannot bypass them.

For Enter, dispatch the Android editor action (for example Go, Search, Send,
Next, Previous or Done) and show its label or accessible equivalent. Honor a
custom action label and ID when supplied. Insert a newline in multiline text or when `IME_FLAG_NO_ENTER_ACTION` is set.
If a single-line editor has no actionable Enter, use the editor’s Enter key path.
Send one action per press. Composition confirmation takes precedence even in a
field with Send or Search.
[Android EditorInfo](https://developer.android.com/reference/android/view/inputmethod/EditorInfo)
