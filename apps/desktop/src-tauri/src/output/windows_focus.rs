//! Windows foreground-window tracking and focus restoration around recording/paste.
//!
//! Showing the capsule overlay or racing with background UI transitions can move Win32
//! `GetForegroundWindow()` away from the text field the user was focused on when dictation
//! started. This module records the non-overlay foreground window before `Preparing` updates
//! the UI and restores it before text output if the foreground is missing or is one of our
//! overlays. An ordinary foreground window remains the paste target.

use std::sync::Mutex;

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ForegroundWindowInfo {
    pub hwnd: isize,
    pub pid: u32,
    pub thread_id: u32,
}

static LAST_NON_OVERLAY_FOREGROUND: Mutex<Option<ForegroundWindowInfo>> = Mutex::new(None);
#[cfg(target_os = "windows")]
static ACTIVE_RECORDING_TARGET: Mutex<Option<ForegroundWindowInfo>> = Mutex::new(None);

#[cfg(target_os = "windows")]
static RECORDING_FOCUS: Mutex<Option<FocusedControl>> = Mutex::new(None);

#[cfg(target_os = "windows")]
#[derive(Clone, Copy, PartialEq, Eq)]
struct FocusedControl {
    hwnd: isize,
    edit_range: Option<usize>,
}

#[cfg(target_os = "windows")]
fn focused_control(thread: u32) -> Option<FocusedControl> {
    use windows_sys::Win32::UI::WindowsAndMessaging::{GetGUIThreadInfo, GUITHREADINFO};
    let mut info: GUITHREADINFO = unsafe { std::mem::zeroed() };
    info.cbSize = std::mem::size_of_val(&info) as u32;
    if unsafe { GetGUIThreadInfo(thread, &mut info) } == 0 || info.hwndFocus.is_null() {
        return None;
    }
    Some(FocusedControl {
        hwnd: info.hwndFocus as isize,
        edit_range: edit_selection_range(info.hwndFocus),
    })
}

#[cfg(target_os = "windows")]
pub(super) fn focused_edit_has_caret() -> bool {
    focused_control(0)
        .and_then(|control| control.edit_range)
        .is_some_and(edit_range_is_caret)
}

#[cfg(target_os = "windows")]
fn edit_range_is_caret(range: usize) -> bool {
    let range = range as u32;
    (range >> 16) == (range & 0xffff)
}

#[cfg(target_os = "windows")]
fn edit_selection_range(hwnd: windows_sys::Win32::Foundation::HWND) -> Option<usize> {
    use windows_sys::Win32::UI::Controls::EM_GETSEL;
    use windows_sys::Win32::UI::WindowsAndMessaging::{
        RealGetWindowClassW, SendMessageTimeoutW, SMTO_ABORTIFHUNG, SMTO_ERRORONEXIT,
    };
    let mut class = [0u16; 64];
    // SAFETY: the buffer is writable and the API validates the handle.
    let count = unsafe { RealGetWindowClassW(hwnd, class.as_mut_ptr(), class.len() as u32) };
    let class = String::from_utf16_lossy(&class[..count as usize]).to_ascii_lowercase();
    // Windows Forms prefixes superclass names (e.g. WindowsForms10.EDIT.app.*).
    let edit_class = class
        .split('.')
        .any(|part| part == "edit" || part.starts_with("richedit"));
    if !edit_class {
        return None;
    }

    // The packed result covers positions up to 64K. Neither argument is a cross-process pointer.
    let mut range = 0;
    // SAFETY: the message accepts zero for both input parameters and the result slot is writable.
    let ok = unsafe {
        SendMessageTimeoutW(
            hwnd,
            EM_GETSEL,
            0,
            0,
            SMTO_ABORTIFHUNG | SMTO_ERRORONEXIT,
            100,
            &mut range,
        )
    };
    (ok != 0 && range as u32 != u32::MAX).then_some(range)
}

