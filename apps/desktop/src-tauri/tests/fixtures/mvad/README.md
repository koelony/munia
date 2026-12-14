# mVAD Test Fixtures

16 kHz mono 16-bit PCM WAV fixtures and Python reference outputs (`reference.json`) used by unit tests for the FireRedAed mVAD pre-ASR filter.

## Provenance & Licensing

- `speech_en.wav` (30,938 bytes): Copied from the repository fixture `benchmarks/runtime/fixtures/en-short.wav`.
- `speech_yue.wav` (38,444 bytes): First 1.2 s (19,200 samples at 16 kHz) trimmed from the repository fixture `benchmarks/runtime/fixtures/yue.wav`.
- `nonspeech_ambient.wav` (48,044 bytes, **CC0**): 1.5 s (24,000 samples at 16 kHz, PCM16 mono) pure-DSP synthetic ambient noise generated with NumPy (`np.random.default_rng(20261215)`) using `hvac_rain_bandpass` synthesis (FFT-shaped `f^(-0.4)` noise modulated by a slow sine LFO plus a 120 Hz hum, clipped to `[-0.85, 0.85]` with a 30 ms linear fade-in/fade-out).
- `nonspeech_instrumental.wav` (48,044 bytes, **CC0**): 1.5 s (24,000 samples at 16 kHz, PCM16 mono) pure-DSP synthetic instrumental sequence generated with NumPy (`np.random.default_rng(20261215)`, drawn immediately after `nonspeech_ambient.wav`) using `pentatonic_arpeggio` synthesis (stepped pentatonic fundamental + 2nd-harmonic sine notes with attack/decay envelopes over a subtle pink-noise floor, clipped to `[-0.85, 0.85]` with a 30 ms linear fade-in/fade-out).
- `reference.json`: Reference frame counts, raw 80-bin Kaldi log-mel filterbank frames (frame `0` and midpoint frame), maximum framewise `[speech, singing, music]` probabilities, and `mvad_dictation_100ms` boolean decisions computed with `kaldi_native_fbank 1.23.1` and `onnxruntime 1.32.0` against the embedded `assets/mvad/firered_aed_int8.onnx` model.
