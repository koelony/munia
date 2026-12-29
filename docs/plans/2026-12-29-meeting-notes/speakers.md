# Optional speaker labels

The [meeting notes plan](index.md) can estimate which system-audio turns sound alike.

For local evaluation only, set `MUNIA_MEETING_WESPEAKER` to the absolute path of a trusted [WeSpeaker VoxCeleb ResNet34 ONNX file](https://huggingface.co/Wespeaker/wespeaker-voxceleb-resnet34/tree/ff1ac5bca8ef11e90662b879aa923979e0bd277b) before launching the app. Check the model and training data terms before use. No weights ship with Munia. The accepted SHA-256 is `9fea6516d7ad6bf0a76c7689f5a49b65d330fad6dde96c91bb4435ffbfe056a1`.

System turns of at least one second use 80-bin Kaldi log filterbanks with per-turn mean subtraction. Normalized embeddings are compared to at most eight in-memory centroids. Similarities of 0.45 or higher update the closest centroid. Below 0.30 a new speaker can be created. Ambiguous turns, missing weights and unsupported inputs retain the system label. The thresholds are experimental. No embedding is sent to an inference service.

This is one guess per pause-delimited turn. A speaker change without a pause or overlapping voices can produce a mixed turn. Labels can split or merge speakers and never establish identity. The microphone bypasses clustering. The session discards its centroids on completion.
