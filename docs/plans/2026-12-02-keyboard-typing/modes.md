# Modes and keyboard state

Describe how the IME shares one editor between the typing layouts and the voice panel.

[Plan index](index.md)

## Surfaces

`MuniaKeyboard` remains the editor-facing service. Its existing voice view
hosts `VoicePanel`, the Translate target control, Backspace and the cursor pad.
The Typing button returns to the last manual layout. The typing mic opens
the same voice surface, where Dictate and Translate remain explicit actions.
Opening the panel alone leaves the mic off. The typing shell uses the existing
appearance setting, brand colors and navigation inset handling.

The internal switcher lists Voice, English and 中文, with separate Jyutping,
Cangjie and Quick choices under 中文. A short tap opens this switcher and
an explicitly labelled action opens Android’s IME picker. The existing
wordmark long-press and system navigation switcher still provide Android
fallback. Entering Voice or selecting a new typing layout resolves composition
first. During recording or Relay processing, keep the voice controls in view
and make the Typing switch unavailable. The existing Stop, Cancel and result
handling can conclude the job before the user returns to typing. Editor/view
teardown still calls the existing discard path, including stale job invalidation.

## State

| State | Values and lifetime |
| --- | --- |
| Surface | Voice, English or Chinese with one active method. An editor policy can temporarily force a manual surface. |
| Layout page | Letters, numbers/common punctuation (`?123`), or secondary symbols. Numeric fields have a dedicated pad. Symbol pages retain the active method and any allowed composition. |
| Shift | Lowercase, one-shot uppercase, or caps lock. English auto-cap seeds one-shot shift from the editor's caps mode when eligible. In Chinese, Shift controls literal letter case and lookup uses normalized case. |
| Composition | Current raw input, display text, candidate IDs and strip/grid visibility. Bound to the editor session and active engine. |
| Voice | Recording and processing state lives in `VoicePanel` and `Capture`. The typing view does not own a voice job. |

A new or restarted editor closes menus and candidate expansion, clears local
composition and transient shift state, and starts on its primary page. In
an eligible text field use the saved manual layout, or English on first use.
Voice is a temporary visit. A configuration-driven redraw can keep the manual
layout and clear transient controls using the same connection rules as input
restart. View-only changes such as candidate expansion reuse the current
session. Never carry a previous editor’s composition into the next one.

Persist only explicitly chosen enabled/default layouts, the last general
manual layout and the last Chinese method in app-private typing preferences.
The settings page also exposes the Cangjie/Quick generation. A field’s forced
layout, a symbol page and a visit to Voice leave the saved layout alone. Use the
configured enabled default when a saved layout is unavailable, falling back to
English. Keep English available for required manual fields.

## Physical keyboards

A visible hardware keyboard keeps the software input view hidden. In a Chinese
layout the IME uses the same engine and editor rules, with a single numbered
candidate strip while there is composition or a follow-up. Shift+Space switches
between enabled English and the last enabled Chinese layout. Ordinary English
keys and application shortcuts go through to the editor.

In Chinese mode, Space selects the first candidate and 1–9 select by number.
Enter confirms the raw text, Escape cancels, and Backspace edits the composition.
In the absence of candidates, Space finishes the raw input and adds a space.
Password and other restricted editors retain direct input, and the existing
learning rules apply to physical selections.