/// Pure decision helper for unit testing: returns `true` when we have a valid recorded
/// target window and the foreground is missing or belongs to one of our overlays.
#[cfg(any(target_os = "windows", test))]
fn should_attempt_focus_restore(
    recorded: Option<&ForegroundWindowInfo>,
    current: Option<&ForegroundWindowInfo>,
    current_is_overlay: bool,
) -> bool {
    let Some(target) = recorded else {
        return false;
    };
    target.hwnd != 0 && current.is_none_or(|fg| current_is_overlay && fg.hwnd != target.hwnd)
}

/// A window as the log names it: its handle and process id. The program's name is left out on
/// purpose: the log is a file users send with a bug report, and it must not record which apps
/// they dictate into (the macOS log does not name the app either).
pub fn format_foreground_summary(info: Option<&ForegroundWindowInfo>) -> String {
    match info {
        Some(fg) => format!("hwnd=0x{:x}, pid={}", fg.hwnd as usize, fg.pid),
        None => "hwnd=0x0, pid=0".to_string(),
    }
}

pub fn last_non_overlay_hwnd() -> Option<isize> {
    LAST_NON_OVERLAY_FOREGROUND
        .lock()
        .unwrap_or_else(|e| e.into_inner())
        .as_ref()
        .map(|info| info.hwnd)
}

#[cfg(target_os = "windows")]
pub fn remember_non_overlay_hwnd(hwnd: isize) {
    if hwnd == 0 || crate::overlay_window::is_own_overlay_hwnd(hwnd) {
        return;
    }
    if let Some(info) = unsafe { win::inspect_hwnd(hwnd as _) } {
        *LAST_NON_OVERLAY_FOREGROUND
            .lock()
            .unwrap_or_else(|e| e.into_inner()) = Some(info);
    }
}

#[cfg(not(target_os = "windows"))]
pub fn remember_non_overlay_hwnd(_hwnd: isize) {}

/// Captures the target window at recording start BEFORE showing `Preparing` capsule UI.
#[cfg(target_os = "windows")]
pub fn capture_recording_start_foreground() -> Option<ForegroundWindowInfo> {
    let fg = unsafe { win::find_non_overlay_foreground() }.or_else(|| {
        LAST_NON_OVERLAY_FOREGROUND
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .clone()
            .filter(|info| unsafe { win::matches_window(info) })
    });
    if let Some(info) = &fg {
        *LAST_NON_OVERLAY_FOREGROUND
            .lock()
            .unwrap_or_else(|e| e.into_inner()) = Some(info.clone());
    }
    *RECORDING_FOCUS.lock().unwrap_or_else(|e| e.into_inner()) =
        fg.as_ref().and_then(|fg| focused_control(fg.thread_id));
    *ACTIVE_RECORDING_TARGET
        .lock()
        .unwrap_or_else(|e| e.into_inner()) = fg.clone();
    tracing::info!(
        "Windows foreground at recording start: {}",
        format_foreground_summary(fg.as_ref())
    );
    fg
}

#[cfg(not(target_os = "windows"))]
pub fn capture_recording_start_foreground() -> Option<ForegroundWindowInfo> {
    None
}

#[cfg(target_os = "windows")]
pub fn recording_window_matches() -> bool {
    let target = ACTIVE_RECORDING_TARGET
        .lock()
        .unwrap_or_else(|e| e.into_inner());
    target.as_ref().is_some_and(|target| {
        unsafe { win::current_foreground_info() }.as_ref() == Some(target)
            && RECORDING_FOCUS
                .lock()
                .unwrap_or_else(|e| e.into_inner())
                .is_none_or(|focus| focused_control(target.thread_id) == Some(focus))
    })
}

