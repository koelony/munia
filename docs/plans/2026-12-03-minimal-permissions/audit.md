# Source audit

This maps each access described in the user guides to the code that triggers it. [Plan index](index.md)

Desktop paths below are relative to `apps/desktop/` at `d34eb747`. Android main sources use the same four manifest permissions on [Kotlin at 91230b6e](https://github.com/koelony/munia/tree/91230b6ec5610348c6b4e7a79d2dd1e02b685f1a/apps/android/app/src/main) and [Koel Cloud at f79ec7a9](https://github.com/koelony/munia/tree/f79ec7a93e164f5919d8f1d7f868d7355c3f73fc/apps/android/app/src). These are branch snapshots, not claims about a mobile release. Findings are from static inspection.

## Desktop

| Access | Request site and timing | Effect without access |
|---|---|---|
| Mac mic | `src/components/Onboarding/{WelcomeStep.tsx,usePermissions.ts}` polls silently. Grant calls AVFoundation in `src-tauri/src/commands/permissions.rs`. The meter and recorder open the input stream | No captured voice |
| Mac Accessibility | Welcome and `MainLayout/AccessibilityBanner.tsx` call `commands/misc.rs` → `pipeline.rs` trust prompt. `hotkey/listener/macos.rs` creates an active session event tap. `commands/misc.rs::register_configured_shortcuts_guarded` installs the native runtime even with plugin shortcuts | No Fn/modifier chords, global interception, synthetic keyboard output or AX field inspection. Pipeline can hold the result for Copy. See `output/{keyboard,focus}.rs`, `selection.rs`, `cursor_context.rs` |
| Mac System Events | Welcome Grant runs a probe in `commands/permissions.rs`. Independently, `lib.rs` starts the context worker. `app_detector/cache.rs::run_detector` refreshes at startup and periodically. `app_detector/platform/macos.rs` runs the front-app script and restores focus on demand | No reliable app/window style or scripted restore. Scripted ⌘V and fallback ⌘C also require System Events and Accessibility (`output/clipboard.rs`, `selection.rs`). Primary AX selection lookup need not send an Apple Event |
| Mac browser Automation | `app_detector/platform/macos.rs::collect` checks the front browser with consent flag false before reading its active URL. The banner calls `commands/misc.rs::request_browser_access` with a particular target and prompts with flag true | No active-tab host for that browser. Other browser grants are independent |
| Mac clipboard read | Automatic paste can snapshot and restore the previous clipboard. Selection fallback reads the copied selection in `selection.rs`. With pasteboard privacy active, programmatic reads can prompt. [Apple pasteboard behaviour](https://developer.apple.com/documentation/appkit/nspasteboard/accessbehavior-swift.enum/default) | Denying reads can prevent selection fallback and clipboard restoration. The write-only Copy path returns before taking a snapshot |
| Mac input/screen | Active keyboard tap above, AX field/window APIs and Apple Events. No separate listen-only input request, screen capture request, screenshot or Apple speech service in the audited workflow | No additional grant identified |
| Mac declarations | `src-tauri/Info.plist` contains NSMicrophoneUsageDescription and NSAppleEventsUsageDescription. `Entitlements.plist` contains com.apple.security.audio.capture, com.apple.security.device.audio-input and com.apple.security.automation.apple-events | Signing declarations enable use of the APIs. The user grants still apply separately |
| Windows mic | `commands/permissions.rs` reads ConsentStore, opens microphone privacy settings and observes WASAPI stream results. Welcome permits undetermined status so the meter can try capture. Windows only shows the mic row | Global/desktop privacy settings or policy can prevent all capture |
| Windows input | `hotkey/listener/windows.rs`, `output/windows_sendinput.rs`, `output/windows_focus.rs`, `app_detector/platform/windows.rs` use native APIs at shortcut registration/feature use | No separate keyboard or Automation grant. Elevated targets can reject insertion. Windows currently lacks the Mac browser URL adapter |
| Desktop startup | `storage/mod.rs::new_install_default`, `lib.rs::sync_auto_start_preference`, `commands/config.rs::set_auto_start` reconcile the per-user login entry at startup and on settings changes. Fresh Mac on, fresh Windows off | App must be opened manually |
| Keychain / Windows Credential Manager | `credentials.rs` uses the platform-native keyring when configuring or resolving keyed presets. Mac checks an old Typelite item if the current item is missing | A missing or refused key prevents keyed requests. Built-in recognition needs no provider key |
| Network | `stt/{models,whisper_compat,qwen_cloud}.rs`, `llm/openai.rs`, `web_search/pages.rs`, `updates.rs` cover downloads, selected endpoints, search and Mac update checks. A LAN endpoint can engage macOS Local Network privacy on first connection | No downloads, remote inference, web search or reachable LAN host as applicable. Downloaded local engines run on the device |

The exact Tauri manifests are [default](../../../apps/desktop/src-tauri/capabilities/default.json) and [windows-main](../../../apps/desktop/src-tauri/capabilities/windows-main.json). The former scopes core/window controls, shortcuts, store, clipboard text access, autostart, process and opener to main/capsule/ask. The latter allows only Windows main-window minimise/toggle-maximise. These are IPC allowlists with no OS prompt or per-user revocation flow.

## Android

Paths below `apps/android/app/src/main/java/dev/munia/android/` unless indicated. The source manifests, scanner dependency manifest and locally available merged debug/release manifests show no notification grant.

| Access | Source and timing | Effect without access |
|---|---|---|
| RECORD_AUDIO | `MainActivity.kt` and the permission activity in `MuniaKeyboard.kt` request on recording/setup interaction. `Capture.kt` opens the recorder | No recording in keyboard or app |
| Keyboard selection | `MainActivity.kt` opens system keyboard settings and picker. `src/main/AndroidManifest.xml` protects the service with BIND_INPUT_METHOD | No Munia keyboard in other apps. In-app practice remains |
| CAMERA | `RelayQrActivity.kt` requests on opening scanner. Camera hardware optional | Can use the compatible manual pairing path in `MainActivity.kt` |
| INTERNET | Normal install grant. `ModelDownload.kt`, `PairingTransports.kt`, `RelayClient.kt` download the model, pair, or send requests to the approved host. No separate local network runtime request on these targets | Model retrieval and remote processing require connectivity |
| ACCESS_NETWORK_STATE | Normal install grant. `Tailnet.kt` checks active network capabilities and addresses for guidance. Manifest queries the Tailscale package only | Route hint unavailable without network information |
| Notifications, storage, screen-on | No POST_NOTIFICATIONS request. Capture uses app-private cache. `VoicePanel.kt` and keyboard show recording state in the foreground | No external-storage or notification switch needed for recording |
| Cloud debug additions | Debug manifest adds an account activity and network security config. `src/debug/.../AccountService.kt` stores the account credential encrypted with an Android Keystore key. `RelayClient.kt` selects the account transport for a debug HTTPS locator | No extra runtime permission or biometric prompt. Account features need the configured endpoint. Direct pairing works independently |
