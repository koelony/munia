# Optional speaker labels

The [meeting notes plan](index.md) estimates which system audio turns sound alike within one meeting.

For local evaluation only, set `MUNIA_MEETING_WESPEAKER` to the absolute path of a trusted [WeSpeaker VoxCeleb ResNet34 ONNX file](https://huggingface.co/Wespeaker/wespeaker-voxceleb-resnet34/tree/ff1ac5bca8ef11e90662b879aa923979e0bd277b) before launching the app. Check the model and training data terms before use. No weights ship with Munia. The accepted SHA-256 is `9fea6516d7ad6bf0a76c7689f5a49b65d330fad6dde96c91bb4435ffbfe056a1`.

## Finding a change of voice

People can hand over a conversation during a pause shorter than the 760 ms that ends a
[capture chunk](capture.md). Before transcription, Munia checks up to 12 quiet gaps of at least
40 ms in each chunk, starting with the longest. It compares up to 1.8 seconds of audio on each
side of a gap. Each side needs at least half a second of activity. A change requires a cosine
similarity below 0.26, or below 0.22 for gaps shorter than 100 ms. These comparisons never
create speaker labels.

Munia keeps the strongest changes at least 1.2 seconds apart and at least one second from
either end. It divides the original audio at the middle of each selected gap so every sample
belongs to exactly one turn. Five cuts limit each chunk to six transcription requests. If
the model is unavailable or no change is clear, the chunk stays intact.

## Assigning labels

The microphone uses one label, even if people share it. System audio has its own speaker
numbers from 1 to 8. Microphone speaker 1 and system speaker 1 have no implied connection.
No embedding leaves the device. The session discards the local profiles when it ends.

For turns of at least one second, the model uses 80-bin Kaldi log filterbanks with per-turn
mean subtraction. Munia compares each normalized embedding with the centroids for that source.
A cosine similarity of at least 0.45 updates the closest centroid. Below 0.30, a new speaker
can be added if space remains. Uncertain matches and turns without usable embeddings keep only
the source label.

## Reviewing the live labels

Before summarizing the meeting, Munia excludes echoes and merges similar system speaker
groups. A single live label can hide two voices. Munia compares the stored turn embeddings
again, starting with distant examples and refining two groups over four passes. Each group
needs at least two turns. The centers must have similarity below 0.26, and each turn must
average at least 0.45 similarity to its peers and prefer its own center by at least 0.15.
A split cannot create a duplicate of another group or exceed the eight-speaker limit.

This pass does not transcribe audio again or guess from the words. An uncertain turn with
a usable embedding can join a group when its similarity reaches 0.36 and beats any alternative
by at least 0.06. Numbers follow the first appearance of each group.

These thresholds are experimental. Similar voices, background noise, short replies, speech
without a quiet break and overlapping voices can still lead to missed changes or incorrect
labels. A label never establishes identity.
