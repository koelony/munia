# Capture and processing

The [meeting notes plan](index.md) keeps audio collection separate from dictation and the clipboard.

Obtain everyone's consent before recording. Close or mute unrelated apps because system audio can include notifications, videos and other calls. Headphones reduce the amount of system audio reaching the microphone.

Enable meeting notes in Settings. Press Command+Option+Shift+M on macOS or Ctrl+Alt+Shift+M on Windows to start or stop. The meeting page offers the same controls. The red tray indicator also stops recording. Clear the last result before starting another meeting. Copying shares text with the OS clipboard and any enabled clipboard history.

macOS 13 or newer uses the audio output of ScreenCaptureKit and requires system recording permission. No video frames are requested. Windows uses WASAPI loopback. The optional microphone is a separate input. Two clocks share a session origin. Each track supplies 16 kHz mono frames to a boundary detector. A 760 ms pause ends a turn. The detector preserves up to 150 ms at each edge, ignores activity shorter than 300 ms and limits a chunk to 25 seconds. Continuous speech may cross a hard cut.

A bounded queue holds up to eight pending chunks. Backpressure or device loss ends capture and reports an error. During normal stop, queued work finishes before summarization. Cancellation clears partial results and stops scheduling requests. It cannot retract requests already sent.

Selected custom speech services can receive audio during capture. The selected custom AI service can receive time-stamped text and intermediate summaries after stop. Built-in models run locally. A selected Koelony Cloud account must advertise meeting support before capture. It receives voiced audio turns for transcription and time-stamped text for summaries under that same session. Account usage limits apply. Paired devices remain unsupported. The app stores no meeting audio, speaker profiles, transcripts or minutes on disk. External providers have their own retention policies.

Both tracks are transcribed before echo detection. When nearly simultaneous turns have very similar text, the timeline hides the suspected microphone echo and the summary uses the system turn. Showing suspected echoes restores them to the visible and copied transcript without regenerating minutes. This cannot reduce speech service usage or remove echo from audio.
