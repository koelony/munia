use async_trait::async_trait;
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::Mutex;

use crate::error::AppError;

use super::pasteboard::{self, Snapshot};
#[cfg(test)]
use super::InsertStatus;
use super::{InsertResult, InsertionStrategy, OutputMode, TextOutput};

/// Delay after writing to clipboard before simulating paste.
const fn clipboard_settle_ms(is_windows: bool) -> u64 {
    if is_windows {
        40
    } else {
        20
    }
}
const CLIPBOARD_SETTLE_MS: u64 = clipboard_settle_ms(cfg!(target_os = "windows"));
const CLIPBOARD_RESTORE_DELAY_MS: u64 = 750;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum PasteShortcut {
    CtrlV,
    CtrlShiftV,
    ShiftInsert,
}

impl PasteShortcut {
    pub fn from_config_value(value: &str) -> Self {
        match value {
            "ctrlShiftV" => Self::CtrlShiftV,
            "shiftInsert" => Self::ShiftInsert,
            _ => Self::CtrlV,
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct ClipboardOutputOptions {
    pub restore_after_paste: bool,
    pub paste_shortcut: PasteShortcut,
    pub auto_paste: bool,
    /// Leave the text on the clipboard when it could not be typed or pasted. Off when the caller
    /// still shows the text and offers Copy; the user's clipboard then comes back instead.
    pub copy_on_failure: bool,
}

impl Default for ClipboardOutputOptions {
    fn default() -> Self {
        Self {
            restore_after_paste: true,
            paste_shortcut: PasteShortcut::CtrlV,
            auto_paste: true,
            copy_on_failure: true,
        }
    }
}

/// The Copy buttons: puts `text` on the clipboard and leaves it there. The user asked for it, so
/// the old clipboard does not come back.
pub async fn copy_text(text: &str) -> Result<(), AppError> {
    let copy_only = ClipboardOutput::with_options(ClipboardOutputOptions {
        restore_after_paste: false,
        auto_paste: false,
        ..ClipboardOutputOptions::default()
    });
    copy_only.type_text(text).await.map(|_| ())
}

pub struct ClipboardOutput {
    options: ClipboardOutputOptions,
}

impl Default for ClipboardOutput {
    fn default() -> Self {
        Self::new()
    }
}

impl ClipboardOutput {
    pub fn new() -> Self {
        Self::with_options(ClipboardOutputOptions::default())
    }

    pub fn with_options(options: ClipboardOutputOptions) -> Self {
        Self { options }
    }
}

#[cfg(any(target_os = "linux", test))]
fn should_auto_paste_after_clipboard(session_type: &str) -> bool {
    !session_type.eq_ignore_ascii_case("wayland")
}

/// Plan `clipboard-safety`: whether to put the user's clipboard back after a paste. Only when the
/// paste went through, restoring is on, there is something to restore, and the clipboard still
/// holds what Munia wrote (no app or person copied something since).
fn should_restore_clipboard(
    restore_enabled: bool,
    paste_succeeded: bool,
    have_previous: bool,
    still_ours: bool,
) -> bool {
    restore_enabled && paste_succeeded && have_previous && still_ours
}

fn clipboard_insert_result(paste_succeeded: bool, inserted_text: &str) -> InsertResult {
    if paste_succeeded {
        InsertResult::inserted(
            InsertionStrategy::ClipboardPaste,
            inserted_text.chars().count(),
        )
    } else {
        InsertResult::copied_fallback(
            InsertionStrategy::ClipboardPaste,
            inserted_text.chars().count(),
        )
    }
}

/// The restore waiting after a paste. Pastes in quick succession share one: the clipboard from
/// before the first is the one that comes back, after the last.
#[derive(Debug)]
struct PendingClipboardRestore {
    latest_restore_id: u64,
    original: Option<Snapshot>,
}

static NEXT_CLIPBOARD_RESTORE_ID: AtomicU64 = AtomicU64::new(1);
static PENDING_CLIPBOARD_RESTORE: Mutex<Option<PendingClipboardRestore>> = Mutex::new(None);

/// Puts `previous` back after [`CLIPBOARD_RESTORE_DELAY_MS`], if the clipboard still holds the
/// pasted text then (its change count is still `written`).
fn schedule_clipboard_restore(previous: Option<Snapshot>, written: i64) {
    let (restore_id, original) = remember_pending_clipboard_restore(previous);
    std::thread::spawn(move || {
        std::thread::sleep(std::time::Duration::from_millis(CLIPBOARD_RESTORE_DELAY_MS));
        restore_clipboard_if_safe(original, written, restore_id);
    });
}

fn remember_pending_clipboard_restore(previous: Option<Snapshot>) -> (u64, Option<Snapshot>) {
    let restore_id = NEXT_CLIPBOARD_RESTORE_ID.fetch_add(1, Ordering::SeqCst);
    let mut pending = PENDING_CLIPBOARD_RESTORE
        .lock()
        .unwrap_or_else(|e| e.into_inner());
    let original = match pending.take() {
        Some(batch) => batch.original,
        None => previous,
    };
    *pending = Some(PendingClipboardRestore {
        latest_restore_id: restore_id,
        original: original.clone(),
    });
    (restore_id, original)
}

/// Runs `restore` if `restore_id` is still the one waiting. The lock is held until it is done, so
/// a Copy pressed at that moment is written after it, never under it.
fn run_pending_clipboard_restore(restore_id: u64, restore: impl FnOnce()) {
    let mut pending = PENDING_CLIPBOARD_RESTORE
        .lock()
        .unwrap_or_else(|e| e.into_inner());
    if matches!(pending.as_ref(), Some(batch) if batch.latest_restore_id == restore_id) {
        restore();
        pending.take();
    }
}

/// Writes text the user asked to copy, and drops a restore still waiting after a paste: it would
/// put the older clipboard back over the copy.
fn write_to_keep(write: impl FnOnce() -> bool) -> bool {
    let mut pending = PENDING_CLIPBOARD_RESTORE
        .lock()
        .unwrap_or_else(|e| e.into_inner());
    let written = write();
    if written {
        pending.take();
    }
    written
}

fn restore_clipboard_if_safe(original: Option<Snapshot>, written: i64, restore_id: u64) {
    run_pending_clipboard_restore(restore_id, || {
        restore_owned_snapshot(
            original.as_ref(),
            written,
            pasteboard::change_count(),
            pasteboard::clipboard_sequence_number(),
            pasteboard::restore,
        );
    });
}

fn restore_owned_snapshot(
    original: Option<&Snapshot>,
    written: i64,
    current_change: Option<i64>,
    seq_now: Option<u32>,
    restore: impl FnOnce(&Snapshot) -> bool,
) {
    let still_ours = current_change == Some(written);
    if should_restore_clipboard(true, true, original.is_some(), still_ours) {
        if let Some(original) = original {
            let restore_started = std::time::Instant::now();
            let restored = restore(original);
            let restore_elapsed_ms = restore_started.elapsed().as_millis();
            tracing::info!(
                "Clipboard restore finished: delay_ms={}, restore_elapsed={}ms, written_seq={}, current_seq={:?}, restored={}",
                CLIPBOARD_RESTORE_DELAY_MS,
                restore_elapsed_ms,
                written,
                seq_now.map(i64::from).or(current_change),
                restored
            );
            if !restored {
                tracing::warn!("Failed to restore the previous clipboard");
            }
        }
    } else if !still_ours {
        tracing::info!(
            "Clipboard changed after paste (written_seq={}, current_seq={:?}); keeping new clipboard",
            written,
            seq_now.map(i64::from).or(current_change)
        );
    }
}

#[cfg(target_os = "macos")]
fn simulate_paste(_shortcut: PasteShortcut) -> Result<(), AppError> {
    // Munia's own ⌘V: it must not fire a shortcut on a bare Command key (plan
    // `own-keystrokes`).
    let _own = crate::hotkey::OwnKeystroke::begin();
    let status = std::process::Command::new("osascript")
        .args([
            "-e",
            r#"tell application "System Events" to keystroke "v" using command down"#,
        ])
        .status()
        .map_err(|e| AppError::Output(format!("osascript error: {}", e)))?;
    if !status.success() {
        return Err(AppError::Output(format!(
            "osascript paste failed with exit code: {:?}",
            status.code()
        )));
    }
    Ok(())
}

#[cfg(target_os = "windows")]
fn windows_paste_keys(shortcut: PasteShortcut) -> (&'static [u16], u16) {
    use windows_sys::Win32::UI::Input::KeyboardAndMouse::{VK_INSERT, VK_LCONTROL, VK_LSHIFT};

    match shortcut {
        PasteShortcut::CtrlV => (&[VK_LCONTROL], b'V' as u16),
        PasteShortcut::CtrlShiftV => (&[VK_LCONTROL, VK_LSHIFT], b'V' as u16),
        PasteShortcut::ShiftInsert => (&[VK_LSHIFT], VK_INSERT),
    }
}

#[cfg(target_os = "windows")]
fn simulate_paste(shortcut: PasteShortcut) -> Result<(), AppError> {
    // Wait until hotkeys' physical modifiers go up so the target app sees plain Ctrl+V / Shift+Insert.
    let guard_started = std::time::Instant::now();
    super::windows_modifier_guard::wait_for_modifier_release()?;
    let guard_elapsed_ms = guard_started.elapsed().as_millis();

    let (modifiers, key) = windows_paste_keys(shortcut);
    let expected_events = modifiers.len() * 2 + 2;
    let result = super::windows_sendinput::send_vk_chord(modifiers, key);
    match &result {
        Ok(sent) => tracing::info!(
            "Windows SendInput paste: shortcut={:?}, sent={}/{}, modifier_guard_elapsed={}ms",
            shortcut,
            sent,
            expected_events,
            guard_elapsed_ms
        ),
        Err(error) => tracing::warn!(
            "Windows SendInput paste failed: shortcut={:?}, expected_events={}, modifier_guard_elapsed={}ms, error={}",
            shortcut,
            expected_events,
            guard_elapsed_ms,
            error
        ),
    }
    // TODO(windows): Windows UIPI blocks `SendInput` into elevated (Admin) windows; surface a fallback toast ("text copied — paste manually") when `SendInput` hits a UIPI boundary.
    result
        .map(|_| ())
        .map_err(|error| AppError::Output(error.to_string()))
}

#[cfg(all(not(target_os = "macos"), not(target_os = "windows")))]
fn paste_keys(shortcut: PasteShortcut) -> (Vec<enigo::Key>, enigo::Key) {
    use enigo::Key;
    match shortcut {
        PasteShortcut::CtrlV => (vec![Key::Control], Key::Unicode('v')),
        PasteShortcut::CtrlShiftV => (vec![Key::Control, Key::Shift], Key::Unicode('v')),
        PasteShortcut::ShiftInsert => (vec![Key::Shift], Key::Insert),
    }
}

#[cfg(all(not(target_os = "macos"), not(target_os = "windows")))]
fn simulate_paste(shortcut: PasteShortcut) -> Result<(), AppError> {
    super::windows_modifier_guard::wait_for_modifier_release()?;

    use enigo::{Direction, Enigo, Keyboard, Settings};
    let (modifiers, primary) = paste_keys(shortcut);
    let mut enigo = Enigo::new(&Settings::default())
        .map_err(|e| AppError::Output(format!("Failed to create Enigo: {:?}", e)))?;

    let mut pressed = 0usize;
    let mut first_error: Option<String> = None;

    for modifier in &modifiers {
        if let Err(error) = enigo.key(*modifier, Direction::Press) {
            first_error = Some(format!("Key press error: {:?}", error));
            break;
        }
        pressed += 1;
    }

    if first_error.is_none() {
        if let Err(error) = enigo.key(primary, Direction::Click) {
            first_error = Some(format!("Key click error: {:?}", error));
        }
    }

    for modifier in modifiers[..pressed].iter().rev() {
        if let Err(error) = enigo.key(*modifier, Direction::Release) {
            if first_error.is_none() {
                first_error = Some(format!("Key release error: {:?}", error));
            }
        }
    }

    match first_error {
        Some(error) => Err(AppError::Output(error)),
        None => Ok(()),
    }
}

fn finish_paste(
    text: &str,
    options: ClipboardOutputOptions,
    paste: Result<(), AppError>,
    keep_text: impl FnOnce(),
    schedule_restore: impl FnOnce(),
) -> InsertResult {
    if let Err(error) = paste {
        if !options.copy_on_failure {
            tracing::warn!("Clipboard paste failed; giving the old clipboard back: {error}");
            schedule_restore();
            return InsertResult::held_for_copy(
                InsertionStrategy::ClipboardPaste,
                text.chars().count(),
            );
        }
        tracing::warn!("Clipboard paste failed; leaving output text on clipboard: {error}");
        keep_text();
        return clipboard_insert_result(false, text);
    }
    if options.restore_after_paste {
        schedule_restore();
    }
    clipboard_insert_result(true, text)
}

#[async_trait]
impl TextOutput for ClipboardOutput {
    async fn type_text(&self, text: &str) -> Result<InsertResult, AppError> {
        let text = text.to_string();
        let options = self.options;
        tokio::task::spawn_blocking(move || -> Result<InsertResult, AppError> {
            if !options.auto_paste {
                // The user asked for the text (Copy): a normal copy that stays.
                write_to_keep(|| pasteboard::write_text(&text))
                    .then_some(())
                    .ok_or_else(|| AppError::Output("Failed to set clipboard".to_string()))?;
                return Ok(InsertResult::copied_fallback(
                    InsertionStrategy::ClipboardCopyOnly,
                    text.chars().count(),
                ));
            }

            // Plan `clipboard-safety`: keep everything that was there (images, files, formatted
            // text), and mark the pasted text as transient so clipboard managers skip it. With
            // restoring off the text is meant to stay, so it is a normal copy.
            let previous = (options.restore_after_paste || !options.copy_on_failure)
                .then(pasteboard::snapshot)
                .flatten();
            let seq_before = pasteboard::clipboard_sequence_number();
            let write_started = std::time::Instant::now();
            let written = if options.restore_after_paste {
                pasteboard::write_transient_text(&text)
            } else {
                pasteboard::write_text(&text)
                    .then(pasteboard::change_count)
                    .flatten()
            }
            .ok_or_else(|| AppError::Output("Failed to set clipboard".to_string()))?;
            let write_elapsed_ms = write_started.elapsed().as_millis();
            let seq_after = pasteboard::clipboard_sequence_number();
            tracing::info!(
                "Clipboard write ok: chars={}, write_elapsed={}ms, seq_before={:?}, seq_after={:?}, written_change={}, settle_ms={}, restore_delay_ms={}, restore_after_paste={}",
                text.chars().count(),
                write_elapsed_ms,
                seq_before,
                seq_after,
                written,
                CLIPBOARD_SETTLE_MS,
                CLIPBOARD_RESTORE_DELAY_MS,
                options.restore_after_paste
            );

            std::thread::sleep(std::time::Duration::from_millis(CLIPBOARD_SETTLE_MS));

            #[cfg(target_os = "linux")]
            if !should_auto_paste_after_clipboard(&crate::platform::current_session_type()) {
                return Ok(InsertResult::copied_fallback(
                    InsertionStrategy::ClipboardCopyOnly,
                    text.chars().count(),
                ));
            }

            Ok(finish_paste(&text, options,
                simulate_paste(options.paste_shortcut),
                || {pasteboard::write_text(&text);},
                || schedule_clipboard_restore(previous, written),
            ))
        })
        .await
        .map_err(|e| AppError::Output(format!("Spawn blocking error: {}", e)))?
    }

    fn mode(&self) -> OutputMode {
        OutputMode::Clipboard
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[cfg(target_os = "macos")]
    #[test]
    fn a_completed_paste_restores_only_on_request_and_a_denied_paste_keeps_the_text() {
        use std::cell::Cell;
        for restore in [true, false] {
            for permitted in [true, false] {
                let kept = Cell::new(false);
                let scheduled = Cell::new(false);
                let paste = if permitted {
                    Ok(())
                } else {
                    Err(AppError::Output("denied".into()))
                };
                let result = finish_paste(
                    "樹🌲",
                    ClipboardOutputOptions {
                        restore_after_paste: restore,
                        ..ClipboardOutputOptions::default()
                    },
                    paste,
                    || kept.set(true),
                    || scheduled.set(true),
                );
                assert_eq!(kept.get(), !permitted);
                assert_eq!(scheduled.get(), permitted && restore);
                if permitted {
                    assert_eq!(
                        (result.status, result.chars_inserted),
                        (InsertStatus::Inserted, 2)
                    );
                } else {
                    assert_eq!(
                        (result.status, result.chars_copied),
                        (InsertStatus::CopiedFallback, 2)
                    );
                }
            }
        }
    }

    #[test]
    fn a_denied_paste_gives_the_old_clipboard_back_when_the_caller_offers_copy() {
        for restore_after_paste in [true, false] {
            let mut restored = false;
            let result = finish_paste(
                "樹🌲",
                ClipboardOutputOptions {
                    restore_after_paste,
                    copy_on_failure: false,
                    ..ClipboardOutputOptions::default()
                },
                Err(AppError::Output("denied".into())),
                || panic!("the text must not stay on the clipboard"),
                || restored = true,
            );
            assert!(restored);
            assert_eq!(result.status, InsertStatus::HeldForCopy);
            assert_eq!(result.chars_inserted, 0);
        }
    }

    #[test]
    fn wayland_clipboard_output_is_copy_only() {
        assert!(!should_auto_paste_after_clipboard("wayland"));
        assert!(!should_auto_paste_after_clipboard("WAYLAND"));
    }

    #[test]
    fn x11_clipboard_output_keeps_auto_paste() {
        assert!(should_auto_paste_after_clipboard("x11"));
        assert!(should_auto_paste_after_clipboard("unknown"));
    }

    #[test]
    fn the_clipboard_comes_back_only_after_a_successful_paste_it_still_holds() {
        assert!(should_restore_clipboard(true, true, true, true));
        assert!(
            !should_restore_clipboard(true, false, true, true),
            "paste failed"
        );
        assert!(
            !should_restore_clipboard(true, true, true, false),
            "something was copied since"
        );
        assert!(
            !should_restore_clipboard(false, true, true, true),
            "restoring is off"
        );
        assert!(
            !should_restore_clipboard(true, true, false, true),
            "nothing to restore"
        );
    }

    /// The waiting restore is one static, so tests that use it take turns.
    static RESTORE_TESTS: Mutex<()> = Mutex::new(());

    #[test]
    fn a_copy_the_user_asked_for_outlives_the_restore_after_a_paste() {
        let _turn = RESTORE_TESTS.lock().unwrap_or_else(|e| e.into_inner());
        let paste = || remember_pending_clipboard_restore(Some(pasteboard::text_snapshot("old"))).0;

        let copied_first = paste();
        assert!(write_to_keep(|| true));
        run_pending_clipboard_restore(copied_first, || panic!("the copy would be lost"));

        // A copy that could not be written leaves the old clipboard to come back.
        let copy_failed = paste();
        assert!(!write_to_keep(|| false));
        let mut restored = false;
        run_pending_clipboard_restore(copy_failed, || restored = true);
        assert!(restored);
    }

    #[test]
    fn quick_pastes_restore_the_clipboard_from_before_the_first() {
        let _turn = RESTORE_TESTS.lock().unwrap_or_else(|e| e.into_inner());
        let before = pasteboard::text_snapshot("what the user copied");
        let (first_id, first) = remember_pending_clipboard_restore(Some(before.clone()));
        assert_eq!(first.as_ref(), Some(&before));
        // A second paste before the restore: its "previous" is Munia's own first text.
        let (second_id, second) =
            remember_pending_clipboard_restore(Some(pasteboard::text_snapshot("first dictation")));
        assert_eq!(second.as_ref(), Some(&before));
        run_pending_clipboard_restore(first_id, || panic!("only the last paste restores"));
        let mut restored = 0;
        run_pending_clipboard_restore(second_id, || restored += 1);
        run_pending_clipboard_restore(second_id, || restored += 1);
        assert_eq!(restored, 1);
    }

    #[test]
    fn paste_shortcut_defaults_unknown_values_to_ctrl_v() {
        assert_eq!(PasteShortcut::from_config_value(""), PasteShortcut::CtrlV);
        assert_eq!(
            PasteShortcut::from_config_value("something-else"),
            PasteShortcut::CtrlV
        );
    }

    #[test]
    fn paste_shortcut_parses_terminal_friendly_shortcuts() {
        assert_eq!(
            PasteShortcut::from_config_value("ctrlShiftV"),
            PasteShortcut::CtrlShiftV
        );
        assert_eq!(
            PasteShortcut::from_config_value("shiftInsert"),
            PasteShortcut::ShiftInsert
        );
    }

    #[test]
    fn clipboard_settle_ms_uses_wider_window_on_windows() {
        assert_eq!(clipboard_settle_ms(true), 40);
        assert_eq!(clipboard_settle_ms(false), 20);
        const { assert!(CLIPBOARD_RESTORE_DELAY_MS >= 400) };
    }

    #[test]
    fn clipboard_result_marks_paste_failure_as_copied_fallback() {
        let result = clipboard_insert_result(false, "typed text");

        assert_eq!(result.status, InsertStatus::CopiedFallback);
        assert_eq!(result.strategy_used, InsertionStrategy::ClipboardPaste);
        assert_eq!(result.chars_inserted, 0);
        assert_eq!(result.chars_copied, 10);
    }
}

#[cfg(all(test, target_os = "windows"))]
mod windows_clipboard_tests;
