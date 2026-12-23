//! Tells the main page whether its window can be seen, on Windows.
//!
//! WebView2 draws into a child window that isn't told when the top-level window is hidden or
//! minimized. Its page then stays `visible` and keeps rendering the flock behind the
//! main window all day. WebKit pauses a hidden page by itself, so macOS needs none of this.
//!
//! WebView2's own switch, `ICoreWebView2Controller::put_IsVisible`, also stops the rendering, but
//! the window can then show blank for a moment when it comes back. Tauri tried it for that
//! purpose and reverted it (tauri-apps/tauri#9246, #9465). So WebView2 keeps its last picture and
//! the page pauses its endless animations instead (`useWindowShown`).

use tauri::Manager;

/// Sent to the main page with `true` or `false` when that changes.
#[cfg(target_os = "windows")]
const WINDOW_SHOWN_EVENT: &str = "window:shown";

/// Whether the main window is on screen: not hidden in the tray and not minimized. The page asks
/// once when it loads, because the window may have been hidden before the page could listen.
#[tauri::command]
pub fn main_window_shown(app: tauri::AppHandle) -> bool {
    app.get_webview_window("main").is_none_or(|window| {
        window.is_visible().unwrap_or(true) && !window.is_minimized().unwrap_or(false)
    })
}

/// Watches the main window itself, so every way to hide, minimize or show it counts: the tray,
/// the close button, the taskbar, Win+D and the pages' own calls. Call it on the main thread.
#[cfg(target_os = "windows")]
pub fn watch_main_window(app: &tauri::AppHandle) {
    use tauri::Emitter;

    let Some(hwnd) = app
        .get_webview_window("main")
        .and_then(|window| window.hwnd().ok())
    else {
        return;
    };
    let app = app.clone();
    let watching = unsafe {
        win::watch(hwnd.0, move |shown| {
            tracing::debug!("Main window shown: {shown}");
            let _ = app.emit_to("main", WINDOW_SHOWN_EVENT, shown);
        })
    };
    if !watching {
        tracing::warn!("Could not watch the main window; its page animates while hidden");
    }
}

#[cfg(target_os = "windows")]
mod win {
    use std::cell::Cell;
    use windows_sys::Win32::Foundation::{HWND, LPARAM, LRESULT, WPARAM};
    use windows_sys::Win32::UI::Shell::{DefSubclassProc, RemoveWindowSubclass, SetWindowSubclass};
    use windows_sys::Win32::UI::WindowsAndMessaging::{
        IsIconic, IsWindowVisible, WM_NCDESTROY, WM_WINDOWPOSCHANGED,
    };

    const SUBCLASS_ID: usize = 0x4d75_6e69;

    struct Watcher {
        shown: Cell<bool>,
        report: Box<dyn Fn(bool)>,
    }

    unsafe fn is_shown(hwnd: HWND) -> bool {
        IsWindowVisible(hwnd) != 0 && IsIconic(hwnd) == 0
    }

    /// Calls `report` whenever the window starts or stops being on screen.
    ///
    /// # Safety
    /// `hwnd` must be a live window created by the calling thread.
    pub(super) unsafe fn watch(hwnd: HWND, report: impl Fn(bool) + 'static) -> bool {
        let watcher = Box::into_raw(Box::new(Watcher {
            shown: Cell::new(is_shown(hwnd)),
            report: Box::new(report),
        }));
        let watching =
            SetWindowSubclass(hwnd, Some(watcher_proc), SUBCLASS_ID, watcher as usize) != 0;
        if !watching {
            drop(Box::from_raw(watcher));
        }
        watching
    }

    unsafe extern "system" fn watcher_proc(
        hwnd: HWND,
        message: u32,
        wparam: WPARAM,
        lparam: LPARAM,
        _id: usize,
        watcher: usize,
    ) -> LRESULT {
        let watcher = watcher as *mut Watcher;
        if message == WM_NCDESTROY {
            RemoveWindowSubclass(hwnd, Some(watcher_proc), SUBCLASS_ID);
            drop(Box::from_raw(watcher));
            return DefSubclassProc(hwnd, message, wparam, lparam);
        }
        // Windows sends this after every show, hide, minimize and restore.
        if message == WM_WINDOWPOSCHANGED {
            let shown = is_shown(hwnd);
            if (*watcher).shown.replace(shown) != shown {
                ((*watcher).report)(shown);
            }
        }
        DefSubclassProc(hwnd, message, wparam, lparam)
    }

    #[cfg(test)]
    mod tests {
        use super::*;
        use std::{cell::RefCell, ptr::null_mut, rc::Rc};
        use windows_sys::Win32::UI::WindowsAndMessaging::{
            CreateWindowExW, DestroyWindow, SetWindowPos, ShowWindow, SWP_NOACTIVATE, SWP_NOZORDER,
            SW_HIDE, SW_SHOWMINNOACTIVE, SW_SHOWNOACTIVATE, WS_OVERLAPPEDWINDOW,
        };

        #[test]
        fn a_real_window_reports_each_hide_minimize_and_return_once() {
            let class: Vec<u16> = "STATIC\0".encode_utf16().collect();
            unsafe {
                let hwnd = CreateWindowExW(
                    0,
                    class.as_ptr(),
                    class.as_ptr(),
                    WS_OVERLAPPEDWINDOW,
                    0,
                    0,
                    300,
                    200,
                    null_mut(),
                    null_mut(),
                    null_mut(),
                    std::ptr::null(),
                );
                assert!(!hwnd.is_null());
                let reports = Rc::new(RefCell::new(Vec::new()));
                let seen = reports.clone();
                assert!(watch(hwnd, move |shown| seen.borrow_mut().push(shown)));
                let after = |command| {
                    ShowWindow(hwnd, command);
                    reports.take()
                };

                assert_eq!(after(SW_SHOWNOACTIVATE), [true]);
                SetWindowPos(
                    hwnd,
                    null_mut(),
                    20,
                    20,
                    400,
                    300,
                    SWP_NOZORDER | SWP_NOACTIVATE,
                );
                assert!(reports.take().is_empty(), "moving is not a change");
                assert_eq!(after(SW_HIDE), [false]);
                assert_eq!(after(SW_SHOWNOACTIVATE), [true]);
                assert_eq!(after(SW_SHOWMINNOACTIVE), [false]);
                assert!(after(SW_HIDE).is_empty(), "minimized, then hidden");
                assert_eq!(after(SW_SHOWNOACTIVATE), [true]);

                DestroyWindow(hwnd);
                assert_eq!(Rc::strong_count(&reports), 1, "the watcher is freed");
            }
        }
    }
}
