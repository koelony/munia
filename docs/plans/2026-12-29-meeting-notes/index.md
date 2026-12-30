# Experimental meeting notes

An explicit desktop session records system output and the selected microphone. Munia shows a timeline during the meeting and drafts minutes after capture stops.

Status: building · 2026-12-29

## Goals and non-goals

Support calls in different apps without a meeting bot. Keep results in memory until cleared or the app exits. This experiment does not archive recordings, identify people, separate simultaneous voices, or paste notes into the focused app.

## Decisions

- Enable in Settings for this app session only. The user can review consent and provider settings before registering a system-wide shortcut.
- Use a distinct recording indicator and an independent stop control so a hidden window cannot conceal capture.
- Require both audio sources so the recording includes the local side of a call. Ask for microphone access first to avoid a second permission prompt if access is denied.
- Keep microphone and system audio separate. A microphone can pick up other people in the room, so the label describes the source.
- Estimate speaker labels separately for each audio source. Labels apply only to one recording and cannot establish identity.
- Keep ordinary dictation limits independent. Bounded audio queues and an automatic two-hour stop limit resource use.
- Preserve the transcript if AI is disabled or summarization fails.

## Parts

| File | What it covers |
| --- | --- |
| [Capture and processing](capture.md) | Controls, data paths, limits and provider boundaries |
| [Speaker labels](speakers.md) | Optional local model, inputs and limits |

## Open questions

Which speaker thresholds work best for short Cantonese and mixed-language turns? Can a separate remote meeting authorization clearly describe what each participant shares?