/// Logs the current foreground window right before output/paste, and restores focus back
/// to the recording-start target when a Munia overlay gained focus or foreground is missing.
#[cfg(target_os = "windows")]
pub fn ensure_recording_target_foreground_before_paste() -> Option<ForegroundWindowInfo> {
    let recorded = ACTIVE_RECORDING_TARGET
        .lock()
        .unwrap_or_else(|e| e.into_inner())
        .clone();
    let current = unsafe { win::current_foreground_info() };
    tracing::info!(
        "Windows foreground before paste: current=({}) recorded=({})",
        format_foreground_summary(current.as_ref()),
        format_foreground_summary(recorded.as_ref())
    );

    let current_is_overlay = current
        .as_ref()
        .is_some_and(|fg| crate::overlay_window::is_own_overlay_hwnd(fg.hwnd));
    if !should_attempt_focus_restore(recorded.as_ref(), current.as_ref(), current_is_overlay) {
        return current;
    }

    let Some(target) = recorded else {
        return current;
    };
    if !unsafe { win::matches_window(&target) } {
        tracing::info!(
            "Windows focus restore skipped: recorded target hwnd=0x{:x} no longer belongs to the recording target",
            target.hwnd as usize
        );
        return current;
    }

    let restored = unsafe { win::restore_foreground_hwnd(&target) };
    std::thread::sleep(std::time::Duration::from_millis(30));
    let final_fg = unsafe { win::current_foreground_info() };
    tracing::info!(
        "Windows focus restore result: target=({}) restored={} final=({})",
        format_foreground_summary(Some(&target)),
        restored,
        format_foreground_summary(final_fg.as_ref())
    );
    final_fg
}

#[cfg(not(target_os = "windows"))]
pub fn ensure_recording_target_foreground_before_paste() -> Option<ForegroundWindowInfo> {
    None
}

#[cfg(target_os = "windows")]
mod win {
    use super::ForegroundWindowInfo;
    use std::ptr;
    use windows_sys::Win32::Foundation::HWND;
    use windows_sys::Win32::System::Threading::{AttachThreadInput, GetCurrentThreadId};
    use windows_sys::Win32::UI::WindowsAndMessaging::{
        BringWindowToTop, GetForegroundWindow, GetWindow, GetWindowThreadProcessId, IsWindow,
        IsWindowVisible, SetForegroundWindow, GW_HWNDNEXT,
    };

    pub(super) unsafe fn matches_window(info: &ForegroundWindowInfo) -> bool {
        inspect_hwnd(info.hwnd as HWND).as_ref() == Some(info)
    }

    pub(super) unsafe fn current_foreground_info() -> Option<ForegroundWindowInfo> {
        let hwnd = GetForegroundWindow();
        inspect_hwnd(hwnd)
    }

    pub(super) unsafe fn find_non_overlay_foreground() -> Option<ForegroundWindowInfo> {
        let fg = GetForegroundWindow();
        if !fg.is_null() && !crate::overlay_window::is_own_overlay_hwnd(fg as isize) {
            return inspect_hwnd(fg);
        }
        // If one of our own overlays somehow holds foreground, walk behind it in Z-order.
        let mut candidate = fg;
        for _ in 0..64 {
            candidate = if candidate.is_null() {
                break;
            } else {
                GetWindow(candidate, GW_HWNDNEXT)
            };
            if candidate.is_null() {
                break;
            }
            if IsWindowVisible(candidate) == 0 {
                continue;
            }
            if crate::overlay_window::is_own_overlay_hwnd(candidate as isize) {
                continue;
            }
            if let Some(info) = inspect_hwnd(candidate) {
                return Some(info);
            }
        }
        None
    }

    pub(super) unsafe fn inspect_hwnd(hwnd: HWND) -> Option<ForegroundWindowInfo> {
        if hwnd.is_null() || IsWindow(hwnd) == 0 {
            return None;
        }
        let mut pid = 0u32;
        let thread_id = GetWindowThreadProcessId(hwnd, &mut pid);
        if thread_id == 0 {
            return None;
        }
        Some(ForegroundWindowInfo {
            hwnd: hwnd as isize,
            pid,
            thread_id,
        })
    }

