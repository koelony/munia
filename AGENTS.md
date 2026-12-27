# munia

Open-source, free, self-hosted alternative to [Typeless](https://www.typeless.com/): press a
shortcut, speak, and get polished text pasted into whatever field has focus. macOS first.

The Tauri 2 app (React/TypeScript frontend, Rust backend) lives in `apps/desktop/`. See the
[repository layout](CONTRIBUTING.md#repository-layout). Scope and decisions are in
`docs/plans/2026-09-24-v1-scope/` and later plans. The user is new to macOS development, so keep the
code plain and explain macOS-specific APIs when you use them.

Local-only notes (sibling folders, machine setup) live in `CLAUDE.local.md`, which is not
committed. Keep private machine details out of committed files. Document public design and
architecture references accurately, and retain any required notices for reused code.

This repository is public. Never link to a private repository, name its paths or files, or write
steps that need a private checkout: in docs, skills, code comments, commit messages, branch names
or pull request text. Describe the service a client talks to (its origins, API and behavior), not
where its code or operator notes live. Before pushing, search the diff for `github.com/koelony/`
links and check that each one is public.

Other projects may be used as references for product design, UX and stack research.
A request to compare or reference another project does not authorise importing its code or
assets. Develop features against Munia's own requirements; obtain explicit approval before
adding code from a reference project and preserve its required licence notices.

## Plans

Plans live in `docs/plans/YYYY-MM-DD-short-slug/` (the date the plan was created), one folder per
feature, each with an `index.md` and small part files. The slug is unique and identifies the plan;
there is no running number. Refer to a plan by its slug ("plan `quick-speech-setup`"), never by a
number. They describe intent and structure, never to-do lists. Follow the rules in
`docs/plans/README.md` whenever you create or change a plan. Read the relevant plan before
building a feature.

## Releases

Desktop (macOS and Windows), Android and, later, iOS have their own release branches
(`release/<platform>/X.Y`), tags and version numbers. They share `main`. Fixes land on `main` and
reach a release branch by `git cherry-pick -x`. Never merge `main` into a release branch, and never
create a `staging` branch: staging is an environment. Follow [Releasing](docs/releasing.md) and the
`prepare-release` (desktop) and `prepare-android-build` skills.

Every candidate passes [the release gates](docs/releasing.md#from-staging-to-a-public-release):
the team and invited internal testers check Munia Staging with diagnostics on. Put their accounts
on the staging sign-in allowlist. Use the separate Munia Staging app in Play Console on the
internal testing track only, never closed, open or production. Desktop testers download it directly.
Then build the same commit once as Munia against production and promote that build from internal
to closed testing and publication. A production build has no environment switch, hidden menu,
test login or diagnostics log. Switch environments by opening the other app.

## Research

Evaluations of runtimes, engines, models and libraries, with their decisions, are in
`docs/research/` (rules in its README). Read it before proposing to replace one, and do not
repeat an entry unless its "Reopen when" conditions are met.

## Hard constraints

- Everything must be free and open source. No paid APIs or cloud STT/LLM by default; a cloud
  service is used only when the user opts in with their own key (plan `qwen-cloud-speech`).
- Sign-in is never required. Koel Cloud is optional, and Munia must work without an account.
- Must be reliable and safe: no telemetry. Audio stays on the user's devices unless they choose a service.
- Updates (plan `auto-update`): the update check fetches only `latest.json` from GitHub Releases
  (on by default, off in Settings → System → Updates) and sends nothing about the user.
- "No history" is about content: Munia never stores what the user said (audio, transcripts,
  answers, pasted text). It does keep run timings for Insights on Home: durations, sizes, preset
  ids/models, mode, outcome and language, the last 200 runs in `run-timings.json` in the app data
  folder. Settings → System → Clear insights data deletes them (plan `speed-by-preset`).
- Main target is macOS (Apple Silicon, M1 Pro, 32 GB, macOS 26). The Windows port will share the desktop app.
- Keep resource use low. The LLM only rephrases and summarises; it does not need a large model.

## Target UX (Typeless as a reference)

- A pill ("capsule") at the bottom-centre of the screen the user is working on, showing
  recording → transcribing → polishing. It must never take focus from the target app.
- Three shortcuts, configurable. App defaults follow Typeless: Dictate `Fn`, Translate `Fn + Shift`,
  Ask anything `Fn + Space`. The user's own bindings (their external keyboard has no Fn key):
  - Dictate: `End` (tap to start, tap to stop)
  - Ask anything: `End + Right Control`
  - Translate: `End + Right Shift`
  The End key must be swallowed so it does not move the cursor in the focused app.
- Output: put text on the clipboard, send ⌘V to the focused app, then restore the previous
  clipboard. Needs Accessibility permission.
- Voice-edit of selected text ("make this shorter") and per-app tone are nice-to-haves.

## Architecture

```
Munia   ──audio──> speech recognition (built-in whisper.cpp or Qwen3-ASR, or an OpenAI-compatible server)
         ──text───> AI polish (built-in llama-server, or an OpenAI-compatible chat server)
         <─polished text── paste into the focused app
```

The developer's own machines, addresses and services are described in `CLAUDE.local.md`
(not committed). Never put private addresses or machine names in committed files.

## Licence

MIT. Keep the required copyright and permission notices in `LICENSE` and
`THIRD_PARTY_NOTICES.md` intact. Do not copy code from GPL projects.

## Testing and logs

- For Koel Cloud build settings, service environments and local tests, read [Koel Cloud setup
  and deployment](docs/koel-cloud.md).
- From `apps/desktop/`, use `--debug --config src-tauri/tauri.relay-dev.conf.json` for Cloud
  development and isolated previews. Use `npm run build:staging-app` for team tests on staging.
  Both include file diagnostics. Never publish Munia Staging. Production uses
  `npm run build:production-app` with Cloud or `npm run build:app` without it. Switch
  environments by opening the other app. See [desktop builds](docs/releasing.md#desktop-builds-for-testers-and-production).
- Include `-PdiagnosticsLog=true` in Android dev, field-test and Munia Staging builds.
  Leave it out of production builds. See [Android development builds](apps/android/README.md#koel-cloud-development-builds).
- Run the [offline gate](CONTRIBUTING.md#the-offline-gate) from the repository root.
  For desktop Cloud changes, repeat `cargo test --lib` in `apps/desktop/src-tauri/` with
  `--features cloud-integration`, `--features relay-dev,relay-dev-logs`,
  `--features cloud-staging` and `--features cloud-production`.
- End-to-end against real servers: `bash apps/desktop/scripts/e2e.sh` (whisper.cpp + an OpenAI-compatible
  chat server; set `MUNIA_E2E_AI_URL` etc., see `apps/desktop/src-tauri/tests/e2e_services.rs`). Speech
  audio is synthesised with macOS `say`. Built-in AI: `npm --prefix apps/desktop run build:llama-server`, then
  set `MUNIA_E2E_LLAMA_MODEL` to a Qwen3 GGUF file.
- Polish and speech quality per language (plan `language-evals`): `npm --prefix apps/desktop run eval -- polish
  --llama-model <gguf>` and `npm --prefix apps/desktop run eval -- speech --whisper-model <bin>` run the dataset in
  `evals/` through the app's code and compare with `evals/baselines/`. Before adding cases or
  changing the polish prompt, follow `evals/AGENTS.md` (never tune on holdout, never copy case
  text into the prompt).
- On macOS, look for `munia.log` under `~/Library/Logs/Munia/`, `~/Library/Logs/Munia Staging/`
  or `~/Library/Logs/Munia Dev Relay/`. Log only timings, states and errors. Never log dictated
  or translated text, transcripts, clipboard contents, account names, emails, tokens, device IDs
  or network addresses.
- Drive a dictation without the keyboard: `/Applications/Munia.app/Contents/MacOS/munia
  toggle` starts, a second call stops. The result is pasted into the frontmost app, so open an
  empty TextEdit document first. Until onboarding is finished the command does nothing
  (plan `onboarding-shortcut-gate`); the log shows it at debug level.

## Lessons learned (do not relearn these)

- Plan [rename-to-munia](docs/plans/2026-12-09-rename-to-munia/index.md) migrates both
  former Mac profiles to the current bundle identifier. Keep the migration's input aliases,
  former release redirects and updater key. Test migrations with synthetic profiles and keys.

- CoreAudio can keep an input stream's callback alive after the stream is dropped. Never rely on
  that drop to close a channel; close it explicitly (see `audio/capture.rs`).
- `cpal` 0.15 never closed a stream on a macOS device chosen by name, only on the system default:
  the stream and its unplug listener held each other. The microphone stayed on until Munia quit
  and every recording leaked a stream. 0.16 fixes it; `tests/microphone_release` checks it on a
  fake CoreAudio, so run it after a `cpal` update.
- One CoreAudio thread runs the callbacks of all of the app's streams on a device. A callback that
  waits forever for a lock therefore also blocks every later recording until the app restarts.
  Take one lock in it at most, and hold that lock only briefly elsewhere.
- Whisper invents text ("Thank you.") for audio without speech, and "loudest moment above a
  threshold" is not a speech test: the shortcut key's click or a mic bump passes it. Every
  speech provider runs the voice check in `stt/silence.rs` before recognition: ignore the first
  and last 80 ms, take the 10th-percentile 20 ms window as the noise floor, count windows above
  −45 dBFS and 12 dB above that floor, and need 200 ms of them (a click gives ~20 ms, a bump
  ~100 ms, a quiet "Yes." ~300 ms). After recognition, built-in whisper drops segments with
  no-speech > 0.6 and average log-prob < −1.0, and `stt/hallucination.rs` drops a transcript
  that is only a known Whisper phrase when under 1.5 s was voiced. Then nothing is pasted and the
  pill ends with the calm fade, not an error: no text and no red, its light drains to grey and it
  hides (plan `quiet-no-speech`). The log line "speech check: …" gives the numbers.
- Built-in speech (in-process whisper.cpp, `stt/builtin.rs`): GGML's Metal backend aborts the
  process in its exit-time cleanup if a model is still loaded, so the model is freed on
  `RunEvent::Exit` (and at the end of tests). whisper.cpp is built by cmake at the crate's
  opt-level, so `Cargo.toml` forces `opt-level = 3` for `whisper-rs-sys` in every profile.

- **macOS permissions and rebuilds:** an ad-hoc-signed app gets a new cdhash on every build, so
  macOS silently ignores the old Accessibility grant (it still shows "on"). Check the grant's
  requirement with `sqlite3 "/Library/Application Support/com.apple.TCC/TCC.db"` plus `csreq`,
  and compare it with `codesign -dr -`. Fix with `tccutil reset Accessibility <bundle-id>` and
  grant again. Since 2026-09-30 every build is signed with one self-signed certificate,
  "Typelite Signing" (`scripts/signing-identity.sh`, docs/releasing.md → Signing), so the
  grant survives rebuilds and updates; the reset is only needed when the certificate is not
  in the keychain.
- An event tap created before Accessibility is granted fails, so the app must restart after the
  grant (or retry until it succeeds).
- Starting the app from a terminal makes TCC check the terminal's permissions. Start it with
  `open -a ... --env RUST_LOG=info --stdout <log> --stderr <log>` to get logs as the app itself.
- Multi-monitor with mixed scale (Retina 2x plus 1x externals): do window maths in logical
  points and convert each monitor with its own scale factor. Never read a window position back,
  change it and write it again, or it drifts.
- Floating windows over full-screen apps (plan `pill-over-full-screen`): Tauri's
  `visibleOnAllWorkspaces` sets only CanJoinAllSpaces, so the pill never appeared on a
  full-screen app's Space. A window also needs the collection behavior FullScreenAuxiliary, and
  since macOS 10.14 a plain `NSWindow` of a Dock-icon (`Regular`) app is still refused there;
  only `Accessory` apps and non-activating `NSPanel`s may float over full screen. Its level must
  beat the Dock (20) and menu bar (24) that slide in over it: `NSStatusWindowLevel` (25).
  `overlay_window.rs` does all three for the pill and Ask windows. Position overlays from the
  monitor's `workArea` (`visibleFrame`), not a fixed Dock-sized offset.
- A live Tauri window is key-value observed (WebKit watches it), so its class is
  `NSKVONotifying_TaoWindow` on top of `TaoWindow`, not `TaoWindow`. Never `object_setClass` an
  observed object naively: observed setters stop notifying, and when an earlier observer
  removes itself (WebKit does at window close) KVO throws "Cannot remove an observer … not
  registered", which aborts Rust. `overlay_window.rs` re-observes the old KVO class's keys and
  routes removals of pre-swap observers through the old class (plan `pill-over-full-screen`,
  `kvo.md`). Success logs "Overlay window capsule: now a non-activating panel" (and `ask`);
  "kept as a window" means the swap was skipped.
- The pill and Ask windows show and place themselves from their own web page
  (`useCapsuleResize`). WebKit suspends a page that has been hidden for about eight minutes,
  so after a quiet spell runs still pasted but no pill appeared. Both windows set
  `"backgroundThrottling": "disabled"` in `tauri.conf.json` (WebKit's `inactiveSchedulingPolicy`
  none, macOS 14+). The system log shows a suspension: `/usr/bin/log show --predicate 'process ==
  "munia" AND subsystem == "com.apple.WebKit"'`, then `sendPrepareToSuspend` for the page.
- Qwen3.5 in Ollama thinks by default. Through the OpenAI API without a thinking-off flag it
  thinks for about 27 s and returns empty `content`. Use a non-thinking instruct model, or send
  `reasoning_effort: "none"`.
- Apple Speech needs one fixed locale and has no auto-detect. whisper.cpp with `-l auto` handles
  mixed English, Cantonese and Mandarin (Cantonese comes out as standard written Chinese).
- Built-in AI (`llm/builtin.rs`): llama-server built with embedded Metal shaders compiles them
  on its first launch, which blocks for one to two minutes (even `llama-server --version`);
  macOS caches the result per binary. Tauri's build script fails when a listed `externalBin` is
  missing, so llama-server is listed only in `apps/desktop/src-tauri/tauri.bundle.conf.json`
  (`npm --prefix apps/desktop run build:app`).
- Built-in Qwen3-ASR (plan `language-model-suggestions`) runs in a second `llama-server` with
  `--mmproj`. Its `/v1/audio/transcriptions` refuses `response_format=verbose_json` (HTTP 400) and
  ignores `language`; the language comes from Qwen3-ASR's `language X<asr_text>` tag. Audio costs
  about 13 tokens per second, plus the transcript's tokens, so a ten-minute dictation needs
  `--ctx-size 12288`.
- Only Command Line Tools are installed on this Mac. `xcodebuild` needs full Xcode.
- The desktop app requires Rust 1.98 or newer. The repository selects stable. Use
  `cargo +1.98.0` when checking the minimum without changing the machine's default.
- WebView2 keeps rendering the page of a hidden or minimized Tauri window (WebKit pauses it), so an
  endless CSS animation or `requestAnimationFrame` loop left there uses CPU all day. The main page
  gets `data-window-hidden` (`window_shown.rs`); the pill stops its loops when it hides. Don't use
  WebView2's `IsVisible` for this: Tauri reverted it because windows flashed blank on return.
- The portable Windows ZIP keeps all data in `userdata` next to `munia.exe`. Get folders and store
  paths from `data_location.rs`: Tauri's `app_data_dir()` and `store("name.json")` always use
  AppData. A window created in Rust needs `with_portable_profile`, or WebView2 does too.
- Windows auto-creates "block" firewall rules for a new listening exe the first time it runs.
  They override allow rules, so check for them.
