# Munia for Android

A native Kotlin app with Munia Keyboard, a Dictate microphone control, and two
speech setup options. The keyboard supports offline manual input and can send voice
recordings to a paired Mac over Relay.

## Build

Use JDK 17 and Android SDK Platform 36. From this directory:

```sh
./gradlew :app:assembleDebug :app:lintDebug
```

The debug APK is at `app/build/outputs/apk/debug/app-debug.apk`. Its package is
`dev.munia.android`, with Android 13 (API 33) as the minimum and API 36 as the
target. Desktop build tooling is independent of Android.

## App and voice keyboard

**Home → Open keyboard guide** walks through enabling and selecting Munia
Keyboard and provides a practice field. The IME opens on
the last manual layout, with English on first use and three offline layouts under 中文: Jyutping, Cangjie and Quick. Tap **Voice** in the keyboard control row, then tap **Dictate** or
**Translate** to start capture, then stop or cancel. While recording, a red dot, the elapsed time and an input meter show
that audio is arriving. A take that stayed near silence is flagged as very low
input. Use **Typing** to return to the last manual layout when the voice panel is idle.
The typing control row opens Android’s keyboard picker. In Voice, hold the wordmark
to open the picker.

**Settings** stores the System, Light or Dark appearance for both surfaces.
**Translation languages** stores the default target and language bookmarks
by locale tag, independently of the input method and OS locale. The
Translate practice and keyboard show the selected target. **About** links to
the public project and its resources.

The app and keyboard request Android microphone permission when recording is
requested. Capture is mono PCM16 at 16 kHz. As on desktop, a recording can run
for up to 10 minutes (the desktop Auto limit in
`apps/desktop/src-tauri/src/stt/capabilities.rs`). One-off notices appear at 60
and 10 seconds remaining, and capture stops 250 ms before the limit. Samples
stream to a WAV file in app-private cache instead of memory. The limit shrinks
when free storage, less a 64 MiB reserve, cannot hold a full take, and capture
does not start with under 5 seconds of space. The screen stays on while
recording. The file is deleted after each take, on cancel, when the surface
closes during capture, and on the next launch after a crash.
Password fields and numeric fields use direct manual keys.
Dictate inserts a transcript through the paired Mac. Translate uses AI polish on
the paired Mac and inserts the translation in the selected language.

## Local typing dictionaries

The Android app bundles a small, hand-written development seed. For local
development, supply your own UTF-8 Rime `.dict.yaml` or tab-separated
`text<TAB>tone-marked code<TAB>weight` file. Run from `apps/android`:

```sh
python3 tools/import_jyutping.py /path/to/local.dict.yaml
python3 -B -m unittest discover -s tools/tests
```

The importer reads explicitly supplied local files and writes
`app/local-jyutping/jyutping.mjl`, a gitignored asset. Include each local
Rime `import_tables` dependency as another argument. Run Gradle again to
package the generated index. Remove the local asset and rebuild to use the
seed. Absolute weights become integer ranking scores. Rime percentage
weights need `--preset-vocabulary /path/to/local-vocabulary.txt`. The file
contains tab-separated text and absolute weights. Use
`--preset-vocabulary ROOT=/path/to/vocabulary.txt` for each dictionary root
with its own preset, where `ROOT` is the dictionary name. A root's preset
applies to its supplied import tables too. An explicit
`use_preset_vocabulary: false` disables the preset throughout that root's
import tree, so blank and percentage weights have a zero base. Otherwise,
import stops and reports the dictionary line if a percentage has no preset
entry. Blank Rime weights use the corresponding preset weight or zero.
Blank weights in plain TSV use 100.
Use `--out /tmp/jyutping.mjl` to inspect an index without adding it to the
Android build.

Cangjie and Quick default to generation 5. The checked-in development seed has 452
characters. Quick takes the first and last codes from Cangjie, with a
single-code entry kept as-is. Import an explicit shape table with:

```sh
python3 tools/import_jyutping.py --scheme cangjie --generation 5 /path/to/local.dict.yaml
python3 tools/import_jyutping.py --scheme quick --generation 5 /path/to/local.tsv
```

Shape imports go to the gitignored `app/local-shape/` asset folder. The
importer can tag generation 3 tables, which Typing settings can select. To try wildcard matching
in a development build, enable the `cangjie_wildcard` typing preference
and hold 難 (X) to enter one wildcard radical.

## Speech setup

- **Model download** downloads the 190,085,487-byte multilingual Whisper Small
  artifact (`ggml-small-q5_1.bin`) from the same catalog used by desktop.
  Android verifies size and SHA-256 before completing the file in private
  storage. **Model downloaded** describes that file state. It does not indicate
  that the Android whisper.cpp runtime is available.
- **Relay devices** accepts a pairing QR from the desktop or pasted desktop
  JSON. **Scan QR code** asks for camera access when needed and reads QR frames
  on device with ZXing, without a Play Services dependency. Use the text field if the
  camera is unavailable. Paste into the text field using Android's edit menu,
  then tap **Import**. Both inputs validate the same version 1 LAN format,
  private IPv4 address, UDP port and 64-digit hexadecimal Host Endpoint ID.
  The following is an example pairing object with a placeholder endpoint ID:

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
  storage. This build sends no Relay traffic.

Page titles and the wordmark use Chiron GoRound TC 700, converted to TTF from
`apps/desktop/src/brand/fonts/goround-latin-700.woff2`. Its SIL Open Font License
ships in `assets/licenses`.

The model catalog reference is `apps/desktop/src-tauri/src/stt/models.rs`.
The launcher image is copied from `apps/desktop/src-tauri/icons/icon.png`,
rendered from `apps/desktop/src/brand/munia-art.json` by
`apps/desktop/scripts/render-brand-svgs.mjs`.

The native activity keeps one scene behind its pages. It reuses the branch paths in
`apps/desktop/src/components/HomePage/HomeScenery.tsx` and the perched geometry
in `apps/desktop/src/brand/MuniaFinch.tsx`. The Munia wing poses come from
`finch.css`. The two Koel silhouettes use `koel-art.json`. The three flight
lanes follow the 18/25/21-second passes in `scenery.css`. Navigation preserves
their timeline. With system animation disabled, only the branches and perched
Munia remain. The backdrop pauses when the activity is inactive. The Android day/night swatches
follow `palette.css` and `finch.css` in the same desktop brand directory.
Munia's eye is neutral in both themes and its beak stays Koel Red. The Koel
mascot's separate artwork retains its own palette.

The T3 Android emulator may start with `-no-audio`. Low-input samples on that
emulator can verify recording and stop controls, while intelligible speech
capture needs an audio-enabled test device.
