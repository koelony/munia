# Composition and candidates

Define the contract between offline engines, the candidate UI and Android text editing.

[Plan index](index.md)

## Engine contract

An engine receives normalized key events and the current composition, and
returns the next snapshot and any requested commit. The following sketch
describes the boundary. Key input includes letters and scheme-specific
delimiters or tone digits. The interface also receives Backspace, candidate
selection and explicit literal confirmation.

```kotlin
interface InputEngine {
    fun handle(composition: Composition, key: EngineKey): EngineResult
}
```

`Composition` holds the original keystrokes with case preserved, a display
string and ranked candidates. A candidate carries a stable ID, displayed text,
commit text, consumed input span and source. `EngineResult` carries the next
composition and an optional commit (with candidate ID when applicable).
Candidates can consume a selected prefix and leave a suffix composing, for
example one syllable in a longer Jyutping entry. Literal confirmation consumes
the entire raw buffer. English QWERTY can commit characters directly through
the same editor path.

The engine has no Android view or connection dependency. The IME validates
the active editor session before applying an outcome. It uses
`setComposingText` for provisional text and `commitText` for confirmed output.
It updates a remaining suffix after committing a prefix, batching the editor
operations. The IME keeps a submitted suffix editable while read-back is
unavailable. It waits for editor confirmation before learning or allowing
undo. If a candidate leaves the same text, the editor must also
report the expected composing range. A rejected editor write clears stale
candidate actions and is never replayed against a different connection.
A shared snapshot uses surrounding text with an absolute offset when available,
then falls back to validated extracted text. Editors that expose neither
receive direct literal input. When the cursor moves before Android reports the
selection update, the IME finishes its previous composing span in place and
applies the next key at the current cursor. Candidate taps carry the composition
revision they were rendered for, so an older strip cannot commit a different
candidate in the same position.
[Android InputConnection](https://developer.android.com/reference/android/view/inputmethod/InputConnection)

## Strip and grid

- The strip uses the middle of the control row while Chinese input is composing.
  The layout switch and mic stay visible, and the system picker is in the layout
  menu. The literal action stays pinned alongside the ranked results.
  With no match, keep the raw input and literal action visible.
- Horizontal scrolling reveals more choices. More candidates opens a scrollable
  grid in the key area, with a close control, composing code, and the same
  order and IDs. A tap commits the chosen candidate and returns to the strip.
- Candidate labels identify the active scheme in the header and label literal
  English separately. The grid yields wider cells to phrases. The default
  highlight indicates the first result, while selection always takes a tap.
- Prefer complete exact matches, then completions or configured fuzzy matches.
  Break ties by base rank and a stable text/ID order. Local learning can
  reorder peers. Keep one active Chinese engine per layout so candidates do
  not swap source as the user types.
- Preserve Hong Kong Traditional forms as entered in the table. Avoid silent
  Simplified conversion or merging visually similar variants.

## Session boundaries

Backspace edits the raw buffer until it is empty. A canceled composition is
removed only from the active composing span on the matching editor.
Layout changes, cursor moves initiated by Munia and Voice entry resolve pending
input literally while the connection still owns that span. Navigation or focus
changes initiated by the editor end the local composition. When the old
connection is still valid and owns the span, finish its displayed composing text
in place. If the editor has already moved or replaced the span, drop local
state and let the editor own the result. Never replay raw letters at the new
cursor or in a different field. A section of Chinese already committed by a
candidate tap stays committed. After an undo restores composition, a queued
callback from the superseded commit can be ignored once if the current text
and range still match the restored span. An acknowledgement of the restored
span or a new edit ends that exemption.
