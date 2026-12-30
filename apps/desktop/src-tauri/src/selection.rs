//! Reading the user's highlight for Ask, Translate and Dictate.
//!
//! Plan `clipboard-safety`: Accessibility first. Most apps report the focused element's selected
//! text (`AXSelectedText`), or that nothing is selected, and the clipboard is not involved at
//! all. Only an app that does not tell gets a ⌘C. Then the clipboard is copied as a whole first,
//! its change count tells whether the app copied anything, and everything that was there is put
//! back. After timeout, a clipboard sequence change cannot distinguish a late copy from a
//! subsequent clipboard write.

#[cfg(all(not(target_os = "macos"), not(target_os = "windows")))]
use enigo::{Direction, Enigo, Key, Keyboard, Settings as EnigoSettings};

use crate::output::focus::{self, SelectedText};
use crate::output::pasteboard;

/// How long to wait for the app to put the selection on the clipboard after ⌘C. Browsers can
/// take well over 100 ms, so the clipboard is polled instead of read once.
const CLIPBOARD_COPY_TIMEOUT_MS: u64 = 500;
const CLIPBOARD_POLL_MS: u64 = 25;
/// How long to wait for the shortcut's own modifier keys (Control, Shift, ...) to be released,
/// so the app sees a plain ⌘C and not, say, ⌃⌘C.
#[cfg(target_os = "macos")]
const MODIFIER_RELEASE_TIMEOUT_MS: u64 = 400;

/// Polls `read` (the clipboard's change count) every `poll` until it differs from `before` (the
/// app copied) or `timeout` passes. True when it changed.
fn wait_for_clipboard_change(
    mut read: impl FnMut() -> Option<i64>,
    before: i64,
    timeout: std::time::Duration,
    poll: std::time::Duration,
) -> bool {
    let deadline = std::time::Instant::now() + timeout;
    loop {
        if read().is_some_and(|count| count != before) {
            return true;
        }
        if std::time::Instant::now() >= deadline {
            return false;
        }
        std::thread::sleep(poll);
    }
}

/// Whether osascript's error output says macOS refused the Apple Event to System Events
/// (Automation permission, error -1743) or the keystroke (Accessibility, error 1002).
#[cfg(any(target_os = "macos", test))]
fn is_permission_error(stderr: &str) -> bool {
    stderr.contains("-1743") || stderr.contains("1002") || stderr.contains("not allowed")
}

#[cfg(target_os = "macos")]
mod modifiers {
    // CGEventSourceFlagsState reads the modifier keys held right now (no permission needed).
    #[link(name = "CoreGraphics", kind = "framework")]
    extern "C" {
        fn CGEventSourceFlagsState(state_id: i32) -> u64;
    }
    /// kCGEventSourceStateHIDSystemState: the hardware state.
    const HID_SYSTEM_STATE: i32 = 1;
    /// Shift, Control, Option and Command. Fn is left out: in hold mode it stays down for the
    /// whole recording and does not change ⌘C.
    const MASK: u64 = 0x0002_0000 | 0x0004_0000 | 0x0008_0000 | 0x0010_0000;

    pub fn any_held() -> bool {
        // SAFETY: a plain query with a valid state id.
        unsafe { CGEventSourceFlagsState(HID_SYSTEM_STATE) & MASK != 0 }
    }
}

#[cfg(target_os = "macos")]
fn wait_for_modifier_release() {
    let deadline =
        std::time::Instant::now() + std::time::Duration::from_millis(MODIFIER_RELEASE_TIMEOUT_MS);
    while modifiers::any_held() {
        if std::time::Instant::now() >= deadline {
            tracing::debug!("Selected text: modifier keys still held; copying anyway");
            return;
        }
        std::thread::sleep(std::time::Duration::from_millis(CLIPBOARD_POLL_MS));
    }
}

#[cfg(target_os = "windows")]
fn wait_for_modifier_release() {
    if let Err(error) = crate::output::windows_modifier_guard::wait_for_modifier_release() {
        tracing::debug!("Windows modifier release wait ended before selection copy: {error}");
    }
}

#[cfg(all(not(target_os = "macos"), not(target_os = "windows")))]
fn wait_for_modifier_release() {}

