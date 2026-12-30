//! Experimental meeting capture. Only the main window can read the in-memory transcript.
mod capture;
mod chunks;
mod echo;
mod inference;
mod session;
mod speakers;

use crate::pipeline::{PipelineHandle, PipelineState};
use crate::shortcut_gate::{ShortcutGate, ShortcutGateState};
use serde::Serialize;
use std::sync::{
    atomic::{AtomicBool, AtomicU8, Ordering},
    Arc, Mutex, MutexGuard,
};
use std::time::Instant;
use tauri::{AppHandle, Emitter, Manager, WebviewWindow};
use tauri_plugin_global_shortcut::{GlobalShortcutExt, Shortcut, ShortcutState};

enum Packet {
    Samples {
        mic: bool,
        pcm: Vec<f32>,
        at_ms: u64,
    },
    Failed,
}

#[derive(Clone, Serialize)]
#[serde(rename_all = "camelCase")]
struct Line {
    echo: bool,
    speaker: Option<usize>,
    mic: bool,
    start_ms: u64,
    end_ms: u64,
    text: String,
}

#[derive(Default, Clone, Copy, PartialEq, Eq, Serialize)]
#[serde(rename_all = "lowercase")]
enum Phase {
    #[default]
    Idle,
    Starting,
    Recording,
    Processing,
    Done,
    Error,
}

#[derive(Default, Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub(crate) struct Meeting {
    enabled: bool,
    mic: bool,
    phase: Phase,
    elapsed_ms: u64,
    levels: [u8; 2],
    lines: Vec<Line>,
    minutes: String,
    error: Option<&'static str>,
}

impl Meeting {
    fn busy(&self) -> bool {
        matches!(
            self.phase,
            Phase::Starting | Phase::Recording | Phase::Processing
        )
    }
    fn ready(&self) -> bool {
        self.enabled && !self.busy() && self.lines.is_empty() && self.minutes.is_empty()
    }
    fn reset(&mut self) {
        *self = Self {
            enabled: self.enabled,
            mic: self.enabled,
            ..Self::default()
        };
    }
}

const RUN: u8 = 0;
const STOP: u8 = 1;
const CANCEL: u8 = 2;

#[derive(Default)]
struct Inner {
    view: Meeting,
    started: Option<Instant>,
    signal: Arc<AtomicU8>,
}
impl Inner {
    fn snapshot(&self) -> Meeting {
        let mut view = self.view.clone();
        if let Some(start) = self.started {
            view.elapsed_ms = start.elapsed().as_millis() as u64;
        }
        view
    }
}

#[derive(Default)]
pub(crate) struct State {
    inner: Mutex<Inner>,
    registered: AtomicBool,
    pressed: AtomicBool,
}

impl State {
    fn lock(&self) -> MutexGuard<'_, Inner> {
        self.inner.lock().unwrap_or_else(|p| p.into_inner())
    }
}

pub(crate) fn busy(app: &AppHandle) -> bool {
    app.try_state::<State>()
        .is_some_and(|s| s.lock().view.busy())
}

fn changed(app: &AppHandle) {
    let _ = app.emit_to("main", "meeting-changed", ());
}
fn shortcut() -> Shortcut {
    use tauri_plugin_global_shortcut::{Code, Modifiers};
    let primary = if cfg!(target_os = "macos") {
        Modifiers::SUPER
    } else {
        Modifiers::CONTROL
    };
    Shortcut::new(
        Some(primary | Modifiers::ALT | Modifiers::SHIFT),
        Code::KeyM,
    )
}
fn allowed(app: &AppHandle) -> bool {
    app.state::<ShortcutGateState>().get() == ShortcutGate::All
}

// Settings and onboarding rebuild all global registrations together. Never let an
// experiment steal a configured binding, or fall through to the dictation handler.
pub(crate) fn paused(app: &AppHandle) {
    if let Some(s) = app.try_state::<State>() {
        s.registered.store(false, Ordering::Release);
        s.pressed.store(false, Ordering::Release);
    }
}

pub(crate) fn reregister(app: &AppHandle) {
    let Some(s) = app.try_state::<State>() else {
        return;
    };
    paused(app);
    if !s.lock().view.enabled || !allowed(app) {
        return;
    }
    if !app.global_shortcut().is_registered(shortcut())
        && app.global_shortcut().register(shortcut()).is_ok()
    {
        s.registered.store(true, Ordering::Release);
    } else {
        let mut state = s.lock();
        state.signal.fetch_max(STOP, Ordering::SeqCst);
        state.view.enabled = false;
        state.view.error = Some("shortcut");
        drop(state);
        changed(app);
    }
}

pub(crate) fn handle(app: &AppHandle, key: &Shortcut, edge: ShortcutState) -> bool {
    if *key != shortcut() {
        return false;
    }
    let Some(s) = app.try_state::<State>() else {
        return false;
    };
    if !s.registered.load(Ordering::Acquire) {
        return false;
    }
    if edge == ShortcutState::Released {
        s.pressed.store(false, Ordering::Release);
    } else if !s.pressed.swap(true, Ordering::AcqRel) && allowed(app) {
        // Don't call back into the shortcut manager from inside its handler.
        let app = app.clone();
        tauri::async_runtime::spawn_blocking(move || {
            let phase = app.state::<State>().lock().view.phase;
            let action = if matches!(phase, Phase::Recording | Phase::Starting) {
                "stop"
            } else {
                "start"
            };
            if control(&app, action).is_err() {
                crate::restore_main_window(&app);
            }
        });
    }
    true
}

