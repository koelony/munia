# The finger and the field

What the finger means, how quick text lives in someone's text field, and what happens when a hold is
interrupted. Part of [hold to talk](index.md).

## The finger

| Finger | Result |
| --- | --- |
| Lifts before 300 ms | Tap, as before |
| Moves more than 16 dp before 300 ms | Swipe or pull, as before |
| Still for 300 ms | Recording starts |
| Drifts less than 48 dp | Recording goes on. The bubble leans towards the finger |
| Moves more than 48 dp in the first second of recording | The bubble follows the finger. The speech is dropped without a note |
| Moves more than 48 dp later | The speech is dropped and the card says "Cancelled". The bubble stays, and nothing else happens until the finger lifts |
| Lifts | Recording ends and the text is finished |

The bubble vibrates when the microphone is open, not when the hold is recognised, so nobody speaks into
a closed microphone. A cancel has its own vibration, and the next touch works at once, also while
"Cancelled" still shows. Holding the card beside the bubble still moves the bubble. The screen reader actions to move it do not depend on a hold and stay as they are.

People who pull the bubble often rest on it first, so the hold started and their pull only cancelled it. That
is why the first second still moves the bubble. The second starts when the microphone opens. Where the bubble
can't be dragged, such as after an error, the first second ignores the movement.

A second finger is ignored, and the hold ends with the first one. If Android takes the touch away, that
counts as letting go: words already spoken are kept.

## The field

Android gives an accessibility service a small part of a keyboard's connection: read around the cursor,
delete before it, and insert. Before each change Munia reads the text around the cursor. It goes on
only if the cursor is right after exactly the text this hold wrote, with the same 16 characters on both
sides. Then it deletes the part that differs and inserts the new ending.

If the check fails, because the person typed, moved the cursor, changed field, or the app changed the
text, the hold never touches the field again. The quick text stays, and the finished text is offered on
the card with **Copy**, as for any text that could not be inserted.

A keyboard can mark the word at the cursor as unfinished, and a deletion would skip that word and take
the text before it. An empty insertion ends that state first.

Quick text shows beside the bubble instead when there is no keyboard connection, when the app does not
report its text, or when text was selected as the hold began. The final text then goes in by the normal
delivery. Password fields never show the bubble, and a field that becomes one stops the writing.

## Words that can still change

A keyboard underlines the words it may still replace. An accessibility service can't: its connection has no
composing text, only a plain insertion that may carry a style. Tried on Android 16 with Google's keyboard:

| Field | Underline inserted with the text |
| --- | --- |
| Android `EditText` | Shows. Marked as composing, the keyboard takes it away 0.2 s after each change, so it blinks. Not marked, it is real formatting that a rich text editor keeps, and it stays if the person types on or leaves |
| Web page and WebView, text box and rich editor | Shows, and stays under words that have settled |
| Jetpack Compose, both kinds of text field | Dropped |

A suggestion underline shows in `EditText` only. So the field gets plain text. The card beside the bubble shows
the words that can still change, underlined, in one line under its hint. The line empties when they settle and goes
away on release. Where the field can't take quick text, the card shows all of it, with the same underline.

## Interruptions

| Event | Result |
| --- | --- |
| Moved away, swiped to cancel | Quick text is removed if it is still untouched |
| No speech | Nothing is inserted. A hold under 1.5 s says nothing either |
| Polish failed, too long or late | The transcript stays |
| A paired device stops answering quick requests | The card says so in place of its hint. The text still comes on release |
| Koelony Cloud's live text is missing or stops | Nothing is said. The text still comes on release |
| A chunk fails | Its last quick text stays, and the card says that a part is missing |
| Focus, app or screen changes | The hold ends as if released. The text is offered on the card if the field is gone |
| Microphone lost | Quick text stays and the error shows |
| No microphone permission, no host | The usual message. Pulling the bubble before 300 ms still drags it |
| Ten-minute limit | The hold ends as if released. Moving the finger no longer cancels |
| Bubble switched off, service stopped | What is in the field stays |
| New hold during polish | The last hold keeps its transcript and the new one starts |

## Considered

- **Selecting the quick text and typing over it.** The selection flashes at every update, and it needs a
  position in the whole text that many apps do not report.
- **Setting the whole field's text.** It would also rewrite the person's own text many times a minute.
- **Cancel at the swipe distance of 38 dp.** Too close to the drift of a thumb that holds for half a minute.