    pub(super) unsafe fn restore_foreground_hwnd(target: &ForegroundWindowInfo) -> bool {
        let target_hwnd = target.hwnd as HWND;
        if !matches_window(target) {
            return false;
        }
        if SetForegroundWindow(target_hwnd) != 0 && GetForegroundWindow() == target_hwnd {
            return true;
        }

        // Windows blocks `SetForegroundWindow` from background threads unless input queues
        // are temporarily attached to the current foreground / target threads.
        let cur_tid = GetCurrentThreadId();
        let fg_hwnd = GetForegroundWindow();
        let fg_tid = if !fg_hwnd.is_null() {
            GetWindowThreadProcessId(fg_hwnd, ptr::null_mut())
        } else {
            0
        };
        let target_tid = target.thread_id;

        let attached_cur = if target_tid != 0 && cur_tid != target_tid {
            AttachThreadInput(cur_tid, target_tid, 1) != 0
        } else {
            false
        };
        let attached_fg = if fg_tid != 0 && fg_tid != target_tid && fg_tid != cur_tid {
            AttachThreadInput(fg_tid, target_tid, 1) != 0
        } else {
            false
        };

        let ok_fg = SetForegroundWindow(target_hwnd) != 0;
        let _ = BringWindowToTop(target_hwnd);

        if attached_fg {
            let _ = AttachThreadInput(fg_tid, target_tid, 0);
        }
        if attached_cur {
            let _ = AttachThreadInput(cur_tid, target_tid, 0);
        }

        ok_fg || GetForegroundWindow() == target_hwnd
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn info(hwnd: isize) -> ForegroundWindowInfo {
        ForegroundWindowInfo {
            hwnd,
            pid: 42,
            thread_id: 100,
        }
    }

    #[cfg(target_os = "windows")]
    #[test]
    fn native_edit_distinguishes_a_caret_from_a_highlight() {
        use std::ptr::null_mut;
        use windows_sys::w;
        use windows_sys::Win32::UI::Controls::EM_SETSEL;
        use windows_sys::Win32::UI::WindowsAndMessaging::{
            CreateWindowExW, DestroyWindow, SendMessageW,
        };

        // SAFETY: this creates a private, hidden system control with no activation or input.
        let hwnd = unsafe {
            CreateWindowExW(
                0,
                w!("EDIT"),
                w!("Café"),
                0,
                0,
                0,
                100,
                24,
                null_mut(),
                null_mut(),
                null_mut(),
                null_mut(),
            )
        };
        assert!(!hwnd.is_null());

        // SAFETY: these system messages apply only to our hidden control on this thread.
        let (caret, highlight) = unsafe {
            SendMessageW(hwnd, EM_SETSEL, 2, 2);
            let caret = edit_selection_range(hwnd);
            SendMessageW(hwnd, EM_SETSEL, 0, 4);
            let highlight = edit_selection_range(hwnd);
            DestroyWindow(hwnd);
            (caret, highlight)
        };
        assert_eq!(caret.map(edit_range_is_caret), Some(true));
        assert_eq!(highlight.map(edit_range_is_caret), Some(false));
    }

    #[test]
    fn the_log_summary_contains_only_handle_and_process_id() {
        assert_eq!(
            format_foreground_summary(Some(&info(0x1234))),
            "hwnd=0x1234, pid=42"
        );
        assert_eq!(format_foreground_summary(None), "hwnd=0x0, pid=0");
    }

    #[test]
    fn focus_restore_respects_the_current_app() {
        let recorded = info(0x1234);
        assert!(!should_attempt_focus_restore(
            Some(&recorded),
            Some(&recorded),
            false
        ));
        assert!(!should_attempt_focus_restore(
            Some(&recorded),
            Some(&info(0x9999)),
            false
        ));
    }

    #[test]
    fn focus_restore_triggers_when_an_overlay_or_no_window_has_focus() {
        let recorded = info(0x1234);
        assert!(should_attempt_focus_restore(
            Some(&recorded),
            Some(&info(0x9999)),
            true
        ));
        assert!(should_attempt_focus_restore(Some(&recorded), None, false));
    }

    #[test]
    fn focus_restore_requires_a_recorded_window() {
        let current = info(0x9999);
        assert!(!should_attempt_focus_restore(None, Some(&current), true));
        assert!(!should_attempt_focus_restore(
            Some(&info(0)),
            Some(&current),
            true
        ));
    }
}
