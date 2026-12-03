# Basic and Full runtime behaviour

This defines what may run in each mode, including after upgrades and revocation. [Plan index](index.md)

## A feasible microphone-only Mac path

Before initialising shortcut or context services, load the mode. A new installation with no choice yet runs no cross-app monitor. After Basic is selected, use the conventional chord branch of `hotkey.rs` and Tauri’s global-shortcut plugin. Its macOS global-hotkey backend registers ordinary chords with Carbon RegisterEventHotKey. This registers a particular shortcut without reading the stream of keystrokes. Choose a modifier plus a letter, handle shortcut-in-use errors, and offer an in-window Record button if registration fails. Recording and local inference can already run independently of Apple Events.

Changing the shortcut string alone is insufficient. Bypass native listener installation in `commands/misc.rs`, including Translate stop keys, Escape interception, shortcut capture and typing-speed observation. Offer a shortcut picker using ordinary focused-window key events in Basic. Route start/stop from the button and registered chord through the usual onboarding gate. Use a visible Cancel control. Stopping or switching modes must unregister stale bindings and prevent the supervisor from reinstalling an old generation.

Use the existing Copy result control and `ClipboardCopyOnly` in `output/mod.rs`. With auto-paste false, `output/clipboard.rs` writes the result and returns before taking a snapshot, synthesising ⌘V or scheduling a restore. Copy replaces clipboard contents only when pressed. Tell the user to paste in the destination with ⌘V. Avoid the automatic insertion path entirely, including its AX focus probes, streaming insertion, fallback keystrokes and attempts to restore the original app.

Suppress the detector worker itself. `app_detector/cache.rs` starts collecting even before a recording. Dropping its snapshot or simply disabling adaptive polish does not prevent Apple Events. Use the general writing profile and skip selected-text reads (including fallback ⌘C), preceding-cursor text, browser URL queries and target restoration across Dictate, Translate and Ask. `NSWorkspace.frontmostApplication` already supplies a native identity when a future feature needs one. It does not supply the full window context. Basic has no reason to poll it.

| Feature | Basic behaviour |
|---|---|
| Dictation and spoken translation | Record, recognise and show result. Copy and paste manually |
| Fn, modifier-only or side-specific shortcuts, typing-speed observation, global Escape | Unavailable. Use a conventional registered chord and visible controls |
| Automatic typing, streaming insertion, paste, selection replacement | Unavailable. No background clipboard reads or writes |
| Per-app/site style, cursor context, Ask about a selection | Unavailable. Use general style or ask a spoken question |
| Ask web search / read result pages | Independent of browser control. Keep it an explicit network choice. `commands/ask.rs` and `web_search/pages.rs` fetch search results over HTTP. Disabling browser Automation removes active-tab host detection, not Ask’s ability to fetch pages |

## Feature switches and live grants

Treat user intent, OS status and effective behaviour as separate values. Selecting Full opens the feature picker without granting anything. Explain the feature, probe without prompting, then request only its missing grant after confirmation. For automatic paste, request Accessibility first and System Events second. If either is refused, show Copy and leave the toggle inactive. Keyboard typing needs Accessibility; do not request System Events just to type. For app style, distinguish native identity from the richer scripted detector. With that detector enabled, a window title obtained through accessibility scripting can also depend on Accessibility. Browser recognition needs the chosen browser target plus the detector prerequisites.

A denied grant gets a Settings link, Skip and an explanation of what still works. Recheck when the user returns. Never open an OS pane repeatedly on a timer. Losing access mid-take must preserve the result for Copy. Turning off a feature stops its work immediately, releases the tap when no remaining feature needs it, and cancels in-flight context work before publishing a stale result. Switching to Basic leaves existing OS grants under the user’s control and prevents all privileged calls even if macOS would allow them.

## Migration

Persist a versioned mode plus feature preferences. For a new profile start with the picker. For a profile with completed onboarding and no mode field, derive Full/custom settings from its existing bindings, insertion strategy, context preferences and startup choice. Keep existing copy-only behaviour, selected presets and disabled switches. Do not infer consent from old settings. Use non-prompting OS status checks and fall back per feature where grants are missing. For an interrupted old onboarding, resume at the picker with configured engines retained. Re-running migration is idempotent. Keep advanced preferences when switching to Basic and ask before reactivating them on return to Full. Fresh Basic defaults launch-at-login off; preserve any explicit existing preference.

## Verification for the implementation

| Level | Scenarios and expected result |
|---|---|
| Rust unit/integration | Use spies for event tap, AX, Apple Events, clipboard reads/restore, context worker and synthetic input. Count **zero** calls from cold start, first-run choice, tutorial, Dictate, Translate, Ask and shortcut re-registration in Basic. Copy writes once on click. A regular shortcut conflict leaves the recording button usable |
| UI and locales | Navigate each mode with keyboard alone. Test permission pending, denied, revoked, settings return and partially approved paste. Basic exercises accept manual paste. Assert EN and zh-HK names, button intent and screen-reader status. No inactive feature offers a global permission banner |
| Migration/retries | Fixtures for new, completed legacy, interrupted, copy-only and custom Fn profiles. Repeat migration and restart. Toggle mode during recording and while a settings dialog is open. Late callbacks cannot re-enable a feature. Failed preference save leaves the previous consistent mode |
| Mac acceptance | Fresh signed build on a clean user with a preloaded local model. Launch, dictate by chord, Copy, switch app and paste. Verify only Microphone was requested including after restart, with browser foreground and during Ask. Separately exercise grant, denial and revocation for each Full feature and browser |
| Windows / Android | Test first-run Windows mic undetermined, denied by policy, and elevated target fallback without elevation. On Android exercise app practice without an IME, IME denial, camera denial/manual pairing, mic revocation, no network and connection recovery. Confirm debug account and ordinary variants request the same runtime grants |
