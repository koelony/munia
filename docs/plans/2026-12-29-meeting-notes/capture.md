# Capture and processing

The [meeting notes plan](index.md) keeps audio collection separate from dictation and the clipboard.

Obtain everyone's consent before recording. Close or mute unrelated apps because system audio can include notifications, videos and other calls. Headphones reduce the amount of system audio reaching the microphone.

Enabling meeting notes in Settings checks microphone access without starting a recording. On macOS, Munia asks for system audio access only after microphone access is granted. Both grants are required. Windows may leave microphone access undetermined until the first recording. Denied access blocks enablement on either platform.

The meeting page shows the selected input device or the system default before recording. Press Command+Option+Shift+M on macOS or Ctrl+Alt+Shift+M on Windows to start or stop. The meeting page offers the same controls. The red tray indicator also stops recording. Clear the last result before starting another meeting. Copying shares text with the OS clipboard and any enabled clipboard history.

macOS 13 or newer uses the audio output of ScreenCaptureKit. No video frames are requested. Windows uses WASAPI loopback. Every meeting also records the selected microphone on a separate track. If that device is missing, capture fails instead of switching inputs. Two clocks share a session origin. Each track supplies 16 kHz mono frames to a boundary detector. A 760 ms pause ends a turn. The detector preserves up to 150 ms at each edge, ignores activity shorter than 300 ms and limits a chunk to 25 seconds. At the limit it looks for a pause of at least 100 ms between seconds 20 and 24, keeping the rest of the audio for the next turn. Continuous speech can still cross a hard cut.

A bounded queue holds up to eight pending chunks. Backpressure or device loss ends capture and reports an error. During normal stop, queued work finishes before summarization. Cancellation clears partial results and stops scheduling requests. It cannot retract requests already sent.

Selected custom speech services can receive audio during capture. The selected custom AI service can receive time-stamped text and intermediate summaries after stop. Built-in models run locally. A selected Koelony Cloud account must advertise meeting support before capture. It receives voiced audio turns for transcription and time-stamped text for summaries under that same session. Account usage limits apply. Paired devices remain unsupported. During capture the app streams audio to a temporary WAV file. The file has no directory entry on Unix and uses delete-on-close on Windows. It remains available for export until cleared or closed. Only an explicit export keeps a recording. Speaker profiles, transcripts and minutes stay in memory. External providers have their own retention policies.

Both tracks are transcribed before echo detection. When nearly simultaneous turns have very similar text, the timeline hides the suspected microphone echo and the summary uses the system turn. Showing suspected echoes restores them to the visible and copied transcript without regenerating minutes. This cannot reduce speech service usage or remove echo from audio.

After stop, compare bounded groups of adjacent turns across the two tracks to reconcile different pause boundaries. Keep the original lines for review. The speaker estimate includes numbered voices outside suspected echoes and manual additions. It cannot count silent attendees. Source numbers are independent, and hearing a name in a discussion is never evidence that person was there.

In Review, people can name voices, assign an individual turn to another person, mark or restore a microphone echo, and edit either document. Replacing a term changes literal matches in both documents. Renaming a source updates matching labels in the minutes. Corrections stay in the main window until cleared or closed and do not trigger another summary request. Check decisions and owners manually after reassigning or restoring individual turns.