#[cfg(target_os = "macos")]
fn copy_selected_text_to_clipboard() -> bool {
    // The same System Events route as the paste (⌘V) in `output/clipboard.rs`, so it needs no
    // permission the paste does not already need: Accessibility, and Automation of System
    // Events (asked once, on first use). Marked as Munia's own, so its ⌘ cannot fire a
    // shortcut on a bare Command key (plan `own-keystrokes`).
    let _own = crate::hotkey::OwnKeystroke::begin();
    match std::process::Command::new("/usr/bin/osascript")
        .args([
            "-e",
            r#"tell application "System Events" to keystroke "c" using command down"#,
        ])
        .output()
    {
        Ok(output) if output.status.success() => true,
        Ok(output) => {
            let stderr = String::from_utf8_lossy(&output.stderr);
            if is_permission_error(&stderr) {
                tracing::warn!(
                    "Selected text: macOS refused the copy keystroke. Allow Munia in System \
                     Settings → Privacy & Security → Accessibility and → Automation → System Events"
                );
            } else {
                tracing::warn!(
                    "macOS selected-text copy failed with exit code: {:?}",
                    output.status.code()
                );
            }
            false
        }
        Err(e) => {
            tracing::warn!("Failed to run osascript for selected-text copy: {}", e);
            false
        }
    }
}

#[cfg(target_os = "windows")]
fn copy_selected_text_to_clipboard() -> bool {
    use windows_sys::Win32::UI::Input::KeyboardAndMouse::VK_LCONTROL;

    // TODO(windows): read selection directly via UI Automation `IUIAutomationTextPattern::GetSelection` before falling back to Ctrl+C `SendInput`.
    match crate::output::windows_sendinput::send_vk_chord(&[VK_LCONTROL], b'C' as u16) {
        Ok(_) => true,
        Err(error) => {
            tracing::warn!("Windows selected-text copy via SendInput failed: {error}");
            false
        }
    }
}

#[cfg(all(not(target_os = "macos"), not(target_os = "windows")))]
fn copy_selected_text_to_clipboard() -> bool {
    let Ok(mut enigo) = Enigo::new(&EnigoSettings::default()) else {
        return false;
    };

    let pressed = enigo.key(Key::Control, Direction::Press).is_ok();
    if pressed {
        let _ = enigo.key(Key::Unicode('c'), Direction::Click);
        let _ = enigo.key(Key::Control, Direction::Release);
    }
    pressed
}

/// The user's highlight, or `None` when nothing is selected or it cannot be read.
pub fn capture_selected_text() -> Option<String> {
    wait_for_modifier_release();
    let started = std::time::Instant::now();
    match focus::focused_selected_text() {
        SelectedText::Text(text) => {
            tracing::info!(
                "Selected text: {} chars through Accessibility in {} ms",
                text.chars().count(),
                started.elapsed().as_millis()
            );
            return (!text.trim().is_empty()).then_some(text);
        }
        SelectedText::Nothing => {
            tracing::info!(
                "Selected text: none (Accessibility) in {} ms",
                started.elapsed().as_millis()
            );
            return None;
        }
        SelectedText::Unknown => {}
    }
    capture_with_copy(started)
}

/// Whether the front app still has `source` highlighted. Accessibility and ⌘C can disagree about
/// the same highlight, and an app may only start to answer Accessibility after `source` was read
/// through ⌘C, so ⌘C decides unless Accessibility already agrees.
pub fn still_selected(source: &str) -> bool {
    wait_for_modifier_release();
    let started = std::time::Instant::now();
    if let SelectedText::Text(now) = focus::focused_selected_text() {
        if same_text(&now, source) {
            return true;
        }
    }
    capture_with_copy(started).is_some_and(|now| same_text(&now, source))
}

/// How long an app gets to replace the highlight after Munia typed or pasted over it.
const REPLACE_TIMEOUT_MS: u64 = 1_000;

/// Whether typing over `source` took. An app that still reports the same highlight a second later
/// ignored the keys: a read-only page or field. An app that does not tell is believed.
pub fn was_replaced(source: &str) -> bool {
    highlight_left(
        focus::focused_selected_text,
        source,
        std::time::Duration::from_millis(REPLACE_TIMEOUT_MS),
        std::time::Duration::from_millis(CLIPBOARD_POLL_MS),
    )
}

fn highlight_left(
    mut read: impl FnMut() -> SelectedText,
    source: &str,
    timeout: std::time::Duration,
    poll: std::time::Duration,
) -> bool {
    let deadline = std::time::Instant::now() + timeout;
    while matches!(read(), SelectedText::Text(now) if same_text(&now, source)) {
        if std::time::Instant::now() >= deadline {
            return false;
        }
        std::thread::sleep(poll);
    }
    true
}

