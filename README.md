<p align="center">
  <img src="apps/desktop/src-tauri/icons/128x128.png" width="96" height="96" alt="Munia icon">
</p>

<h1 align="center">Munia</h1>

<p align="center"><b>Just say it.</b> Press a shortcut in any app, speak, and clean text lands where you're typing.</p>

<p align="center">
  Free and open source (MIT) · Account optional · No telemetry · Runs on your computer or your own servers
</p>

<p align="center"><i>Munia was previously released as Typelite (before 1.2.0) and OraType (1.2.x).</i></p>

Updating from an older Mac build? Munia starts fresh. Use the [optional profile migration tool](scripts/migrate-profile/) to bring over your settings, dictionary, presets and API keys.

<p align="center">
  <a href="https://koelony.com/munia/">Website</a> ·
  <a href="https://github.com/koelony/munia/releases">Download</a> ·
  <a href="docs/guides/README.md">Guides</a>
</p>

<p align="center">
  <img src="docs/media/hero.gif" width="800" alt="Munia's pill listening at the bottom of the screen, then clean text is pasted into a chat: fillers and a self-correction are removed">
</p>

Munia is a voice keyboard for macOS, Windows and Android. Hold or tap a shortcut (or use the
floating bubble on Android) and speak. Munia turns your speech into text, removes fillers, applies
your self-corrections, adds punctuation and pastes the result where you are typing. It can also
translate what you say, or answer a question about highlighted text on desktop.

