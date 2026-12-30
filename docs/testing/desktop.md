# Desktop tests

Run the frontend and Rust offline gates from the desktop checkout. Use Node 24, the repository Rust toolchain, and the desktop build prerequisites for your OS. Build the frontend first so Tauri can embed it. The Windows compiler setup is described in [Building on Windows](../building-windows.md).

```sh
cd apps/desktop
npm ci
npm run build
npm run test:coverage
cd src-tauri
rustup component add llvm-tools-preview
cargo install --locked cargo-llvm-cov --version 0.9.2
cargo llvm-cov --locked --lib --tests --lcov --output-path desktop.lcov -- --test-threads=1
cargo llvm-cov report --summary-only
```

For the same tests without coverage, use `npm test` and `cargo test --locked --lib --tests`. On Windows, append `-- --test-threads=1` to the Cargo test command. Leave live-service and hardware tests ignored. Pull requests to main run the common frontend on Ubuntu, macOS and Windows, plus the matching platform component files on macOS and Windows. The two supported native platforms also run the full offline Rust library and integration targets serially. The Desktop tests workflow publishes Ubuntu and macOS frontend coverage and macOS Rust LCOV. Windows desktop publishes frontend LCOV and a separate report for its native test slice.

## Feature map

Test names below are relative to `apps/desktop`. Frontend component suites live in the component's `__tests__` directory. Rust unit tests live beside their implementations under `src-tauri/src`. Rust integration targets live in `src-tauri/tests`.

| Feature | Tests and observable behavior |
| --- | --- |
| Sidebar and Home | MainLayout, HomePage, SpeedBoard, SpeedCompare. Current route, shortcut tiles, setup progress, release pagination and tour availability. |
| General and shortcuts | Settings, GeneralPane, ShortcutBindingList, SwitchLanguageShortcut. Draft and saved bindings, native capture events, cancellation, conflicts, unavailable registration and rollback. Rust hotkey and listener modules cover parse, press and release. |
| Prompts and apps | Settings, AppStyleMappingDialog, sceneImportExport. Create, edit, reset, assign, import and export scenes, preserve unrelated drafts on save, recover from a failed write. |
| Translate | TranslatePane, LanguageRows, LanguageSheet, TranslatePillLanguage and SelectionTranslation. Language order, keyboard reorder, active target, hints, preview apply/cancel, pending and already-applied results. When Apply cannot work: the reason, Copy in its place, retry, copy failure and keyboard focus. |
| Search, Speech and AI | WebSearchSetup, WebSearchForm, SttPane, LlmPane, PresetShare and HandsFreeSettings. Provider setup, validation, test results, install progress, preset import/export and retry. |
| System and updates | SystemPane, Settings and UpdateBar. Preferences, launch at login rollback, update states, diagnostics and reset actions. Rust updates and updater_config check status serialization, update gating and signed artifact configuration without checking a feed. |
| Dictionary | DictionaryPane, DictionaryImportDialog, desktop_commands, dictionary_io and storage. Empty and disabled submission, keyboard focus, commit lock, CRUD and invalid IPC requests against SQLite. |
| About, dialogs and toasts | AboutPage, ShortcutTourPrompt, AppStyleMappingDialog, PresetShare, DictionaryImportDialog and Toast. Version and repository action, cancel/confirm, loading, failures and timed alert expiration. |
| Onboarding | Onboarding, OnboardingLayout, WelcomeStep, MicrophoneStep, LanguageSetup, SttSetupStep, LlmSetupStep, WebSearchSetup, ShortcutSetupPage and ExercisePage. Navigation gates, skip, permissions, device selection, engine tabs and keyboard navigation, guided recordings. |
| Ask and result cards | AskPanel, AskAnswerPanel, NeedsLiveInfo, CapsuleAskSelection and the Capsule suites. Answers, search fallback, clipboard actions, selection, resize, close and cancel. |
| Settings persistence | appStore, Settings, Rust storage and settings_migration. Unsaved drafts, reload on failed save, legacy hotkeys and targets, migration writeback to a temporary Tauri store, unrelated keys preserved. |
| Transcription and translation | Rust stt, llm, pipeline and pipeline/offline_tests. Synthetic PCM passes through the real speech and chat adapters with both endpoints stubbed. Checks the target-language instruction, transcript and final text. |
| IPC | scripts/invoke-contract.test.mjs checks literal application invoke calls against registered command names and top-level Rust argument names. desktop_commands sends real JSON through Tauri's mock-runtime command deserializer. |
| Relay and Koel Cloud | AccountPage, RelayPage and Onboarding cover Google sign-in, the build-time settings, device registration and naming, the Account route, host selection and optional speech model setup. Rust relay-dev library tests cover the bundle ID guard and the reported speech readiness. |

## Koel Cloud development builds

