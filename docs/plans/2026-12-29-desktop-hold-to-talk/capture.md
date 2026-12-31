# From key down to final text

How [desktop holds](index.md) share keys and protect the editor.

## Keyboard

The native listener tracks complete chords, including side-specific modifiers. A longer
chord such as End + Right Shift wins over a pending prefix. Repeats do nothing. A modifier
passes through. Another key such as a letter cancels the candidate or active hold and reaches
the editor normally. The tentative microphone buffer stays local until the gesture is known.
A short press without a tap action is discarded. Escape discards the buffer and disarms
release. Listener reset, missing physical keys, sleep or lock must never finish an orphaned
take. A changed foreground target must never receive the result.

Release closes the audio input even if the recognition service is still connecting.
If the previous hold is finishing, the next one starts collecting audio at once and
allows up to a second from key down for the previous result to finish. Direct text
insertion on macOS emits Unicode key presses without matching releases. The keyboard
listener ignores events posted by this process so they cannot block the next hold.

## Speech and delivery

Built-in speech and a paired computer can recognise snapshots of the open phrase. Allow
one draft at a time and slow down with the recogniser. After 800 ms of quiet following
at least 300 ms of voice, freeze the phrase and start a fresh one. Draft failures
must leave the normal final transcription available.

A loopback OpenAI-compatible server can also recognise snapshots. Other upload services
(including Qwen Cloud and ElevenLabs) use the ordinary release path.
Koelony Cloud takes the audio once, over one connection for each hold, and answers with drafts
and the final text of each finished phrase. The rules, limits and fallback are
[the same as on Android](../2026-12-27-hold-to-talk/cloud.md): a phrase settles after 900 ms of
quiet, and whatever the connection can't deliver goes out as an ordinary request under the
same name, so it counts once. A finished phrase counts towards usage even if Escape later
cancels insertion. Escape closes the connection and sends nothing more. Without live support
the normal single upload runs at release. No route silently changes provider.

The nonactivating capsule shows Escape and marks the changing words. On release the
transcript goes through optional whole-take polish, with streaming insertion disabled.
Use the existing guarded insertion and clipboard restoration once. Practice never uses the
clipboard. Only timings and states belong in diagnostics.
