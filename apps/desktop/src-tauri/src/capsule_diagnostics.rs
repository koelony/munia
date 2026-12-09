//! State-only capsule diagnostics, written through the normal application logger.
use crate::hotkey::EscapeAction;
use std::{
    sync::{
        mpsc::{sync_channel, SyncSender},
        OnceLock,
    },
    time::Instant,
};
use tauri::WebviewWindow;

pub(crate) const LOG_TARGET: &str = "munia_lib::capsule_diagnostics";

static START: OnceLock<Instant> = OnceLock::new();
pub(crate) fn elapsed_ms() -> u64 {
    START.get_or_init(Instant::now).elapsed().as_millis() as u64
}

#[derive(Debug)]
pub(crate) enum KeyDiagnostic {
    Gate(EscapeAction),
    #[cfg(target_os = "macos")]
    TapReset {
        timeout: bool,
        enabled: bool,
    },
}

static KEY_EVENTS: OnceLock<SyncSender<(u64, KeyDiagnostic)>> = OnceLock::new();

pub(crate) fn start() {
    START.get_or_init(Instant::now);
    KEY_EVENTS.get_or_init(|| {
        let (tx, rx) = sync_channel(64);
        std::thread::spawn(move || {
            for (at_ms, event) in rx {
                match event {
                    KeyDiagnostic::Gate(action) => {
                        tracing::info!(at_ms, ?action, "Capsule Escape gate")
                    }
                    #[cfg(target_os = "macos")]
                    KeyDiagnostic::TapReset { timeout, enabled } => {
                        tracing::warn!(at_ms, timeout, enabled, "Capsule event tap reset")
                    }
                }
            }
        });
        tx
    });
    #[cfg(target_os = "macos")]
    tauri::async_runtime::spawn(async {
        let mut previous = None;
        loop {
            let level = memory_pressure();
            if previous != Some(level) {
                tracing::info!(
                    at_ms = elapsed_ms(),
                    ?level,
                    "Capsule system memory pressure"
                );
                previous = Some(level);
            }
            tokio::time::sleep(std::time::Duration::from_secs(5)).await;
        }
    });
}

/// The event tap must never wait for the log file.
pub(crate) fn key_event(event: KeyDiagnostic) {
    if let Some(tx) = KEY_EVENTS.get() {
        let _ = tx.try_send((elapsed_ms(), event));
    }
}

#[cfg(target_os = "macos")]
fn memory_pressure() -> Option<i32> {
    let mut level: libc::c_int = 0;
    let mut len = std::mem::size_of_val(&level);
    // Read one integer from the kernel. Normal/warning/critical are 1/2/4.
    let result = unsafe {
        libc::sysctlbyname(
            c"kern.memorystatus_vm_pressure_level".as_ptr(),
            (&mut level as *mut libc::c_int).cast(),
            &mut len,
            std::ptr::null_mut(),
            0,
        )
    };
    (result == 0 && len == std::mem::size_of_val(&level)).then_some(level)
}

#[derive(PartialEq, Debug)]
struct WindowState {
    requested: bool,
    observed: Option<bool>,
    on_display: Option<bool>,
}

fn intersects(a: crate::ask_panel::LogicalRect, b: crate::ask_panel::LogicalRect) -> bool {
    a.width > 0.
        && a.height > 0.
        && b.width > 0.
        && b.height > 0.
        && a.x < b.x + b.width
        && b.x < a.x + a.width
        && a.y < b.y + b.height
        && b.y < a.y + a.height
}

fn frame_on_display(w: &WebviewWindow) -> Option<bool> {
    use crate::ask_panel::logical_rect;
    let pos = w.outer_position().ok()?;
    let size = w.outer_size().ok()?;
    // Tao's macOS positions are global points multiplied by each object's own scale.
    // Other platforms supply physical desktop coordinates.
    #[cfg(target_os = "macos")]
    let scale = w.scale_factor().ok()?;
    #[cfg(not(target_os = "macos"))]
    let scale = 1.;
    let frame = logical_rect(pos.x, pos.y, size.width, size.height, scale);
    let monitors = w.available_monitors().ok()?;
    Some(monitors.iter().any(|m| {
        #[cfg(target_os = "macos")]
        let scale = m.scale_factor();
        let p = m.position();
        let s = m.size();
        intersects(frame, logical_rect(p.x, p.y, s.width, s.height, scale))
    }))
}

#[tauri::command]
pub async fn report_capsule_visibility(window: WebviewWindow, requested: bool) {
    if window.label() != "capsule" {
        return;
    }
    static PREVIOUS: std::sync::Mutex<Option<WindowState>> = std::sync::Mutex::new(None);
    let state = WindowState {
        requested,
        observed: window.is_visible().ok(),
        on_display: frame_on_display(&window),
    };
    let mut previous = PREVIOUS.lock().unwrap_or_else(|e| e.into_inner());
    if previous.as_ref() != Some(&state) {
        tracing::info!(at_ms = elapsed_ms(), ?state, "Capsule visibility");
        *previous = Some(state);
    }
}

#[cfg(target_os = "macos")]
pub(crate) fn webcontent_terminated(w: &tauri::Webview) {
    let label = match w.label() {
        "capsule" => "capsule",
        "ask" => "ask",
        "main" => "main",
        _ => "other",
    };
    // Installing a handler replaces Tauri's automatic reload. Preserve that recovery.
    tracing::warn!(at_ms = elapsed_ms(), label, "WebContent terminated");
    if w.reload().is_err() {
        tracing::warn!(label, "WebContent reload failed");
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::ask_panel::LogicalRect;
    #[test]
    fn frame_must_overlap_a_display() {
        let display = LogicalRect {
            x: -100.,
            y: -100.,
            width: 100.,
            height: 100.,
        };
        assert!(intersects(
            display,
            LogicalRect {
                x: -5.,
                y: -5.,
                width: 12.,
                height: 12.
            }
        ));
        assert!(!intersects(display, LogicalRect { x: 0., ..display }));
        assert!(!intersects(
            display,
            LogicalRect {
                width: 0.,
                ..display
            }
        ));
    }
}