Build the frontend with `VITE_KOEL_API_URL` and `VITE_KOEL_RELAY_URL` exported for a local
Worker and relay. The defaults use the hosted dev services. Set `VITE_AGENT_TEST_LOGIN=1`
when exercising disposable password accounts. The normal Account screen uses Google sign-in.
Use the [Relay Dev configuration](../relay-xperia-dev.md#build-and-open) for the debug app.
It enables both sides of Cloud integration and uses a dedicated bundle ID.

For offline verification, run `npm test`, `npm run lint` and `npm run build` in
`apps/desktop`. Repeat the frontend tests and build with `-- --mode cloud-integration`.
From `src-tauri`, run `cargo test --locked --lib -- --test-threads=1` with and without
`--features cloud-integration,relay-dev-logs`. Leave the live-service tests ignored.

## Fixtures

Reuse `src/test-utils/deferred.ts` to hold an IPC reply while checking busy controls. `src/test-utils/i18nMock.ts` resolves English labels and `speechHardware.ts` supplies synthetic capabilities. Keep new cross-platform tests independent of the host's keyboard and devices. Mock the Tauri bridge or pass an explicit platform fixture when a test exercises an OS-specific UI.

`src-tauri/tests/support/mod.rs` sends JSON requests to a mock webview. For data tests, use an in-memory SQLite database or a store under a temporary directory. The HTTP provider example in `src-tauri/src/pipeline/offline_tests.rs` creates a Wiremock server on an ephemeral loopback port, disables proxies on its client, and scripts both responses. It requires no models or credentials. Voice-activity tests load the fixed benchmark WAVs in `benchmarks/runtime/fixtures` so the same short, quiet utterances run on every OS. The coverage gate serializes Rust tests because some existing tests share process-level logging state.

## Measured coverage

Local macOS results. Counts include passing tests only. Frontend lines use Vitest V8 over `src/**/*.{ts,tsx}`. Rust lines use cargo-llvm-cov over the built application sources and include inline unit-test code.

| Revision | Frontend passing | Frontend lines | Rust passing | Rust lines |
| --- | ---: | ---: | ---: | ---: |
| Main at 7ebea6a | 880 | 5,092 / 5,872 (86.71%) | 1,151 | 38,825 / 53,021 (73.23%) |
| Common suite | 1,031 | 5,144 / 5,901 (87.17%) | 1,158 | 38,965 / 53,027 (73.48%) |
| macOS stack | 1,035 | 5,156 / 5,902 (87.36%) | 1,168 | 39,267 / 53,264 (73.72%) |

The Rust baseline used the documented library gate. The original opt-in schedule tests referenced two removed APIs and prevented a full integration-target build. The common suite updates those references. Its full Rust run includes 31 ignored cases. Frontend totals include one contract test per invoke call site.

## macOS platform coverage

| Surface | Test and boundary |
| --- | --- |
| Privacy | WelcomeStep and macPermissions use scripted Microphone, Accessibility and Automation replies. They exercise first request, denial, grant, revocation during polling, busy state and opening the correct settings pane. Rust permissions tests check the native status mappings and the privacy URL allowlist. Accessibility reports a trust bit, so an untrusted app initially shows a Grant action. This revision has no separate Input Monitoring or Screen Recording permission flow. |
| Global shortcuts | hotkey/listener drives raw macOS event fields through TapLogic, including modifier-only bindings, key repeat, missed releases, simulated paste keystrokes, capture mode and recovery after a disabled tap. |
| Focused text and clipboard | output/keyboard sends multi-chunk Unicode and multiline text to an in-memory editor using the Enigo Keyboard interface. output/focus tests Accessibility role and selection decisions. output/clipboard tests paste success, denial, copy fallback and restore scheduling. output/pasteboard checks rich data and change counts on private NSPasteboard instances. |
| Dock, menu bar and windows | dock_tests records activation policy, overlay repair and main-window focus ordering with visible and hidden windows. tray tests assert menu order, record/stop, show/hide, check state, settings, About and quit. The native tray icon is always present. |
| Launch at login | storage tests run the login-item command's persistence logic against a temporary settings file with an injected operation. Both enabling and disabling are tested, including OS rejection. Settings tests cover compensation when preference saving fails. |
| Audio | MicrophonePicker and MicrophoneStep exercise selection, meter restart, refresh, unavailable devices and errors. audio/capture tests stub enumeration and an unplugged preferred device returning with a different handle. |

Native scenarios run as part of the same Rust command. To iterate on the UI permission cases, use `npx vitest run Permissions.macos.test WelcomeStep.test` in `apps/desktop`. Use macos-latest or a macOS host for the complete native suite.

## Known gaps

The suites exercise individual UI controls and linked flows, but there is no exhaustive state-by-control matrix. The static IPC check covers direct literal application invocations and their top-level keys. Plugin commands, nested value types and every command's return shape still need separate runtime checks. The provider test exercises routing and the adapter boundary with generated audio. Physical capture, global shortcut registration and insertion into another application require host integration.

The macOS tests simulate changes to TCC, event-tap input, login items and focused windows. Host-level behavior after signing, registering a real session event tap, typing into a third-party app, or unplugging physical hardware remains outside this suite.

## Windows

Run these commands in an x64 Visual Studio developer PowerShell. Install Node 24,
the MSVC Rust toolchain, CMake, Ninja, libclang and the Vulkan SDK as described in
[Building on Windows](../building-windows.md). Set `CARGO_TARGET_DIR` to a short
absolute path to leave room for the Vulkan shader generator's nested build directories.

```powershell
cd apps/desktop
npm ci
npm run build
npm run test:coverage
rustup component add llvm-tools-preview
./scripts/test-windows.ps1 -Coverage
```

For a faster run during development, use `npm test -- Desktop.windows` and
`./scripts/test-windows.ps1`. CI also runs the full Rust suite with `cargo test --locked --target x86_64-pc-windows-msvc --lib --tests -- --test-threads=1`. The PowerShell script selects offline library tests
and runs them serially. The Windows-only component file uses jsdom, the Tauri
JavaScript mock IPC and event bus, and the shared deferred-reply fixture.
The native tests use a Tauri mock runtime for menu construction. They drive the
Windows dispatch code directly without installing a global hook or sending input to the desktop.

| Feature | What the Windows run exercises |
| --- | --- |
| Microphone privacy and Next | The Rust consent matrix covers app, desktop, user and machine denials. `audio/capture/windows_meter.rs` checks that successful stream startup confirms access before a registry entry exists. A failed play leaves readiness and permission unconfirmed. `Desktop.windows.test.tsx` follows the actual Next and Back controls from Welcome into the meter and back. |
| Meter and device selection | Default and named device IPC, input-level events, save, stop/restart and unmount. The desktop-app privacy hint and Open Settings button remain available during a pending or failed stream open. |
| Global hotkeys and Ask | `windows_dispatch_tests.rs` checks no-repeat registration flags, retry after a reservation conflict, prefix release, duplicate hook/raw input, modifier-only repeats and Escape while a card is visible. Enter and Tab pass through the unbound hook. The Ask component checks focus on presentation, Tab order, Enter to copy, and clearing the card on native dismissal. |
| Foreground text and paste | `windows_text_tests.rs` checks UTF-16 surrogate pairs, Tab, all three newline modes and partial insertion. The clipboard tests cover Ctrl+V, Ctrl+Shift+V, Shift+Insert and preserving a newer clipboard write. Windows focus and output tests cover target changes and clipboard fallback. |
| Tray, taskbar and startup | `windows_menu_tests.rs` inspects all six commands on an unattached menu, checked and recording states, show/hide/focus order, Settings/About routing, hands-free, recording and quit dispatch. Component tests exercise minimize, maximize, restore and close, the hidden Dock setting, tray explanation and launch-at-login toggle. Rust reconciliation tests exercise the startup preference with a fake plugin operation. |
| Translate a selection | Rust tests cycle and wrap the active language. The component run cycles the pill target while the practice text stays selected, displays the result preview, clicks Apply, rejects a stale session result and enables Next after the matching result lands. |

### Windows measurements

Native Windows x64 measurements use the same commands and filters before and after
the Windows changes. The frontend uses the common suite's V8 configuration. The
native line figure covers the nine Rust source files listed in the PowerShell
script, including their existing inline tests. New Windows Rust test bodies live
in separate files outside that denominator.

| Measurement | Common base `aecd14f` | With Windows tests |
| --- | ---: | ---: |
| Frontend tests passed | 1,031 | 1,039 |
| Frontend lines | 5,153 / 5,901 (87.32%) | 5,190 / 5,903 (87.92%) |
| Selected Rust tests passed | 53 | 65 |
| Selected Rust source lines | 609 / 2,515 (24.21%) | 964 / 2,627 (36.70%) |

The `windows-latest` job publishes frontend LCOV and the per-file LLVM Rust report
in the `windows-desktop-coverage` artifact. To check the microphone regression,
bypassing access tracking while still reporting successful playback makes
`ready_meter_stream_is_evidence_before_the_first_registry_entry` fail with
`NotDetermined` where it expects `Granted`.

### Windows integration gaps

The component suite uses mocked IPC in place of tauri-driver/msedgedriver.
The production executable initializes desktop-wide hooks and loads the user's
configuration at startup, and this suite has no isolated WebDriver startup mode.
Physical WASAPI capture, Windows privacy UI, system-wide shortcut contention,
cross-process focus and SendInput delivery, actual login registration, and clicks
in Explorer's notification area still require an isolated interactive desktop.
Clipboard restoration covers plain text. The Windows backend does not preserve
rich-text, file-list or image formats.
