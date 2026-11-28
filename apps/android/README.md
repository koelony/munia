# Munia for Android

A native Kotlin app with Munia Keyboard, a Dictate microphone control, and two
speech setup options. The app currently lets you verify capture and set up a
backend. Android speech inference and Relay LAN transport are pending.

## Build

Use JDK 17 and Android SDK Platform 36. From this directory:

```sh
./gradlew :app:assembleDebug :app:lintDebug
```

The debug APK is at `app/build/outputs/apk/debug/app-debug.apk`. Its package is
`dev.munia.android`, with Android 13 (API 33) as the minimum and API 36 as the
target. Desktop build tooling is independent of Android.

On the Munia home screen, select **Enable Munia** to open Android's input
method settings, enable **Munia Keyboard**, then select **Choose Munia Keyboard**
to switch. Focus **Practice field** to try the keyboard. **Test microphone** in
the app and **Dictate** on the keyboard request Android microphone permission and
start channel-mono PCM16 capture at 16 kHz. Stop with the same control or wait for
the 15-second limit. The capture is memory-only, encoded as a canonical WAV with a
44-byte header, and discarded when the Activity or input view loses visibility
during capture. Dictate is unavailable for password and non-text fields.

## Speech setup

- **Model download** downloads the 190,085,487-byte multilingual Whisper Small
  artifact (`ggml-small-q5_1.bin`) from the same catalog used by desktop.
  Android verifies size and SHA-256 before completing the file in private
  storage. **Model downloaded** describes that file state. It does not indicate
  that the Android whisper.cpp runtime is available.
- **Relay devices** accepts the desktop clipboard format. The app checks the
  version, a private IPv4 address and UDP port, and a 64-digit hexadecimal
  Host Endpoint ID. The following is an example of the format, with a placeholder
  endpoint ID:

  ```json
  {
    "version": 1,
    "transport": "lan",
    "locator": "192.168.1.20:42179",
    "hostEndpointId": "0000000000000000000000000000000000000000000000000000000000000000"
  }
  ```

  **Saved · unverified** means the locator and pin are stored. The phone's public
  Endpoint ID is derived from its persistent Ed25519 key and can be copied for
  approval on desktop. The private key is stored in app-private, backup-excluded
  storage. This build sends no Relay traffic and supports clipboard import.

The model catalog reference is
`apps/desktop/src-tauri/src/stt/models.rs`. The launcher image, Warm Slate
palette, branch geometry and perched Munia come from the desktop launcher
and `apps/desktop/src/brand` and `HomePage/HomeScenery.tsx`.

The T3 Android emulator may start with `-no-audio`. Low-input samples on that
emulator can verify recording and stop controls, while intelligible speech
capture needs an audio-enabled test device.