/// Equal apart from spacing, line breaks and the invisible characters that stand for embedded
/// objects, which differ between ways of reading one highlight.
pub fn same_text(first: &str, second: &str) -> bool {
    let visible = |text: &str| -> String {
        text.chars()
            .filter(|c| !c.is_whitespace() && !matches!(c, '\u{fffc}' | '\u{200b}' | '\u{feff}'))
            .collect()
    };
    let first = visible(first);
    !first.is_empty() && first == visible(second)
}

/// ⌘C for an app that does not report its selection through Accessibility.
fn capture_with_copy(started: std::time::Instant) -> Option<String> {
    let before = pasteboard::change_count()?;
    let saved = pasteboard::snapshot();
    if !copy_selected_text_to_clipboard() {
        tracing::debug!("Selected text copy shortcut could not be sent");
        return None;
    }
    let copied = wait_for_clipboard_change(
        pasteboard::change_count,
        before,
        std::time::Duration::from_millis(CLIPBOARD_COPY_TIMEOUT_MS),
        std::time::Duration::from_millis(CLIPBOARD_POLL_MS),
    );
    if !copied {
        // Nothing was copied, so the clipboard is untouched.
        tracing::info!(
            "Selected text: none (⌘C copied nothing in {} ms)",
            started.elapsed().as_millis()
        );
        return None;
    }
    let selected = pasteboard::read_text();
    let restored = saved.as_ref().is_some_and(pasteboard::restore);
    tracing::info!(
        "Selected text: {} chars through ⌘C in {} ms, clipboard {}",
        selected
            .as_deref()
            .map(|text| text.chars().count())
            .unwrap_or(0),
        started.elapsed().as_millis(),
        if restored { "restored" } else { "not restored" }
    );
    selected.filter(|text| !text.trim().is_empty())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn the_change_count_is_polled_until_the_app_copies() {
        let mut reads = vec![7, 7, 8].into_iter();
        assert!(wait_for_clipboard_change(
            || reads.next(),
            7,
            std::time::Duration::from_secs(1),
            std::time::Duration::from_millis(1),
        ));
    }

    #[test]
    fn polling_gives_up_when_nothing_was_copied() {
        assert!(!wait_for_clipboard_change(
            || Some(7),
            7,
            std::time::Duration::from_millis(20),
            std::time::Duration::from_millis(5),
        ));
        // An unreadable count is not a change.
        assert!(!wait_for_clipboard_change(
            || None,
            7,
            std::time::Duration::from_millis(20),
            std::time::Duration::from_millis(5),
        ));
    }

    #[test]
    fn one_highlight_read_two_ways_is_the_same_text() {
        assert!(same_text(
            "Hello\nthere\u{a0}Sam",
            "Hello\r\n\r\nthere Sam "
        ));
        assert!(same_text("聽日\u{fffc}開會", "聽日 開會"));
        assert!(!same_text("Hello there", "Hello here"));
        assert!(!same_text("Hello", "hello"));
        assert!(!same_text(" ", "\n"));
    }

    #[test]
    fn a_highlight_that_stays_was_not_replaced() {
        let poll = std::time::Duration::from_millis(1);
        let stays = || SelectedText::Text("Hello there".to_string());
        assert!(!highlight_left(
            stays,
            "Hello there",
            std::time::Duration::from_millis(10),
            poll
        ));

        // The app needs a moment, then reports the caret after the new text.
        let mut reads = vec![stays(), stays(), SelectedText::Nothing].into_iter();
        assert!(highlight_left(
            || reads.next().unwrap(),
            "Hello there",
            std::time::Duration::from_secs(5),
            poll
        ));
        for now in [
            SelectedText::Unknown,
            SelectedText::Text("Bonjour".to_string()),
        ] {
            assert!(highlight_left(
                || now.clone(),
                "Hello there",
                std::time::Duration::ZERO,
                poll
            ));
        }
    }

    #[test]
    fn permission_refusals_are_recognised() {
        assert!(is_permission_error(
            "execution error: Not authorized to send Apple events to System Events. (-1743)"
        ));
        assert!(is_permission_error(
            "System Events got an error: osascript is not allowed to send keystrokes. (1002)"
        ));
        assert!(!is_permission_error("syntax error"));
    }
}