On Android, Munia is available as an open-source APK pre-release on GitHub. It pairs with your
computer over [KoelRelay](https://koelony.com/relay/) or runs standalone with
[Koelony Cloud](https://koelony.com/cloud/), with no model downloads on the phone.

## Quick start

### Download

**macOS (Apple Silicon, M1 or later)**

1. Download the Apple Silicon DMG from the
   [latest release](https://github.com/koelony/munia/releases/latest). Munia releases use
   `Munia_X.Y.Z_aarch64.dmg`. Earlier releases use their original product name. To check the
   download, get `SHA256SUMS.txt` and run `shasum -a 256 -c SHA256SUMS.txt --ignore-missing`.
2. Open the DMG and drag the app to **Applications**.
3. Start it once as described in [First launch](#first-launch).

**Windows 10 or 11 (x64)**

From the [release downloads](https://github.com/koelony/munia/releases), choose the x64 setup EXE to install Munia, or extract the portable ZIP and run `munia.exe` from the extracted folder. Installed copies support automatic updates. A portable copy keeps its settings, models and logs in the `userdata` folder next to `munia.exe`. To update it, quit Munia and extract the new ZIP to the same place, replacing the files. See [Portable Munia on Windows](docs/guides/portable-windows.md) for what can't move with the folder.

The Windows build is unsigned. If SmartScreen warns when you open the official download, select **More info → Run anyway**. Open Munia and follow the microphone and model setup prompts.

**Android 13 or later (ARM64, open-source pre-release)**

Download `Munia-Android-0.2.0-arm64.apk` from the
[latest Android pre-release (`android-v0.2.0`)](https://github.com/koelony/munia/releases/tag/android-v0.2.0)
(verify against `SHA256SUMS.txt` with `shasum -a 256 -c SHA256SUMS.txt`). Install the APK on your
phone — no model downloads are needed on the device — then connect to a paired computer over
[KoelRelay](https://koelony.com/relay/) or sign in to [Koelony Cloud](https://koelony.com/cloud/).
If Play Protect blocks sideloading an Accessibility app in your region, install over USB with
`adb install -r Munia-Android-0.2.0-arm64.apk`. See [Munia for Android](apps/android/README.md)
for details and build instructions.

### Build from source on macOS

You need Rust 1.98 or newer ([rustup](https://rustup.rs/)), Node.js 22.12 or later, the Xcode
Command Line Tools and CMake.

```bash
git clone https://github.com/koelony/munia.git
cd munia/apps/desktop
npm ci
npm run build:app      # builds llama-server, then the app
open src-tauri/target/release/bundle/macos/Munia.app
```

More detail is in the [Contributing guide](CONTRIBUTING.md#setup).

### First launch

On macOS:

1. Downloaded builds are not signed by Apple yet, so macOS blocks the first launch. Right-click
   Munia.app and choose **Open** (on macOS 15 and later: **System Settings → Privacy &
   Security → Open Anyway**), or run `xattr -dr com.apple.quarantine /Applications/Munia.app`
   once.
2. Allow **Microphone** to record. The default Fn shortcut uses **Accessibility**, and automatic paste also uses **Automation → System Events**. Welcome offers **Skip for now**.
3. Follow the guided setup: microphone, speech, AI, then a short hands-on tutorial.

## Permissions

See what each setup prompt enables, what happens if you decline, and where to turn access off on Mac, Windows and Android. [English](docs/permissions.md) · [香港粵語](docs/permissions.zh-HK.md)

## What makes Munia different

### Language presets and a router

Each of your languages can carry its own writing instructions. Pick a preset (for example
Cantonese (Hong Kong), English or Mandarin (Taiwan)) from the shared
[preset catalogue](presets/languages/README.md). Your edits are kept, and updates are offered,
never forced.

When you dictate, the router works out which language you spoke. It uses the language that speech
recognition detected, plus hint words a preset carries, such as Cantonese particles. Only that
language's instructions are added, so English dictation never gets Cantonese rules.

Presets are small Markdown files. If you speak a language well, you can improve them: see
[Contributing a language preset](CONTRIBUTING.md#language-presets).

### Translate with quick language switching

Choose up to three target languages. While you speak, press the Switch key (⇧ Shift by default) or
click the language name on the pill to change the target. The recording keeps going. Highlight
text and press Translate to review its translation. Choose **Apply** in the capsule to replace the
highlight.

### Built-in setup in one click

On Apple Silicon Macs and Windows PCs with a supported discrete GPU, both halves can run on your computer with nothing else to install.
[whisper.cpp](https://github.com/ggml-org/whisper.cpp) handles speech recognition inside the app,
and [llama.cpp](https://github.com/ggml-org/llama.cpp)'s server handles AI polish. Press
**Set up** and Munia picks models that suit your hardware, downloads them and checks each
download against a SHA-256.

### Bring your own server or key

Prefer a GPU computer on your network or a cloud key? Munia works with any OpenAI-compatible
speech or chat server (whisper.cpp server, Speaches, Ollama, LM Studio, OpenAI, Groq, OpenRouter
and more) and with the Qwen Cloud and ElevenLabs speech APIs. Cloud services are opt-in and use your own key. See
the [Guides](docs/guides/README.md).

## How it compares with Typeless

Munia is inspired by [Typeless](https://www.typeless.com/), a polished commercial product.

|  | Typeless | Munia |
|---|---|---|
| Source | Closed | Open source (MIT) |
| Price | Free tier and paid plans | Free. Koelony Cloud is optional, with free and paid plans |
| Account | Sign-in required | Optional, only for Koelony Cloud |
| Where speech and AI run | The Typeless cloud | Your computer, your own server, Koelony Cloud, or another cloud service you pick |
| Languages | Built in | Presets from a public library, plus a router |
| Translate targets | Up to 3, switch from the pill | Up to 3, switch with a key or the pill while recording |

## Features

| Feature | What it does | Default keys |
|---|---|---|
| Dictate | Speak to insert clean text. With text highlighted, review the original and proposed replacement, then choose **Apply**. | Fn |
| Hold to talk | Hold a shortcut to speak, then release to insert once. Choose a shortcut for direct transcription or one for AI polish. | Set in General |
| Translate | Speak to insert a translation, or highlight text to review a translation before replacing it. | Fn + ⇧ |
| Ask anything | Ask a question, or highlight text and say "make this shorter". Answers show in a panel above the pill. | Fn + Space |
| Switch language | Change the translation target while you speak. | ⇧ |
| Cancel | Stop the current recording or processing. Nothing is pasted. | esc |
| The pill | Shows recording, transcribing and polishing on the screen you are working on. It never takes focus. | |
| Copy pill | When there is nowhere to paste, the result stays in the pill with a Copy button. | |
| Presets | Save several speech and AI setups, switch between them, and export or import them. | |
| Insights | Your speaking speed against your typing speed, time from speech to text, and how your presets compare. | |
| Typing nudge | After a minute of steady typing, a small hint suggests saying it instead. At most once a day. | |

Keys are shown as macOS menus show them (⇧ is Shift). Every shortcut can be changed.

In **Settings → General → Hold to talk**, you can reuse a Dictate or Translate shortcut.
Tap it to start or stop that action. Hold it for 300 ms to dictate instead. Press **Esc**
to discard the take. With built-in speech, a paired computer, a local OpenAI-compatible
server or Koelony Cloud, you can read the words in the pill as you speak. Other servers
transcribe on release to avoid repeated uploads. Try it in the shortcut tour without typing
into another app.

## Screenshots

<table>
  <tr>
    <td width="50%"><img src="docs/media/translate.gif" alt="Translate: the pill shows the target language and switches it mid-recording"><br><b>Translate</b>: switch language while you speak</td>
    <td width="50%"><img src="docs/media/ask.gif" alt="Ask anything: an answer about highlighted text appears in a glass panel above the pill"><br><b>Ask anything</b>: answers above the pill</td>
  </tr>
  <tr>
    <td><picture><source media="(prefers-color-scheme: dark)" srcset="docs/media/home-dark.png"><img src="docs/media/home.png" alt="Home: shortcuts and Insights, speaking against typing speed and a comparison of presets"></picture><br><b>Home</b>: shortcuts and Insights</td>
    <td><picture><source media="(prefers-color-scheme: dark)" srcset="docs/media/settings-languages-dark.png"><img src="docs/media/settings-languages.png" alt="Settings, General: spoken languages with their writing presets"></picture><br><b>Languages</b>: presets per language</td>
  </tr>
  <tr>
    <td><picture><source media="(prefers-color-scheme: dark)" srcset="docs/media/onboarding-dark.png"><img src="docs/media/onboarding.png" alt="Guided setup: the Translate shortcut with its key caps and the pill preview"></picture><br><b>Guided setup</b> with a hands-on tutorial</td>
    <td><picture><source media="(prefers-color-scheme: dark)" srcset="docs/media/copy-pill-dark.png"><img src="docs/media/copy-pill.png" alt="The Copy pill: the result with a Copy button whose border counts down"></picture><br><b>Copy pill</b>: when there is nowhere to paste</td>
  </tr>
</table>

App screenshots use fixture data. The animated walkthroughs use the website’s demo components.
See [media generation](docs/media/README.md) for recording and Copy capsule stills.

## Documentation

| Document | Covers |
|---|---|
| [Guides](docs/guides/README.md) | Choose a setup: built-in, your own server, or a cloud key |
| [Koel Cloud development](docs/koel-cloud.md#build-settings) | Enable Cloud integration for development and field tests. Standard desktop builds have it OFF. |
| [Speech recognition](docs/guides/speech/README.md) | Connections and supported services |
| [AI polish](docs/guides/ai-polish/README.md) | Connections, services and turning off thinking |
| [Choosing models](docs/guides/models/README.md) | Speech and polish models by hardware |
| [Languages](docs/guides/languages/README.md) | Guides per language, translation languages, presets and recognition |
| [Portable Munia on Windows](docs/guides/portable-windows.md) | Where the portable copy keeps its files, updating and moving it |
| [Munia for Android](apps/android/README.md) | Android app features, floating bubble, Relay pairing, Koelony Cloud and build commands |
| [Sharing presets](docs/guides/sharing-presets.md) | Export and import your speech and AI presets |
| [Benchmarks](docs/guides/benchmarks/README.md) | Polish and speech speed on real setups, and how to measure yours |
| [Code performance](docs/benchmarks/README.md) | Application baseline, runtime evaluations, recorded decisions and performance PR workflow |
| [Preset catalogue](presets/languages/README.md) | Every language preset in the library |
| [Plans](docs/plans/README.md) | How features are designed before they are built |
| [Releasing](docs/releasing.md) | How maintainers cut a release |

## Privacy

- An account is optional, and only for Koelony Cloud. The app has no analytics or telemetry.
- No history of what you say. Insights keep only timings and a keystroke count (never which keys).
  You can turn typing measurement off, and **Settings → System → Clear insights data** deletes them.
- Logs (`~/Library/Logs/Munia/munia.log`) hold timings and errors, never your text.
- Audio goes only where you point it: the built-in models, your own server, a service you chose, or Koelony Cloud
  once you sign in and select it.

## Related projects

- [qwen3-asr-cantonese-hk](https://github.com/koelony/qwen3-asr-cantonese-hk):
  [Koelony](https://koelony.com)'s fine-tune of Qwen3-ASR-1.7B for Hong Kong Cantonese with
  English mixed in (Apache-2.0).
  Munia's built-in speech uses it for any language list with Cantonese. The repository has
  the BF16, GGUF, FP8 and NVFP4 weights and their benchmarks; the weights are published on
  Hugging Face under [koelony](https://huggingface.co/koelony).

## Contributing

Code, services, language presets and docs are all welcome. Start with the
[Contributing guide](CONTRIBUTING.md) for setup and the
[repository layout](CONTRIBUTING.md#repository-layout).

## Licence

[MIT](LICENSE). Third-party components and models are listed in the
[Third-party notices](THIRD_PARTY_NOTICES.md).