fn check(window: &WebviewWindow) -> Result<AppHandle, String> {
    if window.label() != "main" {
        return Err("unsupported".into());
    }
    Ok(window.app_handle().clone())
}
#[tauri::command]
pub(crate) fn meeting_status(window: WebviewWindow) -> Result<Meeting, String> {
    let app = check(&window)?;
    let view = app.state::<State>().lock().snapshot();
    Ok(view)
}
#[tauri::command]
pub(crate) async fn meeting_configure(
    window: WebviewWindow,
    enabled: bool,
) -> Result<Meeting, String> {
    let app = check(&window)?;
    let s = app.state::<State>();
    if enabled && (!cfg!(any(target_os = "macos", target_os = "windows")) || !allowed(&app)) {
        return Err("unsupported".into());
    }
    if s.lock().view.busy() {
        return Err("busy".into());
    }
    #[cfg(target_os = "macos")]
    if enabled && !s.lock().view.enabled {
        use crate::commands::permissions::{get_microphone_permission, PermissionStatus};
        // The UI requests the microphone first. Never trigger the system prompt without it.
        if get_microphone_permission() != PermissionStatus::Granted {
            return Err("capture".into());
        }
        let permission = tauri::async_runtime::spawn_blocking(|| capture::system_permission(true))
            .await
            .map_err(|_| "access")?;
        if !allowed(&app) || s.lock().view.busy() {
            return Err("busy".into());
        }
        tracing::info!(granted = permission.is_ok(), "Meeting access check");
        if let Err(reason) = permission {
            let mut state = s.lock();
            if !state.view.enabled {
                state.view.error = Some(reason);
            }
            return Ok(state.snapshot());
        }
    }
    let bound = s.registered.load(Ordering::Acquire);
    if enabled && !bound {
        if app.global_shortcut().is_registered(shortcut()) {
            return Err("shortcut".into());
        }
        app.global_shortcut()
            .register(shortcut())
            .map_err(|_| "shortcut")?;
    } else if !enabled && bound {
        app.global_shortcut()
            .unregister(shortcut())
            .map_err(|_| "shortcut")?;
    }
    s.registered.store(enabled, Ordering::Release);
    s.pressed.store(false, Ordering::Release);
    let mut state = s.lock();
    state.view.enabled = enabled;
    if enabled {
        state.view.mic = true;
        if state.view.error == Some("access") {
            state.view.error = None;
        }
    } else if state.view.lines.is_empty() && state.view.minutes.is_empty() {
        state.view.reset();
    }
    let view = state.snapshot();
    drop(state);
    changed(&app);
    Ok(view)
}

#[tauri::command]
pub(crate) fn meeting_control(window: WebviewWindow, action: String) -> Result<Meeting, String> {
    control(&check(&window)?, &action)
}

fn control(app: &AppHandle, action: &str) -> Result<Meeting, String> {
    let s = app.state::<State>();
    let mut state = s.lock();
    match action {
        "clear" if !state.view.busy() => state.view.reset(),
        "cancel" if state.view.busy() => {
            state.signal.store(CANCEL, Ordering::SeqCst);
            state.view.reset();
            state.view.phase = Phase::Processing;
        }
        "stop" if matches!(state.view.phase, Phase::Starting | Phase::Recording) => {
            state.signal.fetch_max(STOP, Ordering::SeqCst);
            state.view.phase = Phase::Processing;
        }
        "start" if state.view.ready() && allowed(app) => {
            if app
                .state::<crate::commands::ask::AskDictationState>()
                .is_busy()
                || app.state::<PipelineHandle>().current_state() != PipelineState::Idle
                || app
                    .state::<crate::hands_free::runtime::HandsFreeState>()
                    .is_running()
            {
                return Err("busy".into());
            }
            state.view.reset();
            state.view.phase = Phase::Starting;
            state.signal = Arc::new(AtomicU8::new(RUN));
            let signal = state.signal.clone();
            let handle = app.clone();
            if std::thread::Builder::new()
                .name("meeting".into())
                .spawn(move || {
                    let result = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
                        session::run(&handle, true, &signal)
                    }))
                    .unwrap_or(Err("interrupted"));
                    tracing::info!(
                        outcome = result.as_ref().err().copied().unwrap_or("ok"),
                        "Meeting worker finished"
                    );
                    let s = handle.state::<State>();
                    let mut state = s.lock();
                    state.started = None;
                    if signal.load(Ordering::SeqCst) == CANCEL
                        || (state.view.phase == Phase::Processing
                            && state.view.lines.is_empty()
                            && result.is_ok())
                    {
                        state.view.reset();
                    } else {
                        state.view.phase = if result.is_ok() {
                            Phase::Done
                        } else {
                            Phase::Error
                        };
                        state.view.error = result.err();
                    }
                    drop(state);
                    changed(&handle);
                })
                .is_err()
            {
                state.view.reset();
                return Err("interrupted".into());
            }
        }
        _ => return Err("busy".into()),
    }
    let view = state.snapshot();
    drop(state);
    changed(app);
    Ok(view)
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn results_cannot_be_overwritten_and_clear_preserves_both_sources_when_enabled() {
        let mut m = Meeting::default();
        assert!(!m.ready());
        m.enabled = true;
        m.phase = Phase::Processing;
        assert!(!m.ready());
        m.phase = Phase::Error;
        m.lines.push(Line {
            echo: false,
            speaker: None,
            mic: true,
            start_ms: 0,
            end_ms: 1000,
            text: "sample".into(),
        });
        assert!(!m.ready());
        m.reset();
        assert!(m.ready() && m.mic && m.lines.is_empty());
        m.enabled = false;
        m.reset();
        assert!(!m.ready() && !m.mic);
    }
}
